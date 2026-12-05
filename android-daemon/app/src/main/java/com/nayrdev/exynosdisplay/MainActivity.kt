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
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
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
import android.widget.Toast
import androidx.core.content.ContextCompat
import rikka.shizuku.Shizuku

/**
 * Clean, zero-bloat control & diagnostic UI:
 *  - Strict Exynos Xclipse hardware gate verification
 *  - Shizuku (uid=2000) & optional Overlay permission grants
 *  - Display Mode (Native <-> 16:9 SmartView), Studio Lossless USB Audio toggle,
 *    HEVC Bitrate (up to 120 Mbps), Rate Control (VBR+QP Clamp / CBR), Latency HUD
 */
class MainActivity : Activity() {
    companion object {
        private const val ACTION_USB_PERM = "com.nayrdev.exynosdisplay.USB_PERMISSION"
    }

    private lateinit var shizukuBridge: ShizukuBridge
    private lateinit var audioManager: AudioManager
    private val uiHandler = Handler(Looper.getMainLooper())

    private lateinit var hwStatusText: TextView
    private lateinit var shizukuStatusText: TextView
    private lateinit var streamStatusText: TextView
    private lateinit var shizukuBtn: Button
    private lateinit var overlayBtn: Button
    private lateinit var aspectBtn: Button
    private lateinit var audioUsbBtn: Button
    private lateinit var audioPhoneBtn: Button
    private lateinit var audioBtBtn: Button
    private lateinit var audioRouteHintText: TextView
    private lateinit var bitrateBtn: Button
    private lateinit var rcModeBtn: Button
    private lateinit var benchBtn: Button
    private lateinit var startStopBtn: Button

