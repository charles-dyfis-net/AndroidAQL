package io.github.androidaql

import android.content.Context
import android.content.Intent
import android.database.sqlite.SQLiteDatabase
import android.os.SystemClock
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.androidaql.service.AqlCollectorService
import io.github.androidaql.service.ServiceNotificationManager
import io.github.androidaql.storage.AqlRingBufferStore
import io.github.androidaql.storage.MetadataDatabase
import io.github.androidaql.ui.MainActivity
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files

@RunWith(AndroidJUnit4::class)
class StorageVersionGuardAndroidTest {

    private val ctx: Context
        get() = InstrumentationRegistry.getInstrumentation().targetContext

    private val defaultDbFile: File
        get() = ctx.getDatabasePath(MetadataDatabase.DB_NAME)

    private val defaultRingFile: File
        get() = File(ctx.filesDir, AqlCollectorService.DEFAULT_RING_FILE_NAME)

    private fun stopServiceAndCleanDefaultStorage() {
        ctx.stopService(Intent(ctx, AqlCollectorService::class.java))
        val deadline = SystemClock.uptimeMillis() + 2_000L
        while (AqlCollectorService.instance != null && SystemClock.uptimeMillis() < deadline) {
            SystemClock.sleep(50)
        }
        AqlCollectorService.clearLastIncompatibleStorageStateForTesting()
        ctx.deleteDatabase(MetadataDatabase.DB_NAME)
        defaultRingFile.delete()
    }

    @Before
    fun setUp() {
        stopServiceAndCleanDefaultStorage()
    }

    @After
    fun tearDown() {
        stopServiceAndCleanDefaultStorage()
    }

    private fun seedDefaultDb() {
        MetadataDatabase(ctx).use { db ->
            db.createKnownPlaceWithWifi("Home", "HomeWifi")
        }
    }

    private fun seedDefaultRing(
        archiveSpecs: List<AqlRingBufferStore.ArchiveSpec> = AqlRingBufferStore.DEFAULT_ARCHIVES
    ) {
        AqlRingBufferStore(defaultRingFile, deviceId = 1L, archiveSpecs = archiveSpecs).use { ring ->
            ring.writeSample(
                AqlRingBufferStore.RawSampleInput(
                    timestampEpochSec = 1_795_000_005L,
                    knownPlaceId = 0,
                    co2Ppm = 700,
                    pm25Ugm3 = 8,
                    pm10Ugm3 = 12,
                    tempC = 19f,
                    humidityPct = 40f
                )
            )
        }
    }

    private fun isActivityBlocked(scenario: ActivityScenario<MainActivity>): Boolean {
        var blocked = false
        scenario.onActivity { activity ->
            blocked = activity.isBlockedByIncompatibleStorageForTesting
        }
        return blocked
    }

