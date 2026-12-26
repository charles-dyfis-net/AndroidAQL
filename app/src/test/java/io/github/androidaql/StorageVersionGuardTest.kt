package io.github.androidaql

import io.github.androidaql.storage.AqlRingBufferStore
import io.github.androidaql.storage.MetadataDatabase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files

class StorageVersionGuardTest {

    private fun writeSqliteHeader(file: File, userVersion: Int) {
        val bytes = ByteArray(100)
        val magic = "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII)
        System.arraycopy(magic, 0, bytes, 0, magic.size)
        ByteBuffer.wrap(bytes, 60, 4)
            .order(ByteOrder.BIG_ENDIAN)
            .putInt(userVersion)
        file.writeBytes(bytes)
    }

    private fun writeRingHeader(file: File, magic: String, formatVersion: Int, archiveCount: Int = 1) {
        val bytes = ByteArray(AqlRingBufferStore.HEADER_SIZE)
        val magicBytes = magic.toByteArray(Charsets.US_ASCII)
        System.arraycopy(magicBytes, 0, bytes, 0, magicBytes.size)
        ByteBuffer.wrap(bytes, 8, 8)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putInt(formatVersion)
            .putInt(archiveCount)
        file.writeBytes(bytes)
    }

    @Test
    fun sqliteHeaderProbe_readsBigEndianUserVersionAndRejectsInvalidFiles() {
        val dir = Files.createTempDirectory("aql-sqlite-guard").toFile()
        try {
            val missing = File(dir, "missing.db")
            assertNull(MetadataDatabase.readOnDiskSchemaVersion(missing))

            val truncated = File(dir, "truncated.db").apply { writeBytes(ByteArray(32)) }
            assertNull(MetadataDatabase.readOnDiskSchemaVersion(truncated))

            val nonSqlite = File(dir, "other.db").apply { writeBytes(ByteArray(100) { 0x55 }) }
            assertNull(MetadataDatabase.readOnDiskSchemaVersion(nonSqlite))

            val currentDb = File(dir, "current.db")
            writeSqliteHeader(currentDb, MetadataDatabase.DB_VERSION)
            assertEquals(MetadataDatabase.DB_VERSION, MetadataDatabase.readOnDiskSchemaVersion(currentDb))

            val futureDb = File(dir, "future.db")
            writeSqliteHeader(futureDb, MetadataDatabase.DB_VERSION + 1)
            assertEquals(MetadataDatabase.DB_VERSION + 1, MetadataDatabase.readOnDiskSchemaVersion(futureDb))

            val multiByteVersionDb = File(dir, "multibyte.db")
            writeSqliteHeader(multiByteVersionDb, 258)
            assertEquals(258, MetadataDatabase.readOnDiskSchemaVersion(multiByteVersionDb))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun ringHeaderProbe_readsVersionAndDetectsFutureVersions() {
        val dir = Files.createTempDirectory("aql-ring-guard").toFile()
        try {
            val missing = File(dir, "missing.aqlring")
            assertNull(AqlRingBufferStore.readOnDiskFormatVersion(missing))
            assertNull(AqlRingBufferStore.findUnsupportedNewerFormatVersion(missing))

            val truncated = File(dir, "truncated.aqlring").apply { writeBytes(ByteArray(8)) }
            assertNull(AqlRingBufferStore.readOnDiskFormatVersion(truncated))

            val garbage = File(dir, "garbage.aqlring").apply { writeBytes(ByteArray(64) { 0x7F }) }
            assertNull(AqlRingBufferStore.readOnDiskFormatVersion(garbage))
            assertNull(AqlRingBufferStore.findUnsupportedNewerFormatVersion(garbage))

            val realRing = File(dir, "real.aqlring")
            AqlRingBufferStore(
                file = realRing,
                deviceId = 1L,
                archiveSpecs = listOf(AqlRingBufferStore.ArchiveSpec(stepSec = 15, slotCount = 16))
            ).use { /* initialize header */ }
            assertEquals(
                AqlRingBufferStore.FORMAT_VERSION,
                AqlRingBufferStore.readOnDiskFormatVersion(realRing)
            )
            assertNull(AqlRingBufferStore.findUnsupportedNewerFormatVersion(realRing))

            val futureVersionRing = File(dir, "future_ver.aqlring")
            writeRingHeader(futureVersionRing, AqlRingBufferStore.MAGIC_HEADER, AqlRingBufferStore.FORMAT_VERSION + 1)
            assertEquals(
                AqlRingBufferStore.FORMAT_VERSION + 1,
                AqlRingBufferStore.readOnDiskFormatVersion(futureVersionRing)
            )
            assertEquals(
                AqlRingBufferStore.FORMAT_VERSION + 1,
                AqlRingBufferStore.findUnsupportedNewerFormatVersion(futureVersionRing)
            )

            val futureMagicRing = File(dir, "future_magic.aqlring")
            writeRingHeader(futureMagicRing, "AQLRING2", 1)
            assertEquals(2, AqlRingBufferStore.readOnDiskFormatVersion(futureMagicRing))
            assertEquals(2, AqlRingBufferStore.findUnsupportedNewerFormatVersion(futureMagicRing))

            val zeroVersionRing = File(dir, "zero_ver.aqlring")
            writeRingHeader(zeroVersionRing, AqlRingBufferStore.MAGIC_HEADER, 0)
            assertNull(AqlRingBufferStore.readOnDiskFormatVersion(zeroVersionRing))
            assertNull(AqlRingBufferStore.findUnsupportedNewerFormatVersion(zeroVersionRing))
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun writeRingWithArchive0(
        file: File,
        archiveCount: Int,
        stepSec: Int,
        slotCount: Int,
        slotSizeBytes: Int = AqlRingBufferStore.SLOT_SIZE_BYTES
    ) {
        val bytes = ByteArray(AqlRingBufferStore.HEADER_SIZE + AqlRingBufferStore.ARCHIVE_DESC_SIZE)
        val magicBytes = AqlRingBufferStore.MAGIC_HEADER.toByteArray(Charsets.US_ASCII)
        System.arraycopy(magicBytes, 0, bytes, 0, magicBytes.size)
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        buf.position(8)
        buf.putInt(AqlRingBufferStore.FORMAT_VERSION)
        buf.putInt(archiveCount)
        buf.position(AqlRingBufferStore.HEADER_SIZE)
        buf.putInt(stepSec)
        buf.putInt(slotCount)
        buf.putInt(slotSizeBytes)
        buf.putInt(AqlRingBufferStore.HEADER_SIZE + archiveCount * AqlRingBufferStore.ARCHIVE_DESC_SIZE)
        file.writeBytes(bytes)
    }

    @Test
    fun ringHeaderProbe_detectsIncompatibleLayoutUnderVersion1WithoutBlockingLegacyMigration() {
        val dir = Files.createTempDirectory("aql-ring-layout-guard").toFile()
        try {
            val defaultRing = File(dir, "default.aqlring")
            writeRingWithArchive0(defaultRing, archiveCount = 1, stepSec = 15, slotCount = 80_640)
            assertNull(AqlRingBufferStore.findIncompatibleRingHeader(defaultRing))

            // Legacy multi-archive files whose Archive 0 matches DEFAULT_ARCHIVES must still migrate
            val legacyMultiArchive = File(dir, "legacy_multi.aqlring")
            writeRingWithArchive0(legacyMultiArchive, archiveCount = 3, stepSec = 15, slotCount = 80_640)
            assertNull(AqlRingBufferStore.findIncompatibleRingHeader(legacyMultiArchive))

            // 30-day ring under FORMAT_VERSION 1 must be flagged as incompatible layout
            val longerRing = File(dir, "longer_30d.aqlring")
            writeRingWithArchive0(longerRing, archiveCount = 1, stepSec = 15, slotCount = 172_800)
            val longerRes = AqlRingBufferStore.findIncompatibleRingHeader(longerRing)
            assertNotNull(longerRes)
            assertTrue(longerRes!!.isUnsupportedLayout)
            assertEquals(1, longerRes.formatVersion)
            assertEquals(172_800, longerRes.slotCount)

            // Different step cadence under FORMAT_VERSION 1
            val differentStepRing = File(dir, "step_10s.aqlring")
            writeRingWithArchive0(differentStepRing, archiveCount = 1, stepSec = 10, slotCount = 80_640)
            val stepRes = AqlRingBufferStore.findIncompatibleRingHeader(differentStepRing)
            assertNotNull(stepRes)
            assertTrue(stepRes!!.isUnsupportedLayout)
            assertEquals(10, stepRes.stepSec)

            // Different slot size under FORMAT_VERSION 1
            val differentSlotSizeRing = File(dir, "slot_40b.aqlring")
            writeRingWithArchive0(differentSlotSizeRing, archiveCount = 1, stepSec = 15, slotCount = 80_640, slotSizeBytes = 40)
            val slotSizeRes = AqlRingBufferStore.findIncompatibleRingHeader(differentSlotSizeRing)
            assertNotNull(slotSizeRes)
            assertTrue(slotSizeRes!!.isUnsupportedLayout)
            assertEquals(40, slotSizeRes.slotSizeBytes)

            // Zeroed/corrupted Archive 0 descriptor still returns null so self-healing works
            val zeroedArchive0 = File(dir, "zeroed.aqlring")
            writeRingWithArchive0(zeroedArchive0, archiveCount = 1, stepSec = 0, slotCount = 0, slotSizeBytes = 0)
            assertNull(AqlRingBufferStore.findIncompatibleRingHeader(zeroedArchive0))

            // Newer format version reports isUnsupportedLayout = false
            val futureVerRing = File(dir, "future_v2.aqlring")
            writeRingHeader(futureVerRing, AqlRingBufferStore.MAGIC_HEADER, AqlRingBufferStore.FORMAT_VERSION + 1)
            val futureRes = AqlRingBufferStore.findIncompatibleRingHeader(futureVerRing)
            assertNotNull(futureRes)
            assertFalse(futureRes!!.isUnsupportedLayout)
            assertEquals(AqlRingBufferStore.FORMAT_VERSION + 1, futureRes.formatVersion)
        } finally {
            dir.deleteRecursively()
        }
    }
}
