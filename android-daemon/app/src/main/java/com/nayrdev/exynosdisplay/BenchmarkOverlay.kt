package com.nayrdev.exynosdisplay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.Choreographer
import android.view.Gravity
import android.view.View
import android.view.WindowManager

/**
 * Built-in Glass-to-Glass Latency Benchmark Overlay.
 *
 * Renders a high-contrast millisecond/microsecond counter, frame cadence bar (120Hz check),
 * and a 16-bit binary barcode encoding (elapsedRealtimeMs & 0xFFFF) in the top corner so a
 * 240fps slow-motion camera can measure exact glass-to-glass latency between the phone screen
 * and the ThinkPad / HDMI TV side by side.
 */
class BenchmarkOverlay(private val context: Context) {
    companion object {
        private const val TAG = "BenchOverlay"
    }

    private val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private var overlayView: LatencyHudView? = null

    val isShowing: Boolean
        get() = overlayView != null

    fun setVisible(visible: Boolean): Boolean {
        if (visible == isShowing) return isShowing
        if (visible) show() else hide()
        return isShowing
    }

    fun toggle(): Boolean = setVisible(!isShowing)

    private fun show() {
        if (!Settings.canDrawOverlays(context)) {
            Log.w(TAG, "SYSTEM_ALERT_WINDOW permission not granted — grant 'Appear on top' for global benchmark overlay")
            return
        }
        val view = LatencyHudView(context)
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 24
            y = 96
        }

        try {
            wm.addView(view, params)
            overlayView = view
            view.startTick()
            Log.i(TAG, "Glass-to-glass latency benchmark overlay ENABLED")
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to attach benchmark overlay", t)
        }
    }

    fun hide() {
        overlayView?.let { v ->
            v.stopTick()
            try {
                wm.removeViewImmediate(v)
            } catch (_: Throwable) {
            }
        }
        overlayView = null
    }

    private class LatencyHudView(ctx: Context) : View(ctx), Choreographer.FrameCallback {
        private var active = false
        private var frameCount = 0L

        private val bgPaint = Paint().apply {
            color = Color.argb(235, 0, 0, 0)
            style = Paint.Style.FILL
        }
        private val borderPaint = Paint().apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = 4f
        }
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 42f
            typeface = Typeface.MONOSPACE
            isFakeBoldText = true
        }
        private val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.CYAN
            textSize = 26f
            typeface = Typeface.MONOSPACE
        }
        private val bitOnPaint = Paint().apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }
        private val bitOffPaint = Paint().apply {
            color = Color.rgb(35, 35, 35)
            style = Paint.Style.FILL
        }
        private val pulsePaint = Paint().apply {
            color = Color.YELLOW
            style = Paint.Style.FILL
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            setMeasuredDimension(460, 175)
        }

        fun startTick() {
            if (!active) {
                active = true
                Choreographer.getInstance().postFrameCallback(this)
            }
        }

        fun stopTick() {
            active = false
            Choreographer.getInstance().removeFrameCallback(this)
        }

        override fun doFrame(frameTimeNanos: Long) {
            if (!active) return
            frameCount++
            invalidate()
            Choreographer.getInstance().postFrameCallback(this)
        }

        override fun onDraw(canvas: Canvas) {
            val nowNs = SystemClock.elapsedRealtimeNanos()
            val ms = nowNs / 1_000_000L
            val subUs = (nowNs / 1_000L) % 1_000L

            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), bgPaint)
            canvas.drawRect(2f, 2f, width - 2f, height - 2f, borderPaint)

            // High-contrast ms.us monotonic timestamp
            val tsText = String.format("%07d.%03d ms", ms % 10_000_000L, subUs)
            canvas.drawText(tsText, 18f, 52f, textPaint)

            val subText = String.format("FRM #%06d  (16-bit ms barcode)", frameCount % 1_000_000L)
            canvas.drawText(subText, 18f, 88f, subPaint)

            // 16-bit binary barcode encoding (ms & 0xFFFF) for frame-exact camera diff
            val bits = (ms and 0xFFFFL).toInt()
            val cellW = 24f
            val startX = 18f
            val barY = 104f
            val barH = 32f
            for (i in 0 until 16) {
                val bitOn = ((bits shr (15 - i)) and 1) != 0
                val left = startX + i * (cellW + 2f)
                canvas.drawRect(left, barY, left + cellW, barY + barH, if (bitOn) bitOnPaint else bitOffPaint)
            }

            // 8-phase moving cadence indicator (detects any dropped 120Hz frame immediately)
            val phase = (frameCount % 8L).toInt()
            val pW = (width - 36f) / 8f
            val px = 18f + phase * pW
            canvas.drawRect(px, 146f, px + pW - 4f, 162f, pulsePaint)
        }
    }
}
