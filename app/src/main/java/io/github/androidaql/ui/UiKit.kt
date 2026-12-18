package io.github.androidaql.ui

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.util.TypedValue
import android.view.View
import android.view.Window
import androidx.annotation.ColorInt
import io.github.androidaql.service.AqlCollectorService
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal interface TabController {
    fun getOrCreateView(): View
    fun isViewCreated(): Boolean
    fun onTabSelected(service: AqlCollectorService?)
    fun saveState(outState: Bundle) {}
    fun restoreState(savedInstanceState: Bundle) {}
}

internal object UiColors {
    @ColorInt const val BAR_BG = 0xFF0F172A.toInt()
    @ColorInt const val SCREEN_BG = 0xFF0B1120.toInt()
    @ColorInt const val CARD_BG = 0xFF1E293B.toInt()
    @ColorInt const val CARD_STALE_BG = 0xFF172033.toInt()
    @ColorInt const val CARD_BORDER = 0xFF334155.toInt()
    @ColorInt const val SUBCARD_BORDER = 0xFF263449.toInt()
    @ColorInt const val RAW_LOG_BG = 0xFF090D16.toInt()
    @ColorInt const val ACCENT = 0xFF0284C7.toInt()
    @ColorInt const val ACCENT_DARK = 0xFF0369A1.toInt()
    @ColorInt const val ACCENT_TEXT = 0xFF38BDF8.toInt()
    @ColorInt const val ACCENT_LIGHT = 0xFF7DD3FC.toInt()
    @ColorInt const val ACCENT_PALE = 0xFFF0F9FF.toInt()
    @ColorInt const val TEXT_PRIMARY = 0xFFF8FAFC.toInt()
    @ColorInt const val TEXT_LIGHT = 0xFFE2E8F0.toInt()
    @ColorInt const val TEXT_BODY = 0xFFCBD5E1.toInt()
    @ColorInt const val TEXT_SECONDARY = 0xFF94A3B8.toInt()
    @ColorInt const val TEXT_MUTED = 0xFF64748B.toInt()
    @ColorInt const val BORDER_MUTED = 0xFF475569.toInt()
    @ColorInt const val GOOD = 0xFF34D399.toInt()
    @ColorInt const val GOOD_DARK = 0xFF059669.toInt()
    @ColorInt const val GOOD_DOT = 0xFF10B981.toInt()
    @ColorInt const val WARN = 0xFFFBBF24.toInt()
    @ColorInt const val WARN_AMBER = 0xFFF59E0B.toInt()
    @ColorInt const val WARN_DARK = 0xFFD97706.toInt()
    @ColorInt const val WARN_SOFT = 0xFFFDE68A.toInt()
    @ColorInt const val WARN_LIGHT = 0xFFFCD34D.toInt()
    @ColorInt const val ORANGE = 0xFFF97316.toInt()
    @ColorInt const val TEMP_ORANGE = 0xFFFB923C.toInt()
    @ColorInt const val DANGER = 0xFFF87171.toInt()
    @ColorInt const val DANGER_RED = 0xFFEF4444.toInt()
    @ColorInt const val DANGER_ROSE = 0xFFF43F5E.toInt()
    @ColorInt const val DANGER_SOFT = 0xFFFB7185.toInt()
    @ColorInt const val DANGER_PALE = 0xFFFCA5A5.toInt()
    @ColorInt const val PM25_PURPLE = 0xFFA78BFA.toInt()
    @ColorInt const val PM10_PURPLE = 0xFFC084FC.toInt()
    @ColorInt const val TEAL = 0xFF14B8A6.toInt()
    @ColorInt const val TEAL_LIGHT = 0xFF2DD4BF.toInt()
    @ColorInt const val TEAL_BRIGHT = 0xFF5EEAD4.toInt()
    @ColorInt const val TEAL_PALE = 0xFFCCFBF1.toInt()
    @ColorInt const val MINT = 0xFFA7F3D0.toInt()
    @ColorInt const val WHITE = Color.WHITE
}

internal fun Context.dp(value: Int): Int =
    TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP,
        value.toFloat(),
        resources.displayMetrics
    ).toInt()

internal fun roundedRect(
    @ColorInt fillColor: Int,
    cornerRadiusPx: Int,
    @ColorInt strokeColor: Int = 0,
    strokeWidthPx: Int = 0
): GradientDrawable =
    GradientDrawable().apply {
        setColor(fillColor)
        cornerRadius = cornerRadiusPx.toFloat()
        if (strokeColor != 0 && strokeWidthPx > 0) {
            setStroke(strokeWidthPx, strokeColor)
        }
    }

internal fun installTouchOverlayIfEnabled(window: Window?) {
    if (TouchIndicatorOverlay.isEnabled) {
        TouchIndicatorOverlay.installOnWindow(window)
    }
}

internal class UiTimeFormatters(
    zoneId: ZoneId = ZoneId.systemDefault(),
    locale: Locale = Locale.getDefault()
) {
    val shortTime: DateTimeFormatter =
        DateTimeFormatter.ofPattern("h:mm a", Locale.US).withZone(zoneId)
    val exactTime: DateTimeFormatter =
        DateTimeFormatter.ofPattern("h:mm:ss a", Locale.US).withZone(zoneId)
    val dateShortTime: DateTimeFormatter =
        DateTimeFormatter.ofPattern("MMM d, h:mm a", Locale.US).withZone(zoneId)
    val monthFull: DateTimeFormatter =
        DateTimeFormatter.ofPattern("MMMM yyyy", locale)
    val monthCompact: DateTimeFormatter =
        DateTimeFormatter.ofPattern("MMM yyyy", locale)
    val fullDate: DateTimeFormatter =
        DateTimeFormatter.ofPattern("MMM d, yyyy", locale)
    val shortDay: DateTimeFormatter =
        DateTimeFormatter.ofPattern("MMM d", locale)
}

internal class DialogRegistry {
    private val activeDialogs = mutableListOf<Dialog>()

    fun <T : Dialog> track(dialog: T, onDismiss: (() -> Unit)? = null): T {
        activeDialogs.add(dialog)
        dialog.setOnDismissListener {
            activeDialogs.remove(dialog)
            onDismiss?.invoke()
        }
        return dialog
    }

    fun dismissAll() {
        val snapshot = activeDialogs.toList()
        activeDialogs.clear()
        for (dialog in snapshot) {
            runCatching { dialog.dismiss() }
        }
    }
}
