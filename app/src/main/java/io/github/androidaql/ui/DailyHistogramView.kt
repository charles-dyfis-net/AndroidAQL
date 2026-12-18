package io.github.androidaql.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import io.github.androidaql.R
import io.github.androidaql.storage.DailySummaryEngine
import io.github.androidaql.storage.HistogramMetric
import java.util.Locale
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Compact 9-bin distribution histogram for a single local day's PM2.5 or CO₂ readings.
 * Uses staggered 2-row X-axis labels so every bar is labeled legibly and interpolates
 * arbitrary user Warning/Critical threshold lines smoothly within bars.
 */
class DailyHistogramView(context: Context) : View(context) {

    var metric: HistogramMetric = HistogramMetric.PM25
        set(value) {
            field = value
            selectedBinIdx = -1
            invalidate()
        }

    var histVersion: Int = DailySummaryEngine.HIST_VERSION_V1
        set(value) {
            field = value
            selectedBinIdx = -1
            invalidate()
        }

    var slotCounts: IntArray = IntArray(0)
        set(value) {
            field = value
            selectedBinIdx = -1
            invalidate()
        }

    var exactMax: Float = 0f
        set(value) {
            field = value
            invalidate()
        }

    var warnThreshold: Float = 25f
        set(value) {
            field = value
            invalidate()
        }

    var critThreshold: Float = 55f
        set(value) {
            field = value
            invalidate()
        }

    var title: String = ""
        set(value) {
            field = value
            invalidate()
        }

    var unit: String = ""
        set(value) {
            field = value
            invalidate()
        }

    private var selectedBinIdx: Int = -1
    private val density = resources.displayMetrics.density
    private val barRect = RectF()
    private val tooltipRect = RectF()

