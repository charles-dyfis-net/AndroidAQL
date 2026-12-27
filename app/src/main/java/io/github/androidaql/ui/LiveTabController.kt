package io.github.androidaql.ui

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import io.github.androidaql.R
import io.github.androidaql.engine.ExcursionStateMachine
import io.github.androidaql.engine.StepMovementEstimator
import io.github.androidaql.service.AqlCollectorService
import io.github.androidaql.storage.TimelineNoteRecord
import io.github.androidaql.util.TemperatureUnitFormatter
import java.time.Instant
import java.util.Locale

internal class LiveTabController(
    private val context: Context,
    private val timeFormatters: UiTimeFormatters,
    private val callbacks: Callbacks
) : TabController {

    interface Callbacks {
        fun getCollectorService(): AqlCollectorService?
        fun onAddSavedWifiPlaceRequested()
        fun onManualTripStateChanged()
        fun onAddNoteRequested(capturedEpochSec: Long, alternateNowEpochSec: Long?)
        fun onTimelineNoteTapped(note: TimelineNoteRecord)
    }

    private var rootView: ScrollView? = null
    private lateinit var contextPillView: TextView
    private lateinit var heroCardView: LinearLayout
    private lateinit var co2HeaderLabelView: TextView
    private lateinit var co2HeroValueView: TextView
    private lateinit var co2VentilationBadgeView: TextView
    private lateinit var secondaryMetricsView: TextView
    private lateinit var liveRecentHistoryView: DualPaneSlicerView
    private lateinit var recentGraphHeaderView: TextView
    private lateinit var liveFollowResetBtn: TextView
    private lateinit var wifiStatusView: TextView
    private lateinit var saveCurrentWifiBtn: Button
    private lateinit var manualTripToggleBtn: Button
    private lateinit var addNowNoteBtn: Button
    private lateinit var demoStreamBtn: Button

    private var heroNormalBg: GradientDrawable? = null
    private var heroStaleBg: GradientDrawable? = null
    private var lastHeroStaleState: Boolean? = null

    override fun isViewCreated(): Boolean = rootView != null

    override fun getOrCreateView(): View {
        rootView?.let { return it }

        val normalBg = roundedRect(UiColors.CARD_BG, context.dp(14))
        val staleBg = roundedRect(UiColors.CARD_STALE_BG, context.dp(14))
        heroNormalBg = normalBg
        heroStaleBg = staleBg
        lastHeroStaleState = false

        val scroll = ScrollView(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        val col = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(context.dp(14), context.dp(10), context.dp(14), context.dp(20))
        }

        contextPillView = TextView(context).apply {
            text = context.getString(R.string.now_context_waiting_initial)
            setTextColor(UiColors.TEXT_LIGHT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setTypeface(typeface, Typeface.BOLD)
            setPadding(context.dp(12), context.dp(8), context.dp(12), context.dp(8))
            background = roundedRect(UiColors.CARD_BG, context.dp(10))
        }
        col.addView(contextPillView)

        heroCardView = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(context.dp(16), context.dp(14), context.dp(16), context.dp(14))
            background = normalBg
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = context.dp(10) }
        }

        co2HeaderLabelView = TextView(context).apply {
            text = context.getString(R.string.now_co2_header_initial)
            setTextColor(UiColors.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTypeface(typeface, Typeface.BOLD)
        }
        co2HeroValueView = TextView(context).apply {
            text = context.getString(R.string.now_co2_value_placeholder)
            setTextColor(UiColors.ACCENT_TEXT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 38f)
            setTypeface(typeface, Typeface.BOLD)
        }
        co2VentilationBadgeView = TextView(context).apply {
            text = context.getString(R.string.now_empty_onboarding_badge)
            setTextColor(UiColors.TEXT_BODY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
        }
        secondaryMetricsView = TextView(context).apply {
            text = context.getString(R.string.now_secondary_metrics_placeholder)
            setTextColor(UiColors.TEXT_LIGHT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(0, context.dp(8), 0, 0)
        }

        heroCardView.addView(co2HeaderLabelView)
        heroCardView.addView(co2HeroValueView)
        heroCardView.addView(co2VentilationBadgeView)
        heroCardView.addView(secondaryMetricsView)
        col.addView(heroCardView)

        recentGraphHeaderView = TextView(context).apply {
            text = context.getString(R.string.now_recent_history_header)
            setTextColor(UiColors.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTypeface(typeface, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        liveFollowResetBtn = TextView(context).apply {
            text = context.getString(R.string.now_live_reset_btn)
            maxLines = 1
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            setPadding(context.dp(8), context.dp(2), context.dp(8), context.dp(2))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTextColor(UiColors.ACCENT_LIGHT)
            background = roundedRect(UiColors.BAR_BG, context.dp(6), UiColors.ACCENT_TEXT, context.dp(1))
            visibility = View.GONE
            setOnClickListener { liveRecentHistoryView.snapToLiveEdge() }
        }
        val recentGraphHeaderRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(context.dp(2), context.dp(12), context.dp(2), context.dp(4))
            addView(recentGraphHeaderView)
            addView(liveFollowResetBtn)
        }
        col.addView(recentGraphHeaderRow)

        liveRecentHistoryView = DualPaneSlicerView(context).apply {
            isEditMode = false
            followLatestEdge = true
            desiredHeightDp = 265
            dropoutGracePeriodSec = UiPreferences.getDropoutGracePeriodSec(context)
            emptyStateMessage = context.getString(R.string.now_recent_empty)
            onCursorChanged = { updateLiveGraphHeaderUi() }
            onLiveFollowStateChanged = { updateLiveGraphHeaderUi() }
            onTimelineNoteTapped = { note -> callbacks.onTimelineNoteTapped(note) }
        }
        col.addView(liveRecentHistoryView)

        val wifiCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(context.dp(14), context.dp(12), context.dp(14), context.dp(12))
            background = roundedRect(UiColors.CARD_BG, context.dp(12))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = context.dp(12) }
        }
        wifiStatusView = TextView(context).apply {
            text = context.getString(R.string.now_wifi_checking)
            setTextColor(UiColors.TEXT_BODY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        }
        saveCurrentWifiBtn = Button(context).apply {
            text = context.getString(R.string.now_save_wifi_btn)
            isAllCaps = false
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setOnClickListener { callbacks.onAddSavedWifiPlaceRequested() }
        }
        val tripActionRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        manualTripToggleBtn = Button(context).apply {
            text = context.getString(R.string.now_manual_trip_start_btn)
            isAllCaps = false
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.45f)
            setOnClickListener {
                val svc = callbacks.getCollectorService() ?: return@setOnClickListener
                val snap = svc.buildSnapshot()
                val isTripOpen = snap.activeExcursionId != null ||
                    snap.collectorState == ExcursionStateMachine.CollectorState.FIELD_EXCURSION_ACTIVE ||
                    snap.collectorState == ExcursionStateMachine.CollectorState.FIELD_EXCURSION_SIGNAL_PAUSED
                if (isTripOpen) {
                    svc.endManualExcursion()
                    Toast.makeText(context, context.getString(R.string.toast_trip_ended), Toast.LENGTH_SHORT).show()
                } else {
                    svc.startManualExcursion()
                    Toast.makeText(context, context.getString(R.string.toast_trip_started), Toast.LENGTH_SHORT).show()
                }
                refreshRecentGraph(svc)
                callbacks.onManualTripStateChanged()
            }
        }
        addNowNoteBtn = Button(context).apply {
            text = context.getString(R.string.now_add_note_btn)
            isAllCaps = false
            maxLines = 1
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = context.dp(6)
            }
            setOnClickListener {
                val nowSec = System.currentTimeMillis() / 1000L
                val hasDetachedSelection = liveRecentHistoryView.slots.isNotEmpty() &&
                    !liveRecentHistoryView.isFollowingLiveEdge &&
                    liveRecentHistoryView.cursorEpochSec > 0L
                if (hasDetachedSelection) {
                    callbacks.onAddNoteRequested(liveRecentHistoryView.cursorEpochSec, nowSec)
                } else {
                    callbacks.onAddNoteRequested(nowSec, null)
                }
            }
        }
        tripActionRow.addView(manualTripToggleBtn)
        tripActionRow.addView(addNowNoteBtn)
        demoStreamBtn = Button(context).apply {
            text = context.getString(R.string.now_demo_stream_btn)
            isAllCaps = false
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            visibility = if (UiPreferences.isDemoDataEnabled(context)) View.VISIBLE else View.GONE
            setOnClickListener {
                val running = callbacks.getCollectorService()?.toggleDemoStream() ?: false
                val msg = if (running) {
                    context.getString(R.string.toast_demo_replay_started)
                } else {
                    context.getString(R.string.toast_demo_replay_stopped)
                }
                Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
            }
        }
        wifiCard.addView(wifiStatusView)
        wifiCard.addView(saveCurrentWifiBtn)
        wifiCard.addView(tripActionRow)
        wifiCard.addView(demoStreamBtn)
        col.addView(wifiCard)

        scroll.addView(col)
        rootView = scroll
        return scroll
    }

    override fun onTabSelected(service: AqlCollectorService?) {
        if (service != null) {
            renderSnapshot(service.buildSnapshot(), service)
        }
    }

    fun renderSnapshot(snap: AqlCollectorService.LiveTelemetrySnapshot, service: AqlCollectorService?) {
        if (rootView == null) return
        val useF = TemperatureUnitFormatter.useFahrenheit(context)

        val sourceLabel: String? = when {
            snap.lastFrame == null -> null
            snap.lastFrame.isBtHomeV2 -> context.getString(R.string.now_source_bthome)
            else -> context.getString(R.string.now_source_qingping)
        }
        contextPillView.text = when (snap.collectorState) {
            ExcursionStateMachine.CollectorState.STATIONARY_KNOWN_AP ->
                if (snap.matchedKnownPlace != null) {
                    if (sourceLabel != null) {
                        context.getString(R.string.now_context_at_place_with_source, snap.matchedKnownPlace.label, sourceLabel)
                    } else {
                        context.getString(R.string.now_context_at_place, snap.matchedKnownPlace.label)
                    }
                } else {
                    if (sourceLabel != null) {
                        context.getString(R.string.now_context_monitoring_with_source, sourceLabel)
                    } else {
                        context.getString(R.string.now_context_monitoring)
                    }
                }
            ExcursionStateMachine.CollectorState.FIELD_EXCURSION_ACTIVE -> {
                val movementBadge = when {
                    snap.isGpsActive && snap.isStepSensorActive -> context.getString(R.string.now_movement_gps_steps)
                    snap.isGpsActive -> context.getString(R.string.now_movement_gps)
                    snap.isStepSensorActive -> context.getString(R.string.now_movement_steps)
                    else -> context.getString(R.string.now_movement_gps_off)
                }
                if (sourceLabel != null) {
                    context.getString(R.string.now_context_on_trip_with_source, movementBadge, sourceLabel)
                } else {
                    context.getString(R.string.now_context_on_trip, movementBadge)
                }
            }
            ExcursionStateMachine.CollectorState.FIELD_EXCURSION_SIGNAL_PAUSED ->
                context.getString(R.string.now_context_trip_paused)
            ExcursionStateMachine.CollectorState.IDLE_OUT_OF_RANGE ->
                context.getString(R.string.now_context_out_of_range)
        }

        if (snap.lastFrame != null) {
            val frameAgeSec = ((System.currentTimeMillis() - snap.lastFrame.timestampMs) / 1000L).coerceAtLeast(0L)
            val isStale = frameAgeSec > 45L ||
                snap.collectorState == ExcursionStateMachine.CollectorState.IDLE_OUT_OF_RANGE ||
                snap.collectorState == ExcursionStateMachine.CollectorState.FIELD_EXCURSION_SIGNAL_PAUSED

            val hasValidCo2 = snap.mergedCo2Ppm > 0
            val co2ValueStr = if (hasValidCo2) {
                context.getString(R.string.notif_status_co2_ppm, snap.mergedCo2Ppm)
            } else {
                context.getString(R.string.now_co2_value_placeholder)
            }

            if (lastHeroStaleState != isStale) {
                lastHeroStaleState = isStale
                heroCardView.alpha = if (isStale) 0.74f else 1.0f
                heroCardView.background = if (isStale) heroStaleBg else heroNormalBg
            }

            if (isStale) {
                val formattedAge = MainActivity.formatElapsedAge(context, frameAgeSec)
                co2HeaderLabelView.text = context.getString(
                    R.string.now_co2_header_out_of_date,
                    formattedAge.uppercase(Locale.US)
                )
                co2HeaderLabelView.setTextColor(UiColors.WARN)
                co2HeroValueView.text = co2ValueStr
                co2HeroValueView.setTextColor(UiColors.TEXT_SECONDARY)
                val collectedAt = timeFormatters.shortTime.format(Instant.ofEpochMilli(snap.lastFrame.timestampMs))
                co2VentilationBadgeView.text = context.getString(
                    R.string.now_co2_stale_badge,
                    collectedAt,
                    formattedAge
                )
                co2VentilationBadgeView.setTextColor(UiColors.WARN_SOFT)
                secondaryMetricsView.setTextColor(UiColors.TEXT_SECONDARY)
            } else {
                val liveAgeStr = if (frameAgeSec <= 3L) {
                    context.getString(R.string.now_live_age_just_now)
                } else {
                    context.getString(R.string.now_live_age_seconds, frameAgeSec)
                }
                co2HeaderLabelView.text = context.getString(R.string.now_co2_header_live, liveAgeStr)
                co2HeaderLabelView.setTextColor(UiColors.TEXT_SECONDARY)
                co2HeroValueView.text = co2ValueStr
                co2VentilationBadgeView.setTextColor(UiColors.TEXT_BODY)
                secondaryMetricsView.setTextColor(UiColors.TEXT_LIGHT)
                when {
                    !hasValidCo2 -> {
                        co2HeroValueView.setTextColor(UiColors.TEXT_SECONDARY)
                        co2VentilationBadgeView.text = context.getString(R.string.now_co2_warming_up)
                    }
                    snap.mergedCo2Ppm < 800 -> {
                        co2HeroValueView.setTextColor(UiColors.GOOD)
                        co2VentilationBadgeView.text = context.getString(R.string.now_co2_good)
                    }
                    snap.mergedCo2Ppm < 1200 -> {
                        co2HeroValueView.setTextColor(UiColors.WARN)
                        co2VentilationBadgeView.text = context.getString(R.string.now_co2_moderate)
                    }
                    else -> {
                        co2HeroValueView.setTextColor(UiColors.DANGER)
                        co2VentilationBadgeView.text = context.getString(R.string.now_co2_poor)
                    }
                }
            }
            val spdStr = when {
                snap.currentSpeedMps != null && snap.currentSpeedSource == StepMovementEstimator.SpeedSource.STEP_CADENCE -> {
                    val accSuffix = when {
                        snap.currentGpsAccuracyM != null ->
                            context.getString(R.string.now_speed_steps_gps, snap.currentGpsAccuracyM)
                        !snap.isGpsActive -> context.getString(R.string.now_speed_steps_gps_off)
                        else -> context.getString(R.string.now_speed_steps)
                    }
                    context.getString(R.string.now_speed_source_format, snap.currentSpeedMps, accSuffix)
                }
                snap.currentSpeedMps != null ->
                    context.getString(R.string.now_speed_gps_format, snap.currentSpeedMps, snap.currentGpsAccuracyM ?: 0f)
                snap.isStepSensorActive && !snap.isGpsActive -> context.getString(R.string.now_speed_steps_standby)
                else -> context.getString(R.string.now_speed_off)
            }
            val tempStr = TemperatureUnitFormatter.format(snap.mergedTempC, useF, decimals = 1)
            secondaryMetricsView.text = formatSecondaryMetrics(
                context = context,
                pm25Ugm3 = snap.mergedPm25Ugm3,
                pm10Ugm3 = snap.mergedPm10Ugm3,
                tempStr = tempStr,
                humidityPct = snap.mergedHumidityPct,
                batteryPct = snap.mergedBatteryPct,
                movementStr = spdStr
            )
        }

        val ssidStr = snap.connectedWifiSsid ?: context.getString(R.string.now_wifi_not_connected)
        val placeMatchStr = snap.matchedKnownPlace?.let {
            context.getString(R.string.now_wifi_place_saved, it.label)
        } ?: when {
            !snap.hasConfiguredKnownPlaces -> context.getString(R.string.now_wifi_place_none_configured)
            snap.connectedWifiSsid != null -> context.getString(R.string.now_wifi_place_unrecognized)
            else -> context.getString(R.string.now_wifi_place_none_matched)
        }
        wifiStatusView.text = context.getString(R.string.now_wifi_status_format, ssidStr, placeMatchStr)
        saveCurrentWifiBtn.visibility = if (!snap.connectedWifiSsid.isNullOrBlank() && snap.matchedKnownPlace == null) {
            View.VISIBLE
        } else {
            View.GONE
        }
        val isTripOpen = snap.activeExcursionId != null ||
            snap.collectorState == ExcursionStateMachine.CollectorState.FIELD_EXCURSION_ACTIVE ||
            snap.collectorState == ExcursionStateMachine.CollectorState.FIELD_EXCURSION_SIGNAL_PAUSED
        manualTripToggleBtn.text = if (isTripOpen) {
            context.getString(R.string.now_manual_trip_end_btn)
        } else {
            context.getString(R.string.now_manual_trip_start_btn)
        }

        refreshRecentGraph(service)
    }

    fun refreshRecentGraph(service: AqlCollectorService?) {
        if (rootView == null || service == null) return
        val nowSec = System.currentTimeMillis() / 1000L
        val startSec = nowSec - 15L * 60L
        val recentSlots = service.ringStore.queryRange(0, startSec, nowSec)
        val recentNotes = service.metadataDb.getTimelineNotesInRange(startSec, nowSec)
        liveRecentHistoryView.fixedWindowStartEpochSec = startSec
        liveRecentHistoryView.fixedWindowEndEpochSec = nowSec
        liveRecentHistoryView.slices = emptyList()
        liveRecentHistoryView.timelineNotes = recentNotes
        liveRecentHistoryView.slots = recentSlots
        updateLiveGraphHeaderUi()
    }

    private fun updateLiveGraphHeaderUi() {
        if (rootView == null) return
        val detached = liveRecentHistoryView.slots.isNotEmpty() &&
            !liveRecentHistoryView.isFollowingLiveEdge &&
            liveRecentHistoryView.cursorEpochSec > 0L
        if (detached) {
            recentGraphHeaderView.text = context.getString(
                R.string.now_recent_history_selected,
                timeFormatters.exactTime.format(Instant.ofEpochSecond(liveRecentHistoryView.cursorEpochSec))
            )
            liveFollowResetBtn.visibility = View.VISIBLE
        } else {
            recentGraphHeaderView.text = context.getString(R.string.now_recent_history_header)
            liveFollowResetBtn.visibility = View.GONE
        }
    }

    fun setDemoDataVisible(enabled: Boolean) {
        if (rootView != null) {
            demoStreamBtn.visibility = if (enabled) View.VISIBLE else View.GONE
        }
    }

    fun setDropoutGracePeriodSec(sec: Long) {
        if (rootView != null) {
            liveRecentHistoryView.dropoutGracePeriodSec = sec
        }
    }

    fun invalidateGraphIfCreated() {
        if (rootView != null) {
            liveRecentHistoryView.invalidate()
        }
    }

    fun applyDemoNowDashboard(service: AqlCollectorService) {
        renderSnapshot(service.buildSnapshot(), service)
        val slots = liveRecentHistoryView.slots
        if (slots.isNotEmpty()) {
            liveRecentHistoryView.cursorEpochSec = slots[slots.size / 2].bucketEpochSec
            liveRecentHistoryView.invalidate()
        }
        rootView?.apply { post { scrollTo(0, 0) } }
    }

    companion object {
        fun hasReportedBatteryPct(batteryPct: Int): Boolean = batteryPct in 0..100

        fun formatSecondaryMetrics(
            context: Context,
            pm25Ugm3: Int,
            pm10Ugm3: Int,
            tempStr: String,
            humidityPct: Float,
            batteryPct: Int,
            movementStr: String
        ): String = if (hasReportedBatteryPct(batteryPct)) {
            context.getString(
                R.string.now_secondary_metrics_with_battery_format,
                pm25Ugm3,
                pm10Ugm3,
                tempStr,
                humidityPct,
                batteryPct,
                movementStr
            )
        } else {
            context.getString(
                R.string.now_secondary_metrics_format,
                pm25Ugm3,
                pm10Ugm3,
                tempStr,
                humidityPct,
                movementStr
            )
        }
    }
}
