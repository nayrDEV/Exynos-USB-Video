package com.nayrdev.exynosdisplay

import android.app.ActivityOptions
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.hardware.usb.UsbAccessory
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.view.Surface
import androidx.core.content.ContextCompat
import java.io.FileInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Foreground service hosting the zero-copy mirror + Studio Lossless LPCM audio pipeline:
 *   Video: Display 0 -> Shizuku VirtualDisplay -> Exynos MFC HEVC Surface -> USB AOA Bulk
 *   Audio: Shizuku REMOTE_SUBMIX (48kHz 32-bit Float / 16-bit LPCM) -> Pipe -> USB AOA Bulk
 *   Power: Keeps phone screen awake automatically while streaming; restores on disconnect.
 */
class MirrorForegroundService : Service() {
    companion object {
        private const val TAG = "MirrorFgSvc"
        private const val CHANNEL_ID = "exynos_mirror_channel"
        private const val NOTIF_ID = 1001

        const val ACTION_START_ACCESSORY = "com.nayrdev.exynosdisplay.ACTION_START_ACCESSORY"
        const val ACTION_STOP = "com.nayrdev.exynosdisplay.ACTION_STOP"
        const val ACTION_TOGGLE_BENCHMARK = "com.nayrdev.exynosdisplay.ACTION_TOGGLE_BENCHMARK"
        const val ACTION_UPDATE_SETTINGS = "com.nayrdev.exynosdisplay.ACTION_UPDATE_SETTINGS"
        const val ACTION_UPDATE_AUDIO_ROUTE = "com.nayrdev.exynosdisplay.ACTION_UPDATE_AUDIO_ROUTE"
        const val ACTION_CYCLE_AUDIO_ROUTE = "com.nayrdev.exynosdisplay.ACTION_CYCLE_AUDIO_ROUTE"
        const val ACTION_DISMISS_RECENTS = "com.nayrdev.exynosdisplay.ACTION_DISMISS_RECENTS"
        const val ACTION_TOGGLE_PHONE_SCREEN = "com.nayrdev.exynosdisplay.ACTION_TOGGLE_PHONE_SCREEN"
        const val ACTION_TOGGLE_PERFORMANCE_MODE = "com.nayrdev.exynosdisplay.ACTION_TOGGLE_PERFORMANCE_MODE"
        const val ACTION_TOGGLE_FRAME_PACER = "com.nayrdev.exynosdisplay.ACTION_TOGGLE_FRAME_PACER"
        const val ACTION_REASSERT_MENU_LOCK = "com.nayrdev.exynosdisplay.ACTION_REASSERT_MENU_LOCK"
        const val EXTRA_BITRATE_MBPS = "extra_bitrate_mbps"

        const val AOSP_DESKTOP_WIDTH = 1920
        const val AOSP_DESKTOP_HEIGHT = 1080
        const val AOSP_DESKTOP_DPI = 200

        @Volatile
        var currentState: StreamTelemetry = StreamTelemetry()
            private set

        @Volatile
        var configuredBitrateMbps: Int = 120

        @Volatile
        var configuredTargetFps: Int = 120

        @Volatile
        var configuredUseVbr: Boolean = true

        @Volatile
        var configuredDisplayMode: Int = Protocol.DISPLAY_MODE_NATIVE

        @Volatile
        var configuredAudioRoute: Int = Protocol.AUDIO_ROUTE_USB_PC

        @Volatile
        var configuredLockPhoneToApp: Boolean = true

        @Volatile
        var configuredPerformanceMode: Boolean = false

        @Volatile
        var configuredFramePacer: Boolean = true
    }

