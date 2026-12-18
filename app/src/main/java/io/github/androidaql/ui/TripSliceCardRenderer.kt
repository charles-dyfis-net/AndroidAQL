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
import android.widget.TextView
import androidx.annotation.ColorInt
import io.github.androidaql.R
import io.github.androidaql.storage.AqlRingBufferStore
import io.github.androidaql.storage.MetadataDatabase
import io.github.androidaql.storage.SessionSliceRecord
import io.github.androidaql.storage.TimelineNoteRecord
import io.github.androidaql.util.TemperatureUnitFormatter
import java.time.Instant
import java.util.Locale

internal class TripSliceCardRenderer(
    private val context: Context,
    private val timeFormatters: UiTimeFormatters,
    private val callbacks: Callbacks
) {
    interface Callbacks {
        fun onSliceCardTapped(slice: SessionSliceRecord)
        fun onSliceFocusTapped(slice: SessionSliceRecord)
        fun onSliceTrimRequested(slice: SessionSliceRecord, isStart: Boolean, sliceIdx: Int)
        fun onSliceEditRequested(slice: SessionSliceRecord, nextSlice: SessionSliceRecord?, sliceIdx: Int)
        fun onSliceExportRequested(slice: SessionSliceRecord, sliceNumber: Int, sliceSlots: List<AqlRingBufferStore.RingSlotRecord>)
        fun onTimelineNoteLabelTapped(note: TimelineNoteRecord)
        fun onTimelineNotePromoteSplitRequested(note: TimelineNoteRecord, slice: SessionSliceRecord, sliceIdx: Int)
        fun onTimelineNoteEditRequested(note: TimelineNoteRecord, slice: SessionSliceRecord?, sliceIdx: Int)
    }

    private data class SliceStatRowSpec(
        val label: String,
        @param:ColorInt val color: Int,
        val p50: String,
        val p95: String,
        val max: String,
        val avg: String,
        val highlightMedian: Boolean = false
    )

    private var renderedSliceCards: List<Pair<SessionSliceRecord, LinearLayout>> = emptyList()
    private var lastHighlightedCardIndex: Int = -1
    private val highlightStrokeWidthPx: Int = context.dp(2)

    fun clear() {
        renderedSliceCards = emptyList()
        lastHighlightedCardIndex = -1
    }

    fun updateSliceCardHighlights(cursorTs: Long) {
        if (renderedSliceCards.size <= 1) {
            if (lastHighlightedCardIndex in renderedSliceCards.indices) {
                (renderedSliceCards[lastHighlightedCardIndex].second.background as? GradientDrawable)?.setStroke(0, 0)
            }
            lastHighlightedCardIndex = -1
            return
        }
        val nextIndex = renderedSliceCards.indexOfFirst { (slice, _) ->
            cursorTs in slice.startEpochSec..slice.endEpochSec
        }
        if (nextIndex == lastHighlightedCardIndex) return
        if (lastHighlightedCardIndex in renderedSliceCards.indices) {
            (renderedSliceCards[lastHighlightedCardIndex].second.background as? GradientDrawable)?.setStroke(0, 0)
        }
        if (nextIndex in renderedSliceCards.indices) {
            (renderedSliceCards[nextIndex].second.background as? GradientDrawable)?.setStroke(
                highlightStrokeWidthPx,
                UiColors.ACCENT_TEXT
            )
        }
        lastHighlightedCardIndex = nextIndex
    }

    fun renderSliceCards(
        container: LinearLayout,
        slices: List<SessionSliceRecord>,
        allSlots: List<AqlRingBufferStore.RingSlotRecord>,
        timelineNotes: List<TimelineNoteRecord>,
        cursorTs: Long
    ) {
        container.removeAllViews()
        val cardsList = mutableListOf<Pair<SessionSliceRecord, LinearLayout>>()
        val notesBySliceId = MetadataDatabase.assignNotesToSlices(slices, timelineNotes)
        var initialHighlightIdx = -1

        for ((idx, slice) in slices.withIndex()) {
            val sliceSlots = allSlots.filter { it.bucketEpochSec in slice.startEpochSec..slice.endEpochSec }
            val stats = AqlRingBufferStore.computeSliceStats(sliceSlots, stepSec = 15)
            val isCursorInside = slices.size > 1 && cursorTs in slice.startEpochSec..slice.endEpochSec
            if (isCursorInside && initialHighlightIdx < 0) {
                initialHighlightIdx = idx
            }

            val cardBg = if (isCursorInside) {
                roundedRect(UiColors.CARD_BG, context.dp(10), UiColors.ACCENT_TEXT, highlightStrokeWidthPx)
            } else {
                roundedRect(UiColors.CARD_BG, context.dp(10))
            }
            val card = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(context.dp(12), context.dp(10), context.dp(12), context.dp(10))
                background = cardBg
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = context.dp(8) }
                setOnClickListener { callbacks.onSliceCardTapped(slice) }
            }

            val headerRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val spanDuration = MainActivity.formatElapsedAge(
                context,
                (slice.endEpochSec - slice.startEpochSec).coerceAtLeast(0L)
            )
            val timeSpan = "${timeFormatters.shortTime.format(Instant.ofEpochSecond(slice.startEpochSec))}–${timeFormatters.shortTime.format(Instant.ofEpochSecond(slice.endEpochSec))} ($spanDuration)"
            val titleTv = TextView(context).apply {
                text = "#${idx + 1} ${slice.label}\n$timeSpan"
                setTextColor(UiColors.TEXT_PRIMARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                setTypeface(typeface, Typeface.BOLD)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            headerRow.addView(titleTv)
            if (slices.size >= 2 && (idx == 0 || idx == slices.size - 1)) {
                val isStart = (idx == 0)
                val dropBtn = Button(context).apply {
                    text = context.getString(R.string.trips_drop_slice_btn, if (isStart) 1 else idx + 1)
                    isAllCaps = false
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                    setOnClickListener { callbacks.onSliceTrimRequested(slice, isStart, idx) }
                }
                headerRow.addView(dropBtn)
            }
            if (slices.size > 1) {
                val focusBtn = Button(context).apply {
                    text = "🔍"
                    isAllCaps = false
                    minWidth = 0
                    minimumWidth = 0
                    setPadding(context.dp(8), context.dp(4), context.dp(8), context.dp(4))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                    setOnClickListener { callbacks.onSliceFocusTapped(slice) }
                }
                headerRow.addView(focusBtn)
            }
            val editSegmentBtn = Button(context).apply {
                text = context.getString(R.string.trips_edit_slice_btn)
                isAllCaps = false
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                setOnClickListener {
                    val nextSlice = if (idx < slices.size - 1) slices[idx + 1] else null
                    callbacks.onSliceEditRequested(slice, nextSlice, idx)
                }
            }
            headerRow.addView(editSegmentBtn)
            card.addView(headerRow)

            val metaRow = TextView(context).apply {
                text = context.getString(
                    R.string.trips_slice_meta,
                    stats.totalDistanceMetersEstimate,
                    stats.minutesCo2Above1000,
                    stats.totalSamples
                )
                setTextColor(UiColors.TEXT_SECONDARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                setPadding(0, context.dp(4), 0, context.dp(4))
            }
            card.addView(metaRow)

            card.addView(buildSliceStatsTable(stats))

            if (slice.notes.isNotBlank()) {
                val notesView = TextView(context).apply {
                    text = "📝 \"${slice.notes}\""
                    setTextColor(UiColors.TEXT_BODY)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                    setPadding(0, context.dp(4), 0, context.dp(2))
                }
                card.addView(notesView)
            }

            val sliceTimelineNotes = notesBySliceId[slice.id].orEmpty()
            for (note in sliceTimelineNotes) {
                card.addView(buildTimelineNoteRowView(note, slice, idx))
            }

            val controlsRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END or Gravity.CENTER_VERTICAL
                setPadding(0, context.dp(4), 0, 0)
            }
            val exportSliceBtn = Button(context).apply {
                text = context.getString(R.string.trips_export_slice_btn)
                isAllCaps = false
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                setOnClickListener { callbacks.onSliceExportRequested(slice, idx + 1, sliceSlots) }
            }
            controlsRow.addView(exportSliceBtn)
            card.addView(controlsRow)

            cardsList.add(slice to card)
            container.addView(card)
        }
        renderedSliceCards = cardsList
        lastHighlightedCardIndex = initialHighlightIdx
    }

    fun buildTimelineNoteRowView(
        note: TimelineNoteRecord,
        slice: SessionSliceRecord?,
        sliceIdx: Int
    ): View {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(context.dp(8), context.dp(4), context.dp(6), context.dp(4))
            background = roundedRect(UiColors.BAR_BG, context.dp(6), UiColors.TEAL, context.dp(1))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = context.dp(4) }
        }
        val labelTv = TextView(context).apply {
            text = "📝 ${timeFormatters.exactTime.format(Instant.ofEpochSecond(note.timestampEpochSec))} — ${note.text}"
            setTextColor(UiColors.TEAL_PALE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { callbacks.onTimelineNoteLabelTapped(note) }
        }
        row.addView(labelTv)

        val canPromote = slice != null &&
            MetadataDatabase.computeAlignedSplitForNote(
                note.timestampEpochSec,
                slice.startEpochSec,
                slice.endEpochSec
            ) != null
        if (canPromote) {
            val splitBtn = Button(context).apply {
                text = context.getString(R.string.trips_split_btn)
                isAllCaps = false
                maxLines = 1
                minWidth = 0
                minimumWidth = 0
                minHeight = 0
                minimumHeight = 0
                setPadding(context.dp(6), context.dp(3), context.dp(6), context.dp(3))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginStart = context.dp(4) }
                setOnClickListener { callbacks.onTimelineNotePromoteSplitRequested(note, slice, sliceIdx) }
            }
            row.addView(splitBtn)
        }

        val editNoteBtn = Button(context).apply {
            text = "✏️"
            isAllCaps = false
            maxLines = 1
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            setPadding(context.dp(6), context.dp(3), context.dp(6), context.dp(3))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = context.dp(4) }
            setOnClickListener { callbacks.onTimelineNoteEditRequested(note, slice, sliceIdx) }
        }
        row.addView(editNoteBtn)
        return row
    }

    private fun buildSliceStatsTable(stats: AqlRingBufferStore.SliceStatistics): View {
        if (stats.slotCount <= 0) {
            return TextView(context).apply {
                text = context.getString(R.string.trips_slice_empty_samples)
                setTextColor(UiColors.TEXT_MUTED)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                setPadding(0, context.dp(2), 0, context.dp(4))
            }
        }

        val useF = TemperatureUnitFormatter.useFahrenheit(context)
        val tempUnit = TemperatureUnitFormatter.unitSymbol(useF)
        fun fmtTemp(c: Float): String = String.format(
            Locale.US,
            "%.1f",
            TemperatureUnitFormatter.convertFromCelsius(c, useF)
        )

        val rows = listOf(
            SliceStatRowSpec(
                label = context.getString(R.string.trips_stats_row_co2),
                color = UiColors.ACCENT_TEXT,
                p50 = stats.co2Median.toString(),
                p95 = stats.co2P95.toString(),
                max = stats.co2Max.toString(),
                avg = String.format(Locale.US, "%.0f", stats.co2Mean)
            ),
            SliceStatRowSpec(
                label = context.getString(R.string.trips_stats_row_pm25),
                color = UiColors.PM25_PURPLE,
                p50 = String.format(Locale.US, "%.1f", stats.pm25P50),
                p95 = String.format(Locale.US, "%.1f", stats.pm25P95),
                max = stats.pm25Max.toString(),
                avg = String.format(Locale.US, "%.1f", stats.pm25Mean)
            ),
            SliceStatRowSpec(
                label = context.getString(R.string.trips_stats_row_pm10),
                color = UiColors.PM10_PURPLE,
                p50 = String.format(Locale.US, "%.1f", stats.pm10P50),
                p95 = String.format(Locale.US, "%.1f", stats.pm10P95),
                max = stats.pm10Max.toString(),
                avg = String.format(Locale.US, "%.1f", stats.pm10Mean)
            ),
            SliceStatRowSpec(
                label = context.getString(R.string.trips_stats_row_temp, tempUnit),
                color = UiColors.TEMP_ORANGE,
                p50 = fmtTemp(stats.tempCP50),
                p95 = fmtTemp(stats.tempCP95),
                max = fmtTemp(stats.tempCMax),
                avg = fmtTemp(stats.tempCMean),
                highlightMedian = true
            ),
            SliceStatRowSpec(
                label = context.getString(R.string.trips_stats_row_rh),
                color = UiColors.TEAL_LIGHT,
                p50 = String.format(Locale.US, "%.1f", stats.humidityP50),
                p95 = String.format(Locale.US, "%.1f", stats.humidityP95),
                max = String.format(Locale.US, "%.1f", stats.humidityMax),
                avg = String.format(Locale.US, "%.1f", stats.humidityMean),
                highlightMedian = true
            )
        )

        val table = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedRect(UiColors.BAR_BG, context.dp(8))
            setPadding(context.dp(8), context.dp(6), context.dp(8), context.dp(6))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = context.dp(2)
                bottomMargin = context.dp(4)
            }
        }

        fun makeCell(
            text: String,
            weight: Float,
            alignEnd: Boolean,
            @ColorInt color: Int,
            bold: Boolean = false
        ): TextView =
            TextView(context).apply {
                this.text = text
                setTextColor(color)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                if (bold) setTypeface(typeface, Typeface.BOLD)
                gravity = if (alignEnd) Gravity.END else Gravity.START
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, weight)
            }

        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, context.dp(3))
        }
        header.addView(makeCell(context.getString(R.string.trips_stats_col_metric), 1.55f, alignEnd = false, color = UiColors.TEXT_SECONDARY, bold = true))
        header.addView(makeCell(context.getString(R.string.trips_stats_col_p50), 1.0f, alignEnd = true, color = UiColors.TEXT_SECONDARY, bold = true))
        header.addView(makeCell(context.getString(R.string.trips_stats_col_p95), 1.0f, alignEnd = true, color = UiColors.TEXT_SECONDARY, bold = true))
        header.addView(makeCell(context.getString(R.string.trips_stats_col_max), 1.0f, alignEnd = true, color = UiColors.TEXT_SECONDARY, bold = true))
        header.addView(makeCell(context.getString(R.string.trips_stats_col_avg), 1.0f, alignEnd = true, color = UiColors.TEXT_SECONDARY, bold = true))
        table.addView(header)

        for (spec in rows) {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, context.dp(2), 0, context.dp(2))
            }
            row.addView(makeCell(spec.label, 1.55f, alignEnd = false, color = spec.color, bold = true))
            row.addView(
                makeCell(
                    spec.p50,
                    1.0f,
                    alignEnd = true,
                    color = if (spec.highlightMedian) UiColors.TEXT_PRIMARY else UiColors.TEXT_LIGHT,
                    bold = spec.highlightMedian
                )
            )
            row.addView(makeCell(spec.p95, 1.0f, alignEnd = true, color = UiColors.TEXT_LIGHT))
            row.addView(
                makeCell(
                    spec.max,
                    1.0f,
                    alignEnd = true,
                    color = if (!spec.highlightMedian) UiColors.TEXT_PRIMARY else UiColors.TEXT_LIGHT,
                    bold = !spec.highlightMedian
                )
            )
            row.addView(makeCell(spec.avg, 1.0f, alignEnd = true, color = UiColors.TEXT_BODY))
            table.addView(row)
        }
        return table
    }

    companion object {
        internal fun computeSliceCardsRenderKey(
            excursionId: Long,
            slices: List<SessionSliceRecord>,
            slots: List<AqlRingBufferStore.RingSlotRecord>,
            notes: List<TimelineNoteRecord>,
            useFahrenheit: Boolean
        ): Long {
            var h = 1125899906842597L
            h = h * 31L + excursionId
            h = h * 31L + if (useFahrenheit) 1L else 0L
            h = h * 31L + slices.size.toLong()
            for (slice in slices) {
                h = h * 31L + slice.id
                h = h * 31L + slice.startEpochSec
                h = h * 31L + slice.endEpochSec
                h = h * 31L + slice.label.hashCode().toLong()
                h = h * 31L + slice.notes.hashCode().toLong()
                h = h * 31L + if (slice.includeInExport) 1L else 0L
            }
            h = h * 31L + notes.size.toLong()
            for (note in notes) {
                h = h * 31L + note.id
                h = h * 31L + note.timestampEpochSec
                h = h * 31L + note.text.hashCode().toLong()
            }
            h = h * 31L + slots.size.toLong()
            h = h * 31L + (slots.firstOrNull()?.bucketEpochSec ?: -1L)
            h = h * 31L + (slots.lastOrNull()?.bucketEpochSec ?: -1L)
            h = h * 31L + (slots.lastOrNull()?.sampleCount?.toLong() ?: -1L)
            return h
        }
    }
}
