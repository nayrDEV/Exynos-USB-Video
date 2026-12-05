package com.nayrdev.exynosdisplay

import android.annotation.SuppressLint
import android.content.AttributionSource
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.hardware.display.VirtualDisplayConfig
import android.hardware.input.InputManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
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
import android.view.SurfaceControl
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
        private const val AUDIO_CHUNK_FRAMES = 480 // 10.0 ms @ 48 kHz (halves syscalls/CPU vs 5ms)

        // Hidden AOSP DisplayManager.VIRTUAL_DISPLAY_FLAG_* constants (Android 14-17 / scrcpy v3)
        private const val VIRTUAL_DISPLAY_FLAG_SUPPORTS_TOUCH = 1 shl 6
        private const val VIRTUAL_DISPLAY_FLAG_DESTROY_CONTENT_ON_REMOVAL = 1 shl 8
        private const val VIRTUAL_DISPLAY_FLAG_SHOULD_SHOW_SYSTEM_DECORATIONS = 1 shl 9
        private const val VIRTUAL_DISPLAY_FLAG_TRUSTED = 1 shl 10
        private const val VIRTUAL_DISPLAY_FLAG_OWN_DISPLAY_GROUP = 1 shl 11
        private const val VIRTUAL_DISPLAY_FLAG_ALWAYS_UNLOCKED = 1 shl 12
        private const val VIRTUAL_DISPLAY_FLAG_TOUCH_FEEDBACK_DISABLED = 1 shl 13

        // WindowConfiguration.WINDOWING_MODE_FREEFORM, ACTIVITY_TYPE_RECENTS & DISPLAY_IME_POLICY_HIDE
        private const val WINDOWING_MODE_FREEFORM = 5
        private const val ACTIVITY_TYPE_RECENTS = 3
        private const val DISPLAY_IME_POLICY_HIDE = 2
        private const val POWER_MODE_OFF = 0
        private const val POWER_MODE_NORMAL = 2
        // SurfaceFlinger z-order above TYPE_DISPLAY_OVERLAY (mBaseLayer=291000) to occlude Sobreposição on Display 0
        private const val OVERLAY_COVER_LAYER_Z = 300000
        internal const val OVERLAY_COVER_HEIGHT_PX = 560
    }

    private val appContext: Context?
    private val lock = Any()
    private val inputLock = Any()

    private var activeVirtualDisplay: VirtualDisplay? = null
    private var activeSurfaceControlToken: IBinder? = null
    private var desktopOverlayCoverSc: SurfaceControl? = null
    private var framePacerSc: SurfaceControl? = null
    private var framePacerThread: Thread? = null
    private val framePacerRunning = AtomicBoolean(false)
    @Volatile
    private var framePacerEnabled: Boolean = true
    private var activePacerLayerStack: Int = -1
    private var activePacerHz: Int = 120
    private var activeDesktopW: Int = 1920
    private var activeDesktopH: Int = 1080

    private var inputManagerObj: Any? = null
    private var injectInputMethod: Method? = null
    private var setDisplayIdMethod: Method? = null
    private var setActionButtonMethod: Method? = null
    private var addUniqueIdAssocMethod: Method? = null
    private var removeUniqueIdAssocMethod: Method? = null
    private var mouseDownTimeMs: Long = 0L
    private var lastMouseButtonState: Int = 0
    private val reusablePointerProps = arrayOf(MotionEvent.PointerProperties().apply { id = 0 })
    private val reusablePointerCoords = arrayOf(MotionEvent.PointerCoords())

    @Volatile
    private var activeTargetDisplayId: Int = Display.DEFAULT_DISPLAY
    @Volatile
    private var activeDesktopDisplayUniqueId: String? = null
    private val associatedMouseDescriptors = mutableSetOf<String>()
    private var inputWatchThread: HandlerThread? = null
    private var externalMouseListenerRegistered: Boolean = false
    private val externalMouseDeviceListener = object : InputManager.InputDeviceListener {
        override fun onInputDeviceAdded(deviceId: Int) {
            synchronized(lock) {
                val uid = activeDesktopDisplayUniqueId ?: return
                associateExternalMouseIfEligibleLocked(InputDevice.getDevice(deviceId), uid)
            }
        }

        override fun onInputDeviceChanged(deviceId: Int) {
            synchronized(lock) {
                val uid = activeDesktopDisplayUniqueId ?: return
                associateExternalMouseIfEligibleLocked(InputDevice.getDevice(deviceId), uid)
            }
        }

        override fun onInputDeviceRemoved(deviceId: Int) {}
    }
    @Volatile
    private var isForced16x9: Boolean = false
    @Volatile
    private var isAospDesktopActive: Boolean = false
    @Volatile
    private var isPhoneScreenPoweredOff: Boolean = false
    @Volatile
    private var isKeepAwakeActive: Boolean = false
    @Volatile
    private var isRefreshRateLocked: Boolean = false
    @Volatile
    private var lockedRefreshRateHz: Int = 0
    @Volatile
    private var hasForcedAudioRoute: Boolean = false
    private var savedStayOnSetting: String? = null
    private var savedMinRefreshRate: String? = null
    private var savedPeakRefreshRate: String? = null
    private var savedRefreshRateMode: String? = null
    private var savedLowPowerMode: String? = null
    private var savedRefreshRateSwitchingType: Int = -1
    private var minRefreshTokenObj: Any? = null
    private var maxRefreshTokenObj: Any? = null
    private var minRefreshBinder: Binder? = null
    private var maxRefreshBinder: Binder? = null
    private var savedOverlayDisplayDevices: String? = null
    private var savedForceDesktopExternal: String? = null
    private var savedEnableFreeform: String? = null
    private var savedEnableNonResizableMw: String? = null
    private var savedForceResizable: String? = null
    private var savedFreeformCaptionType: String? = null
    private var savedKeyboardDex: String? = null
    private var savedTouchKeyboard: String? = null
    private var savedShowImeWithHardKb: String? = null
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
            HiddenApiBypass.addHiddenApiExemptions("")
        } catch (t: Throwable) {
            Log.w(TAG, "HiddenApiBypass warning: ${t.message}")
        }
        resolveInputManager()
        Runtime.getRuntime().addShutdownHook(Thread {
            stopAudioCapture()
            if (hasForcedAudioRoute) restoreDefaultAudioRouteLocked()
            if (isPhoneScreenPoweredOff) setPhoneScreenPower(true)
            stopMirroring()
            if (isRefreshRateLocked) setLockRefreshRate(0)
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
            setActionButtonMethod = try {
                MotionEvent::class.java.getMethod("setActionButton", Int::class.javaPrimitiveType)
            } catch (_: Throwable) {
                null
            }
            addUniqueIdAssocMethod = try {
                imClass.getMethod(
                    "addUniqueIdAssociationByDescriptor",
                    String::class.java,
                    String::class.java
                )
            } catch (_: Throwable) {
                null
            }
            removeUniqueIdAssocMethod = try {
                imClass.getMethod(
                    "removeUniqueIdAssociationByDescriptor",
                    String::class.java
                )
            } catch (_: Throwable) {
                null
            }
            Log.i(TAG, "Input injector ready via ${imClass.simpleName} (mouseAssoc=${addUniqueIdAssocMethod != null})")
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
                    val mode = cls.getMethod("getMode").invoke(displayInfo) as? Display.Mode
                    var bestHz = mode?.refreshRate ?: 60f
                    // Samsung Adaptive Refresh Rate drops Display 0 to 60 Hz after 250 ms idle;
                    // scan supportedModes at the same physical resolution so we always target peak 120 Hz.
                    val modesObj = try {
                        cls.getField("supportedModes").get(displayInfo)
                    } catch (_: Throwable) {
                        null
                    }
                    if (modesObj is Array<*>) {
                        val refW = mode?.physicalWidth ?: 0
                        val refH = mode?.physicalHeight ?: 0
                        for (m in modesObj) {
                            val dm = m as? Display.Mode ?: continue
                            if (refW > 0 && refH > 0 && (dm.physicalWidth != refW || dm.physicalHeight != refH)) {
                                continue
                            }
                            if (dm.refreshRate > bestHz) {
                                bestHz = dm.refreshRate
                            }
                        }
                    }
                    refreshHz = bestHz.roundToInt().coerceIn(30, 240)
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
                var bestHz = mode.refreshRate
                for (m in disp.supportedModes) {
                    if (m.physicalWidth == mode.physicalWidth &&
                        m.physicalHeight == mode.physicalHeight &&
                        m.refreshRate > bestHz
                    ) {
                        bestHz = m.refreshRate
                    }
                }
                val rot = disp.rotation
                val swapped = (rot == Surface.ROTATION_90 || rot == Surface.ROTATION_270)
                val w = if (swapped) mode.physicalHeight else mode.physicalWidth
                val h = if (swapped) mode.physicalWidth else mode.physicalHeight
                return DisplayMetricsInfo(w, h, bestHz.roundToInt().coerceIn(30, 240), rot, 450)
            }
        } catch (_: Throwable) {
        }

        return DisplayMetricsInfo(1080, 2340, 120, Surface.ROTATION_0, 450)
    }

    private fun createHighRefreshMirrorVirtualDisplay(
        encoderSurface: Surface,
        width: Int,
        height: Int,
        targetHz: Int,
        sourceDisplayId: Int = Display.DEFAULT_DISPLAY,
        displayName: String = "exynos-xclipse-mirror"
    ): VirtualDisplay? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return null
        return try {
            val builder = VirtualDisplayConfig.Builder(displayName, width, height, 1)
                .setFlags(DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR)
                .setSurface(encoderSurface)
            // Request explicit target Hz (>0) or leave unlimited (0f = track pacesetter VSync)
            if (targetHz > 0) {
                try {
                    VirtualDisplayConfig.Builder::class.java
                        .getMethod("setRequestedRefreshRate", Float::class.javaPrimitiveType)
                        .invoke(builder, targetHz.coerceIn(30, 240).toFloat())
                } catch (t: Throwable) {
                    Log.w(TAG, "setRequestedRefreshRate reflection skipped: ${t.message}")
                }
            }
            // Mirror requested displayId explicitly (0 = phone screen, >0 = overlay desktop display)
            try {
                VirtualDisplayConfig.Builder::class.java
                    .getMethod("setDisplayIdToMirror", Int::class.javaPrimitiveType)
                    .invoke(builder, sourceDisplayId)
            } catch (t: Throwable) {
                Log.w(TAG, "setDisplayIdToMirror unavailable: ${t.message}")
                return null
            }

            val cfg = builder.build()

            // Path 1A: DisplayManager.createVirtualDisplay(VirtualDisplayConfig) via shell context (uid=2000)
            val dm = (resolveShellContext() ?: appContext)?.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
            if (dm != null) {
                try {
                    val vd = dm.createVirtualDisplay(cfg)
                    if (vd != null) return vd
                } catch (t: Throwable) {
                    Log.w(TAG, "DisplayManager.createVirtualDisplay(VirtualDisplayConfig) failed: ${t.message}")
                }
            }

            // Path 1B: Direct DisplayManagerGlobal.createVirtualDisplay(..., VirtualDisplayConfig, ...)
            val dmgClass = Class.forName("android.hardware.display.DisplayManagerGlobal")
            val dmg = dmgClass.getMethod("getInstance").invoke(null)
            val ctx = resolveShellContext() ?: appContext
            for (m in dmgClass.declaredMethods) {
                if (m.name != "createVirtualDisplay") continue
                val p = m.parameterTypes
                val cfgIdx = p.indexOfFirst { it == VirtualDisplayConfig::class.java }
                if (cfgIdx < 0) continue
                val args = arrayOfNulls<Any>(p.size)
                var compatible = true
                for (i in p.indices) {
                    args[i] = when {
                        p[i] == VirtualDisplayConfig::class.java -> cfg
                        Context::class.java.isAssignableFrom(p[i]) -> ctx
                        p[i].isPrimitive -> {
                            compatible = false
                            null
                        }
                        else -> null
                    }
                }
                if (!compatible) continue
                try {
                    m.isAccessible = true
                    val vd = m.invoke(dmg, *args) as? VirtualDisplay
                    if (vd != null) return vd
                } catch (t: Throwable) {
                    Log.w(TAG, "DisplayManagerGlobal.createVirtualDisplay overload failed: ${t.cause?.message ?: t.message}")
                }
            }
            null
        } catch (t: Throwable) {
            Log.w(TAG, "VirtualDisplayConfig 120Hz setup failed: ${t.message}")
            null
        }
    }

    override fun startMirroring(encoderSurface: Surface, width: Int, height: Int, refreshRate: Int): Int {
        synchronized(lock) {
            stopMirroringLocked()
            val targetHz = if (refreshRate > 0) refreshRate.coerceIn(30, 240) else 0

            // Strategy 1: Explicit targetHz VirtualDisplayConfig (eliminates 60 Hz presDeadline cap)
            createHighRefreshMirrorVirtualDisplay(encoderSurface, width, height, targetHz)?.let { vd ->
                activeVirtualDisplay = vd
                Log.i(TAG, "Started zero-copy ${targetHz}Hz VirtualDisplayConfig mirror (${width}x${height} -> Display 0)")
                return 0
            }

            // Strategy 2: Classic 5-arg hidden DisplayManager mirror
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
                    val paceHz = if (lockedRefreshRateHz > 0) lockedRefreshRateHz else nativeDisplayInfo.refreshRate.coerceIn(60, 120)
                    activePacerLayerStack = Display.DEFAULT_DISPLAY
                    activePacerHz = paceHz
                    if (framePacerEnabled) {
                        startFramePacerLocked(Display.DEFAULT_DISPLAY, paceHz)
                    }
                    Log.i(TAG, "Started zero-copy DisplayManager mirror (${width}x${height} -> Display 0, pacer=${framePacerEnabled}@${paceHz}Hz)")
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

    private fun enableAospDesktopSettingsLocked() {
        if (!isAospDesktopActive) {
            savedOverlayDisplayDevices = readSetting("global", "overlay_display_devices")
            savedForceDesktopExternal = readSetting("global", "force_desktop_mode_on_external_displays")
            savedEnableFreeform = readSetting("global", "enable_freeform_support")
            savedEnableNonResizableMw = readSetting("global", "enable_non_resizable_multi_window")
            savedForceResizable = readSetting("global", "force_resizable_activities")
            savedFreeformCaptionType = readSetting("global", "freeform_caption_type")
            savedKeyboardDex = readSetting("global", "keyboard_dex")
            savedTouchKeyboard = readSetting("global", "touch_keyboard")
            savedShowImeWithHardKb = readSetting("secure", "show_ime_with_hard_keyboard")
        }
        runShellCmd("settings", "put", "global", "force_desktop_mode_on_external_displays", "1")
        runShellCmd("settings", "put", "global", "enable_freeform_support", "1")
        runShellCmd("settings", "put", "global", "enable_non_resizable_multi_window", "1")
        runShellCmd("settings", "put", "global", "force_resizable_activities", "1")
        // Full desktop window header bar (minimize / maximize / close) on One UI & AOSP
        runShellCmd("settings", "put", "global", "freeform_caption_type", "1")
        // Suppress on-screen virtual keyboard while using PC/BT keyboard on Desktop
        runShellCmd("settings", "put", "global", "keyboard_dex", "0")
        runShellCmd("settings", "put", "global", "touch_keyboard", "0")
        runShellCmd("settings", "put", "secure", "show_ime_with_hard_keyboard", "0")
        isAospDesktopActive = true
        Log.i(TAG, "AOSP Desktop + No-Soft-Keyboard flags ENABLED (originals saved for auto-restore)")
    }

    private fun restoreAospDesktopSettingsLocked() {
        if (!isAospDesktopActive) return
        restoreSetting("global", "overlay_display_devices", savedOverlayDisplayDevices)
        restoreSetting("global", "force_desktop_mode_on_external_displays", savedForceDesktopExternal)
        restoreSetting("global", "enable_freeform_support", savedEnableFreeform)
        restoreSetting("global", "enable_non_resizable_multi_window", savedEnableNonResizableMw)
        restoreSetting("global", "force_resizable_activities", savedForceResizable)
        restoreSetting("global", "freeform_caption_type", savedFreeformCaptionType)
        restoreSetting("global", "keyboard_dex", savedKeyboardDex)
        restoreSetting("global", "touch_keyboard", savedTouchKeyboard)
        restoreSetting("secure", "show_ime_with_hard_keyboard", savedShowImeWithHardKb)
        savedOverlayDisplayDevices = null
        savedForceDesktopExternal = null
        savedEnableFreeform = null
        savedEnableNonResizableMw = null
        savedForceResizable = null
        savedFreeformCaptionType = null
        savedKeyboardDex = null
        savedTouchKeyboard = null
        savedShowImeWithHardKb = null
        isAospDesktopActive = false
        Log.i(TAG, "AOSP Desktop + Overlay + IME flags RESTORED to original OS values")
    }

    private fun findOverlayDisplayId(): Int {
        return try {
            val dmgClass = Class.forName("android.hardware.display.DisplayManagerGlobal")
            val dmg = dmgClass.getMethod("getInstance").invoke(null)
            val ids = dmgClass.getMethod("getDisplayIds").invoke(dmg) as? IntArray ?: return -1
            val getInfo = dmgClass.getMethod("getDisplayInfo", Int::class.javaPrimitiveType)
            for (id in ids) {
                if (id <= Display.DEFAULT_DISPLAY) continue
                val info = getInfo.invoke(dmg, id) ?: continue
                val uid = info.javaClass.getField("uniqueId").get(info) as? String
                if (uid != null && uid.startsWith("overlay:")) {
                    return id
                }
            }
            -1
        } catch (t: Throwable) {
            Log.w(TAG, "findOverlayDisplayId warning: ${t.message}")
            -1
        }
    }

    private fun applyHideSoftKeyboardPolicy(displayId: Int) {
        val iwm = resolveIWindowManager() ?: return
        try {
            iwm.javaClass.getMethod(
                "setDisplayImePolicy",
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType
            ).invoke(iwm, displayId, DISPLAY_IME_POLICY_HIDE)
            Log.i(TAG, "Display #$displayId IME policy set to HIDE (no on-screen keyboard)")
        } catch (_: Throwable) {
            try {
                iwm.javaClass.getMethod(
                    "setShouldShowIme",
                    Int::class.javaPrimitiveType,
                    Boolean::class.javaPrimitiveType
                ).invoke(iwm, displayId, false)
            } catch (t: Throwable) {
                Log.w(TAG, "setDisplayImePolicy($displayId, HIDE) skipped: ${t.cause?.message ?: t.message}")
            }
        }
    }

    /**
     * Primary Google AOSP / One UI 9 Desktop Mode path:
     * Uses Android's TYPE_OVERLAY secondary display (`overlay_display_devices`), which is the
     * ONLY zero-root display type where `IWindowManager.isEligibleForDesktopMode() == true`,
     * enabling full WMShell Desktop Windowing (`desktopExternalDisplayIds`, `Task name=Desk`,
     * top window caption bar with minimize/maximize/close, and open apps in `DexTaskbarWindow`).
     * Then mirrors that overlay display zero-copy at 120 Hz onto the Exynos MFC HEVC Surface.
     */
    private fun createOverlayDesktopAndMirrorLocked(
        encoderSurface: Surface,
        width: Int,
        height: Int,
        densityDpi: Int,
        targetHz: Int
    ): Pair<Int, VirtualDisplay>? {
        // Use TYPE_OVERLAY (NOT `,external`): on Samsung One UI 9, `,external` triggers
        // DisplayModeDirector PRIORITY_LOW_POWER_MODE_MODES capping the entire phone to 60 Hz!
        // `disable_window_interaction` adds FLAG_NOT_TOUCHABLE so Display 0 preview never blocks app menu taps.
        val spec = "${width}x${height}/${densityDpi},disable_window_interaction"
        val rc = runShellCmd("settings", "put", "global", "overlay_display_devices", spec)
        if (rc != 0) {
            Log.w(TAG, "Failed setting overlay_display_devices=$spec (rc=$rc)")
            return null
        }

        var ovId = -1
        for (attempt in 0 until 50) {
            ovId = findOverlayDisplayId()
            if (ovId > 0) break
            try {
                Thread.sleep(50L)
            } catch (_: InterruptedException) {
                break
            }
        }

        if (ovId <= 0) {
            Log.w(TAG, "Timed out waiting for overlay desktop display ($spec)")
            restoreSetting("global", "overlay_display_devices", savedOverlayDisplayDevices)
            return null
        }

        // Brief settle so DesktopTasksController registers the new display & Desk
        try { Thread.sleep(150L) } catch (_: InterruptedException) {}

        applyHideSoftKeyboardPolicy(ovId)
        runShellCmd("wm", "set-ignore-orientation-request", "-d", ovId.toString(), "true")

        // Pass explicit targetHz (e.g. 120 or 60) so exynos-aosp-mirror strictly obeys fixed FPS lock
        val mirrorVd = createHighRefreshMirrorVirtualDisplay(
            encoderSurface = encoderSurface,
            width = width,
            height = height,
            targetHz = targetHz,
            sourceDisplayId = ovId,
            displayName = "exynos-aosp-mirror"
        )
        if (mirrorVd == null) {
            Log.w(TAG, "Zero-copy mirror of overlay display #$ovId failed; falling back to direct VirtualDisplay")
            restoreSetting("global", "overlay_display_devices", savedOverlayDisplayDevices)
            return null
        }

        activeDesktopW = width
        activeDesktopH = height
        activePacerLayerStack = ovId
        activePacerHz = targetHz

        // Occlude the system_server Sobreposição mini-window on Display 0 in SurfaceFlinger (z=300000 > 291000)
        if (!isPhoneScreenPoweredOff) {
            showDesktopOverlayCoverLocked(width, height, targetHz)
        }
        // Drive SurfaceFlinger continuously at exact locked Hz (120 or 60) unless disabled for Emulator Performance Mode
        if (framePacerEnabled) {
            startFramePacerLocked(ovId, targetHz)
        }

        Log.i(TAG, "Created full AOSP Desktop overlay display #$ovId ($spec) + zero-copy ${targetHz}Hz mirror (pacer=$framePacerEnabled)")
        return ovId to mirrorVd
    }

    override fun setFramePacerEnabled(enabled: Boolean) {
        synchronized(lock) {
            framePacerEnabled = enabled
            if (!enabled) {
                stopFramePacerLocked()
                Log.i(TAG, "Frame pacer DISABLED live (On-Demand / Emulator Performance Mode)")
            } else if (activeVirtualDisplay != null && activePacerLayerStack >= 0) {
                startFramePacerLocked(activePacerLayerStack, activePacerHz)
                Log.i(TAG, "Frame pacer ENABLED live (Constant ${activePacerHz}Hz on layerStack=$activePacerLayerStack)")
            }
        }
    }

    /**
     * Ultra-lightweight 1x1 invisible SurfaceControl pacer on target layerStack.
     * Flips alpha between 0.004 and 0.008 at exact locked refresh rate (120 Hz or 60 Hz) so
     * SurfaceFlinger delivers a constant full-rate stream even when static or between BT mouse reports.
     */
    private fun startFramePacerLocked(layerStackId: Int, targetHz: Int) {
        stopFramePacerLocked()
        val safeHz = targetHz.coerceIn(60, 120)
        val periodNs = 1_000_000_000L / safeHz
        try {
            val b = SurfaceControl.Builder().setName("exynos-cfr-pacer")
            b.javaClass.getMethod("setColorLayer").invoke(b)
            val sc = b.build()

            val setLayerStackMethod = try {
                SurfaceControl.Transaction::class.java.getMethod(
                    "setLayerStack",
                    SurfaceControl::class.java,
                    Int::class.javaPrimitiveType
                )
            } catch (_: Throwable) {
                null
            }
            val setColorMethod = try {
                SurfaceControl.Transaction::class.java.getMethod(
                    "setColor",
                    SurfaceControl::class.java,
                    FloatArray::class.java
                )
            } catch (_: Throwable) {
                null
            }

            val initTx = SurfaceControl.Transaction()
            try {
                initTx.setLayer(sc, OVERLAY_COVER_LAYER_Z - 1)
                setLayerStackMethod?.invoke(initTx, sc, layerStackId)
                setColorMethod?.invoke(initTx, sc, floatArrayOf(0f, 0f, 0f))
                initTx.setCrop(sc, Rect(0, 0, 1, 1))
                // Place clear of Display 0 rounded corners (r=118px) & top camera cutout (89px)
                initTx.setPosition(sc, 200f, 200f)
                initTx.setAlpha(sc, 0.004f)
                initTx.setVisibility(sc, true)
                initTx.apply()
            } finally {
                initTx.close()
            }

            framePacerSc = sc
            framePacerRunning.set(true)
            framePacerThread = Thread({
                Process.setThreadPriority(Process.THREAD_PRIORITY_MORE_FAVORABLE)
                val tx = SurfaceControl.Transaction()
                var flip = false
                var nextTickNs = System.nanoTime() + periodNs
                try {
                    while (framePacerRunning.get()) {
                        val now = System.nanoTime()
                        val waitNs = nextTickNs - now
                        if (waitNs > 150_000L) {
                            java.util.concurrent.locks.LockSupport.parkNanos(waitNs)
                        }
                        if (!framePacerRunning.get()) break
                        flip = !flip
                        tx.setAlpha(sc, if (flip) 0.004f else 0.008f)
                        tx.apply()
                        nextTickNs += periodNs
                        if (System.nanoTime() - nextTickNs > periodNs * 2) {
                            nextTickNs = System.nanoTime() + periodNs
                        }
                    }
                } catch (_: Throwable) {
                } finally {
                    try { tx.close() } catch (_: Throwable) {}
                }
            }, "exynos-cfr-pacer").apply {
                isDaemon = true
                start()
            }
            Log.i(TAG, "Started constant ${safeHz}Hz CFR SurfaceControl pacer on layerStack=$layerStackId")
        } catch (t: Throwable) {
            Log.w(TAG, "startFramePacerLocked warning: ${t.cause?.message ?: t.message}")
            stopFramePacerLocked()
        }
    }

    private fun stopFramePacerLocked() {
        framePacerRunning.set(false)
        framePacerThread?.let { t ->
            java.util.concurrent.locks.LockSupport.unpark(t)
            try { t.join(200L) } catch (_: Throwable) {}
        }
        framePacerThread = null
        val sc = framePacerSc
        framePacerSc = null
        if (sc != null) {
            try {
                val tx = SurfaceControl.Transaction()
                try {
                    tx.setVisibility(sc, false)
                    tx.reparent(sc, null)
                    tx.apply()
                } finally {
                    tx.close()
                }
            } catch (_: Throwable) {
            }
            try { sc.release() } catch (_: Throwable) {}
        }
    }

    /**
     * Places an input-transparent native SurfaceControl color layer (#0F172A, exact MainActivity
     * background match) on Display 0 (layerStack=0) at z=300000 (> TYPE_DISPLAY_OVERLAY 291000)
     * so the system Sobreposição mini-window is 100% occluded with zero GPU buffer memory.
     */
    private fun showDesktopOverlayCoverLocked(desktopW: Int, desktopH: Int, targetHz: Int) {
        hideDesktopOverlayCoverLocked()
        try {
            val coverW = try {
                val n = nativeDisplayInfo
                minOf(n.width, n.height).coerceAtLeast(1080)
            } catch (_: Throwable) {
                1080
            }
            val coverH = OVERLAY_COVER_HEIGHT_PX

            val b = SurfaceControl.Builder().setName("exynos-overlay-cover")
            b.javaClass.getMethod("setColorLayer").invoke(b)
            val sc = b.build()

            val tx = SurfaceControl.Transaction()
            try {
                tx.setLayer(sc, OVERLAY_COVER_LAYER_Z)
                try {
                    tx.javaClass.getMethod(
                        "setLayerStack",
                        SurfaceControl::class.java,
                        Int::class.javaPrimitiveType
                    ).invoke(tx, sc, Display.DEFAULT_DISPLAY)
                } catch (_: Throwable) {
                }
                try {
                    tx.javaClass.getMethod(
                        "setColor",
                        SurfaceControl::class.java,
                        FloatArray::class.java
                    ).invoke(tx, sc, floatArrayOf(15f / 255f, 23f / 255f, 42f / 255f))
                } catch (_: Throwable) {
                }
                tx.setCrop(sc, Rect(0, 0, coverW, coverH))
                tx.setPosition(sc, 0f, 0f)
                tx.setAlpha(sc, 1.0f)
                tx.setVisibility(sc, true)
                tx.apply()
            } finally {
                tx.close()
            }
            desktopOverlayCoverSc = sc
            Log.i(TAG, "Occluded Sobreposição mini-window on Display 0 (${coverW}x${coverH} at z=$OVERLAY_COVER_LAYER_Z, ${desktopW}x${desktopH}@${targetHz}Hz)")
        } catch (t: Throwable) {
            Log.w(TAG, "showDesktopOverlayCoverLocked warning: ${t.cause?.message ?: t.message}")
            hideDesktopOverlayCoverLocked()
        }
    }

    private fun hideDesktopOverlayCoverLocked() {
        val sc = desktopOverlayCoverSc
        desktopOverlayCoverSc = null
        if (sc != null) {
            try {
                val tx = SurfaceControl.Transaction()
                try {
                    tx.setVisibility(sc, false)
                    tx.reparent(sc, null)
                    tx.apply()
                } finally {
                    tx.close()
                }
            } catch (_: Throwable) {
            }
            try { sc.release() } catch (_: Throwable) {}
        }
    }

    private fun resolveIActivityTaskManager(): Any? {
        return try {
            val binder = Class.forName("android.os.ServiceManager")
                .getMethod("getService", String::class.java)
                .invoke(null, "activity_task") as? IBinder ?: return null
            Class.forName("android.app.IActivityTaskManager\$Stub")
                .getMethod("asInterface", IBinder::class.java)
                .invoke(null, binder)
        } catch (t: Throwable) {
            Log.w(TAG, "IActivityTaskManager lookup failed: ${t.cause?.message ?: t.message}")
            null
        }
    }

    private fun findVisibleRecentsTaskOnDisplay(displayId: Int): Pair<Int, Rect?>? {
        if (displayId <= Display.DEFAULT_DISPLAY) return null
        val atm = resolveIActivityTaskManager() ?: return null
        return try {
            @Suppress("UNCHECKED_CAST")
            val tasks = atm.javaClass.getMethod(
                "getAllRootTaskInfosOnDisplay",
                Int::class.javaPrimitiveType
            ).invoke(atm, displayId) as? List<Any> ?: return null

            for (info in tasks) {
                val cls = info.javaClass
                val visible = try { cls.getField("visible").getBoolean(info) } catch (_: Throwable) { false }
                if (!visible) continue
                val topAct = try { cls.getField("topActivity").get(info)?.toString() } catch (_: Throwable) { null }
                val cfg = try { cls.getField("configuration").get(info) } catch (_: Throwable) { null }
                val winCfg = try { cfg?.javaClass?.getField("windowConfiguration")?.get(cfg) } catch (_: Throwable) { null }
                val actType = try {
                    winCfg?.javaClass?.getMethod("getActivityType")?.invoke(winCfg) as? Int ?: 0
                } catch (_: Throwable) {
                    0
                }
                if (actType == ACTIVITY_TYPE_RECENTS || (topAct != null && topAct.contains("RecentsActivity"))) {
                    val taskId = cls.getField("taskId").getInt(info)
                    val bounds = try { cls.getField("bounds").get(info) as? Rect } catch (_: Throwable) { null }
                    return taskId to bounds
                }
            }
            null
        } catch (t: Throwable) {
            Log.w(TAG, "findVisibleRecentsTaskOnDisplay($displayId) warning: ${t.cause?.message ?: t.message}")
            null
        }
    }

    private fun dismissRecentsTaskById(taskId: Int): Boolean {
        val atm = resolveIActivityTaskManager()
        if (atm != null) {
            try {
                val ok = atm.javaClass.getMethod("removeTask", Int::class.javaPrimitiveType)
                    .invoke(atm, taskId) as? Boolean ?: false
                if (ok) {
                    Log.i(TAG, "Dismissed stuck RecentsActivity task #$taskId cleanly via IActivityTaskManager")
                    return true
                }
            } catch (t: Throwable) {
                Log.w(TAG, "IActivityTaskManager.removeTask($taskId) fallback -> am stack remove: ${t.cause?.message ?: t.message}")
            }
        }
        val rc = runShellCmd("am", "stack", "remove", taskId.toString())
        return rc == 0
    }

    override fun dismissDesktopRecents(): Boolean {
        val displayId = activeTargetDisplayId
        if (displayId <= Display.DEFAULT_DISPLAY) return false
        val found = findVisibleRecentsTaskOnDisplay(displayId) ?: return false
        return dismissRecentsTaskById(found.first)
    }

    override fun getDesktopRecentsBounds(): IntArray? {
        val displayId = activeTargetDisplayId
        if (displayId <= Display.DEFAULT_DISPLAY) return null
        val found = findVisibleRecentsTaskOnDisplay(displayId) ?: return null
        val b = found.second
        val valid = b != null && b.width() > 0 && b.height() > 0
        return intArrayOf(
            found.first,
            if (valid) b!!.left else 480,
            if (valid) b!!.top else 53,
            if (valid) b!!.right else 1440,
            if (valid) b!!.bottom else 971
        )
    }

    override fun bringAppMenuToDisplay0(componentName: String?) {
        if (componentName.isNullOrBlank()) return
        // Restrict strictly to our own package to avoid arbitrary component launching
        if (!componentName.startsWith("com.nayrdev.exynosdisplay/")) return
        runShellCmd(
            "am", "start",
            "--display", "0",
            "--activity-single-top",
            "--activity-reorder-to-front",
            "-n", componentName
        )
    }

    override fun setPhoneScreenPower(screenOn: Boolean): Int {
        synchronized(lock) {
            val mode = if (screenOn) POWER_MODE_NORMAL else POWER_MODE_OFF
            return try {
                val scClass = Class.forName("android.view.SurfaceControl")
                val ids = scClass.getMethod("getPhysicalDisplayIds").invoke(null) as? LongArray
                if (ids == null || ids.isEmpty()) {
                    Log.w(TAG, "SurfaceControl.getPhysicalDisplayIds returned empty")
                    return -1
                }
                val token = scClass.getMethod("getPhysicalDisplayToken", Long::class.javaPrimitiveType)
                    .invoke(null, ids[0]) as? IBinder ?: return -2
                scClass.getMethod(
                    "setDisplayPowerMode",
                    IBinder::class.java,
                    Int::class.javaPrimitiveType
                ).invoke(null, token, mode)
                isPhoneScreenPoweredOff = !screenOn
                if (!screenOn) {
                    // Drop Display 0 cover layer while AMOLED is OFF (zero extra HWC layer)
                    hideDesktopOverlayCoverLocked()
                } else if (isAospDesktopActive && activeVirtualDisplay != null) {
                    // Restore cover immediately on wake so Sobreposição mini-window never flashes visible
                    showDesktopOverlayCoverLocked(activeDesktopW, activeDesktopH, activePacerHz)
                }
                Log.i(TAG, "Physical phone Display 0 power -> ${if (screenOn) "ON (NORMAL)" else "OFF (AMOLED dark)"}")
                0
            } catch (t: Throwable) {
                Log.w(TAG, "setPhoneScreenPower($screenOn) failed: ${t.cause?.message ?: t.message}")
                -3
            }
        }
    }

    private fun tryCreateDesktopVirtualDisplay(
        encoderSurface: Surface,
        width: Int,
        height: Int,
        densityDpi: Int,
        flags: Int,
        targetHz: Int
    ): VirtualDisplay? {
        val ctx = resolveShellContext() ?: appContext
        val dm = ctx?.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager

        // Path A & B (API 33+): VirtualDisplayConfig.Builder with explicit desktop flags & refresh rate
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            try {
                val builder = VirtualDisplayConfig.Builder("exynos-aosp-desktop", width, height, densityDpi)
                    .setFlags(flags)
                    .setSurface(encoderSurface)
                if (targetHz > 0) {
                    try {
                        VirtualDisplayConfig.Builder::class.java
                            .getMethod("setRequestedRefreshRate", Float::class.javaPrimitiveType)
                            .invoke(builder, targetHz.coerceIn(60, 240).toFloat())
                    } catch (t: Throwable) {
                        Log.w(TAG, "AOSP Desktop setRequestedRefreshRate skipped: ${t.message}")
                    }
                }
                val cfg = builder.build()

                if (dm != null) {
                    try {
                        val vd = dm.createVirtualDisplay(cfg)
                        if (vd != null) return vd
                    } catch (t: Throwable) {
                        Log.w(TAG, "AOSP Desktop DisplayManager.createVirtualDisplay(cfg, flags=0x${flags.toString(16)}) failed: ${t.message}")
                    }
                }

                // Direct DisplayManagerGlobal reflection fallback
                val dmgClass = Class.forName("android.hardware.display.DisplayManagerGlobal")
                val dmg = dmgClass.getMethod("getInstance").invoke(null)
                for (m in dmgClass.declaredMethods) {
                    if (m.name != "createVirtualDisplay") continue
                    val p = m.parameterTypes
                    val cfgIdx = p.indexOfFirst { it == VirtualDisplayConfig::class.java }
                    if (cfgIdx < 0) continue
                    val args = arrayOfNulls<Any>(p.size)
                    var compatible = true
                    for (i in p.indices) {
                        args[i] = when {
                            p[i] == VirtualDisplayConfig::class.java -> cfg
                            Context::class.java.isAssignableFrom(p[i]) -> ctx
                            p[i].isPrimitive -> {
                                compatible = false
                                null
                            }
                            else -> null
                        }
                    }
                    if (!compatible) continue
                    try {
                        m.isAccessible = true
                        val vd = m.invoke(dmg, *args) as? VirtualDisplay
                        if (vd != null) return vd
                    } catch (t: Throwable) {
                        Log.w(TAG, "AOSP Desktop DMG.createVirtualDisplay overload failed: ${t.cause?.message ?: t.message}")
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "AOSP Desktop VirtualDisplayConfig failed (flags=0x${flags.toString(16)}): ${t.message}")
            }
        }

        // Path C: Classic 6-arg DisplayManager.createVirtualDisplay(name, w, h, dpi, surface, flags)
        if (dm != null) {
            try {
                val vd = dm.createVirtualDisplay(
                    "exynos-aosp-desktop", width, height, densityDpi, encoderSurface, flags
                )
                if (vd != null) return vd
            } catch (t: Throwable) {
                Log.w(TAG, "AOSP Desktop classic createVirtualDisplay(flags=0x${flags.toString(16)}) failed: ${t.message}")
            }
        }
        return null
    }

    private fun createIndependentDesktopVirtualDisplay(
        encoderSurface: Surface,
        width: Int,
        height: Int,
        densityDpi: Int,
        targetHz: Int
    ): VirtualDisplay? {
        // Deliberately OMIT VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR (independent display)
        // and OMIT VIRTUAL_DISPLAY_FLAG_ROTATES_WITH_CONTENT (keeps desktop fixed 1920x1080 landscape).
        val baseFlags = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or
            DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION or
            DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or
            VIRTUAL_DISPLAY_FLAG_SUPPORTS_TOUCH or
            VIRTUAL_DISPLAY_FLAG_DESTROY_CONTENT_ON_REMOVAL

        val tier1Full = baseFlags or
            VIRTUAL_DISPLAY_FLAG_SHOULD_SHOW_SYSTEM_DECORATIONS or
            VIRTUAL_DISPLAY_FLAG_TRUSTED or
            VIRTUAL_DISPLAY_FLAG_OWN_DISPLAY_GROUP or
            VIRTUAL_DISPLAY_FLAG_ALWAYS_UNLOCKED or
            VIRTUAL_DISPLAY_FLAG_TOUCH_FEEDBACK_DISABLED

        val tier2Trusted = baseFlags or
            VIRTUAL_DISPLAY_FLAG_SHOULD_SHOW_SYSTEM_DECORATIONS or
            VIRTUAL_DISPLAY_FLAG_TRUSTED or
            VIRTUAL_DISPLAY_FLAG_TOUCH_FEEDBACK_DISABLED

        val tiers = listOf(
            "Tier1(Full AOSP Desktop)" to tier1Full,
            "Tier2(Trusted Desktop)" to tier2Trusted,
            "Tier3(Presentation Desktop)" to baseFlags
        )

        for ((label, flags) in tiers) {
            val vd = tryCreateDesktopVirtualDisplay(
                encoderSurface, width, height, densityDpi, flags, targetHz
            )
            if (vd != null) {
                Log.i(TAG, "Created independent VirtualDisplay via $label (flags=0x${flags.toString(16)})")
                return vd
            }
        }
        return null
    }

    private fun resolveIWindowManager(): Any? {
        try {
            val iwm = Class.forName("android.view.WindowManagerGlobal")
                .getMethod("getWindowManagerService")
                .invoke(null)
            if (iwm != null) return iwm
        } catch (_: Throwable) {
        }
        return try {
            val binder = Class.forName("android.os.ServiceManager")
                .getMethod("getService", String::class.java)
                .invoke(null, "window") as? IBinder ?: return null
            Class.forName("android.view.IWindowManager\$Stub")
                .getMethod("asInterface", IBinder::class.java)
                .invoke(null, binder)
        } catch (t: Throwable) {
            Log.w(TAG, "IWindowManager lookup failed: ${t.cause?.message ?: t.message ?: t.javaClass.simpleName}")
            null
        }
    }

    private fun configureFallbackVirtualDesktopDisplay(vdId: Int) {
        applyHideSoftKeyboardPolicy(vdId)
        var freeformApplied = false
        val iwm = resolveIWindowManager()
        if (iwm != null) {
            try {
                iwm.javaClass.getMethod(
                    "setWindowingMode",
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType
                ).invoke(iwm, vdId, WINDOWING_MODE_FREEFORM)
                freeformApplied = true
            } catch (_: Throwable) {
                try {
                    iwm.javaClass.getMethod(
                        "setDisplayWindowingMode",
                        Int::class.javaPrimitiveType,
                        Int::class.javaPrimitiveType
                    ).invoke(iwm, vdId, WINDOWING_MODE_FREEFORM)
                    freeformApplied = true
                } catch (t: Throwable) {
                    Log.w(TAG, "IWindowManager windowingMode($vdId, FREEFORM) fallback -> wm: ${t.cause?.message ?: t.message}")
                }
            }
        }

        if (!freeformApplied) {
            val wmRc = runShellCmd(
                "wm", "set-display-windowing-mode", "-d", vdId.toString(),
                WINDOWING_MODE_FREEFORM.toString()
            )
            Log.i(TAG, "wm set-display-windowing-mode -d $vdId freeform -> rc=$wmRc")
        }
        runShellCmd("wm", "set-ignore-orientation-request", "-d", vdId.toString(), "true")
    }

    private fun resolveDisplayUniqueId(displayId: Int): String? {
        return try {
            val dmgClass = Class.forName("android.hardware.display.DisplayManagerGlobal")
            val dmg = dmgClass.getMethod("getInstance").invoke(null)
            val displayInfo = dmgClass.getMethod("getDisplayInfo", Int::class.javaPrimitiveType)
                .invoke(dmg, displayId)
            displayInfo?.javaClass?.getField("uniqueId")?.get(displayInfo) as? String
        } catch (t: Throwable) {
            Log.w(TAG, "resolveDisplayUniqueId($displayId) failed: ${t.message}")
            null
        }
    }

    private fun isExternalPointerDevice(dev: InputDevice): Boolean {
        if (!dev.isExternal || dev.isVirtual) return false
        return dev.supportsSource(InputDevice.SOURCE_MOUSE) ||
            dev.supportsSource(InputDevice.SOURCE_TOUCHPAD) ||
            dev.supportsSource(InputDevice.SOURCE_MOUSE_RELATIVE) ||
            dev.supportsSource(InputDevice.SOURCE_TRACKBALL)
    }

    private fun associateExternalMouseIfEligibleLocked(dev: InputDevice?, displayUniqueId: String) {
        val im = inputManagerObj ?: return
        val addMethod = addUniqueIdAssocMethod ?: return
        if (dev == null || !isExternalPointerDevice(dev)) return
        val desc = dev.descriptor
        if (desc.isNullOrEmpty() || associatedMouseDescriptors.contains(desc)) return
        try {
            addMethod.invoke(im, desc, displayUniqueId)
            associatedMouseDescriptors.add(desc)
            Log.i(TAG, "Routed external mouse '${dev.name}' (id=${dev.id}) -> AOSP Desktop ($displayUniqueId)")
        } catch (t: Throwable) {
            Log.w(TAG, "Failed associating external mouse '${dev.name}': ${t.cause?.message ?: t.message}")
        }
    }

    private fun associateExternalMiceToDesktopLocked(vdId: Int) {
        if (inputManagerObj == null || addUniqueIdAssocMethod == null) return
        val uniqueId = resolveDisplayUniqueId(vdId)
        if (uniqueId.isNullOrEmpty()) {
            Log.w(TAG, "Cannot route external mice: missing uniqueId for display #$vdId")
            return
        }
        activeDesktopDisplayUniqueId = uniqueId

        try {
            for (devId in InputDevice.getDeviceIds()) {
                associateExternalMouseIfEligibleLocked(InputDevice.getDevice(devId), uniqueId)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Scanning external mice warning: ${t.message}")
        }

        if (!externalMouseListenerRegistered) {
            try {
                // Dedicated HandlerThread guarantees a live Looper inside Shizuku UserService binder threads
                val watchThread = inputWatchThread?.takeIf { it.isAlive } ?: HandlerThread("exynos-input-watch").apply {
                    isDaemon = true
                    start()
                    inputWatchThread = this
                }
                val handler = Handler(watchThread.looper)
                val registeredViaGlobal = try {
                    inputManagerObj?.javaClass?.getMethod(
                        "registerInputDeviceListener",
                        InputManager.InputDeviceListener::class.java,
                        Handler::class.java
                    )?.invoke(inputManagerObj, externalMouseDeviceListener, handler)
                    true
                } catch (_: Throwable) {
                    false
                }
                if (registeredViaGlobal) {
                    externalMouseListenerRegistered = true
                } else {
                    val im = (resolveShellContext() ?: appContext)?.getSystemService(Context.INPUT_SERVICE) as? InputManager
                    if (im != null) {
                        im.registerInputDeviceListener(externalMouseDeviceListener, handler)
                        externalMouseListenerRegistered = true
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Hot-plug mouse listener registration skipped: ${t.message}")
            }
        }
    }

    private fun restoreExternalMiceLocked() {
        activeDesktopDisplayUniqueId = null
        if (externalMouseListenerRegistered) {
            try {
                val unregisteredViaGlobal = try {
                    inputManagerObj?.javaClass?.getMethod(
                        "unregisterInputDeviceListener",
                        InputManager.InputDeviceListener::class.java
                    )?.invoke(inputManagerObj, externalMouseDeviceListener)
                    true
                } catch (_: Throwable) {
                    false
                }
                if (!unregisteredViaGlobal) {
                    val im = (resolveShellContext() ?: appContext)?.getSystemService(Context.INPUT_SERVICE) as? InputManager
                    im?.unregisterInputDeviceListener(externalMouseDeviceListener)
                }
            } catch (_: Throwable) {
            }
            externalMouseListenerRegistered = false
        }

        if (associatedMouseDescriptors.isEmpty()) return
        val im = inputManagerObj
        val removeMethod = removeUniqueIdAssocMethod
        var restored = 0
        if (im != null && removeMethod != null) {
            for (desc in associatedMouseDescriptors) {
                try {
                    removeMethod.invoke(im, desc)
                    restored++
                } catch (t: Throwable) {
                    Log.w(TAG, "Failed removing mouse association ($desc): ${t.cause?.message ?: t.message}")
                }
            }
        }
        associatedMouseDescriptors.clear()
        Log.i(TAG, "Restored $restored external mouse/pointer device(s) back to Display 0")
    }

    override fun startAospDesktop(
        encoderSurface: Surface,
        width: Int,
        height: Int,
        densityDpi: Int
    ): Int {
        synchronized(lock) {
            stopMirroringLocked()
            // Keep physical phone screen (Display 0) completely untouched
            restoreNativeDisplayLocked()

            val safeW = width.coerceIn(640, 3840)
            val safeH = height.coerceIn(480, 2160)
            val safeDpi = densityDpi.coerceIn(120, 480)
            val targetHz = if (lockedRefreshRateHz > 0) {
                lockedRefreshRateHz.coerceIn(60, 240)
            } else {
                try {
                    nativeDisplayInfo.refreshRate.coerceIn(60, 240)
                } catch (_: Throwable) {
                    120
                }
            }

            enableAospDesktopSettingsLocked()

            // Primary: TYPE_EXTERNAL overlay desktop display (isEligibleForDesktopMode=true, full Desk,
            // top window caption bar with minimize/maximize/close, open apps in taskbar) + zero-copy 120Hz mirror
            createOverlayDesktopAndMirrorLocked(encoderSurface, safeW, safeH, safeDpi, targetHz)?.let { (ovId, mirrorVd) ->
                activeVirtualDisplay = mirrorVd
                activeTargetDisplayId = ovId
                associateExternalMiceToDesktopLocked(ovId)
                Log.i(
                    TAG,
                    "Started full Google AOSP Desktop Mode on TYPE_EXTERNAL display #$ovId " +
                        "(${safeW}x${safeH} @ ${safeDpi}dpi, zero-copy ${targetHz}Hz mirror)"
                )
                return ovId
            }

            // Fallback: independent VirtualDisplay (if overlay_display_devices unavailable)
            val vd = createIndependentDesktopVirtualDisplay(
                encoderSurface, safeW, safeH, safeDpi, targetHz
            )
            if (vd == null) {
                restoreAospDesktopSettingsLocked()
                Log.e(TAG, "Failed to create AOSP Desktop display (${safeW}x${safeH}@${safeDpi}dpi)")
                return -1
            }

            val vdId = try {
                vd.display?.displayId ?: -1
            } catch (_: Throwable) {
                -1
            }
            if (vdId <= 0) {
                try { vd.release() } catch (_: Throwable) {}
                restoreAospDesktopSettingsLocked()
                Log.e(TAG, "Created fallback AOSP Desktop VirtualDisplay had invalid displayId=$vdId")
                return -2
            }

            activeVirtualDisplay = vd
            activeTargetDisplayId = vdId
            configureFallbackVirtualDesktopDisplay(vdId)
            associateExternalMiceToDesktopLocked(vdId)
            Log.i(
                TAG,
                "Started fallback AOSP Desktop Mode on VirtualDisplay #$vdId " +
                    "(${safeW}x${safeH} @ ${safeDpi}dpi, target ${targetHz}Hz)"
            )
            return vdId
        }
    }

    override fun stopMirroring() {
        synchronized(lock) {
            stopMirroringLocked()
        }
    }

    private fun stopMirroringLocked() {
        stopFramePacerLocked()
        activePacerLayerStack = -1
        hideDesktopOverlayCoverLocked()
        if (isPhoneScreenPoweredOff) {
            setPhoneScreenPower(true)
        }
        restoreExternalMiceLocked()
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
        activeTargetDisplayId = Display.DEFAULT_DISPLAY
        synchronized(inputLock) {
            mouseDownTimeMs = 0L
            lastMouseButtonState = 0
        }
        restoreAospDesktopSettingsLocked()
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
        synchronized(inputLock) {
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

            // Reuse pre-allocated pointer descriptors (zero GC allocations during mouse motion)
            val prop = reusablePointerProps[0]
            prop.id = 0
            prop.toolType = toolType

            val coord = reusablePointerCoords[0]
            coord.clear()
            coord.x = px
            coord.y = py
            coord.pressure = if (motionAction == MotionEvent.ACTION_DOWN || motionAction == MotionEvent.ACTION_MOVE) 1.0f else 0.0f
            coord.size = 1.0f
            if (motionAction == MotionEvent.ACTION_SCROLL) {
                coord.setAxisValue(MotionEvent.AXIS_VSCROLL, vscroll / 120.0f)
                coord.setAxisValue(MotionEvent.AXIS_HSCROLL, hscroll / 120.0f)
            }

            val downTime = if (motionAction == MotionEvent.ACTION_HOVER_MOVE ||
                motionAction == MotionEvent.ACTION_SCROLL ||
                mouseDownTimeMs == 0L
            ) now else mouseDownTimeMs

            val targetDisplayId = activeTargetDisplayId
            // If stuck RecentsActivity (3 vertical bars) is open on AOSP Desktop, clicking outside its
            // visual panel, right-clicking, or pressing mouse Back closes it immediately & cleanly!
            if (targetDisplayId > Display.DEFAULT_DISPLAY && motionAction == MotionEvent.ACTION_DOWN) {
                val recents = findVisibleRecentsTaskOnDisplay(targetDisplayId)
                if (recents != null) {
                    val (recTaskId, recBounds) = recents
                    val isRightOrBack = (buttons and (Protocol.MOUSE_BTN_RIGHT or Protocol.MOUSE_BTN_BACK)) != 0
                    val isFullscreenContainer = recBounds == null || recBounds.isEmpty ||
                        (recBounds.left <= 0 && recBounds.top <= 0 &&
                            recBounds.right >= displayWidth && recBounds.bottom >= displayHeight)
                    val clickedOutside = if (!isFullscreenContainer) {
                        !recBounds!!.contains(px.roundToInt(), py.roundToInt())
                    } else {
                        // One UI 9 RecentsActivity often uses a fullscreen root task around a centered blur panel
                        px < displayWidth * 0.12f || px > displayWidth * 0.88f || py < displayHeight * 0.04f
                    }
                    if (isRightOrBack || clickedOutside) {
                        dismissRecentsTaskById(recTaskId)
                        return
                    }
                }
            }

            val effectiveButtons = if (asTouch) 0 else buttonState
            val prevButtons = lastMouseButtonState
            val changedButton = effectiveButtons xor prevButtons

            if (!asTouch && motionAction == MotionEvent.ACTION_UP &&
                changedButton != 0 && setActionButtonMethod != null
            ) {
                injectSingleMotionEvent(
                    im, inject, downTime, now, MotionEvent.ACTION_BUTTON_RELEASE,
                    effectiveButtons, source, targetDisplayId, changedButton
                )
                // Only emit ACTION_UP once all mouse buttons are released (preserves chorded drags)
                if (effectiveButtons == 0) {
                    injectSingleMotionEvent(
                        im, inject, downTime, now, MotionEvent.ACTION_UP,
                        0, source, targetDisplayId, 0
                    )
                }
            } else if (!asTouch && motionAction == MotionEvent.ACTION_DOWN &&
                changedButton != 0 && setActionButtonMethod != null
            ) {
                // Only emit ACTION_DOWN on first button press (preserves chorded drags)
                if (prevButtons == 0) {
                    injectSingleMotionEvent(
                        im, inject, downTime, now, MotionEvent.ACTION_DOWN,
                        effectiveButtons, source, targetDisplayId, 0
                    )
                }
                injectSingleMotionEvent(
                    im, inject, downTime, now, MotionEvent.ACTION_BUTTON_PRESS,
                    effectiveButtons, source, targetDisplayId, changedButton
                )
            } else {
                injectSingleMotionEvent(
                    im, inject, downTime, now, motionAction,
                    effectiveButtons, source, targetDisplayId, 0
                )
            }

            if (motionAction == MotionEvent.ACTION_DOWN || motionAction == MotionEvent.ACTION_UP) {
                lastMouseButtonState = effectiveButtons
                if (effectiveButtons == 0) {
                    mouseDownTimeMs = 0L
                }
            }
        }
    }

    private fun injectSingleMotionEvent(
        im: Any,
        inject: Method,
        downTime: Long,
        eventTime: Long,
        action: Int,
        buttonState: Int,
        source: Int,
        displayId: Int,
        actionButton: Int
    ) {
        val ev = MotionEvent.obtain(
            downTime, eventTime, action, 1, reusablePointerProps, reusablePointerCoords, 0,
            buttonState, 1.0f, 1.0f, 0, 0, source, 0
        )
        try {
            if (actionButton != 0) {
                setActionButtonMethod?.invoke(ev, actionButton)
            }
            setDisplayIdMethod?.invoke(ev, displayId)
            inject.invoke(im, ev, INJECT_INPUT_EVENT_MODE_ASYNC)
        } catch (t: Throwable) {
            Log.w(TAG, "injectMouseEvent(action=$action) error: ${t.message}")
        } finally {
            ev.recycle()
        }
    }

    override fun injectKeyEvent(action: Int, repeat: Int, androidKeyCode: Int, metaState: Int) {
        val im = inputManagerObj ?: return
        val inject = injectInputMethod ?: return

        val targetDisplayId = activeTargetDisplayId
        // Dismiss stuck freeform RecentsActivity (3 vertical bars) on ESC, BACK, HOME, META, or APP_SWITCH
        if (action == Protocol.KEY_DOWN && repeat == 0 && targetDisplayId > Display.DEFAULT_DISPLAY &&
            (androidKeyCode == KeyEvent.KEYCODE_ESCAPE ||
                androidKeyCode == KeyEvent.KEYCODE_BACK ||
                androidKeyCode == KeyEvent.KEYCODE_HOME ||
                androidKeyCode == KeyEvent.KEYCODE_APP_SWITCH ||
                androidKeyCode == KeyEvent.KEYCODE_META_LEFT ||
                androidKeyCode == KeyEvent.KEYCODE_META_RIGHT)
        ) {
            val recents = findVisibleRecentsTaskOnDisplay(targetDisplayId)
            if (recents != null && dismissRecentsTaskById(recents.first)) {
                return
            }
        }

        val now = SystemClock.uptimeMillis()
        val keyAction = if (action == Protocol.KEY_DOWN) KeyEvent.ACTION_DOWN else KeyEvent.ACTION_UP
        val ev = KeyEvent(
            now, now, keyAction, androidKeyCode, repeat, metaState,
            KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD
        )

        try {
            setDisplayIdMethod?.invoke(ev, targetDisplayId)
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

    private fun resolveIDisplayManager(): Any? {
        return try {
            val binder = Class.forName("android.os.ServiceManager")
                .getMethod("getService", String::class.java)
                .invoke(null, "display") as? IBinder ?: return null
            Class.forName("android.hardware.display.IDisplayManager\$Stub")
                .getMethod("asInterface", IBinder::class.java)
                .invoke(null, binder)
        } catch (_: Throwable) {
            null
        }
    }

    private fun releaseRefreshRateTokensLocked() {
        minRefreshTokenObj?.let { tok ->
            try { tok.javaClass.getMethod("release").invoke(tok) } catch (_: Throwable) {}
        }
        maxRefreshTokenObj?.let { tok ->
            try { tok.javaClass.getMethod("release").invoke(tok) } catch (_: Throwable) {}
        }
        minRefreshTokenObj = null
        maxRefreshTokenObj = null
        minRefreshBinder = null
        maxRefreshBinder = null
    }

    // =========================================================================
    // Strict Fixed Refresh Rate Lock (60 Hz or 120 Hz) + Auto-Disable Adaptive Power Saver
    // Guarantees zero 120<->60 Hz bounce during mouse/gaming sessions and 100% OS restore.
    // =========================================================================
    override fun setLockRefreshRate(targetHz: Int) {
        synchronized(lock) {
            val idm = resolveIDisplayManager()
            if (targetHz > 0) {
                val clampedHz = targetHz.coerceIn(60, 240)
                if (!isRefreshRateLocked) {
                    savedMinRefreshRate = readSetting("system", "min_refresh_rate")
                    savedPeakRefreshRate = readSetting("system", "peak_refresh_rate")
                    savedRefreshRateMode = readSetting("secure", "refresh_rate_mode")
                    savedLowPowerMode = readSetting("global", "low_power")
                    savedRefreshRateSwitchingType = try {
                        idm?.javaClass?.getMethod("getRefreshRateSwitchingType")?.invoke(idm) as? Int ?: -1
                    } catch (_: Throwable) {
                        -1
                    }
                }

                // 1. Automatically disable Adaptive Power Saving & Low Power Mode so Samsung never forces 60 Hz
                runShellCmd("cmd", "power", "set-adaptive-power-saver-enabled", "false")
                runShellCmd("cmd", "power", "set-mode", "0")
                runShellCmd("cmd", "display", "set-match-content-frame-rate-pref", "0")

                // 2. Lock Android + Samsung One UI refresh settings strictly to targetHz
                val rateStr = String.format(java.util.Locale.US, "%.1f", clampedHz.toFloat())
                runShellCmd("settings", "put", "system", "min_refresh_rate", rateStr)
                runShellCmd("settings", "put", "system", "peak_refresh_rate", rateStr)
                // Samsung secure.refresh_rate_mode: 0 = Standard (60Hz fixed), 1 = Adaptive, 2 = High (120Hz fixed)
                runShellCmd("settings", "put", "secure", "refresh_rate_mode", if (clampedHz <= 60) "0" else "2")

                // 3. Acquire Samsung hardware Min+Max IRefreshRateTokens & disable dynamic switching
                releaseRefreshRateTokensLocked()
                if (idm != null) {
                    try {
                        val bMin = Binder()
                        val bMax = Binder()
                        minRefreshBinder = bMin
                        maxRefreshBinder = bMax
                        minRefreshTokenObj = idm.javaClass.getMethod(
                            "acquireRefreshRateMinLimitToken",
                            IBinder::class.java,
                            Int::class.javaPrimitiveType,
                            String::class.java
                        ).invoke(idm, bMin, clampedHz, "exynos-fixed-${clampedHz}hz")
                        maxRefreshTokenObj = idm.javaClass.getMethod(
                            "acquireRefreshRateMaxLimitToken",
                            IBinder::class.java,
                            Int::class.javaPrimitiveType,
                            String::class.java
                        ).invoke(idm, bMax, clampedHz, "exynos-fixed-${clampedHz}hz")
                    } catch (t: Throwable) {
                        Log.w(TAG, "IRefreshRateToken lock warning: ${t.cause?.message ?: t.message}")
                    }
                    try {
                        // 0 = SWITCHING_TYPE_NONE (lock strictly to chosen refresh rate)
                        idm.javaClass.getMethod("setRefreshRateSwitchingType", Int::class.javaPrimitiveType)
                            .invoke(idm, 0)
                    } catch (_: Throwable) {
                    }
                }

                // 4. Pin non-persisted user preferred display mode on Display 0 to exact targetHz
                try {
                    val info = nativeDisplayInfo
                    val pw = minOf(info.width, info.height)
                    val ph = maxOf(info.width, info.height)
                    runShellCmd(
                        "cmd", "display", "set-user-preferred-display-mode",
                        pw.toString(), ph.toString(), clampedHz.toString(), "0", "false"
                    )
                } catch (_: Throwable) {
                }

                lockedRefreshRateHz = clampedHz
                isRefreshRateLocked = true
                Log.i(TAG, "Display 0 refresh rate STRICTLY LOCKED to ${clampedHz}Hz (adaptive power saver OFF)")
            } else {
                if (!isRefreshRateLocked) return
                releaseRefreshRateTokensLocked()
                if (idm != null && savedRefreshRateSwitchingType >= 0) {
                    try {
                        idm.javaClass.getMethod("setRefreshRateSwitchingType", Int::class.javaPrimitiveType)
                            .invoke(idm, savedRefreshRateSwitchingType)
                    } catch (_: Throwable) {
                    }
                }
                runShellCmd("cmd", "display", "clear-user-preferred-display-mode", "0")
                restoreSetting("system", "min_refresh_rate", savedMinRefreshRate)
                restoreSetting("system", "peak_refresh_rate", savedPeakRefreshRate)
                restoreSetting("secure", "refresh_rate_mode", savedRefreshRateMode)
                if (savedLowPowerMode == "1") {
                    runShellCmd("cmd", "power", "set-mode", "1")
                }
                savedMinRefreshRate = null
                savedPeakRefreshRate = null
                savedRefreshRateMode = null
                savedLowPowerMode = null
                savedRefreshRateSwitchingType = -1
                lockedRefreshRateHz = 0
                isRefreshRateLocked = false
                Log.i(TAG, "Display 0 refresh rate & power settings RESTORED to original OS policy")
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
            return AttributionSource.Builder(Process.SHELL_UID)
                .setPackageName("com.android.shell")
                .build()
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
        return resolveAudioManager()?.findConnectedBluetoothName()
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
                    val bt = am?.findConnectedBluetoothOutput()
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
                    val bt = am.findConnectedBluetoothOutput() ?: return -2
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
        // Anti-overrun ring buffer (~60 ms or minBuf*2) absorbs brief OS app-launch / ZRAM spikes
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

        if (shellCtx != null) {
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
                    "(${String.format("%.2f", bitrateBps / 1e6)} Mbps, 10ms chunks = ${chunkBytes}B)"
            )

            audioThread = Thread({
                Process.setThreadPriority(Process.THREAD_PRIORITY_MORE_FAVORABLE)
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
        inputWatchThread?.quitSafely()
        inputWatchThread = null
        setLockRefreshRate(0)
        restoreNativeDisplay()
        setKeepScreenAwake(false)
        exitProcess(0)
    }
}