    private fun waitUntilActivityBlocked(
        scenario: ActivityScenario<MainActivity>,
        timeoutMs: Long = 4_000L
    ): Boolean {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            if (isActivityBlocked(scenario)) return true
            SystemClock.sleep(100)
        }
        return isActivityBlocked(scenario)
    }

    private fun writeFutureRingFile(
        file: File,
        formatVersion: Int,
        magic: String = AqlRingBufferStore.MAGIC_HEADER
    ) {
        val bytes = ByteArray(128) { idx -> (idx * 7 and 0xFF).toByte() }
        val magicBytes = magic.toByteArray(Charsets.US_ASCII)
        System.arraycopy(magicBytes, 0, bytes, 0, magicBytes.size)
        ByteBuffer.wrap(bytes, 8, 8)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putInt(formatVersion)
            .putInt(1)
        file.writeBytes(bytes)
    }

    @Test
    fun newerSqliteUserVersion_isDetectedWithoutModifyingFileAndOnDowngradeThrowsTypedException() {
        val dbName = "storage_guard_newer_db_${System.nanoTime()}.db"
        val tempDir = Files.createTempDirectory("aql-guard-android-db").toFile()
        val absentRing = File(tempDir, "absent.aqlring")
        try {
            MetadataDatabase(ctx, dbName).use { db ->
                db.createKnownPlaceWithWifi("Home", "HomeWifi")
            }
            assertNull(MetadataDatabase.findUnsupportedNewerSchemaVersion(ctx, dbName))
            assertNull(AqlCollectorService.findIncompatibleNewerStorage(ctx, dbName, absentRing))

            val dbFile = ctx.getDatabasePath(dbName)
            val futureVersion = MetadataDatabase.DB_VERSION + 1
            SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READWRITE).use { rawDb ->
                rawDb.version = futureVersion
            }

            val snapshotBytes = dbFile.readBytes()

            assertEquals(
                futureVersion,
                MetadataDatabase.findUnsupportedNewerSchemaVersion(ctx, dbName)
            )
            val detected = AqlCollectorService.findIncompatibleNewerStorage(ctx, dbName, absentRing)
            assertNotNull(detected)
            assertEquals(futureVersion, detected?.dbSchemaVersion)
            assertNull(detected?.ringFormatVersion)
            assertFalse(detected!!.ringLayoutIncompatible)
            assertArrayEquals(
                "Header probe must not modify the on-disk SQLite file",
                snapshotBytes,
                dbFile.readBytes()
            )

            MetadataDatabase(ctx, dbName).use { reopen ->
                try {
                    reopen.writableDatabase
                    fail("Expected UnsupportedNewerDatabaseVersionException on downgrade")
                } catch (expected: MetadataDatabase.UnsupportedNewerDatabaseVersionException) {
                    assertEquals(futureVersion, expected.onDiskVersion)
                    assertEquals(MetadataDatabase.DB_VERSION, expected.supportedVersion)
                }
            }
            assertEquals(
                futureVersion,
                MetadataDatabase.findUnsupportedNewerSchemaVersion(ctx, dbName)
            )
        } finally {
            ctx.deleteDatabase(dbName)
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun newerRingFormatVersion_isDetectedWithoutOverwritingFile() {
        val absentDbName = "storage_guard_absent_${System.nanoTime()}.db"
        val tempDir = Files.createTempDirectory("aql-guard-android-ring").toFile()
        try {
            val ringFile = File(tempDir, "device_1.aqlring")
            val futureRingVersion = AqlRingBufferStore.FORMAT_VERSION + 1
            writeFutureRingFile(ringFile, futureRingVersion)
            val originalBytes = ringFile.readBytes()

            assertEquals(
                futureRingVersion,
                AqlRingBufferStore.findUnsupportedNewerFormatVersion(ringFile)
            )
            val detected = AqlCollectorService.findIncompatibleNewerStorage(ctx, absentDbName, ringFile)
            assertNotNull(detected)
            assertNull(detected?.dbSchemaVersion)
            assertEquals(futureRingVersion, detected?.ringFormatVersion)
            assertFalse(detected!!.ringLayoutIncompatible)
            assertArrayEquals(
                "Ring version probe must leave newer .aqlring file untouched",
                originalBytes,
                ringFile.readBytes()
            )
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun bothNewerDbAndRing_reportsBothAndCurrentVersionsReturnNull() {
        val dbName = "storage_guard_both_${System.nanoTime()}.db"
        val tempDir = Files.createTempDirectory("aql-guard-android-both").toFile()
        try {
            val ringFile = File(tempDir, "device_1.aqlring")
            AqlRingBufferStore(ringFile, deviceId = 1L).use { /* initialize current default v1 ring */ }

            MetadataDatabase(ctx, dbName).use { db ->
                db.writableDatabase
            }
            assertNull(AqlCollectorService.findIncompatibleNewerStorage(ctx, dbName, ringFile))

            val dbFile = ctx.getDatabasePath(dbName)
            val futureDbVersion = MetadataDatabase.DB_VERSION + 2
            SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READWRITE).use { rawDb ->
                rawDb.version = futureDbVersion
            }
            writeFutureRingFile(ringFile, AqlRingBufferStore.FORMAT_VERSION + 1, magic = "AQLRING2")

            val detected = AqlCollectorService.findIncompatibleNewerStorage(ctx, dbName, ringFile)
            assertNotNull(detected)
            assertEquals(futureDbVersion, detected?.dbSchemaVersion)
            assertEquals(2, detected?.ringFormatVersion)
        } finally {
            ctx.deleteDatabase(dbName)
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun buildIncompatibleStorageStoppingNotification_buildsValidNotification() {
        val notification = ServiceNotificationManager.buildIncompatibleStorageStoppingNotification(ctx)
        assertNotNull(notification)
        assertEquals(AqlCollectorService.CHANNEL_STATUS, notification.channelId)
    }

    @Test
    fun newerDbHeader_blocksMainActivityAndAutoStartAndPreservesFiles() {
        seedDefaultDb()
        seedDefaultRing()
        SQLiteDatabase.openDatabase(defaultDbFile.path, null, SQLiteDatabase.OPEN_READWRITE).use { rawDb ->
            rawDb.version = MetadataDatabase.DB_VERSION + 1
        }
        val dbBefore = defaultDbFile.readBytes()
        val ringBefore = defaultRingFile.readBytes()

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            assertTrue(waitUntilActivityBlocked(scenario))
            scenario.moveToState(Lifecycle.State.CREATED)
            scenario.moveToState(Lifecycle.State.RESUMED)
            scenario.recreate()
            assertTrue(waitUntilActivityBlocked(scenario))
        }

        assertNull(AqlCollectorService.instance)
        assertFalse(AqlCollectorService.tryAutoStartService(ctx, "boot_completed"))
        assertArrayEquals(dbBefore, defaultDbFile.readBytes())
        assertArrayEquals(ringBefore, defaultRingFile.readBytes())
    }

    @Test
    fun newerRingVersion_blocksMainActivityAndPreservesFiles() {
        seedDefaultDb()
        seedDefaultRing()
        val ringBytes = defaultRingFile.readBytes()
        ByteBuffer.wrap(ringBytes).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(8, AqlRingBufferStore.FORMAT_VERSION + 1)
        defaultRingFile.writeBytes(ringBytes)
        val dbBefore = defaultDbFile.readBytes()

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            assertTrue(waitUntilActivityBlocked(scenario))
        }

        assertNull(AqlCollectorService.instance)
        assertFalse(AqlCollectorService.tryAutoStartService(ctx, "boot_completed"))
        assertArrayEquals(dbBefore, defaultDbFile.readBytes())
        assertArrayEquals(ringBytes, defaultRingFile.readBytes())
    }

    @Test
    fun sameVersionDifferentRingLayout_blocksMainActivityAndPreservesRing() {
        seedDefaultDb()
        seedDefaultRing(archiveSpecs = listOf(AqlRingBufferStore.ArchiveSpec(stepSec = 15, slotCount = 172_800)))
        val ringBefore = defaultRingFile.readBytes()

        val detected = AqlCollectorService.findIncompatibleNewerStorage(ctx)
        assertNotNull(detected)
        assertTrue(detected!!.ringLayoutIncompatible)
        assertNull(detected.ringFormatVersion)

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            assertTrue(waitUntilActivityBlocked(scenario))
        }

        assertNull(AqlCollectorService.instance)
        assertFalse(AqlCollectorService.tryAutoStartService(ctx, "boot_completed"))
        assertArrayEquals(
            "Different-layout AQLRING1 ring must be preserved untouched",
            ringBefore,
            defaultRingFile.readBytes()
        )
    }

    @Test
    fun directServiceStartWhileBlocked_doesNotCrashOrInitializeService() {
        seedDefaultDb()
        SQLiteDatabase.openDatabase(defaultDbFile.path, null, SQLiteDatabase.OPEN_READWRITE).use { rawDb ->
            rawDb.version = MetadataDatabase.DB_VERSION + 1
        }
        val dbBefore = defaultDbFile.readBytes()

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            assertTrue(waitUntilActivityBlocked(scenario))
            ContextCompat.startForegroundService(ctx, Intent(ctx, AqlCollectorService::class.java))
            SystemClock.sleep(1_500)
        }

        assertNull(AqlCollectorService.instance)
        assertNotNull(AqlCollectorService.lastIncompatibleStorageState)
        assertArrayEquals(dbBefore, defaultDbFile.readBytes())
    }

    @Test
    fun newerDbVersionOnlyInWal_caughtByFallbackAndPreservesData() {
        seedDefaultDb()
        seedDefaultRing()
        val ringBefore = defaultRingFile.readBytes()

        // Create a WAL containing user_version = DB_VERSION + 1 while leaving main DB header at DB_VERSION
        val tempCopy = File(ctx.cacheDir, "wal_probe_${System.nanoTime()}.db")
        try {
            defaultDbFile.copyTo(tempCopy, overwrite = true)
            val writer = SQLiteDatabase.openDatabase(tempCopy.path, null, SQLiteDatabase.OPEN_READWRITE)
            try {
                writer.enableWriteAheadLogging()
                writer.version = MetadataDatabase.DB_VERSION + 1
                writer.execSQL(
                    "INSERT INTO known_wifi_network(known_place_id, ssid, bssid_list) " +
                        "SELECT known_place_id, 'WalOnlySsid', '' FROM known_wifi_network LIMIT 1"
                )
                for (suffix in listOf("", "-wal")) {
                    val src = File(tempCopy.path + suffix)
                    if (src.exists()) {
                        src.copyTo(File(defaultDbFile.path + suffix), overwrite = true)
                    }
                }
            } finally {
                writer.close()
            }
        } finally {
            File(tempCopy.path).delete()
            File(tempCopy.path + "-wal").delete()
            File(tempCopy.path + "-shm").delete()
        }

        assertEquals(
            MetadataDatabase.DB_VERSION,
            MetadataDatabase.readOnDiskSchemaVersion(defaultDbFile)
        )

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            assertTrue(
                "MainActivity should enter blocked state via onNullBinding when WAL holds newer schema version",
                waitUntilActivityBlocked(scenario)
            )
        }

        assertNull(AqlCollectorService.instance)
        assertArrayEquals(ringBefore, defaultRingFile.readBytes())
        SQLiteDatabase.openDatabase(defaultDbFile.path, null, SQLiteDatabase.OPEN_READWRITE).use { rawDb ->
            assertEquals(MetadataDatabase.DB_VERSION + 1, rawDb.version)
            rawDb.rawQuery(
                "SELECT COUNT(*) FROM known_wifi_network WHERE ssid = 'WalOnlySsid'",
                null
            ).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals(1, cursor.getInt(0))
            }
        }
    }
}
