package com.nayrdev.exynosdisplay

import android.annotation.SuppressLint
import android.content.AttributionSource
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.Process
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
import java.io.FileOutputStream
import java.io.IOException
import java.lang.reflect.Method
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt
import kotlin.system.exitProcess

/**
 * Shizuku UserService running under UID 2000 (shell) privileges.
 *
 * Responsibilities:
 *   1. Native Display 0 geometry & zero-copy mirroring onto MediaCodec Surface.
 *   2. Optional SmartView-style 16:9 (1920x1080 landscape) mode with automatic restore.
 *   3. Keep screen awake while mirroring (stay_on_while_plugged_in) with automatic restore.
 *   4. Studio lossless LPCM system audio capture via REMOTE_SUBMIX (48 kHz 32-bit Float / 16-bit Stereo).
 *   5. Low-latency mouse/touch/keyboard injection via InputManagerGlobal.
 */
class PrivilegedDisplayService : IPrivilegedDisplayService.Stub {
    companion object {
        private const val TAG = "PrivDisplaySvc"
        private const val INJECT_INPUT_EVENT_MODE_ASYNC = 0
        private const val AUDIO_SAMPLE_RATE = 48000
        private const val AUDIO_CHANNELS = 2
        private const val AUDIO_CHUNK_FRAMES = 240 // 5.0 ms @ 48 kHz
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
    private var isForced16x9: Boolean = false
    @Volatile
    private var isKeepAwakeActive: Boolean = false
    @Volatile
    private var hasForcedAudioRoute: Boolean = false
    private var savedStayOnSetting: String? = null
    private var cachedShellContext: Context? = null
    private var cachedMediaStrategy: Any? = null

    // Audio capture state (REMOTE_SUBMIX -> Pipe -> MirrorForegroundService -> USB Bulk)
    private val audioRunning = AtomicBoolean(false)
    private var audioRecord: AudioRecord? = null
    private var audioPipePfd: ParcelFileDescriptor? = null
    private var audioThread: Thread? = null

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
            stopAudioCapture()
            if (hasForcedAudioRoute) restoreDefaultAudioRouteLocked()
            if (isForced16x9) restoreNativeDisplay()
            if (isKeepAwakeActive) setKeepScreenAwake(false)
        })
    }

    private fun resolveInputManager() {
        try {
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
                    val mode = cls.getMethod("getMode").invoke(displayInfo)
                    if (mode != null) {
                        val rate = mode.javaClass.getMethod("getRefreshRate").invoke(mode) as Float
                        refreshHz = rate.roundToInt().coerceIn(30, 240)
                    }
                } catch (_: Throwable) {
                }

                if (w > 0 && h > 0) {
                    return DisplayMetricsInfo(w, h, refreshHz, rot, dpi)
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "DisplayManagerGlobal.getDisplayInfo failed, trying Context fallback", t)
        }

        try {
            val dm = appContext?.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
            val disp = dm?.getDisplay(Display.DEFAULT_DISPLAY)
            if (disp != null) {
                val mode = disp.mode
                val rot = disp.rotation
                val swapped = (rot == Surface.ROTATION_90 || rot == Surface.ROTATION_270)
                val w = if (swapped) mode.physicalHeight else mode.physicalWidth
                val h = if (swapped) mode.physicalWidth else mode.physicalHeight
                return DisplayMetricsInfo(w, h, mode.refreshRate.roundToInt().coerceIn(30, 240), rot, 450)
            }
        } catch (_: Throwable) {
        }

        return DisplayMetricsInfo(1080, 2340, 120, Surface.ROTATION_0, 450)
    }

    override fun startMirroring(encoderSurface: Surface, width: Int, height: Int): Int {
        synchronized(lock) {
            stopMirroringLocked()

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

            return try {
                val scClass = Class.forName("android.view.SurfaceControl")
                val token = scClass.getMethod(
                    "createDisplay",
                    String::class.java,
                    Boolean::class.javaPrimitiveType
                ).invoke(null, "exynos-xclipse-mirror", false) as IBinder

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
            try { vd.release() } catch (_: Throwable) {}
            activeVirtualDisplay = null
        }
        activeSurfaceControlToken?.let { token ->
            try {
                Class.forName("android.view.SurfaceControl")
                    .getMethod("destroyDisplay", IBinder::class.java)
                    .invoke(null, token)
            } catch (_: Throwable) {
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
            downTime, now, motionAction, 1, props, coords, 0,
            if (asTouch) 0 else buttonState, 1.0f, 1.0f, 0, 0, source, 0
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
            now, now, keyAction, androidKeyCode, repeat, metaState,
            KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD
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

    // =========================================================================
    // Aspect Mode: Native Orientation <-> 16:9 SmartView (1920x1080 Landscape)
    // =========================================================================
    override fun setAspectMode(force16x9: Boolean): Int {
        synchronized(lock) {
            if (!force16x9) {
                restoreNativeDisplayLocked()
                return 0
            }

            var sizeOk = false
            try {
                val iwm = Class.forName("android.view.WindowManagerGlobal")
                    .getMethod("getWindowManagerService").invoke(null)
                if (iwm != null) {
                    iwm.javaClass.getMethod(
                        "setForcedDisplaySize",
                        Int::class.javaPrimitiveType,
                        Int::class.javaPrimitiveType,
                        Int::class.javaPrimitiveType
                    ).invoke(iwm, Display.DEFAULT_DISPLAY, 1080, 1920)
                    sizeOk = true
                    freezeLandscapeRotation(iwm)
                }
            } catch (t: Throwable) {
                Log.w(TAG, "IWindowManager 16:9 fallback -> wm shell: ${t.message}")
            }

            if (!sizeOk) {
                val r1 = runShellCmd("wm", "size", "1080x1920")
                runShellCmd("wm", "user-rotation", "lock", "1")
                sizeOk = (r1 == 0)
            }

            if (sizeOk) {
                isForced16x9 = true
                Log.i(TAG, "SmartView 16:9 mode ENABLED (1920x1080 landscape)")
                return 0
            }
            return -1
        }
    }

    override fun restoreNativeDisplay() {
        synchronized(lock) {
            restoreNativeDisplayLocked()
        }
    }

    private fun restoreNativeDisplayLocked() {
        if (!isForced16x9) return
        var restored = false
        try {
            val iwm = Class.forName("android.view.WindowManagerGlobal")
                .getMethod("getWindowManagerService").invoke(null)
            if (iwm != null) {
                iwm.javaClass.getMethod("clearForcedDisplaySize", Int::class.javaPrimitiveType)
                    .invoke(iwm, Display.DEFAULT_DISPLAY)
                thawLandscapeRotation(iwm)
                restored = true
            }
        } catch (t: Throwable) {
            Log.w(TAG, "IWindowManager restore fallback -> wm shell: ${t.message}")
        }
        if (!restored) {
            runShellCmd("wm", "size", "reset")
            runShellCmd("wm", "user-rotation", "free")
        }
        isForced16x9 = false
        Log.i(TAG, "Restored native Galaxy display resolution & auto-rotation")
    }

    private fun freezeLandscapeRotation(iwm: Any) {
        try {
            iwm.javaClass.getMethod(
                "freezeDisplayRotation",
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                String::class.java
            ).invoke(iwm, Display.DEFAULT_DISPLAY, Surface.ROTATION_90, "exynos-16x9")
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

    // =========================================================================
    // Keep Phone Screen Awake While Mirroring (Zero Dim / Zero Lock)
    // =========================================================================
    override fun setKeepScreenAwake(keepAwake: Boolean) {
        synchronized(lock) {
            if (keepAwake) {
                if (!isKeepAwakeActive) {
                    savedStayOnSetting = readSetting("global", "stay_on_while_plugged_in")
                }
                // 7 = BATTERY_PLUGGED_AC(1) | USB(2) | WIRELESS(4)
                runShellCmd("settings", "put", "global", "stay_on_while_plugged_in", "7")
                isKeepAwakeActive = true
                Log.i(TAG, "Keep screen awake ENABLED (stay_on_while_plugged_in=7)")
            } else {
                if (!isKeepAwakeActive) return
                restoreSetting("global", "stay_on_while_plugged_in", savedStayOnSetting)
                savedStayOnSetting = null
                isKeepAwakeActive = false
                Log.i(TAG, "Keep screen awake RESTORED to original setting")
            }
        }
    }

    // =========================================================================
    // Studio Lossless LPCM System Audio Capture (REMOTE_SUBMIX via uid=2000)
    // =========================================================================
    private class ShellAttributionContext(base: Context) : ContextWrapper(base) {
        override fun getPackageName(): String = "com.android.shell"
        override fun getOpPackageName(): String = "com.android.shell"

        override fun getAttributionSource(): AttributionSource {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                AttributionSource.Builder(Process.SHELL_UID)
                    .setPackageName("com.android.shell")
                    .build()
            } else {
                super.getAttributionSource()
            }
        }
    }

    private fun resolveShellContext(): Context? {
        cachedShellContext?.let { return it }
        val base: Context? = appContext ?: try {
            val atClass = Class.forName("android.app.ActivityThread")
            val currentAt = atClass.getMethod("currentActivityThread").invoke(null)
                ?: atClass.getMethod("systemMain").invoke(null)
            atClass.getMethod("getSystemContext").invoke(currentAt) as? Context
        } catch (t: Throwable) {
            Log.w(TAG, "ActivityThread systemContext lookup warning: ${t.message}")
            null
        }

        if (base == null) return null

        val pkgCtx = try {
            base.createPackageContext("com.android.shell", Context.CONTEXT_IGNORE_SECURITY)
        } catch (_: Throwable) {
            base
        }
        return ShellAttributionContext(pkgCtx).also { cachedShellContext = it }
    }

    private fun resolveAudioManager(): AudioManager? {
        val ctx = appContext ?: resolveShellContext() ?: return null
        return ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    }

    private fun findConnectedBluetoothOutput(am: AudioManager): AudioDeviceInfo? {
        val devs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        val btTypes = intArrayOf(
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            AudioDeviceInfo.TYPE_BLE_HEADSET,
            AudioDeviceInfo.TYPE_BLE_SPEAKER,
            AudioDeviceInfo.TYPE_HEARING_AID
        )
        for (t in btTypes) {
            val match = devs.firstOrNull { it.type == t }
            if (match != null) return match
        }
        return null
    }

    private fun deviceTypeToCmdName(type: Int): String? = when (type) {
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "BUILTIN_SPEAKER"
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "BLUETOOTH_A2DP"
        AudioDeviceInfo.TYPE_BLE_HEADSET -> "BLE_HEADSET"
        AudioDeviceInfo.TYPE_BLE_SPEAKER -> "BLE_SPEAKER"
        AudioDeviceInfo.TYPE_HEARING_AID -> "HEARING_AID"
        AudioDeviceInfo.TYPE_REMOTE_SUBMIX -> "REMOTE_SUBMIX"
        AudioDeviceInfo.TYPE_USB_HEADSET -> "USB_HEADSET"
        AudioDeviceInfo.TYPE_USB_DEVICE -> "USB_DEVICE"
        else -> null
    }

    private fun resolveMediaStrategy(): Any? {
        cachedMediaStrategy?.let { return it }
        return try {
            val psClass = Class.forName("android.media.audiopolicy.AudioProductStrategy")
            @Suppress("UNCHECKED_CAST")
            val strategies = psClass.getMethod("getAudioProductStrategies").invoke(null) as? List<Any>
                ?: return null
            val mediaAttrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .build()
            val supportsMethod = psClass.getMethod("supportsAudioAttributes", AudioAttributes::class.java)
            val chosen = strategies.firstOrNull { st ->
                (supportsMethod.invoke(st, mediaAttrs) as? Boolean) == true
            } ?: strategies.firstOrNull { st ->
                psClass.getMethod("getName").invoke(st)?.toString()?.contains("MEDIA", ignoreCase = true) == true
            }
            chosen?.also { cachedMediaStrategy = it }
        } catch (t: Throwable) {
            Log.w(TAG, "AudioProductStrategy lookup warning: ${t.message}")
            null
        }
    }

    private fun applyPreferredMediaDevice(
        am: AudioManager?,
        device: AudioDeviceInfo?,
        cmdType: String,
        address: String?
    ): Boolean {
        val strategy = resolveMediaStrategy()
        if (am != null && strategy != null) {
            try {
                if (device == null) {
                    val rmMethod = AudioManager::class.java.getMethod(
                        "removePreferredDeviceForStrategy",
                        strategy.javaClass
                    )
                    val ok = rmMethod.invoke(am, strategy) as? Boolean ?: true
                    Log.i(TAG, "Audio route restored to AUTO via AudioManager (ok=$ok)")
                    return true
                } else {
                    val attrClass = Class.forName("android.media.AudioDeviceAttributes")
                    val attr = try {
                        attrClass.getConstructor(AudioDeviceInfo::class.java).newInstance(device)
                    } catch (_: Throwable) {
                        // role = 2 (ROLE_OUTPUT)
                        attrClass.getConstructor(
                            Int::class.javaPrimitiveType,
                            Int::class.javaPrimitiveType,
                            String::class.java
                        ).newInstance(2, device.type, device.address ?: "")
                    }
                    val setMethod = AudioManager::class.java.getMethod(
                        "setPreferredDeviceForStrategy",
                        strategy.javaClass,
                        attrClass
                    )
                    val ok = setMethod.invoke(am, strategy, attr) as? Boolean ?: false
                    if (ok) {
                        Log.i(TAG, "Audio route -> $cmdType (${device.productName}) via AudioManager")
                        return true
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "AudioManager routing reflection fallback ($cmdType): ${t.message}")
            }
        }

        // Fallback to native `cmd audio set-preferred-output-device` (uid=2000 shell)
        val rc = if (!address.isNullOrEmpty() && device != null && cmdType != "BUILTIN_SPEAKER" && cmdType != "AUTO") {
            runShellCmd("cmd", "audio", "set-preferred-output-device", cmdType, address)
        } else {
            runShellCmd("cmd", "audio", "set-preferred-output-device", cmdType)
        }
        Log.i(TAG, "Audio route -> $cmdType via cmd audio (rc=$rc)")
        return (rc == 0 || cmdType == "AUTO")
    }

    private fun restoreDefaultAudioRouteLocked() {
        if (!hasForcedAudioRoute) return
        val am = resolveAudioManager()
        applyPreferredMediaDevice(am, null, "AUTO", null)
        hasForcedAudioRoute = false
    }

    override fun getConnectedBluetoothAudioName(): String? {
        val am = resolveAudioManager() ?: return null
        val bt = findConnectedBluetoothOutput(am) ?: return null
        val name = bt.productName?.toString()?.trim()
        return if (!name.isNullOrEmpty()) name else "Bluetooth Audio"
    }

    override fun setAudioOutputRoute(routeMode: Int): Int {
        synchronized(lock) {
            val am = resolveAudioManager()
            return when (routeMode) {
                Protocol.AUDIO_ROUTE_AUTO -> {
                    restoreDefaultAudioRouteLocked()
                    0
                }

                Protocol.AUDIO_ROUTE_USB_PC -> {
                    // Wait briefly for REMOTE_SUBMIX output port if capture just started
                    var submixDev: AudioDeviceInfo? = null
                    if (am != null) {
                        for (i in 0..6) {
                            submixDev = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                                .firstOrNull { it.type == AudioDeviceInfo.TYPE_REMOTE_SUBMIX }
                            if (submixDev != null) break
                            try { Thread.sleep(25) } catch (_: InterruptedException) { break }
                        }
                    }
                    val bt = if (am != null) findConnectedBluetoothOutput(am) else null
                    if (submixDev != null && bt != null) {
                        // Force media to REMOTE_SUBMIX so connected Bluetooth does not steal USB audio
                        val ok = applyPreferredMediaDevice(am, submixDev, "REMOTE_SUBMIX", submixDev.address)
                        hasForcedAudioRoute = ok
                    } else {
                        restoreDefaultAudioRouteLocked()
                    }
                    0
                }

                Protocol.AUDIO_ROUTE_PHONE -> {
                    val speaker = am?.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                        ?.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                    val ok = applyPreferredMediaDevice(am, speaker, "BUILTIN_SPEAKER", null)
                    hasForcedAudioRoute = ok
                    if (ok) 0 else -1
                }

                Protocol.AUDIO_ROUTE_BLUETOOTH -> {
                    if (am == null) return -1
                    val bt = findConnectedBluetoothOutput(am) ?: return -2
                    val cmdName = deviceTypeToCmdName(bt.type) ?: "BLUETOOTH_A2DP"
                    val ok = applyPreferredMediaDevice(am, bt, cmdName, bt.address)
                    hasForcedAudioRoute = ok
                    if (ok) 0 else -1
                }

                else -> -1
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun createSubmixAudioRecord(
        shellCtx: Context?,
        sampleRate: Int,
        encoding: Int
    ): AudioRecord? {
        val minBuf = AudioRecord.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_IN_STEREO, encoding)
        if (minBuf <= 0) return null

        val bytesPerFrame = AUDIO_CHANNELS * (if (encoding == AudioFormat.ENCODING_PCM_FLOAT) 4 else 2)
        // Low-latency ring buffer (~30 ms or minBuf*2)
        val bufSize = maxOf(minBuf * 2, AUDIO_CHUNK_FRAMES * bytesPerFrame * 6)

        val format = AudioFormat.Builder()
            .setSampleRate(sampleRate)
            .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
            .setEncoding(encoding)
            .build()

        // Try AudioAttributes with hidden setInternalCapturePreset(REMOTE_SUBMIX) first (scrcpy path)
        val attrs: AudioAttributes? = try {
            val ab = AudioAttributes.Builder()
            AudioAttributes.Builder::class.java
                .getMethod("setInternalCapturePreset", Int::class.javaPrimitiveType)
                .invoke(ab, MediaRecorder.AudioSource.REMOTE_SUBMIX)
            ab.build()
        } catch (t: Throwable) {
            Log.w(TAG, "setInternalCapturePreset reflection fallback: ${t.message}")
            null
        }

        val builder = AudioRecord.Builder()
            .setAudioFormat(format)
            .setBufferSizeInBytes(bufSize)

        if (shellCtx != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setContext(shellCtx)
        }

        if (attrs != null) {
            try {
                AudioRecord.Builder::class.java
                    .getMethod("setAudioAttributes", AudioAttributes::class.java)
                    .invoke(builder, attrs)
            } catch (_: Throwable) {
                builder.setAudioSource(MediaRecorder.AudioSource.REMOTE_SUBMIX)
            }
        } else {
            builder.setAudioSource(MediaRecorder.AudioSource.REMOTE_SUBMIX)
        }

        return try {
            val rec = builder.build()
            if (rec.state == AudioRecord.STATE_INITIALIZED) {
                rec
            } else {
                rec.release()
                null
            }
        } catch (t: Throwable) {
            Log.w(TAG, "AudioRecord(sr=$sampleRate, enc=$encoding) failed: ${t.message}")
            null
        }
    }

    override fun startAudioCapture(writePipe: ParcelFileDescriptor, preferFloat: Boolean): Int {
        synchronized(lock) {
            stopAudioCaptureLocked()

            val shellCtx = resolveShellContext()
            val candidates = if (preferFloat) {
                listOf(
                    AudioFormat.ENCODING_PCM_FLOAT to Protocol.AUDIO_FMT_F32LE,
                    AudioFormat.ENCODING_PCM_16BIT to Protocol.AUDIO_FMT_S16LE
                )
            } else {
                listOf(AudioFormat.ENCODING_PCM_16BIT to Protocol.AUDIO_FMT_S16LE)
            }

            var rec: AudioRecord? = null
            var chosenEnc = AudioFormat.ENCODING_PCM_16BIT
            var protoFmt = Protocol.AUDIO_FMT_S16LE

            for ((enc, pfmt) in candidates) {
                val trial = createSubmixAudioRecord(shellCtx, AUDIO_SAMPLE_RATE, enc)
                if (trial != null) {
                    rec = trial
                    chosenEnc = enc
                    protoFmt = pfmt
                    break
                }
            }

            if (rec == null) {
                Log.e(TAG, "Failed to initialize REMOTE_SUBMIX AudioRecord on uid=${Process.myUid()}")
                try { writePipe.close() } catch (_: Throwable) {}
                return -1
            }

            val bytesPerSample = if (chosenEnc == AudioFormat.ENCODING_PCM_FLOAT) 4 else 2
            val chunkBytes = AUDIO_CHUNK_FRAMES * AUDIO_CHANNELS * bytesPerSample
            val bitrateBps = AUDIO_SAMPLE_RATE * AUDIO_CHANNELS * bytesPerSample * 8

            try {
                rec.startRecording()
            } catch (t: Throwable) {
                Log.e(TAG, "AudioRecord.startRecording failed", t)
                rec.release()
                try { writePipe.close() } catch (_: Throwable) {}
                return -2
            }

            audioRecord = rec
            audioPipePfd = writePipe
            audioRunning.set(true)

            val fmtLabel = if (protoFmt == Protocol.AUDIO_FMT_F32LE) "32-bit Float LPCM" else "16-bit LPCM"
            Log.i(
                TAG,
                "Started Studio Lossless Audio capture: ${AUDIO_SAMPLE_RATE}Hz Stereo $fmtLabel " +
                    "(${String.format("%.2f", bitrateBps / 1e6)} Mbps, 5ms chunks = ${chunkBytes}B)"
            )

            audioThread = Thread({
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
                val out = FileOutputStream(writePipe.fileDescriptor)
                val direct = ByteBuffer.allocateDirect(chunkBytes).order(ByteOrder.LITTLE_ENDIAN)
                val transfer = ByteArray(chunkBytes)

                try {
                    // 1. Write 12-byte exd_audio_config_t header first so MirrorForegroundService knows format
                    val cfg = Protocol.buildAudioConfigPayload(
                        sampleRate = AUDIO_SAMPLE_RATE,
                        channels = AUDIO_CHANNELS,
                        format = protoFmt,
                        frameSamples = AUDIO_CHUNK_FRAMES,
                        bitrateBps = bitrateBps
                    )
                    out.write(cfg)

                    // 2. Stream raw uncompressed 5ms stereo LPCM chunks continuously
                    while (audioRunning.get()) {
                        direct.clear()
                        val read = rec.read(direct, chunkBytes, AudioRecord.READ_BLOCKING)
                        if (read > 0) {
                            direct.position(0)
                            direct.get(transfer, 0, read)
                            out.write(transfer, 0, read)
                        } else if (read < 0) {
                            Log.w(TAG, "AudioRecord.read returned $read")
                            break
                        }
                    }
                } catch (e: IOException) {
                    if (audioRunning.get()) {
                        Log.i(TAG, "Audio pipe closed (${e.message})")
                    }
                } catch (t: Throwable) {
                    Log.e(TAG, "Audio capture loop error", t)
                } finally {
                    try { out.close() } catch (_: Throwable) {}
                }
            }, "exynos-audio-cap").apply {
                isDaemon = true
                start()
            }

            return 0
        }
    }

    override fun stopAudioCapture() {
        synchronized(lock) {
            stopAudioCaptureLocked()
        }
    }

    private fun stopAudioCaptureLocked() {
        audioRunning.set(false)
        audioRecord?.let { rec ->
            try { rec.stop() } catch (_: Throwable) {}
            try { rec.release() } catch (_: Throwable) {}
        }
        audioRecord = null
        audioPipePfd?.let { pfd ->
            try { pfd.close() } catch (_: Throwable) {}
        }
        audioPipePfd = null
        audioThread?.interrupt()
        audioThread = null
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
        stopAudioCapture()
        synchronized(lock) {
            restoreDefaultAudioRouteLocked()
        }
        stopMirroring()
        restoreNativeDisplay()
        setKeepScreenAwake(false)
        exitProcess(0)
    }
}
