package io.github.androidaql.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.DecelerateInterpolator
import io.github.androidaql.storage.DailySummaryRecord
import java.time.LocalDate
import java.time.YearMonth
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

enum class HistoryMetric(val prefValue: String) {
    PM25("pm25"),
    CO2("co2"),
    ALERTS("alerts");

    companion object {
        fun fromPref(raw: String?): HistoryMetric =
            entries.firstOrNull { it.prefValue == raw } ?: PM25
    }
}

enum class HistoryStat(val prefValue: String) {
    MEAN("mean"),
    P50("p50"),
    P95("p95"),
    MAX("max");

    companion object {
        fun fromPref(raw: String?): HistoryStat =
            entries.firstOrNull { it.prefValue == raw } ?: MEAN
    }
}

data class HistoryDayCell(
    val date: LocalDate,
    val summary: DailySummaryRecord?,
    val dayLengthSec: Long,
    val inRingWindow: Boolean,
    val isToday: Boolean,
    val isFuture: Boolean
)

/**
 * 7-column month calendar grid rendering proportional bottom-up "water-level" coverage fills,
 * 14-day high-resolution top-bar cues, alert dots, and horizontal month-swipe gestures.
 */
class HistoryCalendarView(context: Context) : View(context) {

    var cells: List<HistoryDayCell> = emptyList()
        set(value) {
            field = value
            if (!isDraggingHorizontally && !isCommittingSwipe) {
                dragOffsetX = 0f
            }
            requestLayout()
            invalidate()
        }

    var prevCells: List<HistoryDayCell> = emptyList()
        set(value) {
            field = value
            invalidate()
        }

    var nextCells: List<HistoryDayCell> = emptyList()
        set(value) {
            field = value
            invalidate()
        }

    var canSwipePrev: Boolean = false
    var canSwipeNext: Boolean = false

    var selectedDate: LocalDate = LocalDate.now()
        set(value) {
            field = value
            invalidate()
        }

    var metric: HistoryMetric = HistoryMetric.PM25
        set(value) {
            field = value
            invalidate()
        }

    var stat: HistoryStat = HistoryStat.MEAN
        set(value) {
            field = value
            invalidate()
        }

    var pm25Warn: Int = 25
        set(value) {
            field = value
            invalidate()
        }

    var pm25Crit: Int = 55
        set(value) {
            field = value
            invalidate()
        }

    var co2Warn: Int = 1000
        set(value) {
            field = value
            invalidate()
        }

    var co2Crit: Int = 2000
        set(value) {
            field = value
            invalidate()
        }

