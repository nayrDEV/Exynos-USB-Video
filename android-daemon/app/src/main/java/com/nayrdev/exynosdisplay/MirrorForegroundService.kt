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
import android.util.Log
import android.view.Display
import android.view.Surface
import androidx.core.content.ContextCompat
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Foreground service hosting the zero-copy native mirror pipeline:
 *   Display 0 (native WxH@Hz, unchanged) -> Shizuku VirtualDisplay -> Exynos MFC HEVC Surface -> USB AOA Bulk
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
        const val ACTION_RESET_NATIVE = "com.nayrdev.exynosdisplay.ACTION_RESET_NATIVE"
        const val EXTRA_BITRATE_MBPS = "extra_bitrate_mbps"

        @Volatile
        var currentState: StreamTelemetry = StreamTelemetry()
            private set

        @Volatile
        var configuredBitrateMbps: Int = 100

        @Volatile
        var configuredUseVbr: Boolean = true

        @Volatile
        var configuredDisplayMode: Int = PrivilegedDisplayService.DISPLAY_MODE_NATIVE
    }

    data class StreamTelemetry(
        val active: Boolean = false,
        val status: String = "Idle (0% CPU — waiting for USB AOA)",
        val width: Int = 0,
        val height: Int = 0,
        val fps: Int = 0,
        val bitrateMbps: Int = 100,
        val useVbr: Boolean = true,
        val displayMode: Int = PrivilegedDisplayService.DISPLAY_MODE_NATIVE,
        val codecName: String = "",
        val framesSent: Long = 0,
        val benchmarkVisible: Boolean = false
    )

    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "exynos-mirror-ctrl").apply { isDaemon = true }
    }
    private val mainHandler = Handler(Looper.getMainLooper())
    private val isStreaming = AtomicBoolean(false)

    private lateinit var usbManager: UsbManager
    private lateinit var displayManager: DisplayManager
    private lateinit var shizukuBridge: ShizukuBridge
    private lateinit var benchmarkOverlay: BenchmarkOverlay

    private var transport: UsbAoaTransport? = null
    private var encoder: HevcLowLatencyEncoder? = null
    private var encoderSurface: Surface? = null
    private var activeDisplayInfo: DisplayMetricsInfo? = null
    private var lastRotation: Int = -1
    private var lastWidth: Int = 0
    private var lastHeight: Int = 0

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
                } else {
                    currentState = currentState.copy(displayMode = configuredDisplayMode)
                }
                return START_NOT_STICKY
            }

            ACTION_RESET_NATIVE -> {
                configuredDisplayMode = PrivilegedDisplayService.DISPLAY_MODE_NATIVE
                worker.execute {
                    val priv = shizukuBridge.service ?: shizukuBridge.bindBlocking(3000L)
                    try {
                        priv?.restoreNativeDisplay()
                    } catch (_: Throwable) {
                    }
                    if (isStreaming.get()) {
                        applyLiveSettingsChange()
                    } else {
                        updateState(active = false, status = "Restored native 1080x2340 @ 450 DPI")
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

        if (configuredDisplayMode != PrivilegedDisplayService.DISPLAY_MODE_NATIVE) {
            try {
                priv.setDisplayMode(configuredDisplayMode)
                Thread.sleep(350) // Let One UI commit 1920x1080 / 260 DPI landscape layout
            } catch (t: Throwable) {
                Log.w(TAG, "Failed enabling display mode $configuredDisplayMode: ${t.message}")
            }
        }

        val info = try {
            priv.nativeDisplayInfo
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to query native display info", t)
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
            updateState(active = false, status = "Failed opening USB AOA Bulk endpoints")
            stopForegroundAndSelf()
            return
        }
        transport = aoa

        if (!startEncoderAndMirror(priv, info, aoa)) {
            teardownSession("Failed to initialize Exynos HEVC mirror pipeline")
            return
        }

        isStreaming.set(true)
        promoteToForeground("Mirroring ${info.width}x${info.height} @ ${info.refreshRate}Hz (${configuredBitrateMbps} Mbps)")
        Log.i(TAG, "Zero-copy native mirror ACTIVE: ${info.width}x${info.height}@${info.refreshRate}Hz")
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

        // Send initial video config immediately so receiver prepares decoder even before first CSD
        aoa.sendVideoConfig(
            enc.encodedWidth,
            enc.encodedHeight,
            info.refreshRate,
            info.rotation,
            bitrateBps,
            null
        )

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
            status = "Streaming native ${enc.encodedWidth}x${enc.encodedHeight} @ ${info.refreshRate}Hz",
            width = enc.encodedWidth,
            height = enc.encodedHeight,
            fps = info.refreshRate,
            codecName = enc.selectedCodecName
        )
        return true
    }

    private fun applyLiveSettingsChange() {
        if (!isStreaming.get()) return
        val priv = shizukuBridge.service ?: return
        val aoa = transport ?: return

        try {
            priv.setDisplayMode(configuredDisplayMode)
            Thread.sleep(350)
        } catch (t: Throwable) {
            Log.w(TAG, "Live display mode switch warning: ${t.message}")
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
        promoteToForeground(
            "Mirroring ${info.width}x${info.height} @ ${info.refreshRate}Hz " +
                "(${configuredBitrateMbps}M ${if (configuredUseVbr) "VBR" else "CBR"})"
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

        Log.i(
            TAG,
            "Display geometry changed: ${lastWidth}x${lastHeight}(r=$lastRotation) -> " +
                "${info.width}x${info.height}(r=${info.rotation}); reconfiguring zero-copy mirror"
        )
        activeDisplayInfo = info
        lastWidth = info.width
        lastHeight = info.height
        lastRotation = info.rotation

        startEncoderAndMirror(priv, info, aoa)
        promoteToForeground("Mirroring ${info.width}x${info.height} @ ${info.refreshRate}Hz")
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
        stopEncoderAndMirror(shizukuBridge.service)
        try {
            shizukuBridge.service?.restoreNativeDisplay()
        } catch (_: Throwable) {
        }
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
            try {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } catch (_: Throwable) {
            }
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
            displayMode = configuredDisplayMode,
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
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, MirrorForegroundService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val notif = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("Exynos Xclipse USB Display")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(
                Notification.Action.Builder(null, "Stop", stopIntent).build()
            )
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    override fun onDestroy() {
        try {
            unregisterReceiver(usbDetachReceiver)
        } catch (_: Throwable) {
        }
        try {
            displayManager.unregisterDisplayListener(displayListener)
        } catch (_: Throwable) {
        }
        teardownPipelineOnly()
        benchmarkOverlay.hide()
        shizukuBridge.unbind()
        worker.shutdownNow()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