    private val audioDeviceCb = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
            uiHandler.post { refreshStatus() }
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
            uiHandler.post { refreshStatus() }
        }
    }

    private val bitrateOptions = intArrayOf(60, 80, 100, 120)
    private var bitrateIdx = 2 // Default 100 Mbps VBR (120 Mbps max)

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
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        audioManager.registerAudioDeviceCallback(audioDeviceCb, uiHandler)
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
        try {
            audioManager.unregisterAudioDeviceCallback(audioDeviceCb)
        } catch (_: Throwable) {
        }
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

    private fun notifyLiveSettingsChanged() {
        if (MirrorForegroundService.currentState.active) {
            startService(
                Intent(this, MirrorForegroundService::class.java)
                    .setAction(MirrorForegroundService.ACTION_UPDATE_SETTINGS)
            )
        }
    }

    private fun selectAudioRoute(route: Int) {
        if (route == Protocol.AUDIO_ROUTE_BLUETOOTH && findConnectedBluetoothName() == null) {
            Toast.makeText(
                this,
                "Nenhum áudio Bluetooth conectado — abrindo Bluetooth...",
                Toast.LENGTH_SHORT
            ).show()
            try {
                startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
            } catch (_: Throwable) {
            }
            return
        }
        MirrorForegroundService.configuredAudioRoute = route
        if (MirrorForegroundService.currentState.active) {
            startService(
                Intent(this, MirrorForegroundService::class.java)
                    .setAction(MirrorForegroundService.ACTION_UPDATE_AUDIO_ROUTE)
            )
        }
        refreshStatus()
    }

    private fun findConnectedBluetoothName(): String? {
        val devs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        val btTypes = intArrayOf(
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            AudioDeviceInfo.TYPE_BLE_HEADSET,
            AudioDeviceInfo.TYPE_BLE_SPEAKER,
            AudioDeviceInfo.TYPE_HEARING_AID
        )
        for (t in btTypes) {
            val match = devs.firstOrNull { it.type == t }
            if (match != null) {
                val n = match.productName?.toString()?.trim()
                return if (!n.isNullOrEmpty()) n else "Bluetooth Audio"
            }
        }
        return null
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
            text = "Exynos USB Video"
            textSize = 24f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#F8FAFC"))
        }
        val subtitle = TextView(this).apply {
            text = "USB 2.0 AOA • Exynos MFC HEVC Zero-Copy • Studio Lossless LPCM Audio"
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
            startActivity(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
            )
        }

        aspectBtn = makeButton("Display Mode: Native Orientation", "#0284C7") {
            MirrorForegroundService.configuredForce16x9 = !MirrorForegroundService.configuredForce16x9
            notifyLiveSettingsChanged()
            refreshStatus()
        }

        val audioRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = 10 }
        }
        audioUsbBtn = makeSegmentButton("USB (PC)") {
            selectAudioRoute(Protocol.AUDIO_ROUTE_USB_PC)
        }
        audioPhoneBtn = makeSegmentButton("Celular") {
            selectAudioRoute(Protocol.AUDIO_ROUTE_PHONE)
        }
        audioBtBtn = makeSegmentButton("Bluetooth") {
            selectAudioRoute(Protocol.AUDIO_ROUTE_BLUETOOTH)
        }
        audioRow.addView(audioUsbBtn)
        audioRow.addView(audioPhoneBtn)
        audioRow.addView(audioBtBtn)

        audioRouteHintText = TextView(this).apply {
            textSize = 12f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(8, 0, 8, 20)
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

        root.addView(title)
        root.addView(subtitle)
        root.addView(makeSectionLabel("HARDWARE GATE (STRICT EXYNOS XCLIPSE)"))
        root.addView(hwStatusText)
        root.addView(makeSectionLabel("PRIVILEGE & PERMISSIONS (ZERO ROOT)"))
        root.addView(shizukuStatusText)
        root.addView(shizukuBtn)
        root.addView(overlayBtn)
        root.addView(makeSectionLabel("AUDIO OUTPUT (USB PC / CELULAR / BLUETOOTH)"))
        root.addView(audioRow)
        root.addView(audioRouteHintText)
        root.addView(makeSectionLabel("VIDEO & STREAM CONTROLS"))
        root.addView(streamStatusText)
        root.addView(aspectBtn)
        root.addView(bitrateBtn)
        root.addView(rcModeBtn)
        root.addView(benchBtn)
        root.addView(startStopBtn)

        scroll.addView(root)
        setContentView(scroll)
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
        hwStatusText.setTextColor(Color.parseColor(if (gate.isSupported) "#4ADE80" else "#F87171"))

        val shizukuRunning = shizukuBridge.isShizukuRunning()
        val shizukuGranted = shizukuBridge.hasPermission()
        val overlayGranted = Settings.canDrawOverlays(this)

        shizukuStatusText.text = buildString {
            append("Shizuku Daemon: ${if (shizukuRunning) "RUNNING" else "NOT RUNNING"}\n")
            append("Shizuku Permission: ${if (shizukuGranted) "GRANTED (uid=2000 ready)" else "REQUIRED"}\n")
            append("Screen Awake Lock: AUTO (keeps screen ON while mirroring)")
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

        val modeStr = if (MirrorForegroundService.configuredForce16x9) {
            "16:9 SmartView (1920x1080)"
        } else {
            "Native Orientation (1080x2340)"
        }
        val rcStr = if (MirrorForegroundService.configuredUseVbr) "VBR + QP Clamp" else "CBR"
        val route = MirrorForegroundService.configuredAudioRoute
        val btName = findConnectedBluetoothName()

        aspectBtn.text = "Display Mode: $modeStr"
        styleSegmentButton(audioUsbBtn, route == Protocol.AUDIO_ROUTE_USB_PC, "#0D9488", "USB (PC)")
        styleSegmentButton(audioPhoneBtn, route == Protocol.AUDIO_ROUTE_PHONE, "#0284C7", "Celular")
        styleSegmentButton(
            audioBtBtn,
            route == Protocol.AUDIO_ROUTE_BLUETOOTH,
            "#6366F1",
            if (btName != null) "BT: ${btName.take(10)}" else "Bluetooth"
        )

        audioRouteHintText.text = when (route) {
            Protocol.AUDIO_ROUTE_USB_PC ->
                "Ativo: Cabo USB para o PC (48kHz Stereo 32-bit Float LPCM • 0ms codec)"
            Protocol.AUDIO_ROUTE_PHONE ->
                "Ativo: Alto-falante do próprio celular (muda ao vivo sem parar o vídeo)"
            Protocol.AUDIO_ROUTE_BLUETOOTH ->
                if (btName != null) {
                    "Ativo: Bluetooth ($btName)"
                } else {
                    "Bluetooth desconectado — toque para abrir configurações"
                }
            else -> "Automático (Sistema)"
        } + if (btName != null && route != Protocol.AUDIO_ROUTE_BLUETOOTH) " • BT pronto: $btName" else ""

        bitrateBtn.text = "HEVC Bitrate: ${MirrorForegroundService.configuredBitrateMbps} Mbps"
        rcModeBtn.text = "Rate Control: $rcStr"

        val readyAudioLabel = when (route) {
            Protocol.AUDIO_ROUTE_USB_PC -> "USB (PC) — 48kHz Studio Lossless LPCM"
            Protocol.AUDIO_ROUTE_PHONE -> "Celular (Alto-falante)"
            Protocol.AUDIO_ROUTE_BLUETOOTH -> if (btName != null) "Bluetooth ($btName)" else "Bluetooth"
            else -> "Auto"
        }

        streamStatusText.text = buildString {
            append("State: ${st.status}\n")
            append("Mode: $modeStr\n")
            append("Audio: ${if (st.active) st.audioLabel else readyAudioLabel}\n")
            if (st.active) {
                append("Video: ${st.width}x${st.height} @ ${st.fps}Hz | ${st.bitrateMbps}M ${if (st.useVbr) "VBR" else "CBR"}\n")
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
            ).apply { bottomMargin = 16 }
        }
    }

    private fun makeSegmentButton(label: String, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = label
            isAllCaps = false
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setPadding(12, 26, 12, 26)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#1E293B"))
                cornerRadius = 18f
            }
            layoutParams = LinearLayout.LayoutParams(
                0,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                1.0f
            ).apply {
                leftMargin = 6
                rightMargin = 6
            }
            setOnClickListener { onClick() }
        }
    }

    private fun styleSegmentButton(btn: Button, selected: Boolean, activeHex: String, label: String) {
        btn.text = if (selected) "✓ $label" else label
        btn.setTextColor(if (selected) Color.WHITE else Color.parseColor("#94A3B8"))
        btn.background = GradientDrawable().apply {
            setColor(Color.parseColor(if (selected) activeHex else "#1E293B"))
            cornerRadius = 18f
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
            ).apply { bottomMargin = 16 }
            setOnClickListener { onClick() }
        }
    }
}
