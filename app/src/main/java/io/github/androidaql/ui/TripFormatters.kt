package io.github.androidaql.ui

import android.content.Context
import io.github.androidaql.R
import io.github.androidaql.engine.ExcursionStateMachine
import io.github.androidaql.storage.ExcursionRecord

internal object TripFormatters {
    const val MIN_PORTRAIT_SLICER_HEIGHT_DP = 320
    const val MAX_PORTRAIT_SLICER_HEIGHT_DP = 460
    const val PORTRAIT_SLICER_HEIGHT_FRACTION = 0.45f
    const val DEFAULT_RETENTION_WINDOW_SEC = 14L * 86_400L

    fun formatElapsedAge(ageSec: Long): String = when {
        ageSec < 60L -> "${ageSec}s"
        ageSec < 3600L -> {
            val m = ageSec / 60L
            val s = ageSec % 60L
            if (s == 0L) "${m}m" else "${m}m ${s}s"
        }
        else -> {
            val h = ageSec / 3600L
            val m = (ageSec % 3600L) / 60L
            "${h}h ${m}m"
        }
    }

    fun formatElapsedAge(context: Context, ageSec: Long): String = when {
        ageSec < 60L -> context.getString(R.string.trips_age_seconds, ageSec)
        ageSec < 3600L -> {
            val m = ageSec / 60L
            val s = ageSec % 60L
            if (s == 0L) {
                context.getString(R.string.trips_age_minutes, m)
            } else {
                context.getString(R.string.trips_age_minutes_seconds, m, s)
            }
        }
        else -> {
            val h = ageSec / 3600L
            val m = (ageSec % 3600L) / 60L
            context.getString(R.string.trips_age_hours_minutes, h, m)
        }
    }

    fun formatRemainingRetentionCompact(
        excursion: ExcursionRecord,
        nowEpochSec: Long = System.currentTimeMillis() / 1000L,
        retentionWindowSec: Long = DEFAULT_RETENTION_WINDOW_SEC
    ): String {
        val ageSec = (nowEpochSec - excursion.startEpochSec).coerceAtLeast(0L)
        val remainingSec = (retentionWindowSec - ageSec).coerceAtLeast(0L)
        if (remainingSec < 86_400L) return "<1d"
        val maxDays = (retentionWindowSec / 86_400L).coerceAtLeast(1L)
        val days = ((remainingSec + 43_200L) / 86_400L).coerceIn(1L, maxDays)
        return "${days}d"
    }

    fun formatRemainingRetentionCompact(
        context: Context,
        excursion: ExcursionRecord,
        nowEpochSec: Long = System.currentTimeMillis() / 1000L,
        retentionWindowSec: Long = DEFAULT_RETENTION_WINDOW_SEC
    ): String {
        val ageSec = (nowEpochSec - excursion.startEpochSec).coerceAtLeast(0L)
        val remainingSec = (retentionWindowSec - ageSec).coerceAtLeast(0L)
        if (remainingSec < 86_400L) return context.getString(R.string.trips_retention_less_than_1d)
        val maxDays = (retentionWindowSec / 86_400L).coerceAtLeast(1L)
        val days = ((remainingSec + 43_200L) / 86_400L).coerceIn(1L, maxDays)
        return context.getString(R.string.trips_retention_days, days)
    }

    fun formatTripPickerLabel(
        excursion: ExcursionRecord,
        nowEpochSec: Long = System.currentTimeMillis() / 1000L,
        retentionWindowSec: Long = DEFAULT_RETENTION_WINDOW_SEC
    ): String {
        val endSec = excursion.endEpochSec ?: nowEpochSec
        val duration = formatElapsedAge((endSec - excursion.startEpochSec).coerceAtLeast(0L))
        return if (excursion.endEpochSec == null) {
            if (excursion.isPinned) {
                "${excursion.title} • Live ($duration) • 📌 Pinned"
            } else {
                "${excursion.title} • Live ($duration)"
            }
        } else {
            val badge = if (excursion.isPinned) {
                "📌 Pinned"
            } else {
                "⏳ ${formatRemainingRetentionCompact(excursion, nowEpochSec, retentionWindowSec)}"
            }
            "${excursion.title} • $duration • $badge"
        }
    }

    fun formatTripPickerLabel(
        context: Context,
        excursion: ExcursionRecord,
        nowEpochSec: Long = System.currentTimeMillis() / 1000L,
        retentionWindowSec: Long = DEFAULT_RETENTION_WINDOW_SEC
    ): String {
        val endSec = excursion.endEpochSec ?: nowEpochSec
        val duration = formatElapsedAge(context, (endSec - excursion.startEpochSec).coerceAtLeast(0L))
        return if (excursion.endEpochSec == null) {
            if (excursion.isPinned) {
                context.getString(R.string.trips_picker_live_pinned, excursion.title, duration)
            } else {
                context.getString(R.string.trips_picker_live, excursion.title, duration)
            }
        } else if (excursion.isPinned) {
            context.getString(R.string.trips_picker_closed_pinned, excursion.title, duration)
        } else {
            val rem = formatRemainingRetentionCompact(context, excursion, nowEpochSec, retentionWindowSec)
            context.getString(R.string.trips_picker_closed_retention, excursion.title, duration, rem)
        }
    }

    fun computePortraitSlicerHeightDp(screenHeightDp: Int): Int {
        if (screenHeightDp <= 0) return DualPaneSlicerView.DEFAULT_PORTRAIT_HEIGHT_DP
        return (screenHeightDp * PORTRAIT_SLICER_HEIGHT_FRACTION)
            .toInt()
            .coerceIn(MIN_PORTRAIT_SLICER_HEIGHT_DP, MAX_PORTRAIT_SLICER_HEIGHT_DP)
    }

    fun resolveExitConfirmationMode(
        collectorState: ExcursionStateMachine.CollectorState,
        hasActiveExcursion: Boolean,
        hasLinkedCompanionDevice: Boolean,
        isDemoStreamRunning: Boolean = false
    ): MainActivity.Companion.ExitConfirmationMode = when {
        hasActiveExcursion -> MainActivity.Companion.ExitConfirmationMode.ACTIVE_TRIP
        collectorState != ExcursionStateMachine.CollectorState.IDLE_OUT_OF_RANGE || isDemoStreamRunning ->
            MainActivity.Companion.ExitConfirmationMode.MONITOR_IN_RANGE
        hasLinkedCompanionDevice -> MainActivity.Companion.ExitConfirmationMode.COMPANION_LINKED_IDLE
        else -> MainActivity.Companion.ExitConfirmationMode.IDLE_CAN_STOP_SERVICE
    }
}