    private val cardBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#0F172A")
        style = Paint.Style.FILL
    }
    private val cardBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#263449")
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
    }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#1E293B")
        strokeWidth = 1f * density
    }
    private val axisPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#334155")
        strokeWidth = 1f * density
    }
    private val tickPaintUpper = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#64748B")
        strokeWidth = 1f * density
    }
    private val tickPaintLower = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#475569")
        strokeWidth = 1f * density
    }
    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val barSelectedStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#F8FAFC")
        style = Paint.Style.STROKE
        strokeWidth = 1.25f * density
    }
    private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#E2E8F0")
        textSize = 12f * density
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val metaPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#94A3B8")
        textSize = 11.5f * density
        textAlign = Paint.Align.RIGHT
    }
    private val axisTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#94A3B8")
        textSize = 10.5f * density
    }
    private val warnLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FBBF24")
        strokeWidth = 1.6f * density
        pathEffect = DashPathEffect(floatArrayOf(4f * density, 3f * density), 0f)
    }
    private val critLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FB7185")
        strokeWidth = 1.6f * density
        pathEffect = DashPathEffect(floatArrayOf(4f * density, 3f * density), 0f)
    }
    private val thresholdTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 11f * density
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val tooltipBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#1E293B")
        style = Paint.Style.FILL
    }
    private val tooltipBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#475569")
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
    }
    private val tooltipTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#E2E8F0")
        textSize = 11.5f * density
        textAlign = Paint.Align.LEFT
    }

    private var lastPlotLeft = 0f
    private var lastPlotRight = 0f
    private var lastPlotTop = 0f
    private var lastPlotBottom = 0f
    private val touchSlopPx: Float = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private var touchDownX = 0f
    private var touchDownY = 0f
    private var touchDownInPlot = false
    private var touchDragged = false

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val baseHeightDp = if (selectedBinIdx >= 0) 204 else 180
        val desiredH = (baseHeightDp * density).roundToInt()
        val resolvedH = resolveSize(desiredH, heightMeasureSpec)
        setMeasuredDimension(w, resolvedH)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val radius = 8f * density
        val headerH = 20f * density
        val cardTop = headerH + 2f * density

        // Header row above the plot card
        titlePaint.textAlign = Paint.Align.LEFT
        canvas.drawText(title, 2f * density, 14f * density, titlePaint)
        val maxStr = if (metric == HistogramMetric.PM25) {
            String.format(Locale.US, "Max: %.0f %s", exactMax, unit)
        } else {
            String.format(Locale.US, "Max: %.0f %s", exactMax, unit)
        }
        canvas.drawText(maxStr, w - 2f * density, 14f * density, metaPaint)

        // Plot card background
        barRect.set(0f, cardTop, w, h)
        canvas.drawRoundRect(barRect, radius, radius, cardBgPaint)
        canvas.drawRoundRect(barRect, radius, radius, cardBorderPaint)

        val edges = DailySummaryEngine.binEdgesFor(metric, histVersion)
        val labels = DailySummaryEngine.binLabelsFor(metric, histVersion)
        if (edges == null || labels == null || slotCounts.isEmpty()) {
            axisTextPaint.textAlign = Paint.Align.CENTER
            val fallbackMsg = if (edges == null || labels == null) {
                context.getString(R.string.history_hist_unsupported_version, histVersion)
            } else {
                context.getString(R.string.history_no_histogram_data)
            }
            canvas.drawText(fallbackMsg, w / 2f, (cardTop + h) / 2f + 4f * density, axisTextPaint)
            return
        }

        val n = minOf(labels.size, slotCounts.size, edges.size - 1)
        if (n <= 0) return

        // Y-axis gridlines & labels (duration in hours/minutes)
        val maxSlots = max(120, slotCounts.take(n).maxOrNull() ?: 0) // floor 30m
        val maxSec = maxSlots * 15L
        val maxLabel = formatCompactDuration(maxSec)

        val tooltipAreaH = if (selectedBinIdx in 0 until n) 24f * density else 0f
        val plotLeft = max(36f * density, axisTextPaint.measureText(maxLabel) + 10f * density)
        val plotRight = w - 10f * density
        val plotTop = cardTop + 14f * density
        val plotBottom = h - 42f * density - tooltipAreaH
        val plotW = max(10f, plotRight - plotLeft)
        val plotH = max(20f, plotBottom - plotTop)

        lastPlotLeft = plotLeft
        lastPlotRight = plotRight
        lastPlotTop = plotTop
        lastPlotBottom = plotBottom

        canvas.drawLine(plotLeft, plotTop, plotRight, plotTop, gridPaint)
        canvas.drawLine(plotLeft, plotTop + plotH * 0.5f, plotRight, plotTop + plotH * 0.5f, gridPaint)
        canvas.drawLine(plotLeft, plotBottom, plotRight, plotBottom, axisPaint)

        axisTextPaint.textAlign = Paint.Align.RIGHT
        canvas.drawText(maxLabel, plotLeft - 4f * density, plotTop + 8f * density, axisTextPaint)
        canvas.drawText("0", plotLeft - 4f * density, plotBottom, axisTextPaint)

        val slotW = plotW / n.toFloat()
        val barW = max(8f * density, slotW - 5f * density)
        val baseColor = if (metric == HistogramMetric.PM25) {
            Color.parseColor("#C084FC")
        } else {
            Color.parseColor("#38BDF8")
        }

        // Draw bars + staggered 2-row X-axis labels
        for (i in 0 until n) {
            val count = slotCounts[i]
            val ratio = (count.toFloat() / maxSlots.toFloat()).coerceIn(0f, 1f)
            val barH = if (count > 0) max(3f * density, ratio * plotH) else 0f
            val barLeft = plotLeft + i * slotW + (slotW - barW) * 0.5f
            val barTop = plotBottom - barH
            val xCenter = plotLeft + i * slotW + slotW * 0.5f

            if (count > 0) {
                barPaint.color = baseColor
                barPaint.alpha = if (selectedBinIdx == i) 255 else 198
                barRect.set(barLeft, barTop, barLeft + barW, plotBottom)
                canvas.drawRoundRect(barRect, 2.5f * density, 2.5f * density, barPaint)
                if (selectedBinIdx == i) {
                    canvas.drawRoundRect(barRect, 2.5f * density, 2.5f * density, barSelectedStrokePaint)
                }
            } else {
                barPaint.color = baseColor
                barPaint.alpha = 26
                barRect.set(barLeft, plotBottom - 2f * density, barLeft + barW, plotBottom)
                canvas.drawRect(barRect, barPaint)
            }

            val isLowerRow = (i % 2 == 1)
            val tickEndY = if (isLowerRow) plotBottom + 18f * density else plotBottom + 4f * density
            val labelY = if (isLowerRow) plotBottom + 29f * density else plotBottom + 14f * density
            canvas.drawLine(
                xCenter,
                plotBottom,
                xCenter,
                tickEndY,
                if (isLowerRow) tickPaintLower else tickPaintUpper
            )
            val (align, labelX) = when {
                i == 0 -> Paint.Align.CENTER to xCenter
                i == n - 1 -> Paint.Align.RIGHT to minOf(w - 4f * density, xCenter + 10f * density)
                else -> Paint.Align.CENTER to xCenter
            }
            axisTextPaint.textAlign = align
            canvas.drawText(labels[i], labelX, labelY, axisTextPaint)
        }

        // Draw interpolated Warning & Critical threshold vertical lines
        drawThresholdLine(
            canvas = canvas,
            edges = edges,
            value = warnThreshold,
            labelPrefix = "W",
            linePaint = warnLinePaint,
            textColor = Color.parseColor("#FBBF24"),
            labelY = plotTop + 10f * density,
            plotLeft = plotLeft,
            plotRight = plotRight,
            plotTop = plotTop,
            plotBottom = plotBottom,
            slotW = slotW,
            barW = barW,
            binCount = n
        )
        drawThresholdLine(
            canvas = canvas,
            edges = edges,
            value = critThreshold,
            labelPrefix = "C",
            linePaint = critLinePaint,
            textColor = Color.parseColor("#FB7185"),
            labelY = plotTop + 23f * density,
            plotLeft = plotLeft,
            plotRight = plotRight,
            plotTop = plotTop,
            plotBottom = plotBottom,
            slotW = slotW,
            barW = barW,
            binCount = n
        )

        // Selected bar single-duration readout
        if (selectedBinIdx in 0 until n) {
            val sec = slotCounts[selectedBinIdx] * 15L
            val text = "${labels[selectedBinIdx]} $unit: ${formatCompactDuration(sec)}"
            val boxTop = h - tooltipAreaH - 2f * density
            val boxBot = h - 4f * density
            tooltipRect.set(plotLeft, boxTop, plotRight, boxBot)
            canvas.drawRoundRect(tooltipRect, 4f * density, 4f * density, tooltipBgPaint)
            canvas.drawRoundRect(tooltipRect, 4f * density, 4f * density, tooltipBorderPaint)
            canvas.drawText(text, plotLeft + 8f * density, boxBot - 5.5f * density, tooltipTextPaint)
        }
    }

    private fun drawThresholdLine(
        canvas: Canvas,
        edges: FloatArray,
        value: Float,
        labelPrefix: String,
        linePaint: Paint,
        textColor: Int,
        labelY: Float,
        plotLeft: Float,
        plotRight: Float,
        plotTop: Float,
        plotBottom: Float,
        slotW: Float,
        barW: Float,
        binCount: Int
    ) {
        val pos = DailySummaryEngine.computeInterpolatedBinPosition(edges, value)
        val x = if (pos >= binCount.toFloat()) {
            plotRight
        } else {
            val binIdx = pos.toInt().coerceIn(0, binCount - 1)
            val frac = (pos - binIdx).coerceIn(0f, 1f)
            val barStart = plotLeft + binIdx * slotW + (slotW - barW) * 0.5f
            (barStart + frac * barW).coerceIn(plotLeft, plotRight)
        }

        canvas.drawLine(x, plotTop - 2f * density, x, plotBottom, linePaint)
        val label = "$labelPrefix:${value.roundToInt()}"
        val nearRight = x > plotRight - 54f * density
        thresholdTextPaint.color = textColor
        thresholdTextPaint.textAlign = if (nearRight) Paint.Align.RIGHT else Paint.Align.LEFT
        val tx = if (nearRight) x - 4f * density else x + 4f * density
        canvas.drawText(label, tx, labelY, thresholdTextPaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val n = DailySummaryEngine.binLabelsFor(metric, histVersion)?.size ?: 0
        if (n <= 0 || slotCounts.isEmpty()) return super.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val inPlot = event.x in lastPlotLeft..lastPlotRight &&
                    event.y in lastPlotTop..(lastPlotBottom + 30f * density)
                if (inPlot) {
                    touchDownX = event.x
                    touchDownY = event.y
                    touchDownInPlot = true
                    touchDragged = false
                    return true
                }
                touchDownInPlot = false
                touchDragged = false
                return super.onTouchEvent(event)
            }
            MotionEvent.ACTION_MOVE -> {
                if (touchDownInPlot && !touchDragged) {
                    if (hypot(event.x - touchDownX, event.y - touchDownY) > touchSlopPx) {
                        touchDragged = true
                    }
                }
                return touchDownInPlot && !touchDragged
            }
            MotionEvent.ACTION_CANCEL -> {
                touchDownInPlot = false
                touchDragged = false
                return false
            }
            MotionEvent.ACTION_UP -> {
                val wasValidTap = touchDownInPlot &&
                    !touchDragged &&
                    event.x in lastPlotLeft..lastPlotRight &&
                    event.y in lastPlotTop..(lastPlotBottom + 30f * density)
                touchDownInPlot = false
                touchDragged = false
                if (wasValidTap) {
                    val plotW = max(1f, lastPlotRight - lastPlotLeft)
                    val idx = (((event.x - lastPlotLeft) / plotW) * n).toInt().coerceIn(0, n - 1)
                    val wasNone = selectedBinIdx < 0
                    selectedBinIdx = if (selectedBinIdx == idx) -1 else idx
                    val isNowNone = selectedBinIdx < 0
                    if (wasNone != isNowNone) requestLayout()
                    invalidate()
                    performClick()
                    return true
                }
                return false
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        return super.performClick()
    }

    companion object {
        fun formatCompactDuration(durationSec: Long): String {
            if (durationSec <= 0L) return "0m"
            val totalMins = ((durationSec + 30L) / 60L).coerceAtLeast(1L)
            val h = totalMins / 60L
            val m = totalMins % 60L
            return when {
                h == 0L -> "${m}m"
                m == 0L -> "${h}h"
                else -> "${h}h ${m}m"
            }
        }
    }
}
