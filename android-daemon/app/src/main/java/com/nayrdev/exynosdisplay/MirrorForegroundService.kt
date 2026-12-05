package com.nayrdev.exynosdisplay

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
import java.util.concurrent.atomic.AtomicBoolean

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
        const val EXTRA_BITRATE_MBPS = "extra_bitrate_mbps"

        @Volatile
        var currentState: StreamTelemetry = StreamTelemetry()
            private set

        @Volatile
        var configuredBitrateMbps: Int = 100

        @Volatile
        var configuredUseVbr: Boolean = true

        @Volatile
        var configuredForce16x9: Boolean = false

        @Volatile
        var configuredAudioRoute: Int = Protocol.AUDIO_ROUTE_USB_PC
    }

    data class StreamTelemetry(
        val active: Boolean = false,
        val status: String = "Idle (0% CPU — waiting for USB AOA)",
        val width: Int = 0,
        val height: Int = 0,
        val fps: Int = 0,
        val bitrateMbps: Int = 100,
        val useVbr: Boolean = true,
        val force16x9: Boolean = false,
        val audioRoute: Int = Protocol.AUDIO_ROUTE_USB_PC,
        val audioActive: Boolean = false,
        val audioLabel: String = "USB (PC) — 48kHz Lossless",
        val codecName: String = "",
        val framesSent: Long = 0,
        val benchmarkVisible: Boolean = false
    )

    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "exynos-mirror-ctrl").apply { isDaemon = true }
    }
    private val mainHandler = Handler(Looper.getMainLooper())
    private val isStreaming = AtomicBoolean(false)
    private val audioPipeRunning = AtomicBoolean(false)

    private lateinit var usbManager: UsbManager
    private lateinit var displayManager: DisplayManager
    private lateinit var powerManager: PowerManager
    private lateinit var shizukuBridge: ShizukuBridge
    private lateinit var benchmarkOverlay: BenchmarkOverlay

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
    private var appliedForce16x9: Boolean = false
    private var appliedBitrateMbps: Int = 100
    private var appliedUseVbr: Boolean = true

    private val usbDetachReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == UsbManager.ACTION_USB_ACCESSORY_DETACHED) {
                Log.i(TAG, "USB_ACCESSORY_DETACHED broadcast received; stopping mirror cleanly")
                worker.execute { teardownSession("USB cable detached") }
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

        createNotificationChannel()
        val filter = IntentFilter(UsbManager.ACTION_USB_ACCESSORY_DETACHED)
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

                val accessory = extractAccessory(intent) ?: usbManager.accessoryList?.firstOrNull()
                if (accessory == null) {
                    Log.w(TAG, "No USB AOA accessory present")
                    currentState = StreamTelemetry(active = false, status = "No USB AOA accessory attached")
                    stopSelf()
                    return START_NOT_STICKY
                }

                promoteToForeground("Connecting Exynos Xclipse USB 2.0 mirror...")
                worker.execute { startSession(accessory) }
            }
        }
        return START_NOT_STICKY
    }

    @Suppress("DEPRECATION")
    private fun extractAccessory(intent: Intent?): UsbAccessory? {
        if (intent == null) return null
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(UsbManager.EXTRA_ACCESSORY, UsbAccessory::class.java)
        } else {
            intent.getParcelableExtra(UsbManager.EXTRA_ACCESSORY)
        }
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

        if (configuredForce16x9) {
            try {
                priv.setAspectMode(true)
                Thread.sleep(250)
            } catch (t: Throwable) {
                Log.w(TAG, "Failed enabling SmartView 16:9 mode: ${t.message}")
            }
        }

        val info = try {
            priv.nativeDisplayInfo
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to query native display info", t)
            releaseKeepAwake(priv)
            updateState(active = false, status = "Failed reading native display metrics")
            stopForegroundAndSelf()
            return
        }
        activeDisplayInfo = info
        lastRotation = info.rotation
        lastWidth = info.width
        lastHeight = info.height

        val aoa = UsbAoaTransport(usbManager, accessory, object : UsbAoaTransport.Listener {
            override fun onMouseInput(
                action: Int, buttons: Int, flags: Int, x: Int, y: Int, vscroll: Int, hscroll: Int
            ) {
                val cur = activeDisplayInfo ?: return
                try {
                    shizukuBridge.service?.injectMouseEvent(
                        action, buttons, flags, x, y, vscroll, hscroll, cur.width, cur.height
                    )
                } catch (_: Throwable) {
                }
            }

            override fun onKeyInput(action: Int, repeat: Int, androidKeyCode: Int, metaState: Int) {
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
            releaseKeepAwake(priv)
            updateState(active = false, status = "Failed opening USB AOA Bulk endpoints")
            stopForegroundAndSelf()
            return
        }
        transport = aoa

        if (!startEncoderAndMirror(priv, info, aoa)) {
            teardownSession("Failed to initialize Exynos HEVC mirror pipeline")
            return
        }
        appliedForce16x9 = configuredForce16x9
        appliedBitrateMbps = configuredBitrateMbps
        appliedUseVbr = configuredUseVbr

        applyAudioRouteLocked(priv, aoa)

        isStreaming.set(true)
        promoteToForeground(
            "Mirroring ${info.width}x${info.height} @ ${info.refreshRate}Hz | Audio: $activeAudioLabel"
        )
        Log.i(TAG, "Zero-copy mirror ACTIVE: ${info.width}x${info.height}@${info.refreshRate}Hz | Audio=$activeAudioLabel")
    }

    private fun startAudioPipeline(priv: IPrivilegedDisplayService, aoa: UsbAoaTransport) {
        stopAudioPipeline(priv)
        try {
            val pipe = ParcelFileDescriptor.createPipe()
            val readEnd = pipe[0]
            val writeEnd = pipe[1]

            val rc = priv.startAudioCapture(writeEnd, true)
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
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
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

                    // 2. Forward every 5ms uncompressed LPCM stereo chunk immediately over USB Bulk IN
                    val pcmBuf = ByteArray(chunkBytes)
                    while (audioPipeRunning.get()) {
                        if (!readFully(inp, pcmBuf, chunkBytes)) {
                            break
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
        aoa: UsbAoaTransport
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
                if (count % 30L == 0L) {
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

        val rc = try {
            priv.startMirroring(surface, enc.encodedWidth, enc.encodedHeight)
        } catch (t: Throwable) {
            Log.e(TAG, "PrivilegedDisplayService.startMirroring threw", t)
            -1
        }

        if (rc != 0) {
            surface.release()
            enc.stop()
            return false
        }

        encoder = enc
        encoderSurface = surface
        updateState(
            active = true,
            status = "Streaming ${enc.encodedWidth}x${enc.encodedHeight} @ ${info.refreshRate}Hz",
            width = enc.encodedWidth,
            height = enc.encodedHeight,
            fps = info.refreshRate,
            codecName = enc.selectedCodecName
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

    private fun applyLiveAudioRouteOnly() {
        if (!isStreaming.get()) return
        val priv = shizukuBridge.service ?: return
        val aoa = transport ?: return
        applyAudioRouteLocked(priv, aoa)
        activeDisplayInfo?.let { info ->
            promoteToForeground(
                "Mirroring ${info.width}x${info.height} @ ${info.refreshRate}Hz | Audio: $activeAudioLabel"
            )
        }
    }

    private fun applyLiveSettingsChange() {
        if (!isStreaming.get()) return
        val priv = shizukuBridge.service ?: return
        val aoa = transport ?: return

        applyAudioRouteLocked(priv, aoa)

        val videoChanged = (configuredForce16x9 != appliedForce16x9) ||
            (configuredBitrateMbps != appliedBitrateMbps) ||
            (configuredUseVbr != appliedUseVbr)

        if (!videoChanged) {
            activeDisplayInfo?.let { info ->
                promoteToForeground(
                    "Mirroring ${info.width}x${info.height} @ ${info.refreshRate}Hz | Audio: $activeAudioLabel"
                )
            }
            return
        }

        try {
            priv.setAspectMode(configuredForce16x9)
            Thread.sleep(250)
        } catch (t: Throwable) {
            Log.w(TAG, "Live aspect mode switch warning: ${t.message}")
        }

        val info = try {
            priv.nativeDisplayInfo
        } catch (_: Throwable) {
            return
        }
        activeDisplayInfo = info
        lastWidth = info.width
        lastHeight = info.height
        lastRotation = info.rotation

        startEncoderAndMirror(priv, info, aoa)
        appliedForce16x9 = configuredForce16x9
        appliedBitrateMbps = configuredBitrateMbps
        appliedUseVbr = configuredUseVbr
        promoteToForeground(
            "Mirroring ${info.width}x${info.height} @ ${info.refreshRate}Hz | Audio: $activeAudioLabel"
        )
    }

    private fun checkOrientationChange() {
        if (!isStreaming.get()) return
        val priv = shizukuBridge.service ?: return
        val aoa = transport ?: return

        val info = try {
            priv.nativeDisplayInfo
        } catch (_: Throwable) {
            return
        }

        if (info.width == lastWidth && info.height == lastHeight && info.rotation == lastRotation) {
            return
        }

        activeDisplayInfo = info
        lastWidth = info.width
        lastHeight = info.height
        lastRotation = info.rotation

        startEncoderAndMirror(priv, info, aoa)
        promoteToForeground(
            "Mirroring ${info.width}x${info.height} @ ${info.refreshRate}Hz | Audio: $activeAudioLabel"
        )
    }

    private fun stopEncoderAndMirror(priv: IPrivilegedDisplayService?) {
        try {
            priv?.stopMirroring()
        } catch (_: Throwable) {
        }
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
        codecName: String = ""
    ) {
        currentState = StreamTelemetry(
            active = active,
            status = status,
            width = width,
            height = height,
            fps = fps,
            bitrateMbps = configuredBitrateMbps,
            useVbr = configuredUseVbr,
            force16x9 = configuredForce16x9,
            audioRoute = configuredAudioRoute,
            audioActive = audioPipeRunning.get(),
            audioLabel = activeAudioLabel,
            codecName = codecName,
            framesSent = encoder?.framesEncoded?.get() ?: 0L,
            benchmarkVisible = benchmarkOverlay.isShowing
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
            .setContentTitle("Exynos Xclipse USB Display")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(Notification.Action.Builder(null, audioActionLabel, cycleAudioIntent).build())
            .addAction(Notification.Action.Builder(null, "Stop", stopIntent).build())
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    override fun onDestroy() {
        try { unregisterReceiver(usbDetachReceiver) } catch (_: Throwable) {}
        try { displayManager.unregisterDisplayListener(displayListener) } catch (_: Throwable) {}
        teardownPipelineOnly()
        benchmarkOverlay.hide()
        shizukuBridge.unbind()
        worker.shutdownNow()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
