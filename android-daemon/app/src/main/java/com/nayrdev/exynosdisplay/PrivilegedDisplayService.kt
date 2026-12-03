package com.nayrdev.exynosdisplay

import android.content.Context
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.view.InputDevice
import android.view.InputEvent
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import org.lsposed.hiddenapibypass.HiddenApiBypass
import java.lang.reflect.Method
import kotlin.math.roundToInt
import kotlin.system.exitProcess

/**
 * Shizuku UserService running under UID 2000 (shell) privileges.
 *
 * Responsibilities:
 *   1. Read native Display 0 dimensions/rotation/Hz WITHOUT changing phone resolution.
 *   2. Mirror Display 0 directly onto the MediaCodec input Surface (zero-copy, zero prompt)
 *      using Android 14/15/16 DisplayManager.createVirtualDisplay(name, w, h, displayIdToMirror, surface)
 *      with SurfaceControl fallback.
 *   3. Inject mouse/touch/keyboard HID events into Display 0 via InputManagerGlobal/InputManager.
 */
class PrivilegedDisplayService : IPrivilegedDisplayService.Stub {
    companion object {
        private const val TAG = "PrivDisplaySvc"
        private const val INJECT_INPUT_EVENT_MODE_ASYNC = 0

        const val DISPLAY_MODE_NATIVE = 0
        const val DISPLAY_MODE_16X9 = 1
        const val DISPLAY_MODE_CUSTOM_DESKTOP = 2
        const val DESKTOP_TABLET_DPI = 260 // 1080x1920 @ 260dpi -> 665x1181dp (sw600dp+ Tablet UI)
    }

    private val appContext: Context?
    private val lock = Any()

    private var activeVirtualDisplay: VirtualDisplay? = null
    private var activeSurfaceControlToken: IBinder? = null

    private var inputManagerObj: Any? = null
    private var injectInputMethod: Method? = null
    private var setDisplayIdMethod: Method? = null
    private var mouseDownTimeMs: Long = 0L

    @Volatile
    private var activeDisplayMode: Int = DISPLAY_MODE_NATIVE
    private var savedFreeformSetting: String? = null
    private var savedResizableSetting: String? = null
    private var savedNonResizableSetting: String? = null
    private var savedAccelRotation: String? = null
    private var savedSeHomePortraitOnly: String? = null
    private var savedMultiWindowMenu: String? = null

    constructor() {
        appContext = null
        initHiddenApis()
    }

    constructor(context: Context) {
        appContext = context
        initHiddenApis()
    }

