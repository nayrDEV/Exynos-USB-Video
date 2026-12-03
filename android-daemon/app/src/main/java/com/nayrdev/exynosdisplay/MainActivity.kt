package com.nayrdev.exynosdisplay

import android.Manifest
import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.usb.UsbAccessory
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.ContextCompat
import rikka.shizuku.Shizuku

/**
 * Lightweight zero-bloat diagnostic & setup UI:
 *  - Displays strict Exynos Xclipse hardware gate verification (SoC + EGL Renderer)
 *  - Requests Shizuku (uid=2000) permission & optional Overlay permission (Benchmark HUD)
 *  - Configures HEVC CBR bitrate (up to 100 Mbps) & shows live zero-copy mirror telemetry
 */
class MainActivity : Activity() {
    private lateinit var shizukuBridge: ShizukuBridge
    private val uiHandler = Handler(Looper.getMainLooper())

    private lateinit var hwStatusText: TextView
    private lateinit var shizukuStatusText: TextView
    private lateinit var streamStatusText: TextView
    private lateinit var shizukuBtn: Button
    private lateinit var overlayBtn: Button
    private lateinit var aspectBtn: Button
    private lateinit var bitrateBtn: Button
    private lateinit var rcModeBtn: Button
    private lateinit var benchBtn: Button
    private lateinit var startStopBtn: Button
    private lateinit var resetDisplayBtn: Button

    private val bitrateOptions = intArrayOf(60, 80, 100, 120)
    private var bitrateIdx = 2 // Default 100 Mbps VBR (120 Mbps max)

    companion object {
        private const val ACTION_USB_PERM = "com.nayrdev.exynosdisplay.USB_PERMISSION"
    }

    private val shizukuPermListener = Shizuku.OnRequestPermissionResultListener { _, grantResult ->
        uiHandler.post {
            refreshStatus()
            if (grantResult == PackageManager.PERMISSION_GRANTED && !MirrorForegroundService.currentState.active) {
                connectAttachedAccessoryIfReady()
            }
        }
    }

