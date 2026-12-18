package io.github.androidaql.ui

import android.app.AlertDialog
import android.content.Context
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
import androidx.annotation.ColorInt
import io.github.androidaql.R
import io.github.androidaql.service.AqlCollectorService
import io.github.androidaql.storage.DailySummaryEngine
import io.github.androidaql.storage.HistogramMetric
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.util.Locale
import kotlin.math.roundToInt

internal class HistoryTabController(
    private val context: Context,
    private val timeFormatters: UiTimeFormatters,
    private val dialogRegistry: DialogRegistry,
    private val callbacks: Callbacks
) : TabController {

    interface Callbacks {
        fun getCollectorService(): AqlCollectorService?
        fun onOpenDayTimelineWindow(startSec: Long, endSec: Long)
        fun onOpenExcursion(excursionId: Long)
    }

    private var rootView: View? = null
    private var historyDisplayedMonth: YearMonth = YearMonth.now()
    private var historySelectedDate: LocalDate = LocalDate.now()
    private var historyMetric: HistoryMetric = UiPreferences.getHistoryMetric(context)
    private var historyStat: HistoryStat = UiPreferences.getHistoryStat(context)
    private var historyEarliestMonth: YearMonth = YearMonth.now()
    private var lastHistoryLiveRefreshMs: Long = 0L

    private lateinit var historyPrevMonthBtn: TextView
    private lateinit var historyNextMonthBtn: TextView
    private lateinit var historyMonthTitleView: TextView
    private lateinit var historyMonthSummaryView: TextView
    private lateinit var historyMetricButtons: Map<HistoryMetric, TextView>
    private lateinit var historyStatContainer: LinearLayout
    private lateinit var historyStatButtons: Map<HistoryStat, TextView>
    private lateinit var historyCalendarView: HistoryCalendarView
    private lateinit var historyDetailDateView: TextView
    private lateinit var historyDetailCoverageView: TextView
    private lateinit var historyDetailBadgeView: TextView
    private lateinit var historyEmptyDayView: TextView
    private lateinit var historyDetailContentContainer: LinearLayout
    private lateinit var historyPm25StatsHeader: TextView
    private lateinit var historyPm25StatsGrid: TextView
    private lateinit var historyPm25PeakView: TextView
    private lateinit var historyPm25ExceedView: TextView
    private lateinit var historyCo2StatsHeader: TextView
    private lateinit var historyCo2StatsGrid: TextView
    private lateinit var historyCo2PeakView: TextView
    private lateinit var historyCo2ExceedView: TextView
    private lateinit var historyPm25HistView: DailyHistogramView
    private lateinit var historyCo2HistView: DailyHistogramView
    private lateinit var historySummaryNoteView: TextView
    private lateinit var historyTripsHeaderView: TextView
    private lateinit var historyTripsContainer: LinearLayout

    private var metricChipActiveBg: GradientDrawable? = null
    private var statChipActiveBg: GradientDrawable? = null
    private var badgeNoDataBg: GradientDrawable? = null
    private var badgeTimelineBg: GradientDrawable? = null
    private var badgeSummaryOnlyBg: GradientDrawable? = null

    private fun isLandscape(): Boolean =
        context.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE

    private fun isPhoneLandscape(): Boolean =
        isLandscape() && context.resources.configuration.smallestScreenWidthDp < 600

    override fun isViewCreated(): Boolean = rootView != null

    override fun saveState(outState: Bundle) {
        outState.putString(KEY_DISPLAYED_MONTH, historyDisplayedMonth.toString())
        outState.putString(KEY_SELECTED_DATE, historySelectedDate.toString())
    }

    override fun restoreState(savedInstanceState: Bundle) {
        savedInstanceState.getString(KEY_DISPLAYED_MONTH)?.let { raw ->
            runCatching { YearMonth.parse(raw) }.getOrNull()?.let { historyDisplayedMonth = it }
        }
        savedInstanceState.getString(KEY_SELECTED_DATE)?.let { raw ->
            runCatching { LocalDate.parse(raw) }.getOrNull()?.let { historySelectedDate = it }
        }
    }

    override fun getOrCreateView(): View {
        rootView?.let { return it }

        val landscape = isLandscape()
        val phoneLandscape = isPhoneLandscape()

        metricChipActiveBg = roundedRect(UiColors.ACCENT, context.dp(6))
        statChipActiveBg = roundedRect(UiColors.CARD_BORDER, context.dp(6))
        badgeNoDataBg = roundedRect(UiColors.BAR_BG, context.dp(12), UiColors.CARD_BORDER, context.dp(1))
        badgeTimelineBg = roundedRect(UiColors.ACCENT_DARK, context.dp(14), UiColors.ACCENT_TEXT, context.dp(1))
        badgeSummaryOnlyBg = roundedRect(UiColors.CARD_BORDER, context.dp(12), UiColors.BORDER_MUTED, context.dp(1))

        val calendarColumn = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }

        val monthHeaderRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        historyPrevMonthBtn = TextView(context).apply {
            text = "‹"
            gravity = Gravity.CENTER
            setTextColor(UiColors.TEXT_LIGHT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            setTypeface(typeface, Typeface.BOLD)
            setPadding(context.dp(8), context.dp(2), context.dp(8), context.dp(2))
            background = roundedRect(UiColors.CARD_BG, context.dp(6), UiColors.CARD_BORDER, context.dp(1))
            setOnClickListener { historyCalendarView.animateMonthStep(-1) }
        }
        historyMonthTitleView = TextView(context).apply {
            setTextColor(UiColors.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (phoneLandscape) 13.5f else 15f)
            setTypeface(typeface, Typeface.BOLD)
            setPadding(context.dp(8), context.dp(4), context.dp(8), context.dp(4))
            setOnClickListener { showHistoryMonthPickerDialog() }
        }
        historyNextMonthBtn = TextView(context).apply {
            text = "›"
            gravity = Gravity.CENTER
            setTextColor(UiColors.TEXT_LIGHT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            setTypeface(typeface, Typeface.BOLD)
            setPadding(context.dp(8), context.dp(2), context.dp(8), context.dp(2))
            background = roundedRect(UiColors.CARD_BG, context.dp(6), UiColors.CARD_BORDER, context.dp(1))
            setOnClickListener { historyCalendarView.animateMonthStep(1) }
        }
        val monthNavGroup = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            addView(historyPrevMonthBtn)
            addView(historyMonthTitleView)
            addView(historyNextMonthBtn)
        }
        historyMonthSummaryView = TextView(context).apply {
            setTextColor(UiColors.TEXT_BODY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            gravity = Gravity.END
            setPadding(context.dp(8), context.dp(4), context.dp(8), context.dp(4))
            background = roundedRect(UiColors.CARD_BG, context.dp(8), UiColors.CARD_BORDER, context.dp(1))
        }
        monthHeaderRow.addView(monthNavGroup)
        monthHeaderRow.addView(historyMonthSummaryView)
        calendarColumn.addView(monthHeaderRow)

        val filterRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = context.dp(if (phoneLandscape) 5 else 8)
                bottomMargin = context.dp(if (phoneLandscape) 4 else 6)
            }
        }
        val metricGroup = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(context.dp(2), context.dp(2), context.dp(2), context.dp(2))
            background = roundedRect(UiColors.CARD_BG, context.dp(8), UiColors.CARD_BORDER, context.dp(1))
        }
        val metricDefs = listOf(
            HistoryMetric.PM25 to context.getString(R.string.history_metric_pm25),
            HistoryMetric.CO2 to context.getString(R.string.history_metric_co2),
            HistoryMetric.ALERTS to context.getString(R.string.history_metric_alerts)
        )
        val metricBtnMap = LinkedHashMap<HistoryMetric, TextView>()
        for ((m, label) in metricDefs) {
            val tv = TextView(context).apply {
                text = label
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                setTypeface(typeface, Typeface.BOLD)
                setPadding(context.dp(8), context.dp(4), context.dp(8), context.dp(4))
                setOnClickListener {
                    historyMetric = m
                    UiPreferences.setHistoryMetric(context, m)
                    refresh(callbacks.getCollectorService())
                }
            }
            metricBtnMap[m] = tv
            metricGroup.addView(tv)
        }
        historyMetricButtons = metricBtnMap

        val filterSpacer = View(context).apply {
            layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
        }
        historyStatContainer = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(context.dp(2), context.dp(2), context.dp(2), context.dp(2))
            background = roundedRect(UiColors.CARD_BG, context.dp(8), UiColors.CARD_BORDER, context.dp(1))
        }
        val statDefs = listOf(
            HistoryStat.MEAN to context.getString(R.string.history_stat_mean),
            HistoryStat.P50 to context.getString(R.string.history_stat_p50),
            HistoryStat.P95 to context.getString(R.string.history_stat_p95),
            HistoryStat.MAX to context.getString(R.string.history_stat_max)
        )
        val statBtnMap = LinkedHashMap<HistoryStat, TextView>()
        for ((st, label) in statDefs) {
            val tv = TextView(context).apply {
                text = label
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                setTypeface(typeface, Typeface.BOLD)
                setPadding(context.dp(7), context.dp(4), context.dp(7), context.dp(4))
                setOnClickListener {
                    if (historyMetric != HistoryMetric.ALERTS) {
                        historyStat = st
                        UiPreferences.setHistoryStat(context, st)
                        refresh(callbacks.getCollectorService())
                    }
                }
            }
            statBtnMap[st] = tv
            historyStatContainer.addView(tv)
        }
        historyStatButtons = statBtnMap
        filterRow.addView(metricGroup)
        filterRow.addView(filterSpacer)
        filterRow.addView(historyStatContainer)
        calendarColumn.addView(filterRow)

        historyCalendarView = HistoryCalendarView(context).apply {
            compactMode = phoneLandscape
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            onDaySelected = { date ->
                historySelectedDate = date
                refresh(callbacks.getCollectorService())
            }
            onSwipeMonth = { delta ->
                stepHistoryMonth(delta)
            }
        }
        calendarColumn.addView(historyCalendarView)

        val legendRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = context.dp(4) }
        }
        fun addLegendDot(@ColorInt color: Int, label: String, isCircle: Boolean = false) {
            val dot = View(context).apply {
                background = roundedRect(color, context.dp(if (isCircle) 4 else 2))
                layoutParams = LinearLayout.LayoutParams(context.dp(8), context.dp(8)).apply {
                    marginEnd = context.dp(3)
                }
            }
            val tv = TextView(context).apply {
                text = label
                setTextColor(UiColors.TEXT_SECONDARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = context.dp(8) }
            }
            legendRow.addView(dot)
            legendRow.addView(tv)
        }
        addLegendDot(UiColors.GOOD_DOT, context.getString(R.string.history_legend_good))
        addLegendDot(UiColors.WARN_AMBER, context.getString(R.string.history_legend_elevated))
        addLegendDot(UiColors.DANGER_ROSE, context.getString(R.string.history_legend_high))
        addLegendDot(UiColors.WARN, context.getString(R.string.history_legend_alert), isCircle = true)
        val timelineLegendSpacer = View(context).apply {
            layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
        }
        val timelineBar = View(context).apply {
            background = roundedRect(UiColors.ACCENT_TEXT, context.dp(2))
            layoutParams = LinearLayout.LayoutParams(context.dp(10), context.dp(3)).apply {
                marginEnd = context.dp(4)
            }
        }
        val timelineLegend = TextView(context).apply {
            text = context.getString(R.string.history_legend_14d)
            setTextColor(UiColors.ACCENT_TEXT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
        }
        legendRow.addView(timelineLegendSpacer)
        legendRow.addView(timelineBar)
        legendRow.addView(timelineLegend)
        calendarColumn.addView(legendRow)

        val detailCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(context.dp(12), context.dp(10), context.dp(12), context.dp(12))
            background = roundedRect(UiColors.CARD_BG, context.dp(12), UiColors.CARD_BORDER, context.dp(1))
        }

        val detailHeader = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val detailHeaderLeft = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = context.dp(8)
            }
        }
        historyDetailDateView = TextView(context).apply {
            setTextColor(UiColors.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTypeface(typeface, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        historyDetailCoverageView = TextView(context).apply {
            setTextColor(UiColors.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        detailHeaderLeft.addView(historyDetailDateView)
        detailHeaderLeft.addView(historyDetailCoverageView)

        historyDetailBadgeView = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            minHeight = context.dp(28)
            setPadding(context.dp(10), context.dp(5), context.dp(10), context.dp(5))
            maxLines = 1
        }
        detailHeader.addView(detailHeaderLeft)
        detailHeader.addView(historyDetailBadgeView)
        detailCard.addView(detailHeader)

        historyEmptyDayView = TextView(context).apply {
            text = context.getString(R.string.history_no_data_body)
            setTextColor(UiColors.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = context.dp(8) }
        }
        detailCard.addView(historyEmptyDayView)

        historyDetailContentContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = context.dp(8) }
        }

        val statCardsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        fun buildMetricStatCard(
            titleText: String,
            @ColorInt accentColor: Int
        ): Triple<LinearLayout, List<TextView>, TextView> {
            val card = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(context.dp(9), context.dp(8), context.dp(9), context.dp(8))
                background = roundedRect(UiColors.BAR_BG, context.dp(8), UiColors.SUBCARD_BORDER, context.dp(1))
            }
            val hdr = TextView(context).apply {
                text = titleText
                setTextColor(accentColor)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTypeface(typeface, Typeface.BOLD)
            }
            val gridTv = TextView(context).apply {
                setTextColor(UiColors.TEXT_BODY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                setLineSpacing(context.dp(2).toFloat(), 1f)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = context.dp(3) }
            }
            val peakTv = TextView(context).apply {
                setTextColor(UiColors.TEXT_BODY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = context.dp(2) }
            }
            val exceedTv = TextView(context).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = context.dp(2) }
            }
            card.addView(hdr)
            card.addView(gridTv)
            card.addView(peakTv)
            card.addView(exceedTv)
            return Triple(card, listOf(hdr, gridTv, peakTv), exceedTv)
        }

        val (pmCard, pmViews, pmExceed) = buildMetricStatCard(
            context.getString(R.string.history_pm25_card_title),
            UiColors.PM10_PURPLE
        )
        pmCard.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginEnd = context.dp(4)
        }
        historyPm25StatsHeader = pmViews[0]
        historyPm25StatsGrid = pmViews[1]
        historyPm25PeakView = pmViews[2]
        historyPm25ExceedView = pmExceed

        val (co2Card, co2Views, co2Exceed) = buildMetricStatCard(
            context.getString(R.string.history_co2_card_title),
            UiColors.ACCENT_TEXT
        )
        co2Card.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = context.dp(4)
        }
        historyCo2StatsHeader = co2Views[0]
        historyCo2StatsGrid = co2Views[1]
        historyCo2PeakView = co2Views[2]
        historyCo2ExceedView = co2Exceed

        statCardsRow.addView(pmCard)
        statCardsRow.addView(co2Card)
        historyDetailContentContainer.addView(statCardsRow)

        historyPm25HistView = DailyHistogramView(context).apply {
            metric = HistogramMetric.PM25
            title = context.getString(R.string.history_hist_pm25_title)
            unit = "µg/m³"
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = context.dp(10) }
        }
        historyCo2HistView = DailyHistogramView(context).apply {
            metric = HistogramMetric.CO2
            title = context.getString(R.string.history_hist_co2_title)
            unit = "ppm"
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = context.dp(10) }
        }
        historyDetailContentContainer.addView(historyPm25HistView)
        historyDetailContentContainer.addView(historyCo2HistView)

        historySummaryNoteView = TextView(context).apply {
            text = context.getString(R.string.history_summary_retained_note)
            setTextColor(UiColors.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setPadding(context.dp(10), context.dp(8), context.dp(10), context.dp(8))
            background = roundedRect(UiColors.BAR_BG, context.dp(8), UiColors.SUBCARD_BORDER, context.dp(1))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = context.dp(10) }
        }
        historyDetailContentContainer.addView(historySummaryNoteView)

        detailCard.addView(historyDetailContentContainer)

        historyTripsHeaderView = TextView(context).apply {
            setTextColor(UiColors.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = context.dp(10) }
        }
        historyTripsContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = context.dp(4) }
        }
        detailCard.addView(historyTripsHeaderView)
        detailCard.addView(historyTripsContainer)

        val builtRoot: View = if (landscape) {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(
                    context.dp(if (phoneLandscape) 8 else 12),
                    context.dp(if (phoneLandscape) 6 else 10),
                    context.dp(if (phoneLandscape) 8 else 12),
                    context.dp(if (phoneLandscape) 6 else 10)
                )
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            }
            val leftScroll = ScrollView(context).apply {
                isFillViewport = true
                layoutParams = LinearLayout.LayoutParams(
                    0,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    if (phoneLandscape) 0.52f else 0.50f
                )
                addView(calendarColumn)
            }
            val rightScroll = ScrollView(context).apply {
                layoutParams = LinearLayout.LayoutParams(
                    0,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    if (phoneLandscape) 0.48f else 0.50f
                ).apply { marginStart = context.dp(10) }
                addView(detailCard)
            }
            row.addView(leftScroll)
            row.addView(rightScroll)
            row
        } else {
            val portraitScroll = ScrollView(context).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            }
            val portraitCol = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(context.dp(12), context.dp(10), context.dp(12), context.dp(24))
            }
            portraitCol.addView(calendarColumn)
            detailCard.layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = context.dp(12) }
            portraitCol.addView(detailCard)
            portraitScroll.addView(portraitCol)
            portraitScroll
        }

        rootView = builtRoot
        return builtRoot
    }

    override fun onTabSelected(service: AqlCollectorService?) {
        refresh(service)
    }

    fun onLiveSnapshot(service: AqlCollectorService?) {
        if (rootView == null || service == null) return
        if (historySelectedDate == LocalDate.now()) {
            val nowElapsed = SystemClock.elapsedRealtime()
            if (nowElapsed - lastHistoryLiveRefreshMs >= 15_000L) {
                refresh(service)
            }
        }
    }

    fun jumpToToday(service: AqlCollectorService?) {
        historyDisplayedMonth = YearMonth.now()
        historySelectedDate = LocalDate.now()
        refresh(service)
    }

    fun applyDemoHistoryCalendar(focusDate: LocalDate, service: AqlCollectorService?) {
        historyMetric = HistoryMetric.PM25
        historyStat = HistoryStat.MEAN
        historyDisplayedMonth = YearMonth.from(focusDate)
        historySelectedDate = focusDate
        refresh(service)
        (rootView as? ScrollView)?.apply { post { scrollTo(0, 0) } }
    }

    private fun stepHistoryMonth(deltaMonths: Int) {
        val currentMonth = YearMonth.now()
        val candidate = historyDisplayedMonth.plusMonths(deltaMonths.toLong())
        if (candidate.isAfter(currentMonth) || candidate.isBefore(historyEarliestMonth)) return
        historyDisplayedMonth = candidate
        val svc = callbacks.getCollectorService()
        if (candidate == currentMonth) {
            historySelectedDate = LocalDate.now()
        } else if (svc != null) {
            val monthSummaries = svc.metadataDb.getDailySummariesForMonth(1L, candidate.toString())
            val latestLogged = monthSummaries.values
                .filter { it.recordedSec > 0L }
                .maxByOrNull { it.localDate }
                ?.let { runCatching { LocalDate.parse(it.localDate) }.getOrNull() }
            historySelectedDate = latestLogged ?: candidate.atDay(1)
        } else {
            historySelectedDate = candidate.atDay(1)
        }
        refresh(svc)
    }

    private fun showHistoryMonthPickerDialog() {
        val svc = callbacks.getCollectorService() ?: return
        val currentMonth = YearMonth.now()
        val countsByYm = svc.metadataDb.getAvailableSummaryMonths(1L).toMap().toMutableMap()
        val today = LocalDate.now()
        val (todayStart, todayEnd) = DailySummaryEngine.localDayEpochBounds(today)
        val hasTodayRingData = svc.ringStore.queryRange(0, todayStart, todayEnd).isNotEmpty()
        val currentYmKey = currentMonth.toString()
        if (hasTodayRingData && !countsByYm.containsKey(currentYmKey)) {
            countsByYm[currentYmKey] = 1
        }
        val months = countsByYm.keys
            .mapNotNull { runCatching { YearMonth.parse(it) }.getOrNull() }
            .ifEmpty { listOf(currentMonth) }
            .distinct()
            .sortedDescending()
        val labels = months.map { ym ->
            val count = countsByYm[ym.toString()] ?: 0
            context.getString(R.string.history_month_picker_item, ym.format(timeFormatters.monthFull), count)
        }.toTypedArray()

        val dialog = AlertDialog.Builder(context)
            .setTitle(R.string.history_month_picker_title)
            .setItems(labels) { _, which ->
                val picked = months[which]
                historyDisplayedMonth = picked
                if (picked == currentMonth) {
                    historySelectedDate = today
                } else {
                    val monthSummaries = svc.metadataDb.getDailySummariesForMonth(1L, picked.toString())
                    val latestLogged = monthSummaries.values
                        .filter { it.recordedSec > 0L }
                        .maxByOrNull { it.localDate }
                        ?.let { runCatching { LocalDate.parse(it.localDate) }.getOrNull() }
                    historySelectedDate = latestLogged ?: picked.atDay(1)
                }
                refresh(svc)
            }
            .setNeutralButton(R.string.history_month_picker_today) { _, _ ->
                historyDisplayedMonth = currentMonth
                historySelectedDate = today
                refresh(svc)
            }
            .setNegativeButton(R.string.dialog_cancel, null)
            .create()
        dialogRegistry.track(dialog)
        dialog.show()
    }

    fun refresh(service: AqlCollectorService?) {
        if (rootView == null || service == null) return
        lastHistoryLiveRefreshMs = SystemClock.elapsedRealtime()
        service.ensureCompletedDaysFinalized()

        val zoneId = ZoneId.systemDefault()
        val today = LocalDate.now(zoneId)
        val currentMonth = YearMonth.from(today)
        val nowSec = System.currentTimeMillis() / 1000L

        val availableMonths = service.metadataDb.getAvailableSummaryMonths(1L)
            .mapNotNull { runCatching { YearMonth.parse(it.first) }.getOrNull() }
        historyEarliestMonth = (availableMonths.minOrNull() ?: currentMonth).let { minM ->
            if (minM.isAfter(currentMonth)) currentMonth else minM
        }
        if (historyDisplayedMonth.isAfter(currentMonth)) historyDisplayedMonth = currentMonth
        if (historyDisplayedMonth.isBefore(historyEarliestMonth)) historyDisplayedMonth = historyEarliestMonth

        val monthFmt = if (isPhoneLandscape()) timeFormatters.monthCompact else timeFormatters.monthFull
        historyMonthTitleView.text = historyDisplayedMonth.format(monthFmt)
        val canGoPrev = historyDisplayedMonth.isAfter(historyEarliestMonth)
        val canGoNext = historyDisplayedMonth.isBefore(currentMonth)
        historyPrevMonthBtn.isEnabled = canGoPrev
        historyPrevMonthBtn.alpha = if (canGoPrev) 1f else 0.35f
        historyNextMonthBtn.isEnabled = canGoNext
        historyNextMonthBtn.alpha = if (canGoNext) 1f else 0.35f

        for ((m, tv) in historyMetricButtons) {
            if (m == historyMetric) {
                tv.background = metricChipActiveBg
                tv.setTextColor(UiColors.WHITE)
            } else {
                tv.background = null
                tv.setTextColor(UiColors.TEXT_SECONDARY)
            }
        }
        val statEnabled = historyMetric != HistoryMetric.ALERTS
        historyStatContainer.alpha = if (statEnabled) 1f else 0.38f
        for ((st, tv) in historyStatButtons) {
            if (st == historyStat) {
                tv.background = statChipActiveBg
                tv.setTextColor(UiColors.WHITE)
            } else {
                tv.background = null
                tv.setTextColor(UiColors.TEXT_SECONDARY)
            }
        }

        val gridDates = HistoryCalendarView.buildCalendarGridDates(historyDisplayedMonth)
        val prevGridDates = if (canGoPrev) {
            HistoryCalendarView.buildCalendarGridDates(historyDisplayedMonth.minusMonths(1L))
        } else {
            emptyList()
        }
        val nextGridDates = if (canGoNext) {
            HistoryCalendarView.buildCalendarGridDates(historyDisplayedMonth.plusMonths(1L))
        } else {
            emptyList()
        }
        val queryStartDate = prevGridDates.firstOrNull() ?: gridDates.first()
        val queryEndDate = nextGridDates.lastOrNull() ?: gridDates.last()
        val summaries = service.metadataDb.getDailySummariesInDateRange(
            deviceId = 1L,
            startDateIso = queryStartDate.toString(),
            endDateIso = queryEndDate.toString()
        ).toMutableMap()

        val (todayStart, todayEnd) = DailySummaryEngine.localDayEpochBounds(today, zoneId)
        val todaySlots = service.ringStore.queryRange(0, todayStart, minOf(todayEnd, nowSec))
        val todaySummary = DailySummaryEngine.computeDailySummary(1L, today, todaySlots)
        if (todaySummary != null) {
            summaries[today.toString()] = todaySummary
        }

        val ringBounds = service.ringStore.getPopulatedEpochBounds(0)
        val retentionSec = service.ringStore.getArchiveWindowSec(0)
        val ringCutoffDate = today.minusDays(13L)

        fun buildDayCells(dates: List<LocalDate>): List<HistoryDayCell> = dates.map { date ->
            val (dStart, dEnd) = DailySummaryEngine.localDayEpochBounds(date, zoneId)
            val isFuture = date.isAfter(today)
            val inRing = !isFuture &&
                !date.isBefore(ringCutoffDate) &&
                ringBounds != null &&
                dEnd >= maxOf(nowSec - retentionSec, ringBounds.first) &&
                dStart <= ringBounds.second
            HistoryDayCell(
                date = date,
                summary = if (isFuture) null else summaries[date.toString()],
                dayLengthSec = DailySummaryEngine.localDayLengthSec(date, zoneId),
                inRingWindow = inRing,
                isToday = date == today,
                isFuture = isFuture
            )
        }

        val cells = buildDayCells(gridDates)
        val ev = service.alertEvaluator
        historyCalendarView.compactMode = isPhoneLandscape()
        historyCalendarView.metric = historyMetric
        historyCalendarView.stat = historyStat
        historyCalendarView.pm25Warn = ev.pm25WarningThresholdUgm3
        historyCalendarView.pm25Crit = ev.pm25CriticalThresholdUgm3
        historyCalendarView.co2Warn = ev.co2WarningThresholdPpm
        historyCalendarView.co2Crit = ev.co2CriticalThresholdPpm
        historyCalendarView.selectedDate = historySelectedDate
        historyCalendarView.canSwipePrev = canGoPrev
        historyCalendarView.canSwipeNext = canGoNext
        historyCalendarView.prevCells = buildDayCells(prevGridDates)
        historyCalendarView.nextCells = buildDayCells(nextGridDates)
        historyCalendarView.cells = cells

        val monthKey = historyDisplayedMonth.toString()
        val monthDays = cells.filter {
            it.date.toString().startsWith(monthKey) && it.summary != null && it.summary.recordedSec > 0L
        }
        if (monthDays.isEmpty()) {
            historyMonthSummaryView.text = context.getString(R.string.history_month_no_data)
        } else {
            val avgPm = monthDays.map { it.summary!!.pm25Mean }.average().toFloat()
            val avgCo2 = monthDays.map { it.summary!!.co2Mean }.average().roundToInt()
            val pmStr = String.format(Locale.US, "%.1f", avgPm)
            historyMonthSummaryView.text = if (isPhoneLandscape()) {
                context.getString(R.string.history_month_avg_compact, pmStr, avgCo2, monthDays.size)
            } else {
                context.getString(R.string.history_month_avg_full, pmStr, avgCo2) +
                    "\n" +
                    context.getString(R.string.history_month_logged_days, monthDays.size)
            }
        }

        val selDate = historySelectedDate
        val selSummary = summaries[selDate.toString()]
            ?: service.metadataDb.getDailySummariesInDateRange(1L, selDate.toString(), selDate.toString())[selDate.toString()]
        val (selStartSec, selEndSec) = DailySummaryEngine.localDayEpochBounds(selDate, zoneId)
        val selDayLenSec = DailySummaryEngine.localDayLengthSec(selDate, zoneId)
        val selSlots = if (!selDate.isAfter(today) && !selDate.isBefore(ringCutoffDate)) {
            service.ringStore.queryRange(0, selStartSec, minOf(selEndSec, nowSec))
        } else {
            emptyList()
        }
        val has15sTimeline = selSlots.isNotEmpty()
        historyDetailDateView.text = selDate.format(timeFormatters.fullDate)

        val dayExcursions = service.metadataDb.getExcursions().filter { exc ->
            val excEnd = exc.endEpochSec ?: nowSec
            exc.startEpochSec <= selEndSec && excEnd >= selStartSec
        }

        if (selSummary == null || selSummary.recordedSec <= 0L) {
            historyDetailCoverageView.text = context.getString(
                R.string.history_coverage_fmt,
                0.0f,
                (selDayLenSec / 3600L).toInt(),
                0
            )
            historyDetailCoverageView.setTextColor(UiColors.TEXT_SECONDARY)
            historyDetailBadgeView.text = context.getString(R.string.history_badge_no_data)
            historyDetailBadgeView.setTextColor(UiColors.TEXT_SECONDARY)
            historyDetailBadgeView.background = badgeNoDataBg
            historyDetailBadgeView.setPadding(context.dp(8), context.dp(3), context.dp(8), context.dp(3))
            historyDetailBadgeView.setOnClickListener(null)
            historyDetailBadgeView.isClickable = false
            historyDetailBadgeView.isFocusable = false
            historyDetailBadgeView.contentDescription = null
            historyEmptyDayView.visibility = View.VISIBLE
            historyDetailContentContainer.visibility = View.GONE
        } else {
            historyEmptyDayView.visibility = View.GONE
            historyDetailContentContainer.visibility = View.VISIBLE

            val hours = selSummary.recordedSec / 3600.0f
            val totalDayHours = (selDayLenSec / 3600L).toInt()
            val covPct = ((selSummary.recordedSec * 100L) / maxOf(1L, selDayLenSec)).toInt().coerceIn(0, 100)
            historyDetailCoverageView.text = context.getString(R.string.history_coverage_fmt, hours, totalDayHours, covPct)
            val isPartial = selSummary.recordedSec < 18L * 3600L
            historyDetailCoverageView.setTextColor(
                if (isPartial) UiColors.WARN_LIGHT else UiColors.TEXT_SECONDARY
            )
            historyDetailCoverageView.setTypeface(
                null,
                if (isPartial) Typeface.BOLD else Typeface.NORMAL
            )

            if (has15sTimeline) {
                historyDetailBadgeView.text = context.getString(R.string.history_badge_15s_timeline)
                historyDetailBadgeView.setTextColor(UiColors.ACCENT_PALE)
                historyDetailBadgeView.background = badgeTimelineBg
                historyDetailBadgeView.setPadding(context.dp(10), context.dp(5), context.dp(10), context.dp(5))
                historyDetailBadgeView.contentDescription = context.getString(
                    R.string.history_badge_15s_timeline_cd,
                    selDate.format(timeFormatters.shortDay)
                )
                historyDetailBadgeView.isClickable = true
                historyDetailBadgeView.isFocusable = true
                historyDetailBadgeView.setOnClickListener {
                    callbacks.onOpenDayTimelineWindow(
                        selStartSec,
                        minOf(selEndSec, nowSec).coerceAtLeast(selStartSec + 15L)
                    )
                }
            } else {
                historyDetailBadgeView.text = context.getString(R.string.history_badge_summary_only)
                historyDetailBadgeView.setTextColor(UiColors.TEXT_BODY)
                historyDetailBadgeView.background = badgeSummaryOnlyBg
                historyDetailBadgeView.setPadding(context.dp(8), context.dp(3), context.dp(8), context.dp(3))
                historyDetailBadgeView.setOnClickListener(null)
                historyDetailBadgeView.isClickable = false
                historyDetailBadgeView.isFocusable = false
                historyDetailBadgeView.contentDescription = null
            }

            val pmMeanStr = String.format(Locale.US, "%.1f", selSummary.pm25Mean)
            val pmP50Str = String.format(Locale.US, "%.1f", selSummary.pm25P50)
            val pmP95Str = String.format(Locale.US, "%.1f", selSummary.pm25P95)
            val pmPeakStr = String.format(Locale.US, "%.1f", selSummary.pm25Peak8h)
            historyPm25StatsGrid.text =
                context.getString(R.string.history_stat_label_mean, pmMeanStr) + "   " +
                    context.getString(R.string.history_stat_label_p50, pmP50Str) + "\n" +
                    context.getString(R.string.history_stat_label_p95, pmP95Str) + "   " +
                    context.getString(R.string.history_stat_label_max, selSummary.pm25Max)
            historyPm25PeakView.text = context.getString(R.string.history_stat_label_peak8h, pmPeakStr)

            val pmEdges = DailySummaryEngine.binEdgesFor(HistogramMetric.PM25, selSummary.histVersion)
            val pmWarnSec = if (pmEdges != null) {
                DailySummaryEngine.estimateDurationAboveThresholdSec(
                    pmEdges, selSummary.pm25HistSlots, ev.pm25WarningThresholdUgm3.toFloat(), selSummary.pm25Max.toFloat()
                )
            } else 0L
            val pmCritSec = if (pmEdges != null) {
                DailySummaryEngine.estimateDurationAboveThresholdSec(
                    pmEdges, selSummary.pm25HistSlots, ev.pm25CriticalThresholdUgm3.toFloat(), selSummary.pm25Max.toFloat()
                )
            } else 0L
            val pmWarnTxt = context.getString(
                R.string.history_exceed_warn,
                ev.pm25WarningThresholdUgm3,
                DailyHistogramView.formatCompactDuration(pmWarnSec)
            )
            historyPm25ExceedView.text = if (pmCritSec > 0L) {
                "$pmWarnTxt  •  ${context.getString(R.string.history_exceed_warn, ev.pm25CriticalThresholdUgm3, DailyHistogramView.formatCompactDuration(pmCritSec))}"
            } else {
                pmWarnTxt
            }
            historyPm25ExceedView.setTextColor(
                when {
                    pmCritSec > 0L -> UiColors.DANGER_SOFT
                    pmWarnSec > 0L -> UiColors.WARN_LIGHT
                    else -> UiColors.TEXT_MUTED
                }
            )

            historyCo2StatsGrid.text =
                context.getString(R.string.history_stat_label_mean, selSummary.co2Mean.roundToInt().toString()) + "   " +
                    context.getString(R.string.history_stat_label_p50, selSummary.co2P50.toString()) + "\n" +
                    context.getString(R.string.history_stat_label_p95, selSummary.co2P95.toString()) + "   " +
                    context.getString(R.string.history_stat_label_max, selSummary.co2Max)
            historyCo2PeakView.text = context.getString(R.string.history_stat_label_peak8h, selSummary.co2Peak8h.toString())

            val co2Edges = DailySummaryEngine.binEdgesFor(HistogramMetric.CO2, selSummary.histVersion)
            val co2WarnSec = if (co2Edges != null) {
                DailySummaryEngine.estimateDurationAboveThresholdSec(
                    co2Edges, selSummary.co2HistSlots, ev.co2WarningThresholdPpm.toFloat(), selSummary.co2Max.toFloat()
                )
            } else 0L
            val co2CritSec = if (co2Edges != null) {
                DailySummaryEngine.estimateDurationAboveThresholdSec(
                    co2Edges, selSummary.co2HistSlots, ev.co2CriticalThresholdPpm.toFloat(), selSummary.co2Max.toFloat()
                )
            } else 0L
            val co2WarnTxt = context.getString(
                R.string.history_exceed_warn,
                ev.co2WarningThresholdPpm,
                DailyHistogramView.formatCompactDuration(co2WarnSec)
            )
            historyCo2ExceedView.text = if (co2CritSec > 0L) {
                "$co2WarnTxt  •  ${context.getString(R.string.history_exceed_warn, ev.co2CriticalThresholdPpm, DailyHistogramView.formatCompactDuration(co2CritSec))}"
            } else {
                co2WarnTxt
            }
            historyCo2ExceedView.setTextColor(
                when {
                    co2CritSec > 0L -> UiColors.DANGER_SOFT
                    co2WarnSec > 0L -> UiColors.WARN_LIGHT
                    else -> UiColors.TEXT_MUTED
                }
            )

            historyPm25HistView.histVersion = selSummary.histVersion
            historyPm25HistView.exactMax = selSummary.pm25Max.toFloat()
            historyPm25HistView.warnThreshold = ev.pm25WarningThresholdUgm3.toFloat()
            historyPm25HistView.critThreshold = ev.pm25CriticalThresholdUgm3.toFloat()
            historyPm25HistView.slotCounts = selSummary.pm25HistSlots

            historyCo2HistView.histVersion = selSummary.histVersion
            historyCo2HistView.exactMax = selSummary.co2Max.toFloat()
            historyCo2HistView.warnThreshold = ev.co2WarningThresholdPpm.toFloat()
            historyCo2HistView.critThreshold = ev.co2CriticalThresholdPpm.toFloat()
            historyCo2HistView.slotCounts = selSummary.co2HistSlots

            historySummaryNoteView.visibility = if (has15sTimeline) View.GONE else View.VISIBLE
        }

        historyTripsContainer.removeAllViews()
        if (dayExcursions.isEmpty()) {
            historyTripsHeaderView.visibility = View.GONE
            historyTripsContainer.visibility = View.GONE
        } else {
            historyTripsHeaderView.text = context.getString(
                R.string.history_trips_on_day_header,
                selDate.format(timeFormatters.shortDay)
            )
            historyTripsHeaderView.visibility = View.VISIBLE
            historyTripsContainer.visibility = View.VISIBLE
            for (exc in dayExcursions) {
                val durSec = ((exc.endEpochSec ?: nowSec) - exc.startEpochSec).coerceAtLeast(0L)
                val prefix = if (exc.isPinned) "📌" else "🚶"
                val chip = Button(context).apply {
                    text = "$prefix ${exc.title} (${DailyHistogramView.formatCompactDuration(durSec)})"
                    isAllCaps = false
                    gravity = Gravity.START or Gravity.CENTER_VERTICAL
                    setTextColor(UiColors.TEXT_LIGHT)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    background = roundedRect(UiColors.BAR_BG, context.dp(8), UiColors.CARD_BORDER, context.dp(1))
                    setPadding(context.dp(10), context.dp(6), context.dp(10), context.dp(6))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = context.dp(4) }
                    setOnClickListener { callbacks.onOpenExcursion(exc.id) }
                }
                historyTripsContainer.addView(chip)
            }
        }
    }

    companion object {
        private const val KEY_DISPLAYED_MONTH = "historyDisplayedMonth"
        private const val KEY_SELECTED_DATE = "historySelectedDate"
    }
}