    private fun initHiddenApis() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                HiddenApiBypass.addHiddenApiExemptions("")
            }
        } catch (t: Throwable) {
            Log.w(TAG, "HiddenApiBypass warning: ${t.message}")
        }
        resolveInputManager()
        Runtime.getRuntime().addShutdownHook(Thread {
            if (activeDisplayMode != DISPLAY_MODE_NATIVE) {
                restoreNativeDisplay()
            }
        })
    }

    private fun resolveInputManager() {
        try {
            // Android 14/15/16 (One UI 6.1 / 7 / 8): InputManagerGlobal.getInstance()
            val imClass = try {
                Class.forName("android.hardware.input.InputManagerGlobal")
            } catch (_: ClassNotFoundException) {
                Class.forName("android.hardware.input.InputManager")
            }
            val getInstance = imClass.getMethod("getInstance")
            inputManagerObj = getInstance.invoke(null)
            injectInputMethod = imClass.getMethod(
                "injectInputEvent",
                InputEvent::class.java,
                Int::class.javaPrimitiveType
            )
            setDisplayIdMethod = try {
                InputEvent::class.java.getMethod("setDisplayId", Int::class.javaPrimitiveType)
            } catch (_: Throwable) {
                null
            }
            Log.i(TAG, "Input injector ready via ${imClass.simpleName}")
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to resolve InputManager for HID injection", t)
        }
    }

    override fun getNativeDisplayInfo(): DisplayMetricsInfo {
        // Primary: DisplayManagerGlobal.getInstance().getDisplayInfo(Display.DEFAULT_DISPLAY)
        try {
            val dmgClass = Class.forName("android.hardware.display.DisplayManagerGlobal")
            val dmg = dmgClass.getMethod("getInstance").invoke(null)
            val displayInfo = dmgClass.getMethod("getDisplayInfo", Int::class.javaPrimitiveType)
                .invoke(dmg, Display.DEFAULT_DISPLAY)

            if (displayInfo != null) {
                val cls = displayInfo.javaClass
                val w = cls.getField("logicalWidth").getInt(displayInfo)
                val h = cls.getField("logicalHeight").getInt(displayInfo)
                val rot = cls.getField("rotation").getInt(displayInfo)
                val dpi = cls.getField("logicalDensityDpi").getInt(displayInfo)

                var refreshHz = 60
                try {
                    val getMode = cls.getMethod("getMode")
                    val mode = getMode.invoke(displayInfo)
                    if (mode != null) {
                        val rate = mode.javaClass.getMethod("getRefreshRate").invoke(mode) as Float
                        refreshHz = rate.roundToInt().coerceIn(30, 240)
                    }
                } catch (_: Throwable) {
                    try {
                        val rate = cls.getMethod("getRefreshRate").invoke(displayInfo) as Float
                        refreshHz = rate.roundToInt().coerceIn(30, 240)
                    } catch (_: Throwable) {
                    }
                }

                if (w > 0 && h > 0) {
                    return DisplayMetricsInfo(w, h, refreshHz, rot, dpi)
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "DisplayManagerGlobal.getDisplayInfo failed, trying Context fallback", t)
        }

        // Secondary fallback via Context DisplayManager
        try {
            val dm = appContext?.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
            val disp = dm?.getDisplay(Display.DEFAULT_DISPLAY)
            if (disp != null) {
                val mode = disp.mode
                val rot = disp.rotation
                val swapped = (rot == Surface.ROTATION_90 || rot == Surface.ROTATION_270)
                val w = if (swapped) mode.physicalHeight else mode.physicalWidth
                val h = if (swapped) mode.physicalWidth else mode.physicalHeight
                return DisplayMetricsInfo(
                    width = w,
                    height = h,
                    refreshRate = mode.refreshRate.roundToInt().coerceIn(30, 240),
                    rotation = rot,
                    densityDpi = 420
                )
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Context DisplayManager fallback failed", t)
        }

        // Safe Galaxy A55 default fallback (1080x2340 @ 120Hz)
        return DisplayMetricsInfo(1080, 2340, 120, Surface.ROTATION_0, 450)
    }

    override fun startMirroring(encoderSurface: Surface, width: Int, height: Int): Int {
        synchronized(lock) {
            stopMirroringLocked()

            // Strategy 1 (Android 14 / 15 / 16 — One UI 6.1 / 7 / 8):
            // Static hidden API DisplayManager.createVirtualDisplay(String, int, int, int, Surface)
            // Mirrors Display.DEFAULT_DISPLAY directly as shell (uid=2000) without MediaProjection
            // and without touching phone resolution or desktop-mode flags.
            try {
                val createMethod = DisplayManager::class.java.getMethod(
                    "createVirtualDisplay",
                    String::class.java,
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                    Surface::class.java
                )
                val vd = createMethod.invoke(
                    null,
                    "exynos-xclipse-mirror",
                    width,
                    height,
                    Display.DEFAULT_DISPLAY,
                    encoderSurface
                ) as? VirtualDisplay

                if (vd != null) {
                    activeVirtualDisplay = vd
                    Log.i(TAG, "Started zero-copy DisplayManager mirror (${width}x${height} -> Display 0)")
                    return 0
                }
            } catch (t: Throwable) {
                Log.w(TAG, "DisplayManager.createVirtualDisplay mirror failed, trying SurfaceControl fallback", t)
            }

            // Strategy 2 (Fallback for Android 14 / custom vendor builds): SurfaceControl API
            return try {
                val scClass = Class.forName("android.view.SurfaceControl")
                val createDisplay = scClass.getMethod(
                    "createDisplay",
                    String::class.java,
                    Boolean::class.javaPrimitiveType
                )
                val token = createDisplay.invoke(null, "exynos-xclipse-mirror", false) as IBinder

                val openTx = scClass.getMethod("openTransaction")
                val closeTx = scClass.getMethod("closeTransaction")
                val setSurface = scClass.getMethod("setDisplaySurface", IBinder::class.java, Surface::class.java)
                val setProj = scClass.getMethod(
                    "setDisplayProjection",
                    IBinder::class.java,
                    Int::class.javaPrimitiveType,
                    Rect::class.java,
                    Rect::class.java
                )
                val setLayerStack = scClass.getMethod(
                    "setDisplayLayerStack",
                    IBinder::class.java,
                    Int::class.javaPrimitiveType
                )

                val rect = Rect(0, 0, width, height)
                openTx.invoke(null)
                try {
                    setSurface.invoke(null, token, encoderSurface)
                    setProj.invoke(null, token, 0, rect, rect)
                    setLayerStack.invoke(null, token, 0)
                } finally {
                    closeTx.invoke(null)
                }

                activeSurfaceControlToken = token
                Log.i(TAG, "Started zero-copy SurfaceControl mirror (${width}x${height})")
                0
            } catch (t: Throwable) {
                Log.e(TAG, "All mirroring strategies failed", t)
                -1
            }
        }
    }

    override fun stopMirroring() {
        synchronized(lock) {
            stopMirroringLocked()
        }
    }

    private fun stopMirroringLocked() {
        activeVirtualDisplay?.let { vd ->
            try {
                vd.release()
            } catch (t: Throwable) {
                Log.w(TAG, "VirtualDisplay.release warning: ${t.message}")
            }
            activeVirtualDisplay = null
        }

        activeSurfaceControlToken?.let { token ->
            try {
                val scClass = Class.forName("android.view.SurfaceControl")
                scClass.getMethod("destroyDisplay", IBinder::class.java).invoke(null, token)
            } catch (t: Throwable) {
                Log.w(TAG, "SurfaceControl.destroyDisplay warning: ${t.message}")
            }
            activeSurfaceControlToken = null
        }
    }

    override fun injectMouseEvent(
        action: Int,
        buttons: Int,
        flags: Int,
        normX: Int,
        normY: Int,
        vscroll: Int,
        hscroll: Int,
        displayWidth: Int,
        displayHeight: Int
    ) {
        val im = inputManagerObj ?: return
        val inject = injectInputMethod ?: return

        val now = SystemClock.uptimeMillis()
        val px = (normX.coerceIn(0, 65535) / 65535.0f) * displayWidth.coerceAtLeast(1)
        val py = (normY.coerceIn(0, 65535) / 65535.0f) * displayHeight.coerceAtLeast(1)

        val asTouch = (flags and Protocol.MOUSE_FLAG_TOUCH) != 0
        val source = if (asTouch) InputDevice.SOURCE_TOUCHSCREEN else InputDevice.SOURCE_MOUSE
        val toolType = if (asTouch) MotionEvent.TOOL_TYPE_FINGER else MotionEvent.TOOL_TYPE_MOUSE

        val buttonState = buildAndroidButtonState(buttons)
        val motionAction = when (action) {
            Protocol.MOUSE_DOWN -> {
                mouseDownTimeMs = now
                MotionEvent.ACTION_DOWN
            }
            Protocol.MOUSE_UP -> MotionEvent.ACTION_UP
            Protocol.MOUSE_MOVE -> MotionEvent.ACTION_MOVE
            Protocol.MOUSE_SCROLL -> MotionEvent.ACTION_SCROLL
            Protocol.MOUSE_HOVER -> MotionEvent.ACTION_HOVER_MOVE
            else -> return
        }

        if (asTouch && (motionAction == MotionEvent.ACTION_HOVER_MOVE || motionAction == MotionEvent.ACTION_SCROLL)) {
            return
        }

        val props = arrayOf(
            MotionEvent.PointerProperties().apply {
                id = 0
                this.toolType = toolType
            }
        )
        val coords = arrayOf(
            MotionEvent.PointerCoords().apply {
                x = px
                y = py
                pressure = if (motionAction == MotionEvent.ACTION_DOWN || motionAction == MotionEvent.ACTION_MOVE) 1.0f else 0.0f
                size = 1.0f
                if (motionAction == MotionEvent.ACTION_SCROLL) {
                    setAxisValue(MotionEvent.AXIS_VSCROLL, vscroll / 120.0f)
                    setAxisValue(MotionEvent.AXIS_HSCROLL, hscroll / 120.0f)
                }
            }
        )

        val downTime = if (motionAction == MotionEvent.ACTION_HOVER_MOVE ||
            motionAction == MotionEvent.ACTION_SCROLL ||
            mouseDownTimeMs == 0L
        ) now else mouseDownTimeMs

        val ev = MotionEvent.obtain(
            downTime,
            now,
            motionAction,
            1,
            props,
            coords,
            0,
            if (asTouch) 0 else buttonState,
            1.0f,
            1.0f,
            0,
            0,
            source,
            0
        )

        try {
            setDisplayIdMethod?.invoke(ev, Display.DEFAULT_DISPLAY)
            inject.invoke(im, ev, INJECT_INPUT_EVENT_MODE_ASYNC)
        } catch (t: Throwable) {
            Log.w(TAG, "injectMouseEvent error: ${t.message}")
        } finally {
            ev.recycle()
        }
    }

    override fun injectKeyEvent(action: Int, repeat: Int, androidKeyCode: Int, metaState: Int) {
        val im = inputManagerObj ?: return
        val inject = injectInputMethod ?: return

        val now = SystemClock.uptimeMillis()
        val keyAction = if (action == Protocol.KEY_DOWN) KeyEvent.ACTION_DOWN else KeyEvent.ACTION_UP
        val ev = KeyEvent(
            now,
            now,
            keyAction,
            androidKeyCode,
            repeat,
            metaState,
            KeyCharacterMap.VIRTUAL_KEYBOARD,
            0,
            0,
            InputDevice.SOURCE_KEYBOARD
        )

        try {
            setDisplayIdMethod?.invoke(ev, Display.DEFAULT_DISPLAY)
            inject.invoke(im, ev, INJECT_INPUT_EVENT_MODE_ASYNC)
        } catch (t: Throwable) {
            Log.w(TAG, "injectKeyEvent error: ${t.message}")
        }
    }

    private fun buildAndroidButtonState(mask: Int): Int {
        var st = 0
        if ((mask and Protocol.MOUSE_BTN_LEFT) != 0) st = st or MotionEvent.BUTTON_PRIMARY
        if ((mask and Protocol.MOUSE_BTN_RIGHT) != 0) st = st or MotionEvent.BUTTON_SECONDARY
        if ((mask and Protocol.MOUSE_BTN_MIDDLE) != 0) st = st or MotionEvent.BUTTON_TERTIARY
        if ((mask and Protocol.MOUSE_BTN_BACK) != 0) st = st or MotionEvent.BUTTON_BACK
        if ((mask and Protocol.MOUSE_BTN_FORWARD) != 0) st = st or MotionEvent.BUTTON_FORWARD
        return st
    }

    override fun setDisplayMode(mode: Int): Int {
        synchronized(lock) {
            if (mode == DISPLAY_MODE_NATIVE) {
                restoreNativeDisplayLocked(force = true)
                return 0
            }

            val isDesktop = (mode == DISPLAY_MODE_CUSTOM_DESKTOP)

            // 1. Save original desktop/rotation settings once before modifying
            if (activeDisplayMode != DISPLAY_MODE_CUSTOM_DESKTOP && isDesktop) {
                savedFreeformSetting = readSetting("global", "enable_freeform_support")
                savedResizableSetting = readSetting("global", "force_resizable_activities")
                savedNonResizableSetting = readSetting("global", "enable_non_resizable_multi_window")
                savedAccelRotation = readSetting("system", "accelerometer_rotation")
                savedSeHomePortraitOnly = readSetting("global", "sehome_portrait_mode_only")
                savedMultiWindowMenu = readSetting("global", "multi_window_menu_in_full_screen")
            }

            // 2. Apply 16:9 1080x1920 size + lock landscape (ROTATION_90 => 1920x1080)
            var sizeOk = false
            try {
                val wmgClass = Class.forName("android.view.WindowManagerGlobal")
                val iwm = wmgClass.getMethod("getWindowManagerService").invoke(null)
                if (iwm != null) {
                    iwm.javaClass.getMethod(
                        "setForcedDisplaySize",
                        Int::class.javaPrimitiveType,
                        Int::class.javaPrimitiveType,
                        Int::class.javaPrimitiveType
                    ).invoke(iwm, Display.DEFAULT_DISPLAY, 1080, 1920)
                    sizeOk = true

                    if (isDesktop) {
                        applyForcedDensity(iwm, DESKTOP_TABLET_DPI)
                    } else {
                        clearForcedDensity(iwm)
                    }

                    freezeLandscapeRotation(iwm)
                }
            } catch (t: Throwable) {
                Log.w(TAG, "IWindowManager display mode reflection fallback -> wm shell: ${t.message}")
            }

            if (!sizeOk) {
                val r1 = runShellCmd("wm", "size", "1080x1920")
                if (isDesktop) {
                    runShellCmd("wm", "density", DESKTOP_TABLET_DPI.toString())
                } else {
                    runShellCmd("wm", "density", "reset")
                }
                runShellCmd("wm", "user-rotation", "lock", "1")
                sizeOk = (r1 == 0)
            }

            // 3. In Custom Desktop mode, unlock One UI landscape shell + freeform floating windows
            if (isDesktop) {
                runShellCmd("settings", "put", "global", "sehome_portrait_mode_only", "0")
                runShellCmd("settings", "put", "global", "multi_window_menu_in_full_screen", "1")
                runShellCmd("settings", "put", "global", "enable_freeform_support", "1")
                runShellCmd("settings", "put", "global", "force_resizable_activities", "1")
                runShellCmd("settings", "put", "global", "enable_non_resizable_multi_window", "1")
                runShellCmd("settings", "put", "system", "accelerometer_rotation", "1")
                runShellCmd("settings", "put", "system", "user_rotation", "1")
            } else if (activeDisplayMode == DISPLAY_MODE_CUSTOM_DESKTOP) {
                restoreDesktopSettingsOnly()
            }

            if (sizeOk) {
                activeDisplayMode = mode
                Log.i(
                    TAG,
                    if (isDesktop) "Custom Desktop Mode ENABLED (1920x1080 @ ${DESKTOP_TABLET_DPI}dpi One UI Tablet)"
                    else "SmartView 16:9 Mode ENABLED (1920x1080 @ native DPI)"
                )
                return 0
            }
            return -1
        }
    }

    override fun restoreNativeDisplay() {
        synchronized(lock) {
            restoreNativeDisplayLocked(force = true)
        }
    }

    private fun restoreNativeDisplayLocked(force: Boolean) {
        if (!force && activeDisplayMode == DISPLAY_MODE_NATIVE) return
        var restored = false
        try {
            val wmgClass = Class.forName("android.view.WindowManagerGlobal")
            val iwm = wmgClass.getMethod("getWindowManagerService").invoke(null)
            if (iwm != null) {
                iwm.javaClass.getMethod("clearForcedDisplaySize", Int::class.javaPrimitiveType)
                    .invoke(iwm, Display.DEFAULT_DISPLAY)
                clearForcedDensity(iwm)
                thawLandscapeRotation(iwm)
                restored = true
            }
        } catch (t: Throwable) {
            Log.w(TAG, "IWindowManager restore fallback -> wm shell: ${t.message}")
        }

        if (!restored) {
            runShellCmd("wm", "size", "reset")
            runShellCmd("wm", "density", "reset")
            runShellCmd("wm", "user-rotation", "free")
        }

        restoreDesktopSettingsOnly()
        activeDisplayMode = DISPLAY_MODE_NATIVE
        Log.i(TAG, "Restored native Galaxy display resolution, DPI, rotation, and windowing flags")
    }

    private fun restoreDesktopSettingsOnly() {
        restoreSetting("global", "sehome_portrait_mode_only", savedSeHomePortraitOnly)
        restoreSetting("global", "multi_window_menu_in_full_screen", savedMultiWindowMenu)
        restoreSetting("global", "enable_freeform_support", savedFreeformSetting)
        restoreSetting("global", "force_resizable_activities", savedResizableSetting)
        restoreSetting("global", "enable_non_resizable_multi_window", savedNonResizableSetting)
        restoreSetting("system", "accelerometer_rotation", savedAccelRotation)
        savedSeHomePortraitOnly = null
        savedMultiWindowMenu = null
        savedFreeformSetting = null
        savedResizableSetting = null
        savedNonResizableSetting = null
        savedAccelRotation = null
    }

    private fun applyForcedDensity(iwm: Any, dpi: Int) {
        try {
            iwm.javaClass.getMethod(
                "setForcedDisplayDensityForUser",
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType
            ).invoke(iwm, Display.DEFAULT_DISPLAY, dpi, 0)
        } catch (_: Throwable) {
            runShellCmd("wm", "density", dpi.toString())
        }
    }

    private fun clearForcedDensity(iwm: Any) {
        try {
            iwm.javaClass.getMethod(
                "clearForcedDisplayDensityForUser",
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType
            ).invoke(iwm, Display.DEFAULT_DISPLAY, 0)
        } catch (_: Throwable) {
            runShellCmd("wm", "density", "reset")
        }
    }

    private fun freezeLandscapeRotation(iwm: Any) {
        try {
            iwm.javaClass.getMethod(
                "freezeDisplayRotation",
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                String::class.java
            ).invoke(iwm, Display.DEFAULT_DISPLAY, Surface.ROTATION_90, "exynos-desktop")
        } catch (_: Throwable) {
            try {
                iwm.javaClass.getMethod("freezeRotation", Int::class.javaPrimitiveType)
                    .invoke(iwm, Surface.ROTATION_90)
            } catch (_: Throwable) {
                runShellCmd("wm", "user-rotation", "lock", "1")
            }
        }
    }

    private fun thawLandscapeRotation(iwm: Any) {
        try {
            iwm.javaClass.getMethod(
                "thawDisplayRotation",
                Int::class.javaPrimitiveType,
                String::class.java
            ).invoke(iwm, Display.DEFAULT_DISPLAY, "exynos-native")
        } catch (_: Throwable) {
            try {
                iwm.javaClass.getMethod("thawRotation").invoke(iwm)
            } catch (_: Throwable) {
                runShellCmd("wm", "user-rotation", "free")
            }
        }
    }

    private fun readSetting(namespace: String, key: String): String? {
        return try {
            val p = ProcessBuilder("settings", "get", namespace, key).redirectErrorStream(true).start()
            val v = p.inputStream.bufferedReader().use { it.readText().trim() }
            p.waitFor()
            if (v.isEmpty() || v == "null") null else v
        } catch (_: Throwable) {
            null
        }
    }

    private fun restoreSetting(namespace: String, key: String, saved: String?) {
        if (saved != null) {
            runShellCmd("settings", "put", namespace, key, saved)
        } else {
            runShellCmd("settings", "delete", namespace, key)
        }
    }

    private fun runShellCmd(vararg args: String): Int {
        return try {
            val p = ProcessBuilder(*args).redirectErrorStream(true).start()
            p.waitFor()
        } catch (t: Throwable) {
            Log.w(TAG, "Shell command ${args.joinToString(" ")} failed: ${t.message}")
            -1
        }
    }

    override fun destroy() {
        stopMirroring()
        restoreNativeDisplay()
        exitProcess(0)
    }
}