    var compactMode: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                requestLayout()
                invalidate()
            }
        }

    var onDaySelected: ((LocalDate) -> Unit)? = null
    var onSwipeMonth: ((deltaMonths: Int) -> Unit)? = null

    private val density = resources.displayMetrics.density
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var downX = 0f
    private var downY = 0f
    private var dragOffsetX: Float = 0f
    private var dragStartX: Float = 0f
    private var isDraggingHorizontally: Boolean = false
    private var isCommittingSwipe: Boolean = false
    private var snapAnimator: ValueAnimator? = null
    private var velocityTracker: VelocityTracker? = null

    private fun pageStridePx(): Float = width.toFloat() + 12f * density

    private val cellRect = RectF()
    private val clipPath = Path()

    private val weekdayHeaderLabels = arrayOf("Sun", "Mon", "Tue", "Wed", "Thu", "Fri", "Sat")

    private val weekdayPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#94A3B8")
        textSize = 11f * density
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val cellBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#162033")
        style = Paint.Style.FILL
    }
    private val cellBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#263449")
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
    }
    private val selectedBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#38BDF8")
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
    }
    private val ringTopBarPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#38BDF8")
        style = Paint.Style.FILL
    }
    private val waterFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val meniscusPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
    }
    private val alertDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val dayNumPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 11f * density
        textAlign = Paint.Align.LEFT
    }
    private val valTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 12f * density
        textAlign = Paint.Align.LEFT
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }

    override fun onDetachedFromWindow() {
        snapAnimator?.cancel()
        snapAnimator = null
        velocityTracker?.recycle()
        velocityTracker = null
        super.onDetachedFromWindow()
    }

    fun animateMonthStep(deltaMonths: Int) {
        if (deltaMonths == 0 || isCommittingSwipe) return
        if ((deltaMonths < 0 && !canSwipePrev) || (deltaMonths > 0 && !canSwipeNext)) return
        val dir = if (deltaMonths < 0) -1 else 1
        if (width <= 0) {
            onSwipeMonth?.invoke(dir)
        } else {
            animateToTarget(dir)
        }
    }

    private fun animateToTarget(commitDelta: Int) {
        snapAnimator?.cancel()
        val stride = max(1f, pageStridePx())
        val targetX = when {
            commitDelta < 0 -> stride
            commitDelta > 0 -> -stride
            else -> 0f
        }
        val remainingFrac = (abs(targetX - dragOffsetX) / stride).coerceIn(0.25f, 1f)
        val durationMs = (140L + (100f * remainingFrac).toLong()).coerceIn(130L, 240L)
        isCommittingSwipe = commitDelta != 0
        var wasCancelled = false
        val anim = ValueAnimator.ofFloat(dragOffsetX, targetX).apply {
            duration = durationMs
            interpolator = DecelerateInterpolator()
            addUpdateListener { va ->
                dragOffsetX = va.animatedValue as Float
                invalidate()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationCancel(animation: Animator) {
                    wasCancelled = true
                }

                override fun onAnimationEnd(animation: Animator) {
                    if (snapAnimator === animation) {
                        snapAnimator = null
                    }
                    if (commitDelta != 0 && !wasCancelled) {
                        dragOffsetX = 0f
                        isCommittingSwipe = false
                        onSwipeMonth?.invoke(commitDelta)
                    } else {
                        isCommittingSwipe = false
                    }
                }
            })
        }
        snapAnimator = anim
        anim.start()
    }

    private fun rowCount(): Int = max(1, ceil(cells.size / 7.0).toInt())

    private fun headerHeightPx(): Float = if (compactMode) 16f * density else 20f * density
    private fun cellGapPx(): Float = 4f * density
    private fun rowHeightPx(): Float = if (compactMode) 36f * density else 52f * density

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val rows = rowCount()
        val gap = cellGapPx()
        val desiredH = (headerHeightPx() + rows * rowHeightPx() + max(0, rows - 1) * gap + 4f * density)
            .roundToInt()
        setMeasuredDimension(w, resolveSize(desiredH, heightMeasureSpec))
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        if (w <= 0f) return

        val gap = cellGapPx()
        val cellW = max(10f, (w - gap * 6f) / 7f)
        val cellH = rowHeightPx()
        val hdrH = headerHeightPx()
        val radius = 7f * density

        // Pinned weekday labels
        val hdrBaseline = hdrH - 4f * density
        for (col in 0 until 7) {
            val cx = col * (cellW + gap) + cellW * 0.5f
            canvas.drawText(weekdayHeaderLabels[col], cx, hdrBaseline, weekdayPaint)
        }

        // Clip sliding month grids strictly below weekday header
        canvas.save()
        canvas.clipRect(0f, hdrH, w, height.toFloat())
        drawCellsGrid(canvas, cells, dragOffsetX, isAdjacentPreview = false, cellW, cellH, gap, hdrH, radius)
        val stride = pageStridePx()
        if (dragOffsetX > 0.5f && prevCells.isNotEmpty()) {
            drawCellsGrid(canvas, prevCells, dragOffsetX - stride, isAdjacentPreview = true, cellW, cellH, gap, hdrH, radius)
        }
        if (dragOffsetX < -0.5f && nextCells.isNotEmpty()) {
            drawCellsGrid(canvas, nextCells, dragOffsetX + stride, isAdjacentPreview = true, cellW, cellH, gap, hdrH, radius)
        }
        canvas.restore()
    }

    private fun drawCellsGrid(
        canvas: Canvas,
        gridCells: List<HistoryDayCell>,
        offsetX: Float,
        isAdjacentPreview: Boolean,
        cellW: Float,
        cellH: Float,
        gap: Float,
        hdrH: Float,
        radius: Float
    ) {
        val viewW = width.toFloat()
        for ((idx, cell) in gridCells.withIndex()) {
            val row = idx / 7
            val col = idx % 7
            val left = offsetX + col * (cellW + gap)
            val right = left + cellW
            if (right < -cellW || left > viewW + cellW) continue
            val top = hdrH + row * (cellH + gap)
            val bottom = top + cellH
            cellRect.set(left, top, right, bottom)

            val isSelected = !isAdjacentPreview && cell.date == selectedDate && !cell.isFuture
            val hasData = cell.summary != null && cell.summary.recordedSec > 0L && !cell.isFuture

            cellBgPaint.alpha = if (cell.isFuture) 90 else 255
            canvas.drawRoundRect(cellRect, radius, radius, cellBgPaint)

            clipPath.reset()
            clipPath.addRoundRect(cellRect, radius, radius, Path.Direction.CW)
            canvas.save()
            canvas.clipPath(clipPath)

            if (hasData) {
                val summary = cell.summary!!
                val covFrac = (summary.recordedSec.toFloat() / max(3600L, cell.dayLengthSec).toFloat())
                    .coerceIn(0.04f, 1f)
                val tier = resolveTier(summary)
                val (fillColor, lineColor) = tierColors(tier)
                val fillTop = bottom - cellH * covFrac
                waterFillPaint.color = fillColor
                canvas.drawRect(left, fillTop, right, bottom, waterFillPaint)
                meniscusPaint.color = lineColor
                canvas.drawLine(left, fillTop, right, fillTop, meniscusPaint)
            }

            if (cell.inRingWindow && !cell.isFuture) {
                ringTopBarPaint.alpha = if (isSelected) 190 else 120
                canvas.drawRect(left, top, right, top + 2f * density, ringTopBarPaint)
            }
            canvas.restore()

            if (isSelected) {
                canvas.drawRoundRect(cellRect, radius, radius, selectedBorderPaint)
            } else {
                cellBorderPaint.alpha = if (cell.isFuture) 90 else 255
                canvas.drawRoundRect(cellRect, radius, radius, cellBorderPaint)
            }

            // Top-left day number
            val dayStr = cell.date.dayOfMonth.toString()
            dayNumPaint.color = when {
                cell.isFuture -> Color.parseColor("#475569")
                cell.isToday -> Color.parseColor("#38BDF8")
                hasData -> Color.parseColor("#CBD5E1")
                else -> Color.parseColor("#64748B")
            }
            dayNumPaint.typeface = if (cell.isToday) {
                Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            } else {
                Typeface.DEFAULT
            }
            val textPadX = if (compactMode) 4f * density else 5f * density
            val dayY = top + (if (compactMode) 12f else 14f) * density
            canvas.drawText(dayStr, left + textPadX, dayY, dayNumPaint)

            // Top-right alert dot
            if (hasData) {
                val sev = resolveAlertSeverity(cell.summary!!)
                if (sev != AlertSeverity.NONE) {
                    alertDotPaint.color = if (sev == AlertSeverity.CRIT) {
                        Color.parseColor("#F43F5E")
                    } else {
                        Color.parseColor("#FBBF24")
                    }
                    val dotR = if (compactMode) 2.6f * density else 3.2f * density
                    canvas.drawCircle(right - textPadX - dotR, top + 7.5f * density, dotR, alertDotPaint)
                }
            }

            // Bottom-left metric readout
            if (!cell.isFuture) {
                val valStr = if (hasData) formatCellValue(cell.summary!!) else "—"
                valTextPaint.color = if (hasData) Color.parseColor("#F8FAFC") else Color.parseColor("#64748B")
                valTextPaint.textSize = (if (compactMode) 11f else 12f) * density
                val valY = bottom - (if (compactMode) 5f else 7f) * density
                canvas.drawText(valStr, left + textPadX, valY, valTextPaint)
            }
        }
    }

    private fun hitTestCell(x: Float, y: Float): HistoryDayCell? {
        val hdrH = headerHeightPx()
        if (y < hdrH) return null
        val gap = cellGapPx()
        val cellW = max(10f, (width.toFloat() - gap * 6f) / 7f)
        val cellH = rowHeightPx()
        val col = (x / (cellW + gap)).toInt().coerceIn(0, 6)
        val row = ((y - hdrH) / (cellH + gap)).toInt()
        if (row < 0) return null
        val idx = row * 7 + col
        return cells.getOrNull(idx)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (isCommittingSwipe) return true
                snapAnimator?.cancel()
                snapAnimator = null
                downX = event.x
                downY = event.y
                isDraggingHorizontally = false
                velocityTracker?.recycle()
                velocityTracker = VelocityTracker.obtain()?.also { it.addMovement(event) }
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (isCommittingSwipe) return true
                velocityTracker?.addMovement(event)
                val rawDx = event.x - downX
                val rawDy = event.y - downY
                if (!isDraggingHorizontally) {
                    if (abs(rawDx) > touchSlop && abs(rawDx) > abs(rawDy) * 1.15f) {
                        isDraggingHorizontally = true
                        dragStartX = event.x - dragOffsetX
                        parent?.requestDisallowInterceptTouchEvent(true)
                    } else if (abs(rawDy) > touchSlop) {
                        parent?.requestDisallowInterceptTouchEvent(false)
                        return false
                    }
                }
                if (isDraggingHorizontally) {
                    val stride = max(1f, pageStridePx())
                    val delta = event.x - dragStartX
                    dragOffsetX = when {
                        delta > 0f && canSwipePrev -> delta.coerceAtMost(stride)
                        delta > 0f -> (delta * 0.22f).coerceAtMost(width * 0.20f)
                        delta < 0f && canSwipeNext -> delta.coerceAtLeast(-stride)
                        delta < 0f -> (delta * 0.22f).coerceAtLeast(-width * 0.20f)
                        else -> 0f
                    }
                    invalidate()
                    return true
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                velocityTracker?.addMovement(event)
                velocityTracker?.computeCurrentVelocity(1000)
                val vx = velocityTracker?.xVelocity ?: 0f
                velocityTracker?.recycle()
                velocityTracker = null
                if (isCommittingSwipe) return true
                if (isDraggingHorizontally || abs(dragOffsetX) > 1f) {
                    isDraggingHorizontally = false
                    val thresholdPx = width * 0.25f
                    val flingThreshold = 550f * density
                    val commitDelta = when {
                        canSwipePrev && (dragOffsetX > thresholdPx || (vx > flingThreshold && dragOffsetX > 16f * density)) -> -1
                        canSwipeNext && (dragOffsetX < -thresholdPx || (vx < -flingThreshold && dragOffsetX < -16f * density)) -> 1
                        else -> 0
                    }
                    animateToTarget(commitDelta)
                    return true
                }
                if (hypot(event.x - downX, event.y - downY) <= touchSlop) {
                    val cell = hitTestCell(event.x, event.y)
                    if (cell != null && !cell.isFuture) {
                        selectedDate = cell.date
                        onDaySelected?.invoke(cell.date)
                        performClick()
                    }
                }
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                velocityTracker?.recycle()
                velocityTracker = null
                isDraggingHorizontally = false
                if (!isCommittingSwipe && abs(dragOffsetX) > 0.5f) {
                    animateToTarget(0)
                }
                return false
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        return super.performClick()
    }

    private enum class CellTier { GOOD, ELEVATED, HIGH }
    private enum class AlertSeverity { NONE, WARN, CRIT }

    private fun resolveAlertSeverity(s: DailySummaryRecord): AlertSeverity = when {
        s.pm25Max >= pm25Crit || s.co2Max >= co2Crit -> AlertSeverity.CRIT
        s.pm25Max >= pm25Warn || s.co2Max >= co2Warn -> AlertSeverity.WARN
        else -> AlertSeverity.NONE
    }

    private fun resolveTier(s: DailySummaryRecord): CellTier = when (metric) {
        HistoryMetric.ALERTS -> when (resolveAlertSeverity(s)) {
            AlertSeverity.CRIT -> CellTier.HIGH
            AlertSeverity.WARN -> CellTier.ELEVATED
            AlertSeverity.NONE -> CellTier.GOOD
        }
        HistoryMetric.PM25 -> {
            val v = when (stat) {
                HistoryStat.MEAN -> s.pm25Mean
                HistoryStat.P50 -> s.pm25P50
                HistoryStat.P95 -> s.pm25P95
                HistoryStat.MAX -> s.pm25Max.toFloat()
            }
            when {
                v >= pm25Warn.toFloat() -> CellTier.HIGH
                v >= pm25Warn.toFloat() * 0.6f -> CellTier.ELEVATED
                else -> CellTier.GOOD
            }
        }
        HistoryMetric.CO2 -> {
            val v = when (stat) {
                HistoryStat.MEAN -> s.co2Mean
                HistoryStat.P50 -> s.co2P50.toFloat()
                HistoryStat.P95 -> s.co2P95.toFloat()
                HistoryStat.MAX -> s.co2Max.toFloat()
            }
            when {
                v >= co2Crit.toFloat() -> CellTier.HIGH
                v >= co2Warn.toFloat() -> CellTier.ELEVATED
                else -> CellTier.GOOD
            }
        }
    }

    private fun tierColors(tier: CellTier): Pair<Int, Int> = when (tier) {
        CellTier.GOOD -> Color.argb(72, 16, 185, 129) to Color.argb(140, 16, 185, 129)
        CellTier.ELEVATED -> Color.argb(86, 245, 158, 11) to Color.argb(155, 245, 158, 11)
        CellTier.HIGH -> Color.argb(96, 244, 63, 94) to Color.argb(175, 244, 63, 94)
    }

    private fun formatCellValue(s: DailySummaryRecord): String = when (metric) {
        HistoryMetric.ALERTS -> when (resolveAlertSeverity(s)) {
            AlertSeverity.CRIT -> "Crit"
            AlertSeverity.WARN -> "Warn"
            AlertSeverity.NONE -> "OK"
        }
        HistoryMetric.PM25 -> {
            val v = when (stat) {
                HistoryStat.MEAN -> s.pm25Mean
                HistoryStat.P50 -> s.pm25P50
                HistoryStat.P95 -> s.pm25P95
                HistoryStat.MAX -> s.pm25Max.toFloat()
            }
            if (v >= 100f) {
                v.roundToInt().toString()
            } else {
                String.format(Locale.US, "%.1f", v).removeSuffix(".0")
            }
        }
        HistoryMetric.CO2 -> {
            val v = when (stat) {
                HistoryStat.MEAN -> s.co2Mean.roundToInt()
                HistoryStat.P50 -> s.co2P50
                HistoryStat.P95 -> s.co2P95
                HistoryStat.MAX -> s.co2Max
            }
            if (v >= 1000) {
                String.format(Locale.US, "%.1fk", v / 1000f).replace(".0k", "k")
            } else {
                v.toString()
            }
        }
    }

    companion object {
        fun buildCalendarGridDates(month: YearMonth): List<LocalDate> {
            val firstOfMonth = month.atDay(1)
            val leadDays = firstOfMonth.dayOfWeek.value % 7 // Sun=0 .. Sat=6
            val startDate = firstOfMonth.minusDays(leadDays.toLong())
            val lastOfMonth = month.atEndOfMonth()
            val trailDays = 6 - (lastOfMonth.dayOfWeek.value % 7)
            val endDate = lastOfMonth.plusDays(trailDays.toLong())
            val out = mutableListOf<LocalDate>()
            var cur = startDate
            while (!cur.isAfter(endDate)) {
                out.add(cur)
                cur = cur.plusDays(1L)
            }
            return out
        }
    }
}
