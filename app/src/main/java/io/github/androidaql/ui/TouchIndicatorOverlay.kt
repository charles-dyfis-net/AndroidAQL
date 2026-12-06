package io.github.androidaql.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import java.lang.reflect.Proxy

/**
 * Non-intercepting window overlay that renders visible touch circles and tap ripples
 * for automated demo/tutorial screen recordings when enabled via debug-build `DEV_COMMAND`.
 */
class TouchIndicatorOverlay(context: Context) : View(context) {

    private val density = resources.displayMetrics.density

    private val activeFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#6638BDF8")
        style = Paint.Style.FILL
    }
    private val activeStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#EEFFFFFF")
        style = Paint.Style.STROKE
        strokeWidth = 2.5f * density
    }
    private val rippleFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val rippleStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.5f * density
    }

    private var pointerDown = false
    private var touchX = 0f
    private var touchY = 0f

    private var rippleStartMs = 0L
    private var rippleX = 0f
    private var rippleY = 0f

    init {
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        elevation = 1000f
    }

    fun handleTouchEvent(ev: MotionEvent) {
        if (!isEnabled) return
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_MOVE -> {
                pointerDown = true
                touchX = ev.x
                touchY = ev.y
                invalidate()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                pointerDown = false
                rippleX = ev.x
                rippleY = ev.y
                rippleStartMs = SystemClock.uptimeMillis()
                postInvalidateOnAnimation()
            }
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!isEnabled) return

        if (pointerDown) {
            canvas.drawCircle(touchX, touchY, 18f * density, activeFillPaint)
            canvas.drawCircle(touchX, touchY, 20f * density, activeStrokePaint)
        }

        if (rippleStartMs > 0L) {
            val elapsed = SystemClock.uptimeMillis() - rippleStartMs
            if (elapsed in 0L..RIPPLE_DURATION_MS) {
                val frac = elapsed.toFloat() / RIPPLE_DURATION_MS.toFloat()
                val radius = (20f + 20f * frac) * density
                val alphaScale = (1f - frac).coerceIn(0f, 1f)
                rippleFillPaint.color = Color.argb((0x55 * alphaScale).toInt(), 56, 189, 248)
                rippleStrokePaint.color = Color.argb((0xEE * alphaScale).toInt(), 255, 255, 255)
                canvas.drawCircle(rippleX, rippleY, radius, rippleFillPaint)
                canvas.drawCircle(rippleX, rippleY, radius, rippleStrokePaint)
                postInvalidateOnAnimation()
            } else {
                rippleStartMs = 0L
            }
        }
    }

    companion object {
        private const val RIPPLE_DURATION_MS = 360L
        private const val OVERLAY_TAG = "airslice_touch_indicator_overlay"
        private const val CALLBACK_TAG_KEY = 0x5A3F1102

        @Volatile
        var isEnabled: Boolean = false

        fun installOnWindow(window: Window?) {
            if (window == null) return
            val decor = window.decorView as? ViewGroup ?: return
            var overlay = decor.findViewWithTag<TouchIndicatorOverlay>(OVERLAY_TAG)
            if (overlay == null) {
                overlay = TouchIndicatorOverlay(decor.context).apply {
                    tag = OVERLAY_TAG
                }
                decor.addView(
                    overlay,
                    ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                )
            } else {
                overlay.bringToFront()
            }

            if (decor.getTag(CALLBACK_TAG_KEY) == true) return
            val baseCallback = window.callback ?: return
            val wrapped = Proxy.newProxyInstance(
                Window.Callback::class.java.classLoader,
                arrayOf(Window.Callback::class.java)
            ) { _, method, args ->
                if (method.name == "dispatchTouchEvent" && args != null && args.isNotEmpty()) {
                    val ev = args[0] as? MotionEvent
                    if (ev != null) {
                        overlay.handleTouchEvent(ev)
                    }
                }
                try {
                    if (args == null) method.invoke(baseCallback) else method.invoke(baseCallback, *args)
                } catch (ite: java.lang.reflect.InvocationTargetException) {
                    throw ite.targetException ?: ite
                }
            } as Window.Callback
            window.callback = wrapped
            decor.setTag(CALLBACK_TAG_KEY, true)
        }
    }
}
