package io.github.androidaql.ui

import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.SystemClock
import android.text.TextUtils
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
import io.github.androidaql.service.AqlCollectorService
import io.github.androidaql.storage.ExcursionRecord
import io.github.androidaql.storage.MetadataDatabase
import io.github.androidaql.storage.SessionSliceRecord
import io.github.androidaql.storage.TimelineNoteRecord
import io.github.androidaql.storage.TrimExcursionResult
import io.github.androidaql.util.TemperatureUnitFormatter
import java.time.Instant
import kotlin.math.abs

internal class TripsTabController(
    private val context: Context,
    private val timeFormatters: UiTimeFormatters,
    private val dialogRegistry: DialogRegistry,
    private val callbacks: Callbacks
) : TabController {

    interface Callbacks {
        fun getCollectorService(): AqlCollectorService?
        fun onLaunchXlsxImport(timeShiftForDemo: Boolean)
        fun onExportExcursionRequested(exc: ExcursionRecord)
        fun onExportSliceRequested(
            slice: SessionSliceRecord,
            sliceNumber: Int,
            preloadedSlots: List<io.github.androidaql.storage.AqlRingBufferStore.RingSlotRecord>
        )
        fun onAddNoteRequested(capturedEpochSec: Long)
        fun onEditOrPromoteNoteRequested(note: TimelineNoteRecord, slice: SessionSliceRecord?, sliceIdx: Int)
        fun onPromoteNoteToSplitRequested(note: TimelineNoteRecord, slice: SessionSliceRecord, sliceIdx: Int)
    }

    var selectedExcursionId: Long? = null
        private set
    private var lastSeenLatestExcursionId: Long? = null
    private var isTripEditMode: Boolean = false

    private var customWindowStartEpochSec: Long? = null
    private var customWindowEndEpochSec: Long? = null

    private var savedViewStartEpochSec: Long? = null
    private var savedViewEndEpochSec: Long? = null
    private var lastViewportExcursionId: Long? = null
    private var lastViewportCustomWindow: Pair<Long, Long>? = null

    private var rootView: View? = null
    private lateinit var tripSelectorLabel: TextView
    private var pinTripBtn: TextView? = null
    private var manageTripBtn: TextView? = null
    private lateinit var modeToggleBtn: Button
    private var tripsAddNoteBtn: TextView? = null
    private var landAddNoteBtn: Button? = null
    private lateinit var dualPaneSlicerView: DualPaneSlicerView
    private var zoomControlBar: LinearLayout? = null
    private var zoomStatusView: TextView? = null
    private var zoomFullBtn: Button? = null
    private var zoom1hBtn: Button? = null
    private var zoom30mBtn: Button? = null
    private var zoom10mBtn: Button? = null
    private var zoomSegBtn: Button? = null
    private var landZoomToggleBtn: Button? = null
    private var landFocusSegBtn: Button? = null
    private lateinit var dividerNudgeBar: LinearLayout
    private lateinit var cursorModeBtn: Button
    private lateinit var editHelperView: TextView
    private var tripRetentionBanner: TextView? = null
    private var slicesContainer: LinearLayout? = null

    private var pinBtnPinnedBg: GradientDrawable? = null
    private var pinBtnUnpinnedBg: GradientDrawable? = null
    private var lastRenderedCardKey: Long? = null
    private var lastLiveBucketSig: Triple<Long, Int, Long>? = null
    private var lastLiveStructSig: Triple<Int, Int, Boolean>? = null
    private var lastLiveCardBuildMs: Long = 0L

    private val tripDialogs = TripDialogs(context, timeFormatters, dialogRegistry)
    private val cardRenderer: TripSliceCardRenderer = TripSliceCardRenderer(
        context = context,
        timeFormatters = timeFormatters,
        callbacks = object : TripSliceCardRenderer.Callbacks {
            override fun onSliceCardTapped(slice: SessionSliceRecord) {
                dualPaneSlicerView.selectedDividerIndex = -1
                val mid = (((slice.startEpochSec + slice.endEpochSec) / 2L) / 15L) * 15L
                dualPaneSlicerView.cursorEpochSec = mid.coerceIn(slice.startEpochSec, slice.endEpochSec)
                dualPaneSlicerView.ensureTimestampVisibleInViewport(
                    dualPaneSlicerView.cursorEpochSec,
                    centerIfOutside = true
                )
                updateEditModeUi()
                cardRenderer.updateSliceCardHighlights(dualPaneSlicerView.cursorEpochSec)
                dualPaneSlicerView.invalidate()
            }

            override fun onSliceFocusTapped(slice: SessionSliceRecord) {
                dualPaneSlicerView.selectedDividerIndex = -1
                val mid = (((slice.startEpochSec + slice.endEpochSec) / 2L) / 15L) * 15L
                dualPaneSlicerView.cursorEpochSec = mid.coerceIn(slice.startEpochSec, slice.endEpochSec)
                dualPaneSlicerView.focusOnSegment(slice.startEpochSec, slice.endEpochSec)
                updateEditModeUi()
                cardRenderer.updateSliceCardHighlights(dualPaneSlicerView.cursorEpochSec)
                (rootView as? ScrollView)?.smoothScrollTo(0, 0)
            }

            override fun onSliceTrimRequested(slice: SessionSliceRecord, isStart: Boolean, sliceIdx: Int) {
                tripDialogs.confirmAndTrimSlice(slice, isStart, sliceIdx) { targetSlice, trimStart, _ ->
                    applyExcursionTrim(
                        targetSlice.excursionId,
                        if (trimStart) targetSlice.endEpochSec else targetSlice.startEpochSec,
                        trimStart = trimStart
                    )
                }
            }

            override fun onSliceEditRequested(slice: SessionSliceRecord, nextSlice: SessionSliceRecord?, sliceIdx: Int) {
                showSegmentEditModal(slice, nextSlice, sliceIdx)
            }

            override fun onSliceExportRequested(
                slice: SessionSliceRecord,
                sliceNumber: Int,
                sliceSlots: List<io.github.androidaql.storage.AqlRingBufferStore.RingSlotRecord>
            ) {
                callbacks.onExportSliceRequested(slice, sliceNumber, sliceSlots)
            }

            override fun onTimelineNoteLabelTapped(note: TimelineNoteRecord) {
                dualPaneSlicerView.selectedDividerIndex = -1
                val (tripStart, tripEnd) = dualPaneSlicerView.getTripBoundsEpochSec()
                val snapped = ((note.timestampEpochSec + DualPaneSlicerView.STEP_SEC / 2L) / DualPaneSlicerView.STEP_SEC) * DualPaneSlicerView.STEP_SEC
                val clamped = snapped.coerceIn(tripStart, tripEnd)
                dualPaneSlicerView.cursorEpochSec = clamped
                dualPaneSlicerView.ensureTimestampVisibleInViewport(clamped, centerIfOutside = true)
                updateEditModeUi()
                cardRenderer.updateSliceCardHighlights(clamped)
                dualPaneSlicerView.invalidate()
                (rootView as? ScrollView)?.smoothScrollTo(0, 0)
            }

            override fun onTimelineNotePromoteSplitRequested(
                note: TimelineNoteRecord,
                slice: SessionSliceRecord,
                sliceIdx: Int
            ) {
                callbacks.onPromoteNoteToSplitRequested(note, slice, sliceIdx)
            }

            override fun onTimelineNoteEditRequested(
                note: TimelineNoteRecord,
                slice: SessionSliceRecord?,
                sliceIdx: Int
            ) {
                callbacks.onEditOrPromoteNoteRequested(note, slice, sliceIdx)
            }
        }
    )

    private fun isLandscape(): Boolean =
        context.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE

    override fun isViewCreated(): Boolean = rootView != null

    override fun saveState(outState: Bundle) {
        outState.putLong(KEY_SELECTED_EXCURSION_ID, selectedExcursionId ?: -1L)
        outState.putLong(KEY_LAST_SEEN_LATEST_EXCURSION_ID, lastSeenLatestExcursionId ?: -1L)
        outState.putBoolean(KEY_IS_TRIP_EDIT_MODE, isTripEditMode)
        outState.putLong(KEY_CUSTOM_WINDOW_START, customWindowStartEpochSec ?: -1L)
        outState.putLong(KEY_CUSTOM_WINDOW_END, customWindowEndEpochSec ?: -1L)
        outState.putLong(KEY_LAST_VIEWPORT_EXCURSION_ID, lastViewportExcursionId ?: -1L)
        val saveVs = if (rootView != null && dualPaneSlicerView.isViewportZoomed()) {
            dualPaneSlicerView.viewStartEpochSec ?: -1L
        } else {
            savedViewStartEpochSec ?: -1L
        }
        val saveVe = if (rootView != null && dualPaneSlicerView.isViewportZoomed()) {
            dualPaneSlicerView.viewEndEpochSec ?: -1L
        } else {
            savedViewEndEpochSec ?: -1L
        }
        outState.putLong(KEY_VIEW_START, saveVs)
        outState.putLong(KEY_VIEW_END, saveVe)
    }

    override fun restoreState(savedInstanceState: Bundle) {
        val savedExc = savedInstanceState.getLong(KEY_SELECTED_EXCURSION_ID, -1L)
        if (savedExc > 0L) selectedExcursionId = savedExc
        val savedLatestExc = savedInstanceState.getLong(KEY_LAST_SEEN_LATEST_EXCURSION_ID, -1L)
        if (savedLatestExc > 0L) lastSeenLatestExcursionId = savedLatestExc
        isTripEditMode = savedInstanceState.getBoolean(KEY_IS_TRIP_EDIT_MODE, false)
        val cwStart = savedInstanceState.getLong(KEY_CUSTOM_WINDOW_START, -1L)
        val cwEnd = savedInstanceState.getLong(KEY_CUSTOM_WINDOW_END, -1L)
        if (cwStart > 0L && cwEnd > cwStart) {
            customWindowStartEpochSec = cwStart
            customWindowEndEpochSec = cwEnd
            lastViewportCustomWindow = cwStart to cwEnd
        }
        val savedLastVpExc = savedInstanceState.getLong(KEY_LAST_VIEWPORT_EXCURSION_ID, -1L)
        if (savedLastVpExc > 0L) lastViewportExcursionId = savedLastVpExc
        val savedVs = savedInstanceState.getLong(KEY_VIEW_START, -1L)
        val savedVe = savedInstanceState.getLong(KEY_VIEW_END, -1L)
        if (savedVs > 0L && savedVe > savedVs) {
            savedViewStartEpochSec = savedVs
            savedViewEndEpochSec = savedVe
        }
    }

    override fun getOrCreateView(): View {
        rootView?.let { return it }

        val landscape = isLandscape()
        pinBtnPinnedBg = roundedRect(UiColors.CARD_BG, context.dp(6), UiColors.CARD_BORDER, context.dp(1))
        pinBtnUnpinnedBg = roundedRect(UiColors.CARD_BG, context.dp(6), UiColors.WARN_DARK, context.dp(1))

        tripSelectorLabel = TextView(context).apply {
            text = context.getString(R.string.trips_title_default)
            setTextColor(UiColors.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (landscape) 13.5f else 15f)
            setTypeface(typeface, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { showManageTripDialog() }
        }

        modeToggleBtn = Button(context).apply {
            isAllCaps = false
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setOnClickListener {
                isTripEditMode = !isTripEditMode
                dualPaneSlicerView.selectedDividerIndex = -1
                updateEditModeUi()
            }
        }

        dualPaneSlicerView = DualPaneSlicerView(context).apply {
            isEditMode = isTripEditMode
            enableZoomAndMinimap = true
            desiredHeightDp = MainActivity.computePortraitSlicerHeightDp(context.resources.configuration.screenHeightDp)
            dropoutGracePeriodSec = UiPreferences.getDropoutGracePeriodSec(context)
            onCursorChanged = { ts ->
                cardRenderer.updateSliceCardHighlights(ts)
                updateEditHelperText()
            }
            onSharedDividerMoved = { leftId, rightId, newTs ->
                val svc = callbacks.getCollectorService()
                svc?.metadataDb?.moveSharedDivider(leftId, rightId, newTs, svc.ringStore)
                refresh(svc)
            }
            onDividerSelected = { _ ->
                updateEditModeUi()
                refresh(callbacks.getCollectorService())
            }
            onViewportChanged = { _, _, _ ->
                updateZoomControlsUi()
            }
            onTimelineNoteTapped = { note ->
                val curSlices = slices
                val containingIdx = curSlices.indices.firstOrNull { idx ->
                    val s = curSlices[idx]
                    if (idx < curSlices.lastIndex) {
                        note.timestampEpochSec >= s.startEpochSec && note.timestampEpochSec < s.endEpochSec
                    } else {
                        note.timestampEpochSec >= s.startEpochSec && note.timestampEpochSec <= s.endEpochSec
                    }
                } ?: -1
                callbacks.onEditOrPromoteNoteRequested(note, curSlices.getOrNull(containingIdx), containingIdx)
            }
        }

        dividerNudgeBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = if (isTripEditMode) View.VISIBLE else View.GONE
        }
        editHelperView = TextView(context).apply {
            setTextColor(UiColors.ACCENT_TEXT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setPadding(context.dp(2), context.dp(2), context.dp(2), context.dp(4))
            visibility = if (isTripEditMode) View.VISIBLE else View.GONE
            setOnClickListener {
                if (dualPaneSlicerView.selectedDividerIndex >= 0) {
                    switchToSplitCursorMode()
                }
            }
        }
        fun makeEditBarButton(label: String, portraitWeight: Float, onClick: () -> Unit): Button =
            Button(context).apply {
                text = label
                isAllCaps = false
                maxLines = 1
                minWidth = 0
                minimumWidth = 0
                setPadding(context.dp(4), context.dp(6), context.dp(4), context.dp(6))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                layoutParams = LinearLayout.LayoutParams(
                    if (landscape) ViewGroup.LayoutParams.WRAP_CONTENT else 0,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    if (landscape) 0f else portraitWeight
                )
                setOnClickListener { onClick() }
            }

        cursorModeBtn = makeEditBarButton(context.getString(R.string.trips_cursor_btn), 1.2f) {
            switchToSplitCursorMode()
        }.apply {
            backgroundTintList = ColorStateList.valueOf(UiColors.ACCENT)
            setTextColor(UiColors.WHITE)
            visibility = View.GONE
        }
        dividerNudgeBar.addView(makeEditBarButton(context.getString(R.string.trips_split_btn), 1.2f) { splitAtCurrentCursor() })
        dividerNudgeBar.addView(cursorModeBtn)
        dividerNudgeBar.addView(makeEditBarButton(context.getString(R.string.trips_nudge_minus_1m), 0.95f) { nudgeSelectedDivider(-60L) })
        dividerNudgeBar.addView(makeEditBarButton(context.getString(R.string.trips_nudge_minus_15s), 1f) { nudgeSelectedDivider(-15L) })
        dividerNudgeBar.addView(makeEditBarButton(context.getString(R.string.trips_nudge_plus_15s), 1f) { nudgeSelectedDivider(+15L) })
        dividerNudgeBar.addView(makeEditBarButton(context.getString(R.string.trips_nudge_plus_1m), 0.95f) { nudgeSelectedDivider(+60L) })

        val builtRoot: View = if (landscape) {
            tripSelectorLabel.maxLines = 1
            tripSelectorLabel.ellipsize = TextUtils.TruncateAt.END
            zoomControlBar = null
            zoomStatusView = null
            zoomFullBtn = null
            zoom1hBtn = null
            zoom30mBtn = null
            zoom10mBtn = null
            zoomSegBtn = null

            val landRoot = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(context.dp(8), context.dp(4), context.dp(8), context.dp(4))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            }

            val compactTopBar = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val switchTripBtn = Button(context).apply {
                text = context.getString(R.string.trips_switch_trip_btn)
                isAllCaps = false
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                setOnClickListener { showTripPickerDialog() }
            }
            val landZoomBtn = Button(context).apply {
                text = context.getString(R.string.trips_land_zoom_30m)
                isAllCaps = false
                maxLines = 1
                minWidth = 0
                minimumWidth = 0
                setPadding(context.dp(6), context.dp(4), context.dp(6), context.dp(4))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                setOnClickListener {
                    if (dualPaneSlicerView.isViewportZoomed()) {
                        dualPaneSlicerView.resetZoom()
                    } else {
                        val (tStart, tEnd) = dualPaneSlicerView.getTripBoundsEpochSec()
                        val span = maxOf(DualPaneSlicerView.STEP_SEC, tEnd - tStart)
                        val target = DualPaneSlicerView.computeLandscapeQuickZoomTargetSec(span)
                        if (target != null) {
                            dualPaneSlicerView.zoomToWindowAroundCursor(target)
                        }
                    }
                }
            }
            val landSegBtn = Button(context).apply {
                text = context.getString(R.string.trips_focus_seg_btn)
                isAllCaps = false
                maxLines = 1
                minWidth = 0
                minimumWidth = 0
                setPadding(context.dp(6), context.dp(4), context.dp(6), context.dp(4))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                setOnClickListener { focusCurrentSegmentOrDivider() }
            }
            val landNoteBtn = Button(context).apply {
                text = context.getString(R.string.trips_land_add_note_btn)
                isAllCaps = false
                maxLines = 1
                minWidth = 0
                minimumWidth = 0
                setPadding(context.dp(6), context.dp(4), context.dp(6), context.dp(4))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                setOnClickListener {
                    val ts = if (dualPaneSlicerView.cursorEpochSec > 0L) {
                        dualPaneSlicerView.cursorEpochSec
                    } else {
                        System.currentTimeMillis() / 1000L
                    }
                    callbacks.onAddNoteRequested(ts)
                }
            }
            landZoomToggleBtn = landZoomBtn
            landFocusSegBtn = landSegBtn
            landAddNoteBtn = landNoteBtn
            tripsAddNoteBtn = null

            compactTopBar.addView(tripSelectorLabel)
            compactTopBar.addView(switchTripBtn)
            compactTopBar.addView(landZoomBtn)
            compactTopBar.addView(landSegBtn)
            compactTopBar.addView(landNoteBtn)
            compactTopBar.addView(modeToggleBtn)
            compactTopBar.addView(dividerNudgeBar)
            landRoot.addView(compactTopBar)

            dualPaneSlicerView.layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
            landRoot.addView(dualPaneSlicerView)
            slicesContainer = null
            pinTripBtn = null
            manageTripBtn = null
            tripRetentionBanner = null
            landRoot
        } else {
            landZoomToggleBtn = null
            landFocusSegBtn = null
            landAddNoteBtn = null

            val scroll = ScrollView(context).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            }
            val col = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(context.dp(12), context.dp(8), context.dp(12), context.dp(24))
            }

            val actionRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val chooseTripBtn = Button(context).apply {
                text = context.getString(R.string.trips_choose_trip_btn)
                isAllCaps = false
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setOnClickListener { showTripPickerDialog() }
            }
            val carveWindowBtn = Button(context).apply {
                text = context.getString(R.string.trips_14d_window_btn)
                isAllCaps = false
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setOnClickListener { show14dRingWindowSelectorDialog() }
            }
            actionRow.addView(chooseTripBtn)
            actionRow.addView(carveWindowBtn)
            actionRow.addView(modeToggleBtn)
            col.addView(actionRow)

            val titleRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(context.dp(2), context.dp(2), context.dp(2), context.dp(2))
            }
            val pinBtn = TextView(context).apply {
                text = context.getString(R.string.trips_pin_initial)
                maxLines = 1
                gravity = Gravity.CENTER
                isClickable = true
                isFocusable = true
                setPadding(context.dp(8), context.dp(2), context.dp(8), context.dp(2))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                setTextColor(UiColors.WARN_SOFT)
                background = pinBtnUnpinnedBg
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = context.dp(4) }
                setOnClickListener { toggleSelectedTripPin() }
            }
            val manageBtn = TextView(context).apply {
                text = "✏️"
                maxLines = 1
                gravity = Gravity.CENTER
                isClickable = true
                isFocusable = true
                setPadding(context.dp(8), context.dp(2), context.dp(8), context.dp(2))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTextColor(UiColors.TEXT_BODY)
                background = roundedRect(UiColors.CARD_BG, context.dp(6), UiColors.CARD_BORDER, context.dp(1))
                setOnClickListener { showManageTripDialog() }
            }
            pinTripBtn = pinBtn
            manageTripBtn = manageBtn
            titleRow.addView(tripSelectorLabel)
            titleRow.addView(pinBtn)
            titleRow.addView(manageBtn)
            col.addView(titleRow)

            col.addView(dualPaneSlicerView)

            val zStatus = TextView(context).apply {
                text = context.getString(R.string.trips_zoom_view_full)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setTextColor(UiColors.TEXT_SECONDARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                setPadding(context.dp(2), context.dp(2), context.dp(2), context.dp(2))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            zoomStatusView = zStatus

            val addTripsNoteBtn = TextView(context).apply {
                text = context.getString(R.string.trips_portrait_add_note_btn)
                maxLines = 1
                gravity = Gravity.CENTER
                isClickable = true
                isFocusable = true
                setPadding(context.dp(8), context.dp(2), context.dp(8), context.dp(2))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                setTextColor(UiColors.TEAL_BRIGHT)
                background = roundedRect(UiColors.BAR_BG, context.dp(6), UiColors.TEAL, context.dp(1))
                setOnClickListener {
                    val ts = if (dualPaneSlicerView.cursorEpochSec > 0L) {
                        dualPaneSlicerView.cursorEpochSec
                    } else {
                        System.currentTimeMillis() / 1000L
                    }
                    callbacks.onAddNoteRequested(ts)
                }
            }
            tripsAddNoteBtn = addTripsNoteBtn

            val zoomHeaderRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, context.dp(2), 0, context.dp(2))
                addView(zStatus)
                addView(addTripsNoteBtn)
            }

            fun makeZoomBtn(label: String, weight: Float, onClick: () -> Unit): Button =
                Button(context).apply {
                    text = label
                    isAllCaps = false
                    maxLines = 1
                    minWidth = 0
                    minimumWidth = 0
                    minHeight = 0
                    minimumHeight = 0
                    setPadding(context.dp(4), context.dp(5), context.dp(4), context.dp(5))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, weight).apply {
                        marginStart = context.dp(2)
                        marginEnd = context.dp(2)
                    }
                    setOnClickListener { onClick() }
                }

            val fullBtn = makeZoomBtn(context.getString(R.string.trips_zoom_preset_full), 1f) { dualPaneSlicerView.resetZoom() }
            val z1hBtn = makeZoomBtn(context.getString(R.string.trips_zoom_preset_1h), 1f) {
                dualPaneSlicerView.zoomToWindowAroundCursor(DualPaneSlicerView.ZOOM_PRESET_1H_SEC)
            }
            val z30Btn = makeZoomBtn(context.getString(R.string.trips_zoom_preset_30m), 1f) {
                dualPaneSlicerView.zoomToWindowAroundCursor(DualPaneSlicerView.ZOOM_PRESET_30M_SEC)
            }
            val z10Btn = makeZoomBtn(context.getString(R.string.trips_zoom_preset_10m), 1f) {
                dualPaneSlicerView.zoomToWindowAroundCursor(DualPaneSlicerView.ZOOM_PRESET_10M_SEC)
            }
            val segBtn = makeZoomBtn(context.getString(R.string.trips_focus_seg_btn), 1.15f) { focusCurrentSegmentOrDivider() }
            zoomFullBtn = fullBtn
            zoom1hBtn = z1hBtn
            zoom30mBtn = z30Btn
            zoom10mBtn = z10Btn
            zoomSegBtn = segBtn

            val zoomBtnRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(fullBtn)
                addView(z1hBtn)
                addView(z30Btn)
                addView(z10Btn)
                addView(segBtn)
            }
            val zBar = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, context.dp(2), 0, context.dp(2))
                addView(zoomHeaderRow)
                addView(zoomBtnRow)
            }
            zoomControlBar = zBar
            col.addView(zBar)

            col.addView(dividerNudgeBar)
            col.addView(editHelperView)

            val retentionBanner = TextView(context).apply {
                setTextColor(UiColors.WARN_SOFT)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                setPadding(context.dp(10), context.dp(8), context.dp(10), context.dp(8))
                background = roundedRect(UiColors.CARD_BG, context.dp(8), UiColors.WARN_AMBER, context.dp(1))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = context.dp(4) }
                visibility = View.GONE
                setOnClickListener { toggleSelectedTripPin(forcePin = true) }
            }
            tripRetentionBanner = retentionBanner
            col.addView(retentionBanner)

            val segList = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, context.dp(8), 0, 0)
            }
            slicesContainer = segList
            col.addView(segList)

            scroll.addView(col)
            scroll
        }

        rootView = builtRoot
        updateEditModeUi()
        updateZoomControlsUi()
        return builtRoot
    }

    override fun onTabSelected(service: AqlCollectorService?) {
        refresh(service, isLiveTelemetryTick = false)
    }

    fun onLiveSnapshot(
        snap: AqlCollectorService.LiveTelemetrySnapshot,
        service: AqlCollectorService?,
        activeChanged: Boolean
    ) {
        if (rootView == null || service == null) return
        if (activeChanged || (snap.activeExcursionId != null && snap.activeExcursionId == selectedExcursionId)) {
            refresh(service, isLiveTelemetryTick = !activeChanged)
        }
    }

    fun openExcursion(excursionId: Long, service: AqlCollectorService?) {
        customWindowStartEpochSec = null
        customWindowEndEpochSec = null
        savedViewStartEpochSec = null
        savedViewEndEpochSec = null
        lastViewportCustomWindow = null
        selectedExcursionId = excursionId
        lastRenderedCardKey = null
        refresh(service, isLiveTelemetryTick = false)
    }

    fun openCustomWindow(startSec: Long, endSec: Long, service: AqlCollectorService?) {
        customWindowStartEpochSec = startSec
        customWindowEndEpochSec = endSec
        savedViewStartEpochSec = null
        savedViewEndEpochSec = null
        lastViewportCustomWindow = null
        lastRenderedCardKey = null
        refresh(service, isLiveTelemetryTick = false)
    }

    fun onPromoteSplitCompleted(sliceIdx: Int, alignedSplit: Long, service: AqlCollectorService?) {
        isTripEditMode = true
        lastRenderedCardKey = null
        refresh(service, isLiveTelemetryTick = false)
        if (rootView == null) return
        dualPaneSlicerView.selectedDividerIndex = sliceIdx
        dualPaneSlicerView.cursorEpochSec = alignedSplit
        dualPaneSlicerView.ensureTimestampVisibleInViewport(alignedSplit, centerIfOutside = true)
        updateEditModeUi()
        updateZoomControlsUi()
        cardRenderer.updateSliceCardHighlights(alignedSplit)
        dualPaneSlicerView.invalidate()
        (rootView as? ScrollView)?.smoothScrollTo(0, 0)
    }

    fun setDropoutGracePeriodSec(sec: Long) {
        if (rootView != null) {
            dualPaneSlicerView.dropoutGracePeriodSec = sec
        }
    }

    fun invalidateSlicerIfCreated() {
        if (rootView != null) {
            dualPaneSlicerView.invalidate()
        }
    }

    fun openDemoTrip(excursionId: Long, latestExcursionId: Long, editMode: Boolean) {
        customWindowStartEpochSec = null
        customWindowEndEpochSec = null
        savedViewStartEpochSec = null
        savedViewEndEpochSec = null
        lastViewportCustomWindow = null
        lastRenderedCardKey = null
        if (rootView != null) {
            dualPaneSlicerView.resetZoom(notify = false)
        }
        selectedExcursionId = excursionId
        lastSeenLatestExcursionId = latestExcursionId
        isTripEditMode = editMode
    }

    fun applySeedDemoView() {
        if (rootView == null) return
        dualPaneSlicerView.selectedDividerIndex = -1
        val slots = dualPaneSlicerView.slots
        if (slots.isNotEmpty()) {
            dualPaneSlicerView.cursorEpochSec = slots[slots.size / 3].bucketEpochSec
        }
        updateEditModeUi()
        cardRenderer.updateSliceCardHighlights(dualPaneSlicerView.cursorEpochSec)
        dualPaneSlicerView.invalidate()
        (rootView as? ScrollView)?.apply { post { scrollTo(0, 0) } }
    }

    fun applyDemoEditDivider() {
        if (rootView == null) return
        val slices = dualPaneSlicerView.slices
        val divIdx = when {
            slices.size >= 3 -> 1
            slices.size >= 2 -> 0
            else -> -1
        }
        dualPaneSlicerView.selectedDividerIndex = divIdx
        if (divIdx in slices.indices) {
            dualPaneSlicerView.cursorEpochSec = slices[divIdx].endEpochSec
        }
        updateEditModeUi()
        cardRenderer.updateSliceCardHighlights(dualPaneSlicerView.cursorEpochSec)
        dualPaneSlicerView.invalidate()
        (rootView as? ScrollView)?.apply { post { scrollTo(0, 0) } }
    }

    fun applyDemoSegmentModal() {
        if (rootView == null) return
        dualPaneSlicerView.selectedDividerIndex = -1
        updateEditModeUi()
        val slices = dualPaneSlicerView.slices
        if (slices.isNotEmpty()) {
            showSegmentEditModal(slices[0], slices.getOrNull(1), sliceIdx = 0)
        }
    }

    fun applyDemoLandscapeEdit() {
        if (rootView == null) return
        val slots = dualPaneSlicerView.slots
        dualPaneSlicerView.selectedDividerIndex = -1
        if (slots.isNotEmpty()) {
            dualPaneSlicerView.cursorEpochSec = slots[slots.size / 2].bucketEpochSec
        }
        updateEditModeUi()
        cardRenderer.updateSliceCardHighlights(dualPaneSlicerView.cursorEpochSec)
        dualPaneSlicerView.invalidate()
    }

    fun refresh(service: AqlCollectorService?, isLiveTelemetryTick: Boolean = false) {
        if (rootView == null || service == null) return

        val cwStart = customWindowStartEpochSec
        val cwEnd = customWindowEndEpochSec
        if (cwStart != null && cwEnd != null && cwEnd > cwStart) {
            val windowPair = cwStart to cwEnd
            if (lastViewportCustomWindow != windowPair) {
                lastViewportCustomWindow = windowPair
                lastViewportExcursionId = null
                dualPaneSlicerView.resetZoom(notify = false)
            }
            val slots = service.ringStore.queryRange(0, cwStart, cwEnd)
            val windowNotes = service.metadataDb.getTimelineNotesInRange(cwStart, cwEnd)
            val spanLabel = "${timeFormatters.dateShortTime.format(Instant.ofEpochSecond(cwStart))} – ${timeFormatters.shortTime.format(Instant.ofEpochSecond(cwEnd))}"
            tripSelectorLabel.text = context.getString(R.string.trips_window_title, spanLabel)
            pinTripBtn?.visibility = View.GONE
            manageTripBtn?.visibility = View.GONE
            tripRetentionBanner?.visibility = View.GONE
            dualPaneSlicerView.slices = emptyList()
            dualPaneSlicerView.timelineNotes = windowNotes
            dualPaneSlicerView.slots = slots
            applyPendingSavedViewportIfNeeded()
            updateZoomControlsUi()
            invalidateCardRenderCache()
            cardRenderer.clear()
            slicesContainer?.removeAllViews()
            slicesContainer?.let { container ->
                val carveBtn = Button(context).apply {
                    text = context.getString(R.string.trips_carve_window_btn)
                    isAllCaps = false
                    setOnClickListener { carveCustomWindowAsTrip(cwStart, cwEnd) }
                }
                container.addView(carveBtn)
                if (windowNotes.isNotEmpty()) {
                    val notesHdr = TextView(context).apply {
                        text = context.getString(R.string.trips_window_notes_header, windowNotes.size)
                        setTextColor(UiColors.TEAL_BRIGHT)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                        setTypeface(typeface, Typeface.BOLD)
                        setPadding(context.dp(2), context.dp(8), context.dp(2), context.dp(4))
                    }
                    container.addView(notesHdr)
                    for (note in windowNotes) {
                        container.addView(cardRenderer.buildTimelineNoteRowView(note, slice = null, sliceIdx = -1))
                    }
                }
            }
            return
        }

        val excursions = service.metadataDb.getExcursions()
        if (excursions.isEmpty()) {
            selectedExcursionId = null
            lastSeenLatestExcursionId = null
            lastViewportExcursionId = null
            lastViewportCustomWindow = null
            tripSelectorLabel.text = context.getString(R.string.trips_none_recorded)
            pinTripBtn?.visibility = View.GONE
            manageTripBtn?.visibility = View.GONE
            tripRetentionBanner?.visibility = View.GONE
            dualPaneSlicerView.resetZoom(notify = false)
            dualPaneSlicerView.slots = emptyList()
            dualPaneSlicerView.slices = emptyList()
            dualPaneSlicerView.timelineNotes = emptyList()
            updateZoomControlsUi()
            invalidateCardRenderCache()
            cardRenderer.clear()
            slicesContainer?.removeAllViews()
            slicesContainer?.addView(Button(context).apply {
                text = context.getString(R.string.trips_import_xlsx_btn)
                isAllCaps = false
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setOnClickListener { callbacks.onLaunchXlsxImport(false) }
            })
            if (UiPreferences.isDemoDataEnabled(context)) {
                slicesContainer?.addView(Button(context).apply {
                    text = context.getString(R.string.trips_load_demo_btn)
                    isAllCaps = false
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                    setOnClickListener {
                        openExcursion(service.seedDemoChicagoExcursion(), service)
                    }
                })
                slicesContainer?.addView(Button(context).apply {
                    text = context.getString(R.string.trips_demo_replay_xlsx_btn)
                    isAllCaps = false
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                    setOnClickListener { callbacks.onLaunchXlsxImport(true) }
                })
            }
            return
        }

        val (resolvedId, newestId) = MetadataDatabase.resolveSelectedExcursionId(
            excursions = excursions,
            currentSelectedId = selectedExcursionId,
            lastSeenLatestId = lastSeenLatestExcursionId,
            isTripEditMode = isTripEditMode
        )
        selectedExcursionId = resolvedId
        lastSeenLatestExcursionId = newestId
        val currentExc = excursions.firstOrNull { it.id == resolvedId } ?: excursions.first()
        lastViewportCustomWindow = null
        if (lastViewportExcursionId != currentExc.id) {
            lastViewportExcursionId = currentExc.id
            dualPaneSlicerView.resetZoom(notify = false)
        }
        val slices = service.metadataDb.getSlicesForExcursion(currentExc.id)
        val slots = service.metadataDb.resolveSlotsForExcursion(currentExc.id, service.ringStore)
        val excEndSec = currentExc.endEpochSec ?: (System.currentTimeMillis() / 1000L)
        val tripNotes = service.metadataDb.getTimelineNotesInRange(currentExc.startEpochSec, excEndSec)

        val remLabel = MainActivity.formatRemainingRetentionCompact(
            context,
            currentExc,
            System.currentTimeMillis() / 1000L,
            service.ringStore.getArchiveWindowSec(0)
        )
        val pinBadge = if (currentExc.isPinned) "📌" else "⏳ $remLabel"
        tripSelectorLabel.text = if (isLandscape()) "${currentExc.title} [$pinBadge]" else currentExc.title
        manageTripBtn?.visibility = View.VISIBLE
        pinTripBtn?.apply {
            visibility = View.VISIBLE
            text = if (currentExc.isPinned) {
                context.getString(R.string.trips_pin_pinned)
            } else {
                context.getString(R.string.trips_pin_unpinned, remLabel)
            }
            if (currentExc.isPinned) {
                background = pinBtnPinnedBg
                setTextColor(UiColors.TEXT_SECONDARY)
            } else {
                background = pinBtnUnpinnedBg
                setTextColor(UiColors.WARN_SOFT)
            }
        }
        dualPaneSlicerView.slices = slices
        dualPaneSlicerView.timelineNotes = tripNotes
        dualPaneSlicerView.slots = slots
        applyPendingSavedViewportIfNeeded()
        updateEditHelperText()
        updateZoomControlsUi()
        updateTripRetentionBanner(currentExc, slices)

        val container = slicesContainer
        if (isLandscape() || container == null) {
            invalidateCardRenderCache()
            cardRenderer.clear()
            return
        }

        val useF = TemperatureUnitFormatter.useFahrenheit(context)
        val renderKey = TripSliceCardRenderer.computeSliceCardsRenderKey(
            excursionId = currentExc.id,
            slices = slices,
            slots = slots,
            notes = tripNotes,
            useFahrenheit = useF
        )
        val bucketSig = Triple(currentExc.id, slots.size, slots.lastOrNull()?.bucketEpochSec ?: -1L)
        val structSig = Triple(slices.hashCode(), tripNotes.hashCode(), useF)
        val nowElapsed = SystemClock.elapsedRealtime()
        val shouldRebuildCards = if (isLiveTelemetryTick) {
            lastRenderedCardKey == null ||
                bucketSig != lastLiveBucketSig ||
                structSig != lastLiveStructSig ||
                (nowElapsed - lastLiveCardBuildMs) >= LIVE_CARD_REBUILD_INTERVAL_MS
        } else {
            lastRenderedCardKey != renderKey
        }
        if (shouldRebuildCards && lastRenderedCardKey != renderKey) {
            cardRenderer.renderSliceCards(
                container = container,
                slices = slices,
                allSlots = slots,
                timelineNotes = tripNotes,
                cursorTs = dualPaneSlicerView.cursorEpochSec
            )
            lastRenderedCardKey = renderKey
            lastLiveBucketSig = bucketSig
            lastLiveStructSig = structSig
            lastLiveCardBuildMs = nowElapsed
        }
    }

    private fun invalidateCardRenderCache() {
        lastRenderedCardKey = null
        lastLiveBucketSig = null
        lastLiveStructSig = null
    }

    private fun updateEditModeUi() {
        if (rootView == null) return
        dualPaneSlicerView.isEditMode = isTripEditMode
        dividerNudgeBar.visibility = if (isTripEditMode) View.VISIBLE else View.GONE
        val dividerActive = isTripEditMode &&
            dualPaneSlicerView.selectedDividerIndex in 0 until (dualPaneSlicerView.slices.size - 1)
        cursorModeBtn.visibility = if (dividerActive) View.VISIBLE else View.GONE
        editHelperView.visibility = if (isTripEditMode) View.VISIBLE else View.GONE
        updateEditHelperText()
        modeToggleBtn.text = if (isTripEditMode) {
            context.getString(R.string.trips_edit_done_btn)
        } else {
            context.getString(R.string.trips_edit_trip_btn)
        }
        modeToggleBtn.backgroundTintList = ColorStateList.valueOf(
            if (isTripEditMode) UiColors.WARN_DARK else UiColors.CARD_BORDER
        )
        modeToggleBtn.setTextColor(UiColors.WHITE)

        val svc = callbacks.getCollectorService()
        val excId = selectedExcursionId
        if (svc != null && excId != null && customWindowStartEpochSec == null) {
            val currentExc = svc.metadataDb.getExcursions().firstOrNull { it.id == excId }
            updateTripRetentionBanner(currentExc, dualPaneSlicerView.slices)
        } else {
            tripRetentionBanner?.visibility = View.GONE
        }
        updateZoomControlsUi()
    }

    private fun focusCurrentSegmentOrDivider() {
        val slices = dualPaneSlicerView.slices
        if (slices.isEmpty() || dualPaneSlicerView.slots.isEmpty()) return
        val divIdx = dualPaneSlicerView.selectedDividerIndex
        val (tripStart, tripEnd) = dualPaneSlicerView.getTripBoundsEpochSec()
        val tripSpan = maxOf(DualPaneSlicerView.STEP_SEC, tripEnd - tripStart)
        if (isTripEditMode && divIdx in 0 until (slices.size - 1)) {
            val boundaryTs = slices[divIdx].endEpochSec
            val halfWindow = maxOf(
                DualPaneSlicerView.DIVIDER_FOCUS_MIN_HALF_SPAN_SEC,
                ((tripSpan * DualPaneSlicerView.DIVIDER_FOCUS_SPAN_FRACTION).toLong() / DualPaneSlicerView.STEP_SEC) * DualPaneSlicerView.STEP_SEC
            ).coerceAtMost(DualPaneSlicerView.DIVIDER_FOCUS_MAX_HALF_SPAN_SEC)
            dualPaneSlicerView.setViewportEpochSec(boundaryTs - halfWindow, boundaryTs + halfWindow)
            return
        }
        val cursorTs = dualPaneSlicerView.cursorEpochSec
        val targetSlice = slices.firstOrNull { cursorTs in it.startEpochSec..it.endEpochSec }
            ?: slices.first()
        dualPaneSlicerView.focusOnSegment(targetSlice.startEpochSec, targetSlice.endEpochSec)
    }

    private fun applyPendingSavedViewportIfNeeded() {
        val vs = savedViewStartEpochSec
        val ve = savedViewEndEpochSec
        savedViewStartEpochSec = null
        savedViewEndEpochSec = null
        if (vs != null && ve != null && ve > vs && dualPaneSlicerView.slots.isNotEmpty()) {
            dualPaneSlicerView.setViewportEpochSec(vs, ve, notify = false)
        }
    }

    private fun updateZoomControlsUi() {
        if (rootView == null) return
        val hasSlots = dualPaneSlicerView.slots.isNotEmpty()
        val (tripStart, tripEnd) = dualPaneSlicerView.getTripBoundsEpochSec()
        val (viewStart, viewEnd) = dualPaneSlicerView.getEffectiveViewportEpochSec()
        val tripSpanSec = maxOf(0L, tripEnd - tripStart)
        val viewSpanSec = maxOf(0L, viewEnd - viewStart)
        val isZoomed = dualPaneSlicerView.isViewportZoomed()

        zoomControlBar?.visibility = if (hasSlots) View.VISIBLE else View.GONE
        zoomStatusView?.apply {
            if (isZoomed) {
                setTextColor(UiColors.ACCENT_TEXT)
                text = context.getString(
                    R.string.trips_zoom_active,
                    MainActivity.formatElapsedAge(context, viewSpanSec),
                    MainActivity.formatElapsedAge(context, tripSpanSec)
                )
            } else {
                setTextColor(UiColors.TEXT_SECONDARY)
                text = context.getString(
                    R.string.trips_zoom_view_full_span,
                    MainActivity.formatElapsedAge(context, tripSpanSec)
                )
            }
        }

        fun stylePresetButton(btn: Button?, active: Boolean, enabledHint: Boolean) {
            btn ?: return
            btn.alpha = if (enabledHint) MainActivity.ENABLED_BUTTON_ALPHA else MainActivity.DISABLED_BUTTON_ALPHA
            btn.backgroundTintList = ColorStateList.valueOf(
                if (active) UiColors.ACCENT else UiColors.CARD_BG
            )
            btn.setTextColor(if (active) UiColors.WHITE else UiColors.TEXT_BODY)
        }

        stylePresetButton(zoomFullBtn, active = !isZoomed, enabledHint = hasSlots)
        stylePresetButton(
            zoom1hBtn,
            active = isZoomed && abs(viewSpanSec - DualPaneSlicerView.ZOOM_PRESET_1H_SEC) <= DualPaneSlicerView.STEP_SEC,
            enabledHint = hasSlots && tripSpanSec > DualPaneSlicerView.ZOOM_PRESET_1H_SEC
        )
        stylePresetButton(
            zoom30mBtn,
            active = isZoomed && abs(viewSpanSec - DualPaneSlicerView.ZOOM_PRESET_30M_SEC) <= DualPaneSlicerView.STEP_SEC,
            enabledHint = hasSlots && tripSpanSec > DualPaneSlicerView.ZOOM_PRESET_30M_SEC
        )
        stylePresetButton(
            zoom10mBtn,
            active = isZoomed && abs(viewSpanSec - DualPaneSlicerView.ZOOM_PRESET_10M_SEC) <= DualPaneSlicerView.STEP_SEC,
            enabledHint = hasSlots && tripSpanSec > DualPaneSlicerView.ZOOM_PRESET_10M_SEC
        )
        val canFocusSeg = hasSlots && (dualPaneSlicerView.slices.size > 1 ||
            (isTripEditMode && dualPaneSlicerView.selectedDividerIndex >= 0))
        stylePresetButton(zoomSegBtn, active = false, enabledHint = canFocusSeg)

        val quickTarget = DualPaneSlicerView.computeLandscapeQuickZoomTargetSec(tripSpanSec)
        landZoomToggleBtn?.apply {
            visibility = if (hasSlots) View.VISIBLE else View.GONE
            text = when {
                isZoomed -> context.getString(R.string.trips_land_zoom_full)
                quickTarget == DualPaneSlicerView.ZOOM_PRESET_30M_SEC -> context.getString(R.string.trips_land_zoom_30m)
                else -> context.getString(R.string.trips_land_zoom_10m)
            }
            alpha = if (hasSlots && (isZoomed || quickTarget != null)) {
                MainActivity.ENABLED_BUTTON_ALPHA
            } else {
                MainActivity.DISABLED_BUTTON_ALPHA
            }
            backgroundTintList = ColorStateList.valueOf(
                if (isZoomed) UiColors.ACCENT else UiColors.CARD_BORDER
            )
            setTextColor(UiColors.WHITE)
        }
        landFocusSegBtn?.apply {
            visibility = if (hasSlots && dualPaneSlicerView.slices.isNotEmpty()) View.VISIBLE else View.GONE
            alpha = if (canFocusSeg) MainActivity.ENABLED_BUTTON_ALPHA else MainActivity.DISABLED_BUTTON_ALPHA
        }
        landAddNoteBtn?.visibility = if (hasSlots && !isTripEditMode) View.VISIBLE else View.GONE
    }

    private fun toggleSelectedTripPin(forcePin: Boolean? = null) {
        val svc = callbacks.getCollectorService() ?: return
        if (customWindowStartEpochSec != null) return
        val excId = selectedExcursionId ?: return
        val exc = svc.metadataDb.getExcursions().firstOrNull { it.id == excId } ?: return
        val newPinned = forcePin ?: !exc.isPinned
        if (!newPinned && svc.metadataDb.isExcursionOutsideRingWindow(exc, svc.ringStore)) {
            tripDialogs.confirmDeleteTrip(svc, exc, initiatedByUnpin = true) { nextExcId ->
                selectedExcursionId = nextExcId
                refresh(svc)
            }
            return
        }
        val saved = svc.metadataDb.setExcursionPinned(exc.id, newPinned, svc.ringStore)
        refresh(svc)
        Toast.makeText(
            context,
            when {
                !saved -> context.getString(R.string.toast_pin_storage_error)
                newPinned -> context.getString(R.string.toast_trip_pinned)
                else -> context.getString(R.string.toast_trip_unpinned_retention)
            },
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun updateTripRetentionBanner(exc: ExcursionRecord?, slices: List<SessionSliceRecord>) {
        val banner = tripRetentionBanner ?: return
        if (exc == null || exc.isPinned || (!isTripEditMode && slices.size <= 1)) {
            banner.visibility = View.GONE
            return
        }
        val retentionSec = callbacks.getCollectorService()?.ringStore?.getArchiveWindowSec(0)
            ?: MainActivity.DEFAULT_RETENTION_WINDOW_SEC
        val remLabel = MainActivity.formatRemainingRetentionCompact(
            context,
            exc,
            System.currentTimeMillis() / 1000L,
            retentionSec
        )
        banner.text = context.getString(R.string.trips_retention_banner, remLabel)
        banner.visibility = View.VISIBLE
    }

    private fun updateEditHelperText() {
        if (rootView == null || !isTripEditMode) return
        val slices = dualPaneSlicerView.slices
        val divIdx = dualPaneSlicerView.selectedDividerIndex
        val cursorTs = dualPaneSlicerView.cursorEpochSec
        val cursorTime = if (cursorTs > 0L) {
            timeFormatters.shortTime.format(Instant.ofEpochSecond(cursorTs))
        } else {
            context.getString(R.string.trips_edit_helper_tap_chart)
        }
        if (divIdx in 0 until slices.size - 1) {
            val boundaryTime = timeFormatters.shortTime.format(Instant.ofEpochSecond(slices[divIdx].endEpochSec))
            editHelperView.setTextColor(UiColors.ORANGE)
            editHelperView.text = context.getString(
                R.string.trips_edit_helper_divider,
                divIdx + 1,
                divIdx + 2,
                boundaryTime
            )
        } else {
            editHelperView.setTextColor(UiColors.ACCENT_TEXT)
            editHelperView.text = if (slices.size <= 1) {
                context.getString(R.string.trips_edit_helper_cursor_single, cursorTime)
            } else {
                context.getString(R.string.trips_edit_helper_cursor_multi, cursorTime)
            }
        }
    }

    private fun switchToSplitCursorMode() {
        val slices = dualPaneSlicerView.slices
        val prevDivIdx = dualPaneSlicerView.selectedDividerIndex
        dualPaneSlicerView.selectedDividerIndex = -1
        val cursorTs = dualPaneSlicerView.cursorEpochSec
        val insideSlice = slices.any { cursorTs > it.startEpochSec && cursorTs < it.endEpochSec }
        if (!insideSlice && slices.isNotEmpty()) {
            val left = slices.getOrNull(prevDivIdx)
            val right = slices.getOrNull(prevDivIdx + 1)
            val preferred = when {
                left != null && right != null ->
                    if ((left.endEpochSec - left.startEpochSec) >= (right.endEpochSec - right.startEpochSec)) left else right
                left != null -> left
                right != null -> right
                else -> slices.first()
            }
            val mid = (((preferred.startEpochSec + preferred.endEpochSec) / 2L) / 15L) * 15L
            val candidate = mid.coerceIn(preferred.startEpochSec, preferred.endEpochSec)
            if (candidate > preferred.startEpochSec && candidate < preferred.endEpochSec) {
                dualPaneSlicerView.cursorEpochSec = candidate
            } else if (preferred.startEpochSec + 15L < preferred.endEpochSec) {
                dualPaneSlicerView.cursorEpochSec = preferred.startEpochSec + 15L
            }
        }
        updateEditModeUi()
        cardRenderer.updateSliceCardHighlights(dualPaneSlicerView.cursorEpochSec)
        dualPaneSlicerView.invalidate()
    }

    private fun splitAtCurrentCursor() {
        val svc = callbacks.getCollectorService() ?: return
        val excId = selectedExcursionId ?: return
        val cursorTs = dualPaneSlicerView.cursorEpochSec
        val slices = svc.metadataDb.getSlicesForExcursion(excId)
        val targetSlice = slices.firstOrNull { cursorTs > it.startEpochSec && cursorTs < it.endEpochSec }
        if (targetSlice == null) {
            if (dualPaneSlicerView.selectedDividerIndex >= 0) {
                switchToSplitCursorMode()
                Toast.makeText(context, context.getString(R.string.toast_split_switched_cursor), Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(context, context.getString(R.string.toast_split_tap_inside), Toast.LENGTH_SHORT).show()
            }
            return
        }
        val alignedSplit = (cursorTs / 15L) * 15L
        if (svc.metadataDb.splitSliceAt(targetSlice.id, cursorTs, svc.ringStore)) {
            dualPaneSlicerView.selectedDividerIndex = -1
            refresh(svc)
            val newRight = dualPaneSlicerView.slices.firstOrNull { it.startEpochSec == alignedSplit }
            if (newRight != null && newRight.endEpochSec - newRight.startEpochSec >= 30L) {
                val mid = (((newRight.startEpochSec + newRight.endEpochSec) / 2L) / 15L) * 15L
                dualPaneSlicerView.cursorEpochSec = mid.coerceIn(newRight.startEpochSec, newRight.endEpochSec)
            }
            dualPaneSlicerView.ensureTimestampVisibleInViewport(
                dualPaneSlicerView.cursorEpochSec,
                centerIfOutside = false
            )
            updateEditModeUi()
            cardRenderer.updateSliceCardHighlights(dualPaneSlicerView.cursorEpochSec)
            dualPaneSlicerView.invalidate()
        }
    }

    private fun nudgeSelectedDivider(deltaSec: Long) {
        val svc = callbacks.getCollectorService() ?: return
        val excId = selectedExcursionId ?: return
        val slices = svc.metadataDb.getSlicesForExcursion(excId)
        val divIdx = dualPaneSlicerView.selectedDividerIndex
        if (slices.size < 2 || divIdx < 0 || divIdx >= slices.size - 1) {
            dualPaneSlicerView.nudgeCursor(deltaSec)
            return
        }
        val left = slices[divIdx]
        val right = slices[divIdx + 1]
        val newBoundary = left.endEpochSec + deltaSec
        if (svc.metadataDb.moveSharedDivider(left.id, right.id, newBoundary, svc.ringStore)) {
            dualPaneSlicerView.cursorEpochSec = (newBoundary / 15L) * 15L
            dualPaneSlicerView.ensureTimestampVisibleInViewport(
                dualPaneSlicerView.cursorEpochSec,
                centerIfOutside = false
            )
            refresh(svc)
        }
    }

    private fun applyExcursionTrim(excursionId: Long, boundaryEpochSec: Long, trimStart: Boolean) {
        val svc = callbacks.getCollectorService() ?: return
        val result = if (trimStart) {
            svc.metadataDb.trimExcursionStartWithResult(excursionId, boundaryEpochSec, svc.ringStore)
        } else {
            val res = svc.metadataDb.trimExcursionEndWithResult(excursionId, boundaryEpochSec, svc.ringStore)
            if (res == TrimExcursionResult.TRIMMED) svc.detachActiveExcursionIfMatching(excursionId)
            res
        }
        if (result != TrimExcursionResult.TRIMMED) {
            val msgRes = when (result) {
                TrimExcursionResult.UNREADABLE_PINNED_DATA -> R.string.toast_trim_unreadable_pinned
                TrimExcursionResult.STORAGE_ERROR -> R.string.toast_trim_storage_error
                else -> R.string.toast_trim_outside_bounds
            }
            Toast.makeText(context, context.getString(msgRes), Toast.LENGTH_SHORT).show()
            return
        }
        dualPaneSlicerView.selectedDividerIndex = -1
        refresh(svc)
        val remaining = dualPaneSlicerView.slices
        if (remaining.isNotEmpty()) {
            val focusSlice = if (trimStart) remaining.first() else remaining.last()
            val mid = (((focusSlice.startEpochSec + focusSlice.endEpochSec) / 2L) / 15L) * 15L
            dualPaneSlicerView.cursorEpochSec = mid.coerceIn(focusSlice.startEpochSec, focusSlice.endEpochSec)
            dualPaneSlicerView.ensureTimestampVisibleInViewport(
                dualPaneSlicerView.cursorEpochSec,
                centerIfOutside = false
            )
        }
        updateEditModeUi()
        cardRenderer.updateSliceCardHighlights(dualPaneSlicerView.cursorEpochSec)
        dualPaneSlicerView.invalidate()
    }

    private fun showSegmentEditModal(slice: SessionSliceRecord, nextSlice: SessionSliceRecord?, sliceIdx: Int) {
        val svc = callbacks.getCollectorService() ?: return
        tripDialogs.showSegmentEditModal(
            service = svc,
            slice = slice,
            nextSlice = nextSlice,
            sliceIdx = sliceIdx,
            allSlices = dualPaneSlicerView.slices,
            onSlicesChanged = { refresh(svc) },
            onTrimSliceConfirmed = { targetSlice, isStart, _ ->
                applyExcursionTrim(
                    targetSlice.excursionId,
                    if (isStart) targetSlice.endEpochSec else targetSlice.startEpochSec,
                    trimStart = isStart
                )
            }
        )
    }

    private fun showManageTripDialog() {
        val svc = callbacks.getCollectorService() ?: return
        if (customWindowStartEpochSec != null) return
        val excId = selectedExcursionId ?: return
        val exc = svc.metadataDb.getExcursions().firstOrNull { it.id == excId } ?: return
        tripDialogs.showManageTripDialog(
            service = svc,
            exc = exc,
            onTripsChanged = { refresh(svc) },
            onExportExcursion = { updatedExc -> callbacks.onExportExcursionRequested(updatedExc) },
            onAfterDeleted = { nextExcId ->
                selectedExcursionId = nextExcId
                refresh(svc)
            }
        )
    }

    private fun showTripPickerDialog() {
        val svc = callbacks.getCollectorService() ?: return
        tripDialogs.showTripPickerDialog(
            service = svc,
            onSelectExcursion = { excId ->
                customWindowStartEpochSec = null
                customWindowEndEpochSec = null
                selectedExcursionId = excId
                refresh(svc)
            },
            onLaunchXlsxImport = { timeShiftForDemo ->
                customWindowStartEpochSec = null
                customWindowEndEpochSec = null
                callbacks.onLaunchXlsxImport(timeShiftForDemo)
            },
            onSeedDemoTrip = { excId ->
                customWindowStartEpochSec = null
                customWindowEndEpochSec = null
                selectedExcursionId = excId
                refresh(svc)
            }
        )
    }

    private fun show14dRingWindowSelectorDialog() {
        if (callbacks.getCollectorService() == null) return
        tripDialogs.show14dRingWindowSelectorDialog(
            onCarveWindow = { startSec, endSec -> carveCustomWindowAsTrip(startSec, endSec) },
            onPreviewWindow = { startSec, endSec ->
                customWindowStartEpochSec = startSec
                customWindowEndEpochSec = endSec
                refresh(callbacks.getCollectorService())
            }
        )
    }

    private fun carveCustomWindowAsTrip(startSec: Long, endSec: Long) {
        val svc = callbacks.getCollectorService() ?: return
        val title = context.getString(
            R.string.trips_carved_title,
            timeFormatters.dateShortTime.format(Instant.ofEpochSecond(startSec))
        )
        val exc = svc.metadataDb.startExcursion(deviceId = 1L, startEpochSec = startSec, title = title, isManual = true)
        svc.metadataDb.updateOngoingExcursionEnd(exc.id, endSec, closeExcursion = true, ringStore = svc.ringStore)
        val pinned = svc.metadataDb.setExcursionPinned(exc.id, true, svc.ringStore)
        customWindowStartEpochSec = null
        customWindowEndEpochSec = null
        selectedExcursionId = exc.id
        refresh(svc)
        val toastMsg = if (pinned) {
            context.getString(R.string.toast_carved_pinned, title)
        } else {
            context.getString(R.string.toast_pin_storage_error)
        }
        Toast.makeText(context, toastMsg, Toast.LENGTH_SHORT).show()
    }

    companion object {
        private const val LIVE_CARD_REBUILD_INTERVAL_MS = 15_000L
        private const val KEY_SELECTED_EXCURSION_ID = "selectedExcursionId"
        private const val KEY_LAST_SEEN_LATEST_EXCURSION_ID = "lastSeenLatestExcursionId"
        private const val KEY_IS_TRIP_EDIT_MODE = "isTripEditMode"
        private const val KEY_CUSTOM_WINDOW_START = "customWindowStartEpochSec"
        private const val KEY_CUSTOM_WINDOW_END = "customWindowEndEpochSec"
        private const val KEY_LAST_VIEWPORT_EXCURSION_ID = "lastViewportExcursionId"
        private const val KEY_VIEW_START = "viewStartEpochSec"
        private const val KEY_VIEW_END = "viewEndEpochSec"
    }
}
