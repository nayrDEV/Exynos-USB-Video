package com.nayrdev.exynosdisplay

import android.Manifest
import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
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
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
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
 *  - Display Mode (Native / 16:9 SmartView / Google AOSP Desktop 1920x1080),
 *    Studio Lossless USB Audio route selector, HEVC Bitrate (default 120 Mbps),
 *    Rate Control (VBR+QP Clamp / CBR), Latency HUD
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
    private lateinit var modeNativeBtn: Button
    private lateinit var mode16x9Btn: Button
    private lateinit var modeDesktopBtn: Button
    private lateinit var displayModeHintText: TextView
    private lateinit var audioUsbBtn: Button
    private lateinit var audioPhoneBtn: Button
    private lateinit var audioBtBtn: Button
    private lateinit var audioRouteHintText: TextView
    private lateinit var bitrateBtn: Button
    private lateinit var fps60Btn: Button
    private lateinit var fps120Btn: Button
    private lateinit var rcModeBtn: Button
    private lateinit var perfModeBtn: Button
    private lateinit var pacerModeBtn: Button
    private lateinit var dismissRecentsBtn: Button
    private lateinit var lockMenuBtn: Button
    private lateinit var screenOffBtn: Button
    private lateinit var benchBtn: Button
    private lateinit var startStopBtn: Button
    private lateinit var rootContainer: LinearLayout
    private lateinit var rootScroll: ScrollView

    private var suppressMenuLockOnce: Boolean = false
    private var lastImmersiveLocked: Boolean = false
    private var lastDesktopCoverApplied: Boolean = false
    private var hwStatusPopulated: Boolean = false
    private var backInvokedRegistered: Boolean = false
    private val backInvokedCallback: OnBackInvokedCallback? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            OnBackInvokedCallback {
                Toast.makeText(
                    this,
                    "Celular travado no menu do app — toque em Destravar Menu para sair",
                    Toast.LENGTH_SHORT
                ).show()
            }
        } else {
            null
        }

    private val audioDeviceCb = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
            uiHandler.post { refreshStatus() }
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
            uiHandler.post { refreshStatus() }
        }
    }

    private val bitrateOptions = intArrayOf(60, 80, 100, 120)
    private var bitrateIdx = 3 // Default 120 Mbps VBR
    private var lastStyledDisplayMode: Int = Int.MIN_VALUE
    private var lastStyledTargetFps: Int = Int.MIN_VALUE
    private var lastStyledAudioRoute: Int = Int.MIN_VALUE
    private var lastStyledPerfMode: Boolean? = null
    private var lastStyledBtName: String? = "__init__"

    private val shizukuPermListener = Shizuku.OnRequestPermissionResultListener { _, grantResult ->
        uiHandler.post {
            refreshStatus()
            if (grantResult == PackageManager.PERMISSION_GRANTED && !MirrorForegroundService.currentState.active) {
                connectAttachedAccessoryIfReady()
            }
        }
    }

    private val usbPermReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != ACTION_USB_PERM) return
            val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
            val acc = intent.getUsbAccessoryExtra()
            if (granted && acc != null) {
                launchMirrorService(acc)
            }
            refreshStatus()
        }
    }

    private val ticker = object : Runnable {
        override fun run() {
            refreshStatus()
            val st = MirrorForegroundService.currentState
            val delayMs = when {
                st.active && st.phoneScreenOff -> 2500L
                st.active -> 1500L
                else -> 500L
            }
            uiHandler.postDelayed(this, delayMs)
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

        bitrateIdx = bitrateOptions.indexOf(MirrorForegroundService.configuredBitrateMbps)
            .let { if (it >= 0) it else bitrateOptions.lastIndex }

        buildUi()
        refreshStatus()
    }

    override fun onResume() {
        super.onResume()
        suppressMenuLockOnce = false
        uiHandler.post(ticker)
        applyPhoneMenuLockUi()
    }

    override fun onPause() {
        super.onPause()
        uiHandler.removeCallbacks(ticker)
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        // While Display 0 AMOLED is intentionally powered OFF, swallow blind touches so the user
        // cannot accidentally tap Stop/Mode buttons; lifting a finger wakes Display 0 cleanly.
        val st = MirrorForegroundService.currentState
        if (st.active && st.phoneScreenOff) {
            if (ev.actionMasked == MotionEvent.ACTION_UP) {
                startService(
                    Intent(this, MirrorForegroundService::class.java)
                        .setAction(MirrorForegroundService.ACTION_TOGGLE_PHONE_SCREEN)
                )
            }
            return true
        }
        return super.dispatchTouchEvent(ev)
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        val st = MirrorForegroundService.currentState
        val locked = st.active &&
            st.displayMode == Protocol.DISPLAY_MODE_AOSP_DESKTOP &&
            MirrorForegroundService.configuredLockPhoneToApp
        if (locked && !suppressMenuLockOnce) {
            startService(
                Intent(this, MirrorForegroundService::class.java)
                    .setAction(MirrorForegroundService.ACTION_REASSERT_MENU_LOCK)
            )
        }
    }

    @Deprecated("Deprecated in Java")
    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        val st = MirrorForegroundService.currentState
        val locked = st.active &&
            st.displayMode == Protocol.DISPLAY_MODE_AOSP_DESKTOP &&
            MirrorForegroundService.configuredLockPhoneToApp
        if (locked) {
            Toast.makeText(this, "Celular travado no menu do app — toque em Destravar Menu para sair", Toast.LENGTH_SHORT).show()
            return
        }
        super.onBackPressed()
    }

    private fun applyPhoneMenuLockUi() {
        val st = MirrorForegroundService.currentState
        val locked = st.active &&
            st.displayMode == Protocol.DISPLAY_MODE_AOSP_DESKTOP &&
            MirrorForegroundService.configuredLockPhoneToApp
        if (locked == lastImmersiveLocked) return
        lastImmersiveLocked = locked
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            backInvokedCallback?.let { cb ->
                try {
                    if (locked && !backInvokedRegistered) {
                        onBackInvokedDispatcher.registerOnBackInvokedCallback(
                            OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                            cb
                        )
                        backInvokedRegistered = true
                    } else if (!locked && backInvokedRegistered) {
                        onBackInvokedDispatcher.unregisterOnBackInvokedCallback(cb)
                        backInvokedRegistered = false
                    }
                } catch (_: Throwable) {
                }
            }
        }
        try {
            val ctrl = window.insetsController ?: return
            if (locked) {
                ctrl.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                ctrl.hide(WindowInsets.Type.systemBars())
            } else {
                ctrl.show(WindowInsets.Type.systemBars())
            }
        } catch (_: Throwable) {
        }
    }

    override fun onDestroy() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && backInvokedRegistered) {
            backInvokedCallback?.let { cb ->
                try { onBackInvokedDispatcher.unregisterOnBackInvokedCallback(cb) } catch (_: Throwable) {}
            }
            backInvokedRegistered = false
        }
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

    private fun selectDisplayMode(mode: Int) {
        if (MirrorForegroundService.configuredDisplayMode == mode) return
        MirrorForegroundService.configuredDisplayMode = mode
        notifyLiveSettingsChanged()
        refreshStatus()
    }

    private fun selectAudioRoute(route: Int) {
        if (route == Protocol.AUDIO_ROUTE_BLUETOOTH && audioManager.findConnectedBluetoothName() == null) {
            Toast.makeText(
                this,
                "Nenhum áudio Bluetooth conectado — abrindo Bluetooth...",
                Toast.LENGTH_SHORT
            ).show()
            try {
                suppressMenuLockOnce = true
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

    private fun selectTargetFps(fps: Int) {
        if (MirrorForegroundService.configuredTargetFps == fps) return
        MirrorForegroundService.configuredTargetFps = fps
        notifyLiveSettingsChanged()
        refreshStatus()
    }

    private fun buildUi() {
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#0F172A"))
        }
        rootScroll = scroll

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 72, 48, 72)
        }
        rootContainer = root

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
            suppressMenuLockOnce = true
            startActivity(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
            )
        }

        val displayModeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = 10 }
        }
        modeNativeBtn = makeSegmentButton("Nativo") {
            selectDisplayMode(Protocol.DISPLAY_MODE_NATIVE)
        }
        mode16x9Btn = makeSegmentButton("16:9 Full") {
            selectDisplayMode(Protocol.DISPLAY_MODE_16X9)
        }
        modeDesktopBtn = makeSegmentButton("Desktop AOSP") {
            selectDisplayMode(Protocol.DISPLAY_MODE_AOSP_DESKTOP)
        }
        displayModeRow.addView(modeNativeBtn)
        displayModeRow.addView(mode16x9Btn)
        displayModeRow.addView(modeDesktopBtn)

        displayModeHintText = TextView(this).apply {
            textSize = 12f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(8, 0, 8, 18)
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

        val fpsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = 16 }
        }
        fps60Btn = makeSegmentButton("60 Hz Fixo") {
            selectTargetFps(60)
        }
        fps120Btn = makeSegmentButton("120 Hz Fixo") {
            selectTargetFps(120)
        }
        fpsRow.addView(fps60Btn)
        fpsRow.addView(fps120Btn)

        bitrateBtn = makeButton("HEVC Bitrate: 120 Mbps", "#334155") {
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

        perfModeBtn = makeButton("⚡ Modo Performance (Emulador): DESATIVADO", "#334155") {
            if (MirrorForegroundService.currentState.active) {
                startService(
                    Intent(this, MirrorForegroundService::class.java)
                        .setAction(MirrorForegroundService.ACTION_TOGGLE_PERFORMANCE_MODE)
                )
                uiHandler.postDelayed({ refreshStatus() }, 120L)
            } else {
                val enablePerf = !MirrorForegroundService.configuredPerformanceMode
                MirrorForegroundService.configuredPerformanceMode = enablePerf
                MirrorForegroundService.configuredFramePacer = !enablePerf
                refreshStatus()
            }
        }

        pacerModeBtn = makeButton("Pacer FPS: CONSTANTE (120/60)", "#1E293B") {
            if (MirrorForegroundService.currentState.active) {
                startService(
                    Intent(this, MirrorForegroundService::class.java)
                        .setAction(MirrorForegroundService.ACTION_TOGGLE_FRAME_PACER)
                )
                uiHandler.postDelayed({ refreshStatus() }, 120L)
            } else {
                val wantPacer = !MirrorForegroundService.configuredFramePacer
                MirrorForegroundService.configuredFramePacer = wantPacer
                if (wantPacer) MirrorForegroundService.configuredPerformanceMode = false
                refreshStatus()
            }
        }

        dismissRecentsBtn = makeButton("Fechar Menu ||| (Recents no Desktop)", "#0369A1") {
            startService(
                Intent(this, MirrorForegroundService::class.java)
                    .setAction(MirrorForegroundService.ACTION_DISMISS_RECENTS)
            )
        }

        lockMenuBtn = makeButton("Trava no Menu do App: ATIVA", "#B45309") {
            MirrorForegroundService.configuredLockPhoneToApp = !MirrorForegroundService.configuredLockPhoneToApp
            applyPhoneMenuLockUi()
            refreshStatus()
        }

        screenOffBtn = makeButton("Apagar Tela do Celular (Ocultar Overlay)", "#1E293B") {
            startService(
                Intent(this, MirrorForegroundService::class.java)
                    .setAction(MirrorForegroundService.ACTION_TOGGLE_PHONE_SCREEN)
            )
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
        root.addView(makeSectionLabel("DISPLAY MODE (NATIVO / 16:9 / DESKTOP AOSP 1920x1080)"))
        root.addView(displayModeRow)
        root.addView(displayModeHintText)
        root.addView(makeSectionLabel("DESKTOP & PERFORMANCE CONTROLS"))
        root.addView(perfModeBtn)
        root.addView(pacerModeBtn)
        root.addView(dismissRecentsBtn)
        root.addView(lockMenuBtn)
        root.addView(screenOffBtn)
        root.addView(makeSectionLabel("VIDEO & STREAM CONTROLS"))
        root.addView(streamStatusText)
        root.addView(fpsRow)
        root.addView(bitrateBtn)
        root.addView(rcModeBtn)
        root.addView(benchBtn)
        root.addView(startStopBtn)

        scroll.addView(root)
        setContentView(scroll)
    }

    private fun setTextIfChanged(view: TextView, newText: String) {
        if (view.text?.toString() != newText) {
            view.text = newText
        }
    }

    private fun setEnabledIfChanged(view: View, enabled: Boolean) {
        if (view.isEnabled != enabled) {
            view.isEnabled = enabled
        }
    }

    private fun refreshStatus() {
        val st = MirrorForegroundService.currentState
        if (st.active && st.phoneScreenOff) {
            // Display 0 panel is powered OFF: skip layout/RenderThread work completely (0% UI CPU/GPU)
            applyPhoneMenuLockUi()
            return
        }

        val gate = ExynosXclipseValidator.validate()
        if (!hwStatusPopulated) {
            hwStatusText.text = buildString {
                append(if (gate.isSupported) "PASS — " else "REJECTED — ")
                append(gate.reason)
                append("\nDevice: ${gate.manufacturer} ${gate.deviceModel}")
                append("\nSoC: ${gate.socFriendlyName} (${gate.socModel} / ${gate.hardware})")
                append("\nGPU: ${gate.gpuRenderer}")
                append("\nAndroid: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
            }
            hwStatusText.setTextColor(Color.parseColor(if (gate.isSupported) "#4ADE80" else "#F87171"))
            hwStatusPopulated = true
        }

        val shizukuRunning = shizukuBridge.isShizukuRunning()
        val shizukuGranted = shizukuBridge.hasPermission()
        val overlayGranted = Settings.canDrawOverlays(this)

        setTextIfChanged(
            shizukuStatusText,
            buildString {
                append("Shizuku Daemon: ${if (shizukuRunning) "RUNNING" else "NOT RUNNING"}\n")
                append("Shizuku Permission: ${if (shizukuGranted) "GRANTED (uid=2000 ready)" else "REQUIRED"}\n")
                append("Screen Awake Lock: AUTO (keeps screen ON while mirroring)")
            }
        )

        setEnabledIfChanged(shizukuBtn, gate.isSupported && shizukuRunning && !shizukuGranted)
        setTextIfChanged(
            shizukuBtn,
            when {
                !shizukuRunning -> "Start Shizuku App First (Wireless Debugging)"
                shizukuGranted -> "Shizuku Permission Granted ✓"
                else -> "1. Grant Shizuku Permission (uid=2000)"
            }
        )

        setTextIfChanged(
            overlayBtn,
            if (overlayGranted) {
                "Benchmark Overlay Permission Granted ✓"
            } else {
                "2. Grant Overlay Permission (Optional HUD)"
            }
        )

        val usbMgr = getSystemService(Context.USB_SERVICE) as UsbManager
        val accCount = usbMgr.accessoryList?.size ?: 0

        val displayMode = MirrorForegroundService.configuredDisplayMode
        val modeStr = when (displayMode) {
            Protocol.DISPLAY_MODE_16X9 -> "16:9 SmartView (1920x1080)"
            Protocol.DISPLAY_MODE_AOSP_DESKTOP ->
                if (st.active && st.virtualDisplayId > 0) {
                    "Google AOSP Desktop (1920x1080 • 200 DPI • Display #${st.virtualDisplayId})"
                } else {
                    "Google AOSP Desktop (1920x1080 • 200 DPI)"
                }
            else -> "Native Orientation (Display 0)"
        }
        val rcStr = if (MirrorForegroundService.configuredUseVbr) "VBR + QP Clamp" else "CBR"
        val route = MirrorForegroundService.configuredAudioRoute
        val btName = audioManager.findConnectedBluetoothName()

        if (displayMode != lastStyledDisplayMode) {
            styleSegmentButton(modeNativeBtn, displayMode == Protocol.DISPLAY_MODE_NATIVE, "#0284C7", "Nativo")
            styleSegmentButton(mode16x9Btn, displayMode == Protocol.DISPLAY_MODE_16X9, "#0D9488", "16:9 Full")
            styleSegmentButton(
                modeDesktopBtn,
                displayMode == Protocol.DISPLAY_MODE_AOSP_DESKTOP,
                "#7C3AED",
                "Desktop AOSP"
            )
            lastStyledDisplayMode = displayMode
        }

        setTextIfChanged(
            displayModeHintText,
            when (displayMode) {
                Protocol.DISPLAY_MODE_16X9 ->
                    "Ativo: Força o Display 0 para 1920x1080 (16:9 horizontal) tipo SmartView; restaura ao parar."
                Protocol.DISPLAY_MODE_AOSP_DESKTOP ->
                    "Ativo: Modo Desktop AOSP do Google em VirtualDisplay 1920x1080 (200 DPI) independente; tela do celular intacta e restaurada ao parar."
                else ->
                    "Ativo: Espelhamento direto do Display 0 sem alterar resolução ou rotação do celular."
            }
        )
        if (route != lastStyledAudioRoute || btName != lastStyledBtName) {
            styleSegmentButton(audioUsbBtn, route == Protocol.AUDIO_ROUTE_USB_PC, "#0D9488", "USB (PC)")
            styleSegmentButton(audioPhoneBtn, route == Protocol.AUDIO_ROUTE_PHONE, "#0284C7", "Celular")
            styleSegmentButton(
                audioBtBtn,
                route == Protocol.AUDIO_ROUTE_BLUETOOTH,
                "#6366F1",
                if (btName != null) "BT: ${btName.take(10)}" else "Bluetooth"
            )
            lastStyledAudioRoute = route
            lastStyledBtName = btName
        }

        setTextIfChanged(
            audioRouteHintText,
            when (route) {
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
        )

        val targetFps = MirrorForegroundService.configuredTargetFps
        if (targetFps != lastStyledTargetFps) {
            styleSegmentButton(fps60Btn, targetFps <= 60, "#0284C7", "60 Hz Fixo")
            styleSegmentButton(fps120Btn, targetFps > 60, "#10B981", "120 Hz Fixo")
            lastStyledTargetFps = targetFps
        }

        setTextIfChanged(bitrateBtn, "HEVC Bitrate: ${MirrorForegroundService.configuredBitrateMbps} Mbps")
        setTextIfChanged(rcModeBtn, "Rate Control: $rcStr")

        val inDesktop = st.active && st.displayMode == Protocol.DISPLAY_MODE_AOSP_DESKTOP
        if (inDesktop != lastDesktopCoverApplied) {
            lastDesktopCoverApplied = inDesktop
            requestedOrientation = if (inDesktop) {
                ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            } else {
                ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            }
            // Shift scrollable controls below the SurfaceFlinger cover banner (0..560px) occluding Sobreposição
            val topPad = if (inDesktop) PrivilegedDisplayService.OVERLAY_COVER_HEIGHT_PX + 24 else 72
            rootContainer.setPadding(48, topPad, 48, 72)
            if (inDesktop) {
                rootScroll.post { rootScroll.scrollTo(0, 0) }
            }
        }
        val perfActive = MirrorForegroundService.configuredPerformanceMode
        val pacerActive = MirrorForegroundService.configuredFramePacer
        if (perfActive != lastStyledPerfMode) {
            (perfModeBtn.background as? GradientDrawable)?.setColor(
                Color.parseColor(if (perfActive) "#15803D" else "#334155")
            )
            lastStyledPerfMode = perfActive
        }
        setTextIfChanged(
            perfModeBtn,
            if (perfActive) {
                "⚡ Modo Performance (Emulador): ATIVO (Tela OFF + GPU Livre)"
            } else {
                "⚡ Modo Performance (Emulador): DESATIVADO"
            }
        )
        setTextIfChanged(
            pacerModeBtn,
            if (pacerActive) {
                "Pacer FPS: CONSTANTE (Sempre 120/60 — Desktop)"
            } else {
                "Pacer FPS: SOB DEMANDA (GPU Leve — Emuladores)"
            }
        )
        setEnabledIfChanged(dismissRecentsBtn, inDesktop)
        setTextIfChanged(
            lockMenuBtn,
            if (MirrorForegroundService.configuredLockPhoneToApp) {
                "Trava no Menu do App: ATIVA (toque p/ destravar)"
            } else {
                "Trava no Menu do App: DESATIVADA"
            }
        )
        setEnabledIfChanged(screenOffBtn, st.active)
        setTextIfChanged(
            screenOffBtn,
            if (st.phoneScreenOff) {
                "Religar Tela do Celular"
            } else {
                "Apagar Tela do Celular (0% Burn-in)"
            }
        )
        applyPhoneMenuLockUi()

        val readyAudioLabel = when (route) {
            Protocol.AUDIO_ROUTE_USB_PC -> "USB (PC) — 48kHz Studio Lossless LPCM"
            Protocol.AUDIO_ROUTE_PHONE -> "Celular (Alto-falante)"
            Protocol.AUDIO_ROUTE_BLUETOOTH -> if (btName != null) "Bluetooth ($btName)" else "Bluetooth"
            else -> "Auto"
        }

        setTextIfChanged(
            streamStatusText,
            buildString {
                append("State: ${st.status}\n")
                append("Mode: $modeStr\n")
                append("Audio: ${if (st.active) st.audioLabel else readyAudioLabel}\n")
                if (st.active) {
                    append("Video: ${st.width}x${st.height} @ ${st.fps}Hz Fixo | ${st.bitrateMbps}M ${if (st.useVbr) "VBR" else "CBR"}\n")
                    append("Codec: ${st.codecName} (HW MFC Zero-Copy Active)\n")
                } else {
                    append("USB AOA Accessories Detected: $accCount\n")
                    append("Plug USB-C cable into PC receiver to auto-start.\n")
                }
                append("Latency HUD: ${if (st.benchmarkVisible) "VISIBLE" else "Hidden"}")
            }
        )

        setEnabledIfChanged(startStopBtn, gate.isSupported && (st.active || (shizukuGranted && accCount > 0)))
        setTextIfChanged(
            startStopBtn,
            if (st.active) {
                "Stop USB Mirror Stream"
            } else {
                "Connect Attached USB AOA Receiver ($accCount)"
            }
        )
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
        val bg = btn.background as? GradientDrawable
        if (bg != null) {
            bg.setColor(Color.parseColor(if (selected) activeHex else "#1E293B"))
        } else {
            btn.background = GradientDrawable().apply {
                setColor(Color.parseColor(if (selected) activeHex else "#1E293B"))
                cornerRadius = 18f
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
            ).apply { bottomMargin = 16 }
            setOnClickListener { onClick() }
        }
    }
}