    data class StreamTelemetry(
        val active: Boolean = false,
        val status: String = "Idle (0% CPU — waiting for USB AOA)",
        val width: Int = 0,
        val height: Int = 0,
        val fps: Int = 0,
        val bitrateMbps: Int = 120,
        val useVbr: Boolean = true,
        val displayMode: Int = Protocol.DISPLAY_MODE_NATIVE,
        val virtualDisplayId: Int = Display.DEFAULT_DISPLAY,
        val audioRoute: Int = Protocol.AUDIO_ROUTE_USB_PC,
        val audioActive: Boolean = false,
        val audioLabel: String = "USB (PC) — 48kHz Lossless",
        val codecName: String = "",
        val framesSent: Long = 0,
        val benchmarkVisible: Boolean = false,
        val phoneScreenOff: Boolean = false,
        val lockPhoneToApp: Boolean = true,
        val performanceMode: Boolean = false,
        val framePacerEnabled: Boolean = true
    )

    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "exynos-mirror-ctrl").apply { isDaemon = true }
    }
    private val recentsWatcher: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "exynos-recents-watch").apply { isDaemon = true }
    }
    private var recentsWatchTask: ScheduledFuture<*>? = null
    private val lastRecentsDismissMs = AtomicLong(0L)
    private val lastDismissedRecentsTaskId = AtomicLong(-1L)

    private val mainHandler = Handler(Looper.getMainLooper())
    private val isStreaming = AtomicBoolean(false)
    private val audioPipeRunning = AtomicBoolean(false)

    private lateinit var usbManager: UsbManager
    private lateinit var displayManager: DisplayManager
    private lateinit var powerManager: PowerManager
    private lateinit var shizukuBridge: ShizukuBridge
    private lateinit var benchmarkOverlay: BenchmarkOverlay
    private lateinit var recentsCloseOverlay: DesktopRecentsCloseOverlay

    private var wakeLock: PowerManager.WakeLock? = null
    private var transport: UsbAoaTransport? = null
    private var encoder: HevcLowLatencyEncoder? = null
    private var encoderSurface: Surface? = null
    private var audioReadPfd: ParcelFileDescriptor? = null
    private var audioReadThread: Thread? = null
    @Volatile
    private var lastAudioConfigPayload: ByteArray? = null
    private var activeAudioLabel: String = "Off"

    private var activeDisplayInfo: DisplayMetricsInfo? = null
    private var lastRotation: Int = -1
    private var lastWidth: Int = 0
    private var lastHeight: Int = 0
    private var appliedDisplayMode: Int = Protocol.DISPLAY_MODE_NATIVE
    private var appliedBitrateMbps: Int = 120
    private var appliedTargetFps: Int = 120
    private var appliedUseVbr: Boolean = true
    private var activeVirtualDisplayId: Int = Display.DEFAULT_DISPLAY
    @Volatile
    private var isSwitchingMode: Boolean = false

    private val usbDetachReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                UsbManager.ACTION_USB_ACCESSORY_DETACHED -> {
                    Log.i(TAG, "USB_ACCESSORY_DETACHED broadcast received; stopping mirror cleanly")
                    worker.execute { teardownSession("USB cable detached") }
                }
                Intent.ACTION_SCREEN_ON -> {
                    if (currentState.phoneScreenOff) {
                        currentState = currentState.copy(phoneScreenOff = false)
                        worker.execute {
                            try { shizukuBridge.service?.setPhoneScreenPower(true) } catch (_: Throwable) {}
                        }
                    }
                }
            }
        }
    }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) {
            if (displayId != Display.DEFAULT_DISPLAY || !isStreaming.get()) return
            worker.execute { checkOrientationChange() }
        }
    }

    override fun onCreate() {
        super.onCreate()
        usbManager = getSystemService(Context.USB_SERVICE) as UsbManager
        displayManager = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        shizukuBridge = ShizukuBridge(packageName)
        benchmarkOverlay = BenchmarkOverlay(this)
        recentsCloseOverlay = DesktopRecentsCloseOverlay(this) {
            lastRecentsDismissMs.set(SystemClock.uptimeMillis())
            worker.execute {
                try {
                    shizukuBridge.service?.dismissDesktopRecents()
                } catch (t: Throwable) {
                    Log.w(TAG, "dismissDesktopRecents from overlay warning: ${t.message}")
                }
            }
        }

        createNotificationChannel()
        val filter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_ACCESSORY_DETACHED)
            addAction(Intent.ACTION_SCREEN_ON)
        }
        ContextCompat.registerReceiver(this, usbDetachReceiver, filter, ContextCompat.RECEIVER_EXPORTED)
        displayManager.registerDisplayListener(displayListener, mainHandler)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                worker.execute { teardownSession("Stopped by user") }
                return START_NOT_STICKY
            }

            ACTION_TOGGLE_BENCHMARK -> {
                mainHandler.post {
                    val vis = benchmarkOverlay.toggle()
                    currentState = currentState.copy(benchmarkVisible = vis)
                }
                return START_NOT_STICKY
            }

            ACTION_UPDATE_SETTINGS -> {
                if (isStreaming.get()) {
                    worker.execute { applyLiveSettingsChange() }
                }
                return START_NOT_STICKY
            }

            ACTION_UPDATE_AUDIO_ROUTE -> {
                if (isStreaming.get()) {
                    worker.execute { applyLiveAudioRouteOnly() }
                }
                return START_NOT_STICKY
            }

            ACTION_CYCLE_AUDIO_ROUTE -> {
                worker.execute {
                    val priv = shizukuBridge.service
                    val btConnected = try { !priv?.connectedBluetoothAudioName.isNullOrEmpty() } catch (_: Throwable) { false }
                    configuredAudioRoute = when (configuredAudioRoute) {
                        Protocol.AUDIO_ROUTE_USB_PC -> Protocol.AUDIO_ROUTE_PHONE
                        Protocol.AUDIO_ROUTE_PHONE -> if (btConnected) Protocol.AUDIO_ROUTE_BLUETOOTH else Protocol.AUDIO_ROUTE_USB_PC
                        else -> Protocol.AUDIO_ROUTE_USB_PC
                    }
                    if (isStreaming.get()) {
                        applyLiveAudioRouteOnly()
                    } else {
                        priv?.let { applyAudioRouteLocked(it, null) }
                    }
                }
                return START_NOT_STICKY
            }

            ACTION_DISMISS_RECENTS -> {
                lastRecentsDismissMs.set(SystemClock.uptimeMillis())
                mainHandler.post { recentsCloseOverlay.hide() }
                worker.execute {
                    try {
                        shizukuBridge.service?.dismissDesktopRecents()
                    } catch (t: Throwable) {
                        Log.w(TAG, "dismissDesktopRecents warning: ${t.message}")
                    }
                }
                return START_NOT_STICKY
            }

            ACTION_TOGGLE_PHONE_SCREEN -> {
                worker.execute {
                    val priv = shizukuBridge.service ?: return@execute
                    val wantOff = !currentState.phoneScreenOff
                    val rc = try {
                        priv.setPhoneScreenPower(!wantOff)
                    } catch (_: Throwable) {
                        -1
                    }
                    if (rc == 0) {
                        currentState = currentState.copy(phoneScreenOff = wantOff)
                    }
                }
                return START_NOT_STICKY
            }

            ACTION_TOGGLE_PERFORMANCE_MODE -> {
                worker.execute {
                    val enablePerf = !configuredPerformanceMode
                    configuredPerformanceMode = enablePerf
                    configuredFramePacer = !enablePerf
                    val priv = shizukuBridge.service
                    if (priv != null && isStreaming.get()) {
                        try { priv.setFramePacerEnabled(configuredFramePacer) } catch (_: Throwable) {}
                        if (enablePerf) {
                            stopDesktopRecentsWatcher()
                            val rc = try { priv.setPhoneScreenPower(false) } catch (_: Throwable) { -1 }
                            currentState = currentState.copy(
                                performanceMode = true,
                                framePacerEnabled = false,
                                phoneScreenOff = (rc == 0)
                            )
                        } else {
                            try { priv.setPhoneScreenPower(true) } catch (_: Throwable) {}
                            if (appliedDisplayMode == Protocol.DISPLAY_MODE_AOSP_DESKTOP) {
                                startDesktopRecentsWatcher()
                            }
                            currentState = currentState.copy(
                                performanceMode = false,
                                framePacerEnabled = true,
                                phoneScreenOff = false
                            )
                        }
                        // Live-switch USB audio precision: 16-bit LPCM (1.54 Mbps) in Performance Mode
                        // vs 32-bit IEEE Float (3.07 Mbps) in Normal Mode without interrupting video
                        val aoa = transport
                        if (aoa != null && configuredAudioRoute == Protocol.AUDIO_ROUTE_USB_PC) {
                            startAudioPipeline(priv, aoa)
                            try { priv.setAudioOutputRoute(Protocol.AUDIO_ROUTE_USB_PC) } catch (_: Throwable) {}
                        }
                        activeDisplayInfo?.let { updateActiveNotification(it) }
                    } else {
                        currentState = currentState.copy(
                            performanceMode = enablePerf,
                            framePacerEnabled = configuredFramePacer
                        )
                    }
                }
                return START_NOT_STICKY
            }

            ACTION_TOGGLE_FRAME_PACER -> {
                worker.execute {
                    val wantPacer = !configuredFramePacer
                    configuredFramePacer = wantPacer
                    if (wantPacer) {
                        configuredPerformanceMode = false
                    }
                    val priv = shizukuBridge.service
                    if (priv != null && isStreaming.get()) {
                        try { priv.setFramePacerEnabled(wantPacer) } catch (_: Throwable) {}
                    }
                    currentState = currentState.copy(
                        framePacerEnabled = wantPacer,
                        performanceMode = configuredPerformanceMode
                    )
                }
                return START_NOT_STICKY
            }

            ACTION_REASSERT_MENU_LOCK -> {
                if (isStreaming.get() && configuredLockPhoneToApp &&
                    appliedDisplayMode == Protocol.DISPLAY_MODE_AOSP_DESKTOP
                ) {
                    mainHandler.postDelayed({ bringAppMenuToPhoneDisplay() }, 180L)
                }
                return START_NOT_STICKY
            }

            ACTION_START_ACCESSORY, null -> {
                val gate = ExynosXclipseValidator.validate()
                if (!gate.isSupported) {
                    Log.e(TAG, "Refusing to start on unsupported hardware: ${gate.reason}")
                    currentState = StreamTelemetry(active = false, status = "BLOCKED: ${gate.reason}")
                    stopSelf()
                    return START_NOT_STICKY
                }

                val requestedMbps = intent?.getIntExtra(EXTRA_BITRATE_MBPS, configuredBitrateMbps)
                    ?: configuredBitrateMbps
                configuredBitrateMbps = requestedMbps.coerceIn(20, 120)

                val accessory = intent.getUsbAccessoryExtra() ?: usbManager.accessoryList?.firstOrNull()
                if (accessory == null) {
                    Log.w(TAG, "No USB AOA accessory present")
                    currentState = StreamTelemetry(active = false, status = "No USB AOA accessory attached")
                    stopSelf()
                    return START_NOT_STICKY
                }

                promoteToForeground("Connecting Exynos USB Video mirror...")
                worker.execute { startSession(accessory) }
            }
        }
        return START_NOT_STICKY
    }

    @Suppress("DEPRECATION")
    private fun acquireKeepAwake(priv: IPrivilegedDisplayService) {
        try {
            priv.setKeepScreenAwake(true)
        } catch (t: Throwable) {
            Log.w(TAG, "setKeepScreenAwake(true) warning: ${t.message}")
        }
        try {
            if (wakeLock?.isHeld != true) {
                wakeLock = powerManager.newWakeLock(
                    PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ON_AFTER_RELEASE,
                    "exynosdisplay:mirror_awake"
                ).apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "WakeLock acquire warning: ${t.message}")
        }
    }

    private fun releaseKeepAwake(priv: IPrivilegedDisplayService?) {
        try {
            wakeLock?.let { wl -> if (wl.isHeld) wl.release() }
        } catch (_: Throwable) {
        }
        wakeLock = null
        try {
            priv?.setKeepScreenAwake(false)
        } catch (_: Throwable) {
        }
    }

    private fun startSession(accessory: UsbAccessory) {
        teardownPipelineOnly()

        if (!usbManager.hasPermission(accessory)) {
            Log.e(TAG, "Missing USB permission for accessory ${accessory.model}")
            updateState(active = false, status = "USB accessory permission not granted")
            stopForegroundAndSelf()
            return
        }

        updateState(active = false, status = "Binding Shizuku (uid=2000)...")
        val priv = shizukuBridge.bindBlocking(timeoutMs = 6000L)
        if (priv == null) {
            updateState(
                active = false,
                status = "Shizuku unavailable — start Shizuku & grant permission in app"
            )
            stopForegroundAndSelf()
            return
        }

        // Prevent phone screen from ever dimming or locking while mirroring
        acquireKeepAwake(priv)

        val targetMode = configuredDisplayMode
        val info = prepareDisplayModeAndInfo(priv, targetMode, previousMode = Protocol.DISPLAY_MODE_NATIVE)
        if (info == null) {
            try { priv.restoreNativeDisplay() } catch (_: Throwable) {}
            releaseKeepAwake(priv)
            updateState(active = false, status = "Failed reading native display metrics")
            stopForegroundAndSelf()
            return
        }
        activeDisplayInfo = info
        lastRotation = info.rotation
        lastWidth = info.width
        lastHeight = info.height

        // Strictly lock Display 0 + VirtualDisplay to exact chosen refresh rate (60 Hz Fixo or 120 Hz Fixo)
        // and auto-disable Adaptive Power Saving so Samsung never bounces 120 <-> 60 Hz during gameplay
        try {
            priv.setLockRefreshRate(info.refreshRate)
        } catch (t: Throwable) {
            Log.w(TAG, "setLockRefreshRate(${info.refreshRate}) warning: ${t.message}")
        }

        val aoa = UsbAoaTransport(usbManager, accessory, object : UsbAoaTransport.Listener {
            override fun onKeyInput(action: Int, repeat: Int, androidKeyCode: Int, metaState: Int) {
                if (isSwitchingMode) return
                try {
                    shizukuBridge.service?.injectKeyEvent(action, repeat, androidKeyCode, metaState)
                } catch (_: Throwable) {
                }
            }

            override fun onIdrRequested() {
                encoder?.requestSyncFrame()
                lastAudioConfigPayload?.let { cfg ->
                    transport?.sendAudioConfig(cfg)
                }
            }

            override fun onBenchmarkToggle(mode: Int) {
                mainHandler.post {
                    val vis = when (mode) {
                        0 -> benchmarkOverlay.setVisible(false)
                        1 -> benchmarkOverlay.setVisible(true)
                        else -> benchmarkOverlay.toggle()
                    }
                    currentState = currentState.copy(benchmarkVisible = vis)
                }
            }

            override fun onRemoteStop() {
                worker.execute { teardownSession("Host receiver requested stop") }
            }

            override fun onDisconnected(reason: String) {
                worker.execute { teardownSession(reason) }
            }
        })

        if (!aoa.open()) {
            try { priv.setLockRefreshRate(0) } catch (_: Throwable) {}
            try { priv.restoreNativeDisplay() } catch (_: Throwable) {}
            releaseKeepAwake(priv)
            updateState(active = false, status = "Failed opening USB AOA Bulk endpoints")
            stopForegroundAndSelf()
            return
        }
        transport = aoa

        try {
            priv.setFramePacerEnabled(configuredFramePacer)
        } catch (_: Throwable) {
        }

        if (!startEncoderAndMirror(priv, info, aoa, targetMode)) {
            teardownSession("Failed to initialize Exynos HEVC pipeline")
            return
        }
        appliedDisplayMode = targetMode
        appliedBitrateMbps = configuredBitrateMbps
        appliedTargetFps = info.refreshRate
        appliedUseVbr = configuredUseVbr

        applyAudioRouteLocked(priv, aoa)

        isStreaming.set(true)
        updateActiveNotification(info)
        if (targetMode == Protocol.DISPLAY_MODE_AOSP_DESKTOP) {
            if (!configuredPerformanceMode) {
                startDesktopRecentsWatcher()
            } else {
                stopDesktopRecentsWatcher()
            }
            if (configuredLockPhoneToApp) {
                mainHandler.post { bringAppMenuToPhoneDisplay() }
            }
        } else {
            stopDesktopRecentsWatcher()
        }
        if (configuredPerformanceMode) {
            mainHandler.postDelayed({
                worker.execute {
                    if (isStreaming.get() && configuredPerformanceMode) {
                        val rc = try { shizukuBridge.service?.setPhoneScreenPower(false) ?: -1 } catch (_: Throwable) { -1 }
                        if (rc == 0) {
                            currentState = currentState.copy(phoneScreenOff = true)
                        }
                    }
                }
            }, 350L)
        }
        Log.i(
            TAG,
            "Zero-copy stream ACTIVE (mode=$targetMode, vd=$activeVirtualDisplayId): " +
                "${info.width}x${info.height}@${info.refreshRate}Hz | Audio=$activeAudioLabel"
        )
    }

    private fun startDesktopRecentsWatcher() {
        stopDesktopRecentsWatcher()
        recentsWatchTask = recentsWatcher.scheduleWithFixedDelay({
            if (!isStreaming.get() || isSwitchingMode || appliedDisplayMode != Protocol.DISPLAY_MODE_AOSP_DESKTOP) {
                mainHandler.post { recentsCloseOverlay.hide() }
                return@scheduleWithFixedDelay
            }
            val vdId = activeVirtualDisplayId
            if (vdId <= Display.DEFAULT_DISPLAY) return@scheduleWithFixedDelay
            val priv = shizukuBridge.service ?: return@scheduleWithFixedDelay
            val bounds = try {
                priv.desktopRecentsBounds
            } catch (_: Throwable) {
                null
            }
            if (bounds != null && bounds.size >= 5) {
                val taskId = bounds[0].toLong()
                val sinceDismiss = SystemClock.uptimeMillis() - lastRecentsDismissMs.get()
                if (sinceDismiss < 600L && taskId == lastDismissedRecentsTaskId.get()) {
                    return@scheduleWithFixedDelay
                }
                lastDismissedRecentsTaskId.set(taskId)
                mainHandler.post {
                    recentsCloseOverlay.show(vdId, bounds[1], bounds[2], bounds[3], bounds[4])
                }
            } else {
                if (recentsCloseOverlay.isShowing) {
                    mainHandler.post { recentsCloseOverlay.hide() }
                }
            }
        }, 500L, 800L, TimeUnit.MILLISECONDS)
    }

    private fun stopDesktopRecentsWatcher() {
        recentsWatchTask?.cancel(false)
        recentsWatchTask = null
        mainHandler.post { recentsCloseOverlay.hide() }
    }

    private fun bringAppMenuToPhoneDisplay() {
        if (!powerManager.isInteractive) return
        try {
            val intent = Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
            }
            val opts = ActivityOptions.makeBasic()
                .setLaunchDisplayId(Display.DEFAULT_DISPLAY)
                .toBundle()
            startActivity(intent, opts)
        } catch (t: Throwable) {
            Log.w(TAG, "bringAppMenuToPhoneDisplay direct warning: ${t.message}")
        }
        // Reinforce via uid=2000 shell so Android 14-17 Background Activity Launch rules never block menu lock
        val component = "$packageName/${MainActivity::class.java.name}"
        worker.execute {
            try {
                shizukuBridge.service?.bringAppMenuToDisplay0(component)
            } catch (_: Throwable) {
            }
        }
    }

    private fun prepareDisplayModeAndInfo(
        priv: IPrivilegedDisplayService,
        targetMode: Int,
        previousMode: Int
    ): DisplayMetricsInfo? {
        when (targetMode) {
            Protocol.DISPLAY_MODE_16X9 -> {
                try {
                    priv.setAspectMode(true)
                    Thread.sleep(250)
                } catch (t: Throwable) {
                    Log.w(TAG, "Failed enabling SmartView 16:9 mode: ${t.message}")
                }
            }

            Protocol.DISPLAY_MODE_AOSP_DESKTOP -> {
                // Physical screen stays untouched in AOSP Desktop mode
                if (previousMode == Protocol.DISPLAY_MODE_16X9) {
                    try {
                        priv.restoreNativeDisplay()
                        Thread.sleep(250)
                    } catch (t: Throwable) {
                        Log.w(TAG, "Restore native display before AOSP Desktop warning: ${t.message}")
                    }
                }
            }

            else -> {
                if (previousMode == Protocol.DISPLAY_MODE_16X9) {
                    try {
                        priv.setAspectMode(false)
                        Thread.sleep(250)
                    } catch (t: Throwable) {
                        Log.w(TAG, "Restore native display warning: ${t.message}")
                    }
                }
            }
        }

        val nativeInfo = try {
            priv.nativeDisplayInfo
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to query native display info", t)
            return null
        }

        val maxSupportedHz = nativeInfo.refreshRate.coerceAtLeast(60)
        val lockedHz = if (configuredTargetFps <= 60) 60 else configuredTargetFps.coerceAtMost(maxSupportedHz)

        return if (targetMode == Protocol.DISPLAY_MODE_AOSP_DESKTOP) {
            DisplayMetricsInfo(
                AOSP_DESKTOP_WIDTH,
                AOSP_DESKTOP_HEIGHT,
                lockedHz,
                Surface.ROTATION_0,
                AOSP_DESKTOP_DPI
            )
        } else {
            DisplayMetricsInfo(
                nativeInfo.width,
                nativeInfo.height,
                lockedHz,
                nativeInfo.rotation,
                nativeInfo.densityDpi
            )
        }
    }

    private fun startAudioPipeline(priv: IPrivilegedDisplayService, aoa: UsbAoaTransport) {
        stopAudioPipeline(priv)
        try {
            val pipe = ParcelFileDescriptor.createPipe()
            val readEnd = pipe[0]
            val writeEnd = pipe[1]

            // Performance Mode uses 16-bit LPCM (1.54 Mbps — half audio USB & RAM copy overhead);
            // Normal Mode uses 32-bit IEEE Float Studio Lossless (3.07 Mbps).
            val preferFloat = !configuredPerformanceMode
            val rc = priv.startAudioCapture(writeEnd, preferFloat)
            // Parent process closes its copy of writeEnd so EOF propagates cleanly
            try { writeEnd.close() } catch (_: Throwable) {}

            if (rc != 0) {
                Log.w(TAG, "REMOTE_SUBMIX audio capture returned rc=$rc; continuing video-only")
                try { readEnd.close() } catch (_: Throwable) {}
                activeAudioLabel = "Unavailable (rc=$rc)"
                return
            }

            audioReadPfd = readEnd
            audioPipeRunning.set(true)
            activeAudioLabel = "48kHz Studio LPCM"

            audioReadThread = Thread({
                Process.setThreadPriority(Process.THREAD_PRIORITY_MORE_FAVORABLE)
                val inp = FileInputStream(readEnd.fileDescriptor)
                try {
                    // 1. Read exact 12-byte exd_audio_config_t header from PrivilegedDisplayService
                    val cfgBuf = ByteArray(Protocol.AUDIO_CONFIG_SIZE)
                    if (!readFully(inp, cfgBuf, Protocol.AUDIO_CONFIG_SIZE)) {
                        return@Thread
                    }
                    val bb = ByteBuffer.wrap(cfgBuf).order(ByteOrder.LITTLE_ENDIAN)
                    val sr = bb.int
                    val ch = bb.get().toInt() and 0xFF
                    val fmt = bb.get()
                    val frameSamples = bb.short.toInt() and 0xFFFF
                    val bps = bb.int

                    val bytesPerSample = if (fmt == Protocol.AUDIO_FMT_F32LE) 4 else 2
                    val chunkBytes = frameSamples * ch * bytesPerSample
                    val fmtName = if (fmt == Protocol.AUDIO_FMT_F32LE) "32-bit Float" else "16-bit PCM"
                    activeAudioLabel = "${sr / 1000}kHz $fmtName (${String.format("%.2f", bps / 1e6)} Mbps)"
                    currentState = currentState.copy(audioActive = true, audioLabel = activeAudioLabel)

                    // Cache & send config header to Linux/Windows receiver
                    lastAudioConfigPayload = cfgBuf.copyOf()
                    aoa.sendAudioConfig(cfgBuf)

                    // 2. Forward 10ms uncompressed LPCM stereo chunks over USB Bulk IN with
                    // zero-packet silence skip (100ms hangover prevents cut-off clicks & saves 100% idle audio USB I/O)
                    val pcmBuf = ByteArray(chunkBytes)
                    var consecutiveSilentChunks = 0
                    val silenceHangoverChunks = 10 // 10 * 10ms = 100ms trailing tail
                    while (audioPipeRunning.get()) {
                        if (!readFully(inp, pcmBuf, chunkBytes)) {
                            break
                        }
                        if (Protocol.isSilentPcmChunk(pcmBuf, chunkBytes)) {
                            if (consecutiveSilentChunks >= silenceHangoverChunks) {
                                continue
                            }
                            consecutiveSilentChunks++
                        } else {
                            consecutiveSilentChunks = 0
                        }
                        aoa.sendAudioFrame(pcmBuf, 0, chunkBytes, SystemClock.elapsedRealtimeNanos())
                    }
                } catch (e: IOException) {
                    if (audioPipeRunning.get()) {
                        Log.i(TAG, "Audio pipe ended: ${e.message}")
                    }
                } finally {
                    try { inp.close() } catch (_: Throwable) {}
                }
            }, "audio-pipe-rx").apply {
                isDaemon = true
                start()
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Failed starting audio pipe", t)
            activeAudioLabel = "Error"
        }
    }

    private fun readFully(inp: FileInputStream, dst: ByteArray, len: Int): Boolean {
        var pos = 0
        while (pos < len) {
            val n = inp.read(dst, pos, len - pos)
            if (n <= 0) return false
            pos += n
        }
        return true
    }

    private fun stopAudioPipeline(priv: IPrivilegedDisplayService?) {
        audioPipeRunning.set(false)
        try {
            priv?.stopAudioCapture()
        } catch (_: Throwable) {
        }
        audioReadPfd?.let { pfd ->
            try { pfd.close() } catch (_: Throwable) {}
        }
        audioReadPfd = null
        audioReadThread?.interrupt()
        audioReadThread = null
        lastAudioConfigPayload = null
        activeAudioLabel = "Off"
    }

    private fun startEncoderAndMirror(
        priv: IPrivilegedDisplayService,
        info: DisplayMetricsInfo,
        aoa: UsbAoaTransport,
        displayMode: Int
    ): Boolean {
        stopEncoderAndMirror(priv)

        val bitrateBps = configuredBitrateMbps * 1_000_000
        val enc = HevcLowLatencyEncoder(
            nativeWidth = info.width,
            nativeHeight = info.height,
            fps = info.refreshRate,
            rotation = info.rotation,
            bitrateBps = bitrateBps,
            useVbr = configuredUseVbr,
            onCodecConfig = { w, h, fps, rot, bps, csd ->
                aoa.sendVideoConfig(w, h, fps, rot, bps, csd)
            },
            onEncodedFrame = { buf, off, size, isKey, tsNs ->
                aoa.sendVideoFrame(buf, off, size, isKey, tsNs)
                val count = encoder?.framesEncoded?.get() ?: 0L
                if (count % 240L == 0L) {
                    currentState = currentState.copy(framesSent = count)
                }
            },
            onError = { err ->
                Log.e(TAG, "Encoder runtime error", err)
                worker.execute { teardownSession("Encoder error: ${err.message}") }
            }
        )

        val surface = try {
            enc.start()
        } catch (t: Throwable) {
            Log.e(TAG, "HevcLowLatencyEncoder.start failed", t)
            enc.stop()
            return false
        }

        aoa.sendVideoConfig(enc.encodedWidth, enc.encodedHeight, info.refreshRate, info.rotation, bitrateBps, null)

        val startedOk: Boolean
        val statusText: String
        if (displayMode == Protocol.DISPLAY_MODE_AOSP_DESKTOP) {
            val vdId = try {
                priv.startAospDesktop(surface, enc.encodedWidth, enc.encodedHeight, info.densityDpi)
            } catch (t: Throwable) {
                Log.e(TAG, "PrivilegedDisplayService.startAospDesktop threw", t)
                -1
            }
            startedOk = (vdId > 0)
            activeVirtualDisplayId = if (startedOk) vdId else Display.DEFAULT_DISPLAY
            statusText = "AOSP Desktop ${enc.encodedWidth}x${enc.encodedHeight} @ ${info.refreshRate}Hz (Display #$vdId)"
        } else {
            val rc = try {
                // Pass 0 (unlimited) so VirtualDisplay mirrors every single locked 120.00001 Hz
                // Display 0 VSync without floating-point cadence skips (measured 300/300 = 119.89 FPS)
                priv.startMirroring(surface, enc.encodedWidth, enc.encodedHeight, 0)
            } catch (t: Throwable) {
                Log.e(TAG, "PrivilegedDisplayService.startMirroring threw", t)
                -1
            }
            startedOk = (rc == 0)
            activeVirtualDisplayId = Display.DEFAULT_DISPLAY
            statusText = "Streaming ${enc.encodedWidth}x${enc.encodedHeight} @ ${info.refreshRate}Hz"
        }

        if (!startedOk) {
            surface.release()
            enc.stop()
            return false
        }

        encoder = enc
        encoderSurface = surface
        updateState(
            active = true,
            status = statusText,
            width = enc.encodedWidth,
            height = enc.encodedHeight,
            fps = info.refreshRate,
            codecName = enc.selectedCodecName,
            displayMode = displayMode,
            virtualDisplayId = activeVirtualDisplayId
        )
        return true
    }

    private fun applyAudioRouteLocked(priv: IPrivilegedDisplayService, aoa: UsbAoaTransport?) {
        when (configuredAudioRoute) {
            Protocol.AUDIO_ROUTE_USB_PC -> {
                if (aoa != null) {
                    if (!audioPipeRunning.get()) {
                        startAudioPipeline(priv, aoa)
                    }
                    try { priv.setAudioOutputRoute(Protocol.AUDIO_ROUTE_USB_PC) } catch (_: Throwable) {}
                } else {
                    try { priv.setAudioOutputRoute(Protocol.AUDIO_ROUTE_AUTO) } catch (_: Throwable) {}
                    activeAudioLabel = "USB (PC) — 48kHz Studio LPCM"
                }
            }

            Protocol.AUDIO_ROUTE_PHONE -> {
                stopAudioPipeline(priv)
                val rc = try { priv.setAudioOutputRoute(Protocol.AUDIO_ROUTE_PHONE) } catch (_: Throwable) { -1 }
                activeAudioLabel = if (rc == 0) {
                    "Phone Speaker (Celular)"
                } else {
                    "Phone Speaker (Fallback)"
                }
            }

            Protocol.AUDIO_ROUTE_BLUETOOTH -> {
                stopAudioPipeline(priv)
                val rc = try { priv.setAudioOutputRoute(Protocol.AUDIO_ROUTE_BLUETOOTH) } catch (_: Throwable) { -1 }
                if (rc == 0) {
                    val btName = try { priv.connectedBluetoothAudioName } catch (_: Throwable) { null }
                    activeAudioLabel = if (!btName.isNullOrEmpty()) "Bluetooth ($btName)" else "Bluetooth"
                } else {
                    // Bluetooth disconnected — revert to Phone Speaker cleanly
                    configuredAudioRoute = Protocol.AUDIO_ROUTE_PHONE
                    try { priv.setAudioOutputRoute(Protocol.AUDIO_ROUTE_PHONE) } catch (_: Throwable) {}
                    activeAudioLabel = "Phone Speaker (BT disconnected)"
                }
            }

            else -> {
                stopAudioPipeline(priv)
                try { priv.setAudioOutputRoute(Protocol.AUDIO_ROUTE_AUTO) } catch (_: Throwable) {}
                activeAudioLabel = "Auto (System)"
            }
        }

        currentState = currentState.copy(
            audioRoute = configuredAudioRoute,
            audioActive = audioPipeRunning.get(),
            audioLabel = activeAudioLabel
        )
    }

    private fun updateActiveNotification(info: DisplayMetricsInfo) {
        val prefix = if (appliedDisplayMode == Protocol.DISPLAY_MODE_AOSP_DESKTOP) {
            "AOSP Desktop"
        } else {
            "Mirroring"
        }
        promoteToForeground(
            "$prefix ${info.width}x${info.height} @ ${info.refreshRate}Hz | Audio: $activeAudioLabel"
        )
    }

    private fun applyLiveAudioRouteOnly() {
        if (!isStreaming.get()) return
        val priv = shizukuBridge.service ?: return
        val aoa = transport ?: return
        applyAudioRouteLocked(priv, aoa)
        activeDisplayInfo?.let { updateActiveNotification(it) }
    }

    private fun applyLiveSettingsChange() {
        if (!isStreaming.get()) return
        val priv = shizukuBridge.service ?: return
        val aoa = transport ?: return

        applyAudioRouteLocked(priv, aoa)

        val videoChanged = (configuredDisplayMode != appliedDisplayMode) ||
            (configuredBitrateMbps != appliedBitrateMbps) ||
            (configuredTargetFps != appliedTargetFps) ||
            (configuredUseVbr != appliedUseVbr)

        if (!videoChanged) {
            activeDisplayInfo?.let { updateActiveNotification(it) }
            return
        }

        val prevMode = appliedDisplayMode
        val targetMode = configuredDisplayMode

        isSwitchingMode = true
        try {
            // Stop old virtual display & restore AOSP flags BEFORE changing Display 0 geometry
            stopEncoderAndMirror(priv)

            val info = prepareDisplayModeAndInfo(priv, targetMode, previousMode = prevMode) ?: return
            activeDisplayInfo = info
            lastWidth = info.width
            lastHeight = info.height
            lastRotation = info.rotation

            try {
                priv.setLockRefreshRate(info.refreshRate)
                priv.setFramePacerEnabled(configuredFramePacer)
            } catch (t: Throwable) {
                Log.w(TAG, "Live setLockRefreshRate(${info.refreshRate}) warning: ${t.message}")
            }

            val ok = startEncoderAndMirror(priv, info, aoa, targetMode)
            if (ok) {
                appliedDisplayMode = targetMode
                appliedBitrateMbps = configuredBitrateMbps
                appliedTargetFps = info.refreshRate
                appliedUseVbr = configuredUseVbr
                updateActiveNotification(info)
                if (targetMode == Protocol.DISPLAY_MODE_AOSP_DESKTOP) {
                    if (!configuredPerformanceMode) {
                        startDesktopRecentsWatcher()
                    } else {
                        stopDesktopRecentsWatcher()
                    }
                    if (configuredLockPhoneToApp) {
                        mainHandler.post { bringAppMenuToPhoneDisplay() }
                    }
                } else {
                    stopDesktopRecentsWatcher()
                }
            } else {
                Log.e(TAG, "Live switch to mode=$targetMode failed; falling back to Native Mirror")
                configuredDisplayMode = Protocol.DISPLAY_MODE_NATIVE
                val fallbackInfo = prepareDisplayModeAndInfo(
                    priv, Protocol.DISPLAY_MODE_NATIVE, previousMode = targetMode
                ) ?: return
                activeDisplayInfo = fallbackInfo
                lastWidth = fallbackInfo.width
                lastHeight = fallbackInfo.height
                lastRotation = fallbackInfo.rotation
                if (startEncoderAndMirror(priv, fallbackInfo, aoa, Protocol.DISPLAY_MODE_NATIVE)) {
                    appliedDisplayMode = Protocol.DISPLAY_MODE_NATIVE
                    appliedBitrateMbps = configuredBitrateMbps
                    appliedTargetFps = fallbackInfo.refreshRate
                    appliedUseVbr = configuredUseVbr
                    updateActiveNotification(fallbackInfo)
                }
            }
        } finally {
            isSwitchingMode = false
        }
    }

    private fun checkOrientationChange() {
        // Independent AOSP Desktop stays locked 1920x1080 landscape even when rotating physical phone
        if (!isStreaming.get() || appliedDisplayMode == Protocol.DISPLAY_MODE_AOSP_DESKTOP) return
        val priv = shizukuBridge.service ?: return
        val aoa = transport ?: return

        val nativeInfo = try {
            priv.nativeDisplayInfo
        } catch (_: Throwable) {
            return
        }

        if (nativeInfo.width == lastWidth && nativeInfo.height == lastHeight && nativeInfo.rotation == lastRotation) {
            return
        }

        val maxSupportedHz = nativeInfo.refreshRate.coerceAtLeast(60)
        val lockedHz = if (configuredTargetFps <= 60) 60 else configuredTargetFps.coerceAtMost(maxSupportedHz)
        val info = DisplayMetricsInfo(
            nativeInfo.width,
            nativeInfo.height,
            lockedHz,
            nativeInfo.rotation,
            nativeInfo.densityDpi
        )

        activeDisplayInfo = info
        lastWidth = info.width
        lastHeight = info.height
        lastRotation = info.rotation

        startEncoderAndMirror(priv, info, aoa, appliedDisplayMode)
        updateActiveNotification(info)
    }

    private fun stopEncoderAndMirror(priv: IPrivilegedDisplayService?) {
        stopDesktopRecentsWatcher()
        try {
            priv?.stopMirroring()
        } catch (_: Throwable) {
        }
        activeVirtualDisplayId = Display.DEFAULT_DISPLAY
        encoder?.stop()
        encoder = null
        encoderSurface?.release()
        encoderSurface = null
    }

    private fun teardownPipelineOnly() {
        isStreaming.set(false)
        val priv = shizukuBridge.service
        stopAudioPipeline(priv)
        try {
            priv?.setAudioOutputRoute(Protocol.AUDIO_ROUTE_AUTO)
        } catch (_: Throwable) {
        }
        stopEncoderAndMirror(priv)
        try {
            priv?.setPhoneScreenPower(true)
        } catch (_: Throwable) {
        }
        try {
            priv?.setLockRefreshRate(0)
        } catch (_: Throwable) {
        }
        try {
            priv?.restoreNativeDisplay()
        } catch (_: Throwable) {
        }
        releaseKeepAwake(priv)
        transport?.close()
        transport = null
    }

    private fun teardownSession(reason: String) {
        teardownPipelineOnly()
        mainHandler.post { benchmarkOverlay.hide() }
        updateState(active = false, status = "Idle ($reason)")
        stopForegroundAndSelf()
    }

    private fun stopForegroundAndSelf() {
        mainHandler.post {
            try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: Throwable) {}
            stopSelf()
        }
    }

    private fun updateState(
        active: Boolean,
        status: String,
        width: Int = 0,
        height: Int = 0,
        fps: Int = 0,
        codecName: String = "",
        displayMode: Int = configuredDisplayMode,
        virtualDisplayId: Int = activeVirtualDisplayId
    ) {
        currentState = StreamTelemetry(
            active = active,
            status = status,
            width = width,
            height = height,
            fps = fps,
            bitrateMbps = configuredBitrateMbps,
            useVbr = configuredUseVbr,
            displayMode = displayMode,
            virtualDisplayId = virtualDisplayId,
            audioRoute = configuredAudioRoute,
            audioActive = audioPipeRunning.get(),
            audioLabel = activeAudioLabel,
            codecName = codecName,
            framesSent = encoder?.framesEncoded?.get() ?: 0L,
            benchmarkVisible = benchmarkOverlay.isShowing,
            phoneScreenOff = if (active) currentState.phoneScreenOff else false,
            lockPhoneToApp = configuredLockPhoneToApp,
            performanceMode = configuredPerformanceMode,
            framePacerEnabled = configuredFramePacer
        )
    }

    private fun createNotificationChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val ch = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notif_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.notif_channel_desc)
            setShowBadge(false)
        }
        nm.createNotificationChannel(ch)
    }

    private fun promoteToForeground(text: String) {
        val openIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val cycleAudioIntent = PendingIntent.getService(
            this, 2, Intent(this, MirrorForegroundService::class.java).setAction(ACTION_CYCLE_AUDIO_ROUTE),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this, 1, Intent(this, MirrorForegroundService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val audioActionLabel = when (configuredAudioRoute) {
            Protocol.AUDIO_ROUTE_USB_PC -> "Audio: USB (PC)"
            Protocol.AUDIO_ROUTE_PHONE -> "Audio: Phone"
            Protocol.AUDIO_ROUTE_BLUETOOTH -> "Audio: BT"
            else -> "Audio"
        }

        val notif = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("Exynos USB Video")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(Notification.Action.Builder(null, audioActionLabel, cycleAudioIntent).build())
            .addAction(Notification.Action.Builder(null, "Stop", stopIntent).build())
            .build()

        startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
    }

    override fun onDestroy() {
        try { unregisterReceiver(usbDetachReceiver) } catch (_: Throwable) {}
        try { displayManager.unregisterDisplayListener(displayListener) } catch (_: Throwable) {}
        teardownPipelineOnly()
        benchmarkOverlay.hide()
        recentsCloseOverlay.hide()
        shizukuBridge.unbind()
        recentsWatcher.shutdownNow()
        worker.shutdownNow()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
