package com.nayrdev.exynosdisplay

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.os.Build
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.TextView

/**
 * Floating "✕ Fechar" button rendered directly on the secondary AOSP Desktop display
 * whenever the stuck freeform RecentsActivity (3 vertical bars) popup is open.
 *
 * Allows closing RecentsActivity cleanly with ANY pointer device — including Bluetooth
 * mice or USB hub mice connected directly to the phone (which bypass PC AOA input injection).
 * Strictly hidden whenever RecentsActivity is not visible (zero draw / zero CPU overhead).
 */
class DesktopRecentsCloseOverlay(
    private val context: Context,
    private val onDismissClicked: () -> Unit
) {
    companion object {
        private const val TAG = "DesktopRecentsClose"
    }

    private var windowManager: WindowManager? = null
    private var buttonView: View? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var attachedDisplayId: Int = -1
    private var lastX: Int = Int.MIN_VALUE
    private var lastY: Int = Int.MIN_VALUE

    val isShowing: Boolean
        get() = buttonView != null

    fun show(displayId: Int, left: Int, top: Int, right: Int, bottom: Int) {
        if (displayId <= 0) return
        if (!Settings.canDrawOverlays(context)) return

        val dm = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager ?: return
        val display = dm.getDisplay(displayId) ?: run {
            hide()
            return
        }

        // Convert visual padding/position relative to RecentsActivity bounds on the desktop display
        val density = try {
            val metrics = android.util.DisplayMetrics()
            @Suppress("DEPRECATION")
            display.getRealMetrics(metrics)
            metrics.density.coerceAtLeast(1.0f)
        } catch (_: Throwable) {
            1.25f
        }
        val approxBtnW = (118 * density).toInt()
        val marginX = (20 * density).toInt()
        val marginY = (14 * density).toInt()

        val displayW = try { display.mode.physicalWidth } catch (_: Throwable) { 1920 }
        val displayH = try { display.mode.physicalHeight } catch (_: Throwable) { 1080 }

        val isFullscreen = (left <= 0 && top <= 0 && right >= displayW && bottom >= displayH)
        val targetX = if (isFullscreen) {
            (displayW - approxBtnW - (24 * density).toInt()).coerceAtLeast(16)
        } else {
            (right - approxBtnW - marginX).coerceIn(16, (displayW - approxBtnW - 16).coerceAtLeast(16))
        }
        val targetY = if (isFullscreen) {
            (24 * density).toInt().coerceAtLeast(16)
        } else {
            (top + marginY).coerceIn(16, (displayH - 96).coerceAtLeast(16))
        }

        if (buttonView != null && attachedDisplayId == displayId) {
            val lp = layoutParams
            if (lp != null && (targetX != lastX || targetY != lastY)) {
                lp.x = targetX
                lp.y = targetY
                lastX = targetX
                lastY = targetY
                try {
                    windowManager?.updateViewLayout(buttonView, lp)
                } catch (_: Throwable) {
                }
            }
            return
        }

        hide()

        try {
            val displayCtx = context.createDisplayContext(display)
            val winCtx = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                try {
                    displayCtx.createWindowContext(
                        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                        null
                    )
                } catch (_: Throwable) {
                    displayCtx
                }
            } else {
                displayCtx
            }

            val wm = winCtx.getSystemService(WindowManager::class.java) ?: return
            val btn = TextView(winCtx).apply {
                text = "✕  Fechar"
                textSize = 14f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                setPadding(
                    (18 * density).toInt(),
                    (10 * density).toInt(),
                    (18 * density).toInt(),
                    (10 * density).toInt()
                )
                background = GradientDrawable().apply {
                    setColor(Color.argb(235, 220, 38, 38))
                    cornerRadius = 24f * density
                    setStroke((1.5f * density).toInt().coerceAtLeast(1), Color.argb(220, 254, 202, 202))
                }
                elevation = 8f * density
                isClickable = true
                setOnClickListener {
                    hide()
                    onDismissClicked()
                }
            }

            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = targetX
                y = targetY
                title = "ExynosRecentsClose"
            }

            wm.addView(btn, lp)
            windowManager = wm
            buttonView = btn
            layoutParams = lp
            attachedDisplayId = displayId
            lastX = targetX
            lastY = targetY
            Log.i(TAG, "Displayed '✕ Fechar' button on AOSP Desktop #$displayId at ($targetX, $targetY)")
        } catch (t: Throwable) {
            Log.w(TAG, "Unable to attach desktop close button on display #$displayId: ${t.message}")
            hide()
        }
    }

    fun hide() {
        val v = buttonView
        val wm = windowManager
        buttonView = null
        windowManager = null
        layoutParams = null
        attachedDisplayId = -1
        lastX = Int.MIN_VALUE
        lastY = Int.MIN_VALUE
        if (v != null && wm != null) {
            try {
                wm.removeViewImmediate(v)
            } catch (_: Throwable) {
                try {
                    wm.removeView(v)
                } catch (_: Throwable) {
                }
            }
        }
    }
}