    private val usbPermReceiver = object : BroadcastReceiver() {
        @Suppress("DEPRECATION")
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != ACTION_USB_PERM) return
            val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
            val acc: UsbAccessory? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(UsbManager.EXTRA_ACCESSORY, UsbAccessory::class.java)
            } else {
                intent.getParcelableExtra(UsbManager.EXTRA_ACCESSORY)
            }
            if (granted && acc != null) {
                launchMirrorService(acc)
            }
            refreshStatus()
        }
    }

    private val ticker = object : Runnable {
        override fun run() {
            refreshStatus()
            uiHandler.postDelayed(this, 500L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        shizukuBridge = ShizukuBridge(packageName)
        Shizuku.addRequestPermissionResultListener(shizukuPermListener)
        ContextCompat.registerReceiver(
            this,
            usbPermReceiver,
            IntentFilter(ACTION_USB_PERM),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 100)
        }

        buildUi()
        refreshStatus()
    }

    override fun onResume() {
        super.onResume()
        uiHandler.post(ticker)
    }

    override fun onPause() {
        super.onPause()
        uiHandler.removeCallbacks(ticker)
    }

    override fun onDestroy() {
        Shizuku.removeRequestPermissionResultListener(shizukuPermListener)
        try {
            unregisterReceiver(usbPermReceiver)
        } catch (_: Throwable) {
        }
        super.onDestroy()
    }

    private fun connectAttachedAccessoryIfReady() {
        val usbMgr = getSystemService(Context.USB_SERVICE) as UsbManager
        val acc = usbMgr.accessoryList?.firstOrNull() ?: return
        if (usbMgr.hasPermission(acc)) {
            launchMirrorService(acc)
        } else {
            val pi = PendingIntent.getBroadcast(
                this,
                0,
                Intent(ACTION_USB_PERM).setPackage(packageName),
                PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            usbMgr.requestPermission(acc, pi)
        }
    }

    private fun launchMirrorService(acc: UsbAccessory) {
        val intent = Intent(this, MirrorForegroundService::class.java).apply {
            action = MirrorForegroundService.ACTION_START_ACCESSORY
            putExtra(UsbManager.EXTRA_ACCESSORY, acc)
            putExtra(
                MirrorForegroundService.EXTRA_BITRATE_MBPS,
                MirrorForegroundService.configuredBitrateMbps
            )
        }
        startForegroundService(intent)
    }

    private fun buildUi() {
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#0F172A"))
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 72, 48, 72)
        }

        val title = TextView(this).apply {
            text = "Exynos Xclipse USB Display"
            textSize = 24f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#F8FAFC"))
        }
        val subtitle = TextView(this).apply {
            text = "USB 2.0 AOA • Native Screen Mirror • Exynos MFC HEVC Zero-Copy"
            textSize = 13f
            setTextColor(Color.parseColor("#38BDF8"))
            setPadding(0, 8, 0, 36)
        }

        hwStatusText = makeCardText()
        shizukuStatusText = makeCardText()
        streamStatusText = makeCardText()

        shizukuBtn = makeButton("1. Grant Shizuku Permission (uid=2000)", "#2563EB") {
            shizukuBridge.requestPermission()
        }

        overlayBtn = makeButton("2. Grant Overlay Permission (Latency HUD)", "#475569") {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
        }

        aspectBtn = makeButton("Display Mode: Native Orientation", "#0284C7") {
            val next = (MirrorForegroundService.configuredDisplayMode + 1) % 3
            MirrorForegroundService.configuredDisplayMode = next
            notifyLiveSettingsChanged()
            refreshStatus()
        }

        bitrateBtn = makeButton("HEVC Bitrate: 100 Mbps", "#334155") {
            bitrateIdx = (bitrateIdx + 1) % bitrateOptions.size
            MirrorForegroundService.configuredBitrateMbps = bitrateOptions[bitrateIdx]
            notifyLiveSettingsChanged()
            refreshStatus()
        }

        rcModeBtn = makeButton("Rate Control: VBR + QP Clamp (Sharpest)", "#334155") {
            MirrorForegroundService.configuredUseVbr = !MirrorForegroundService.configuredUseVbr
            notifyLiveSettingsChanged()
            refreshStatus()
        }

        benchBtn = makeButton("Toggle Latency Benchmark Overlay", "#6D28D9") {
            startService(
                Intent(this, MirrorForegroundService::class.java)
                    .setAction(MirrorForegroundService.ACTION_TOGGLE_BENCHMARK)
            )
        }

        startStopBtn = makeButton("Connect Attached USB AOA Receiver", "#059669") {
            if (MirrorForegroundService.currentState.active) {
                startService(
                    Intent(this, MirrorForegroundService::class.java)
                        .setAction(MirrorForegroundService.ACTION_STOP)
                )
            } else {
                connectAttachedAccessoryIfReady()
            }
        }

        resetDisplayBtn = makeButton("Reset Display to Native (1080x2340 • 450 DPI)", "#475569") {
            startService(
                Intent(this, MirrorForegroundService::class.java)
                    .setAction(MirrorForegroundService.ACTION_RESET_NATIVE)
            )
            uiHandler.postDelayed({ refreshStatus() }, 300L)
        }

        root.addView(title)
        root.addView(subtitle)
        root.addView(makeSectionLabel("HARDWARE GATE (STRICT EXYNOS XCLIPSE)"))
        root.addView(hwStatusText)
        root.addView(makeSectionLabel("PRIVILEGE & PERMISSIONS (ZERO ROOT)"))
        root.addView(shizukuStatusText)
        root.addView(shizukuBtn)
        root.addView(overlayBtn)
        root.addView(makeSectionLabel("DESKTOP MODE & STREAM CONTROLS"))
        root.addView(streamStatusText)
        root.addView(aspectBtn)
        root.addView(bitrateBtn)
        root.addView(rcModeBtn)
        root.addView(benchBtn)
        root.addView(startStopBtn)
        root.addView(resetDisplayBtn)

        scroll.addView(root)
        setContentView(scroll)
    }

    private fun notifyLiveSettingsChanged() {
        if (MirrorForegroundService.currentState.active) {
            startService(
                Intent(this, MirrorForegroundService::class.java)
                    .setAction(MirrorForegroundService.ACTION_UPDATE_SETTINGS)
            )
        }
    }

    private fun refreshStatus() {
        val gate = ExynosXclipseValidator.validate()
        hwStatusText.text = buildString {
            append(if (gate.isSupported) "PASS — " else "REJECTED — ")
            append(gate.reason)
            append("\nDevice: ${gate.manufacturer} ${gate.deviceModel}")
            append("\nSoC: ${gate.socFriendlyName} (${gate.socModel} / ${gate.hardware})")
            append("\nGPU: ${gate.gpuRenderer}")
            append("\nAndroid: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
        }
        hwStatusText.setTextColor(
            Color.parseColor(if (gate.isSupported) "#4ADE80" else "#F87171")
        )

        val shizukuRunning = shizukuBridge.isShizukuRunning()
        val shizukuGranted = shizukuBridge.hasPermission()
        val overlayGranted = Settings.canDrawOverlays(this)

        shizukuStatusText.text = buildString {
            append("Shizuku Daemon: ${if (shizukuRunning) "RUNNING" else "NOT RUNNING"}\n")
            append("Shizuku Permission: ${if (shizukuGranted) "GRANTED (uid=2000 ready)" else "REQUIRED"}\n")
            append("Benchmark Overlay Permission: ${if (overlayGranted) "GRANTED" else "Optional (for 240fps HUD)"}")
        }

        shizukuBtn.isEnabled = gate.isSupported && shizukuRunning && !shizukuGranted
        shizukuBtn.text = when {
            !shizukuRunning -> "Start Shizuku App First (Wireless Debugging)"
            shizukuGranted -> "Shizuku Permission Granted ✓"
            else -> "1. Grant Shizuku Permission (uid=2000)"
        }

        overlayBtn.text = if (overlayGranted) {
            "Benchmark Overlay Permission Granted ✓"
        } else {
            "2. Grant Overlay Permission (Optional HUD)"
        }

        val st = MirrorForegroundService.currentState
        val usbMgr = getSystemService(Context.USB_SERVICE) as UsbManager
        val accCount = usbMgr.accessoryList?.size ?: 0

        val modeStr = when (MirrorForegroundService.configuredDisplayMode) {
            PrivilegedDisplayService.DISPLAY_MODE_16X9 ->
                "16:9 SmartView (1920x1080)"
            PrivilegedDisplayService.DISPLAY_MODE_CUSTOM_DESKTOP ->
                "Custom Desktop (1920x1080 • 260 DPI One UI)"
            else ->
                "Native Orientation (1080x2340)"
        }
        val rcStr = if (MirrorForegroundService.configuredUseVbr) "VBR + QP Clamp" else "CBR"

        aspectBtn.text = "Display Mode: $modeStr"
        bitrateBtn.text = "HEVC Bitrate: ${MirrorForegroundService.configuredBitrateMbps} Mbps"
        rcModeBtn.text = "Rate Control: $rcStr"

        streamStatusText.text = buildString {
            append("State: ${st.status}\n")
            append("Mode: $modeStr\n")
            if (st.active) {
                append("Stream: ${st.width}x${st.height} @ ${st.fps}Hz | ${st.bitrateMbps}M ${if (st.useVbr) "VBR" else "CBR"}\n")
                append("Codec: ${st.codecName} (HW MFC) | Frames: ${st.framesSent}\n")
            } else {
                append("USB AOA Accessories Detected: $accCount\n")
                append("Plug USB-C cable into PC receiver to auto-start.\n")
            }
            append("Latency HUD: ${if (st.benchmarkVisible) "VISIBLE" else "Hidden"}")
        }

        startStopBtn.isEnabled = gate.isSupported && (st.active || (shizukuGranted && accCount > 0))
        startStopBtn.text = if (st.active) {
            "Stop USB Mirror Stream"
        } else {
            "Connect Attached USB AOA Receiver ($accCount)"
        }
    }

    private fun makeSectionLabel(label: String): TextView {
        return TextView(this).apply {
            text = label
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, 24, 0, 8)
        }
    }

    private fun makeCardText(): TextView {
        return TextView(this).apply {
            textSize = 13f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#E2E8F0"))
            setPadding(32, 28, 32, 28)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#1E293B"))
                cornerRadius = 24f
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = 16
            }
        }
    }

    private fun makeButton(label: String, hexColor: String, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = label
            isAllCaps = false
            textSize = 14f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setPadding(24, 28, 24, 28)
            background = GradientDrawable().apply {
                setColor(Color.parseColor(hexColor))
                cornerRadius = 20f
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = 16
            }
            setOnClickListener { onClick() }
        }
    }
}
