package io.github.androidaql

import io.github.androidaql.service.AqlCollectorService
import io.github.androidaql.storage.AqlRingBufferStore
import io.github.androidaql.storage.SessionSliceRecord
import io.github.androidaql.storage.TimelineNoteRecord
import io.github.androidaql.ui.LiveTabController
import io.github.androidaql.ui.MainActivity
import io.github.androidaql.ui.TripDialogs
import io.github.androidaql.ui.TripSliceCardRenderer
import io.github.androidaql.ui.XlsxShareCoordinator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneOffset

class MainActivityUiHelpersTest {

    @Test
    fun slugifyFilenamePartNormalizesPunctuationAndTruncates() {
        assertEquals(
            "morning_commute_home",
            XlsxShareCoordinator.slugifyFilenamePart("Morning Commute -> Home!", "trip")
        )
        assertEquals(
            "fallback_name",
            XlsxShareCoordinator.slugifyFilenamePart("!!! --- ___", "fallback_name")
        )
        assertEquals(
            "fallback_name",
            XlsxShareCoordinator.slugifyFilenamePart("   ", "fallback_name")
        )
        val longResult = XlsxShareCoordinator.slugifyFilenamePart(
            "a_very_long_excursion_title_exceeding_thirty_two_characters",
            "trip"
        )
        assertEquals(32, longResult.length)
        assertEquals("a_very_long_excursion_title_exce", longResult)
    }

    @Test
    fun computeWindowEpochRangeProduces15sAlignedBounds() {
        val anchorDate = LocalDate.of(2026, 12, 18)
        val (startSec, endSec) = TripDialogs.computeWindowEpochRange(
            daysAgo = 2,
            halfHourIdx = 19, // 09:30 UTC
            durationMins = 90,
            nowDate = anchorDate,
            zoneId = ZoneOffset.UTC
        )
        val expectedStart = LocalDate.of(2026, 12, 16)
            .atTime(9, 30)
            .toEpochSecond(ZoneOffset.UTC)
        assertEquals(0L, startSec % 15L)
        assertEquals(expectedStart, startSec)
        assertEquals(expectedStart + 90L * 60L, endSec)
    }

    @Test
    fun computeSliceCardsRenderKeyDetectsAllRelevantMutations() {
        val baseSlices = listOf(
            SessionSliceRecord(
                id = 10L,
                excursionId = 1L,
                startEpochSec = 1_500L,
                endEpochSec = 1_560L,
                includeInExport = true,
                label = "Commute",
                notes = "Train"
            )
        )
        val baseSlots = listOf(
            AqlRingBufferStore.RingSlotRecord(1500L, 2, 0, 950, 920, 980, 80, 10, 120, 15, 215, 400, 90, -60, 450, 150),
            AqlRingBufferStore.RingSlotRecord(1515L, 3, 0, 980, 950, 1010, 85, 12, 125, 17, 216, 405, 90, -59, 460, 145)
        )
        val baseNotes = listOf(
            TimelineNoteRecord(id = 5L, timestampEpochSec = 1_515L, text = "Boarded", createdEpochSec = 1_516L)
        )

        val baseKey = TripSliceCardRenderer.computeSliceCardsRenderKey(
            excursionId = 1L,
            slices = baseSlices,
            slots = baseSlots,
            notes = baseNotes,
            useFahrenheit = true
        )
        val identicalKey = TripSliceCardRenderer.computeSliceCardsRenderKey(
            excursionId = 1L,
            slices = baseSlices,
            slots = baseSlots,
            notes = baseNotes,
            useFahrenheit = true
        )
        assertEquals(baseKey, identicalKey)

        // New 15s bucket arrives
        val withNewBucket = baseSlots + AqlRingBufferStore.RingSlotRecord(
            1530L, 1, 0, 1020, 1020, 1020, 90, 15, 130, 19, 217, 410, 90, -58, 470, 140
        )
        assertNotEquals(
            baseKey,
            TripSliceCardRenderer.computeSliceCardsRenderKey(1L, baseSlices, withNewBucket, baseNotes, true)
        )

        // Sample count increments in last bucket
        val withIncrementedSamples = listOf(
            baseSlots[0],
            baseSlots[1].copy(sampleCount = baseSlots[1].sampleCount + 1)
        )
        assertNotEquals(
            baseKey,
            TripSliceCardRenderer.computeSliceCardsRenderKey(1L, baseSlices, withIncrementedSamples, baseNotes, true)
        )

        // Slice edited
        val withEditedSlice = listOf(baseSlices[0].copy(label = "Walk"))
        assertNotEquals(
            baseKey,
            TripSliceCardRenderer.computeSliceCardsRenderKey(1L, withEditedSlice, baseSlots, baseNotes, true)
        )

        // Note added
        val withExtraNote = baseNotes + TimelineNoteRecord(6L, 1_530L, "Door opened", 1_531L)
        assertNotEquals(
            baseKey,
            TripSliceCardRenderer.computeSliceCardsRenderKey(1L, baseSlices, baseSlots, withExtraNote, true)
        )

        // Temperature unit flips
        assertNotEquals(
            baseKey,
            TripSliceCardRenderer.computeSliceCardsRenderKey(1L, baseSlices, baseSlots, baseNotes, false)
        )
    }

    @Test
    fun hasReportedBatteryPctOnlyAcceptsValidPercentages() {
        assertTrue(LiveTabController.hasReportedBatteryPct(0))
        assertTrue(LiveTabController.hasReportedBatteryPct(1))
        assertTrue(LiveTabController.hasReportedBatteryPct(87))
        assertTrue(LiveTabController.hasReportedBatteryPct(100))

        assertFalse(LiveTabController.hasReportedBatteryPct(-1))
        assertFalse(LiveTabController.hasReportedBatteryPct(101))
        assertFalse(LiveTabController.hasReportedBatteryPct(255))
    }

    @Test
    fun isDevCommandEntryIntentRequiresAliasComponentAndAction() {
        assertTrue(
            MainActivity.isDevCommandEntryIntent(
                AqlCollectorService.ACTION_DEV_COMMAND,
                MainActivity.DEV_COMMAND_ALIAS_CLASS
            )
        )
        assertFalse(
            MainActivity.isDevCommandEntryIntent(
                AqlCollectorService.ACTION_DEV_COMMAND,
                "io.github.androidaql.ui.MainActivity"
            )
        )
        assertFalse(
            MainActivity.isDevCommandEntryIntent(
                AqlCollectorService.ACTION_DEV_COMMAND,
                null
            )
        )
        assertFalse(
            MainActivity.isDevCommandEntryIntent(
                AqlCollectorService.ACTION_DEV_COMMAND,
                "com.example.DevCommandActivity"
            )
        )
        assertFalse(
            MainActivity.isDevCommandEntryIntent(
                "android.intent.action.MAIN",
                MainActivity.DEV_COMMAND_ALIAS_CLASS
            )
        )
        assertFalse(
            MainActivity.isDevCommandEntryIntent(
                null,
                MainActivity.DEV_COMMAND_ALIAS_CLASS
            )
        )
    }
}
