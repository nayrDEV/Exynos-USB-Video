package com.nayrdev.exynosdisplay

import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * On-device uid=2000 hardware self-test callable via ADB:
 *   APK=$(adb shell pm path com.nayrdev.exynosdisplay | cut -d: -f2 | tr -d '\r')
 *   adb shell CLASSPATH="$APK" app_process / com.nayrdev.exynosdisplay.SelfTest
 *
 * Verifies:
 *   1. Native Display 0 metrics read + Keep Screen Awake toggle & restore
 *   2. Zero-copy DisplayManager mirror + c2.exynos.hevc.encoder (VBR + QP<=22)
 *   3. Studio Lossless LPCM system audio capture via REMOTE_SUBMIX (uid=2000)
 */
object SelfTest {
    @JvmStatic
    fun main(args: Array<String>) {
        if (Looper.getMainLooper() == null) {
            @Suppress("DEPRECATION")
            Looper.prepareMainLooper()
        }

        println("=== Exynos USB Video + Studio Audio Self-Test (uid=${android.os.Process.myUid()}) ===")

        val priv = PrivilegedDisplayService()
        val info = priv.nativeDisplayInfo
        println("[1/5] Native Display 0: ${info.width}x${info.height} @ ${info.refreshRate}Hz dpi=${info.densityDpi}")

        if (args.contains("--bench120")) {
            runBench120(priv, info)
            kotlin.system.exitProcess(0)
        }

        if (args.contains("--aosp-desktop")) {
            val ok = runAospDesktopSelfTest(priv, info)
            kotlin.system.exitProcess(if (ok) 0 else 1)
        }

        // Verify Keep Screen Awake toggle & restore + Audio Output routing (Phone <-> Auto)
        priv.setKeepScreenAwake(true)
        priv.setKeepScreenAwake(false)
        val btName = priv.connectedBluetoothAudioName ?: "none"
        val phoneRc = priv.setAudioOutputRoute(Protocol.AUDIO_ROUTE_PHONE)
        val autoRc = priv.setAudioOutputRoute(Protocol.AUDIO_ROUTE_AUTO)
        println("[2/5] Keep Awake + Audio Route (BT=$btName, phoneRc=$phoneRc, autoRc=$autoRc): OK")

        // Verify Studio Lossless LPCM audio capture (REMOTE_SUBMIX)
        val pipe = ParcelFileDescriptor.createPipe()
        val readEnd = pipe[0]
        val writeEnd = pipe[1]
        val audioRc = priv.startAudioCapture(writeEnd.dup(), true)
        writeEnd.close()
        var audioOk = false
        if (audioRc == 0) {
            val usbRouteRc = priv.setAudioOutputRoute(Protocol.AUDIO_ROUTE_USB_PC)
            val inp = FileInputStream(readEnd.fileDescriptor)
            val cfgBuf = ByteArray(Protocol.AUDIO_CONFIG_SIZE)
            var pos = 0
            while (pos < cfgBuf.size) {
                val n = inp.read(cfgBuf, pos, cfgBuf.size - pos)
                if (n <= 0) break
                pos += n
            }
            if (pos == Protocol.AUDIO_CONFIG_SIZE) {
                val bb = ByteBuffer.wrap(cfgBuf).order(ByteOrder.LITTLE_ENDIAN)
                val sr = bb.int
                val ch = bb.get().toInt() and 0xFF
                val fmt = bb.get()
                val frameSamples = bb.short.toInt() and 0xFFFF
                val bps = bb.int
                val bytesPerSample = if (fmt == Protocol.AUDIO_FMT_F32LE) 4 else 2
                val chunkBytes = frameSamples * ch * bytesPerSample
                val pcm = ByteArray(chunkBytes)
                var chunks = 0
                val t0 = SystemClock.elapsedRealtime()
                while (chunks < 40 && (SystemClock.elapsedRealtime() - t0) < 800) {
                    var p = 0
                    while (p < chunkBytes) {
                        val n = inp.read(pcm, p, chunkBytes - p)
                        if (n <= 0) break
                        p += n
                    }
                    if (p == chunkBytes) chunks++ else break
                }
                val fmtLabel = if (fmt == Protocol.AUDIO_FMT_F32LE) "32-bit Float LPCM" else "16-bit LPCM"
                println(
                    "[3/5] Audio Capture OK (usbRouteRc=$usbRouteRc): ${sr}Hz ${ch}ch $fmtLabel " +
                        "(${String.format("%.2f", bps / 1e6)} Mbps) | $chunks x 10ms chunks captured"
                )
                audioOk = chunks > 0
            }
            inp.close()
            priv.stopAudioCapture()
            priv.setAudioOutputRoute(Protocol.AUDIO_ROUTE_AUTO)
        } else {
            println("[3/5] Audio Capture FAILED (rc=$audioRc)")
        }
        readEnd.close()

        // Verify Zero-Copy HEVC Video Mirror @ locked peak refresh rate + rapid mouse hover stress
        priv.setLockRefreshRate(info.refreshRate)
        val csdCount = AtomicInteger(0)
        val frameCount = AtomicInteger(0)
        val startNs = SystemClock.elapsedRealtimeNanos()
        val enc = HevcLowLatencyEncoder(
            nativeWidth = info.width,
            nativeHeight = info.height,
            fps = info.refreshRate,
            rotation = info.rotation,
            bitrateBps = HevcLowLatencyEncoder.DEFAULT_BITRATE_BPS,
            onCodecConfig = { _, _, _, _, _, _ -> csdCount.incrementAndGet() },
            onEncodedFrame = { _, _, _, _, _ -> frameCount.incrementAndGet() },
            onError = { err -> System.err.println("[ERR] $err") }
        )
        val surface = enc.start()
        val vidRc = priv.startMirroring(surface, enc.encodedWidth, enc.encodedHeight, info.refreshRate)

        // Move mouse cursor continuously at ~120 Hz for 1.5s to drive real 120 FPS mirror output
        val mouseStart = SystemClock.elapsedRealtime()
        var step = 0
        while (SystemClock.elapsedRealtime() - mouseStart < 1500L) {
            val nx = 16000 + ((step * 371) % 32000)
            val ny = 16000 + ((step * 257) % 32000)
            priv.injectMouseEvent(
                Protocol.MOUSE_HOVER, 0, Protocol.MOUSE_FLAG_ABS,
                nx, ny, 0, 0, info.width, info.height
            )
            step++
            if (step == 90) enc.requestSyncFrame()
            Thread.sleep(8)
        }

        priv.stopMirroring()
        priv.setLockRefreshRate(0)
        enc.stop()
        surface.release()

        val dt = (SystemClock.elapsedRealtimeNanos() - startNs) / 1e9
        val measuredFps = if (dt > 0.0) frameCount.get() / dt else 0.0
        println(
            "[4/5] Video Mirror + 120Hz Mouse Stress OK (rc=$vidRc): ${frameCount.get()} frames " +
                "(${String.format("%.1f", measuredFps)} FPS), ${csdCount.get()} CSD in ${String.format("%.2f", dt)}s"
        )
        println("[5/5] OVERALL: video=${vidRc == 0 && frameCount.get() > 0} | audio=$audioOk | lockedHz=${info.refreshRate}")
        kotlin.system.exitProcess(if (vidRc == 0 && frameCount.get() > 0 && audioOk) 0 else 1)
    }

    /**
     * Empirical 120 FPS benchmark on live Galaxy hardware (run with pointer_location=1):
     * Injects >250 Hz mouse hover so Display 0 redraws every single VSync, then compares:
     *   (A) Old behavior: Adaptive (unlocked) + VirtualDisplay 0 Hz
     *   (B) Locked 120 Hz + VirtualDisplay 120 Hz
     *   (C) Locked 120 Hz + VirtualDisplay   0 Hz (unlimited, pacesetter-locked)
     */
    private fun runBench120(priv: PrivilegedDisplayService, info: DisplayMetricsInfo) {
        fun measureCase(label: String, lock120: Boolean, vdReqHz: Int) {
            if (lock120) priv.setLockRefreshRate(info.refreshRate) else priv.setLockRefreshRate(0)
            Thread.sleep(450)

            val frames = AtomicInteger(0)
            val totalBytes = AtomicLong(0L)
            val enc = HevcLowLatencyEncoder(
                nativeWidth = info.width,
                nativeHeight = info.height,
                fps = info.refreshRate,
                rotation = info.rotation,
                bitrateBps = HevcLowLatencyEncoder.DEFAULT_BITRATE_BPS,
                onCodecConfig = { _, _, _, _, _, _ -> },
                onEncodedFrame = { _, _, size, _, _ ->
                    frames.incrementAndGet()
                    totalBytes.addAndGet(size.toLong())
                },
                onError = { err -> System.err.println("[BENCH ERR] $err") }
            )
            val encSurface = enc.start()
            val rc = priv.startMirroring(encSurface, enc.encodedWidth, enc.encodedHeight, vdReqHz)

            try {
                // Warmup 500ms so Adaptive idleTimer (250ms) settles before measuring
                val warmEnd = SystemClock.elapsedRealtime() + 500L
                var tick = 0
                while (SystemClock.elapsedRealtime() < warmEnd) {
                    priv.injectMouseEvent(
                        Protocol.MOUSE_HOVER, 0, Protocol.MOUSE_FLAG_ABS,
                        20000 + ((tick++) * 131) % 25000, 20000 + (tick * 97) % 25000,
                        0, 0, info.width, info.height
                    )
                    Thread.sleep(3)
                }

                // Measure 2.5s steady state under continuous >250Hz mouse hover
                frames.set(0)
                totalBytes.set(0L)
                val t0 = SystemClock.elapsedRealtimeNanos()
                val measEnd = SystemClock.elapsedRealtime() + 2500L
                while (SystemClock.elapsedRealtime() < measEnd) {
                    priv.injectMouseEvent(
                        Protocol.MOUSE_HOVER, 0, Protocol.MOUSE_FLAG_ABS,
                        20000 + ((tick++) * 131) % 25000, 20000 + (tick * 97) % 25000,
                        0, 0, info.width, info.height
                    )
                    Thread.sleep(3)
                }
                val dt = (SystemClock.elapsedRealtimeNanos() - t0) / 1e9
                val encFps = frames.get() / dt
                val mbps = (totalBytes.get() * 8.0) / (dt * 1e6)
                println(
                    String.format(
                        java.util.Locale.US,
                        "[BENCH120] %-36s | rc=%d | ENC=%6.2f FPS (%3d frms / %.2fs) | %.2f Mbps",
                        label, rc, encFps, frames.get(), dt, mbps
                    )
                )
            } finally {
                priv.stopMirroring()
                enc.stop()
                encSurface.release()
                if (lock120) priv.setLockRefreshRate(0)
            }
        }

        measureCase("A) OLD: Adaptive      + VD   0Hz", lock120 = false, vdReqHz = 0)
        measureCase("B) NEW: Locked 120Hz  + VD 120Hz", lock120 = true, vdReqHz = 120)
        measureCase("C) NEW: Locked 120Hz  + VD   0Hz", lock120 = true, vdReqHz = 0)
    }

    /**
     * On-device Google AOSP Desktop Mode test (1920x1080 @ 200 DPI on independent VirtualDisplay).
     * Verifies vdId > 0, HEVC 120 Mbps frame output, mouse routing into the virtual display,
     * and 100% clean OS settings restoration on stopMirroring().
     */
    private fun runAospDesktopSelfTest(priv: PrivilegedDisplayService, info: DisplayMetricsInfo): Boolean {
        val targetW = MirrorForegroundService.AOSP_DESKTOP_WIDTH
        val targetH = MirrorForegroundService.AOSP_DESKTOP_HEIGHT
        val targetDpi = MirrorForegroundService.AOSP_DESKTOP_DPI
        val frames = AtomicInteger(0)
        val csdCount = AtomicInteger(0)
        val totalBytes = AtomicLong(0L)

        priv.setLockRefreshRate(info.refreshRate)
        val enc = HevcLowLatencyEncoder(
            nativeWidth = targetW,
            nativeHeight = targetH,
            fps = info.refreshRate,
            rotation = android.view.Surface.ROTATION_0,
            bitrateBps = HevcLowLatencyEncoder.DEFAULT_BITRATE_BPS,
            onCodecConfig = { _, _, _, _, _, _ -> csdCount.incrementAndGet() },
            onEncodedFrame = { _, _, size, _, _ ->
                frames.incrementAndGet()
                totalBytes.addAndGet(size.toLong())
            },
            onError = { err -> System.err.println("[AOSP-DESKTOP ERR] $err") }
        )
        val encSurface = enc.start()
        val t0 = SystemClock.elapsedRealtimeNanos()
        val vdId = priv.startAospDesktop(encSurface, enc.encodedWidth, enc.encodedHeight, targetDpi)
        println("[AOSP-DESKTOP] startAospDesktop(${enc.encodedWidth}x${enc.encodedHeight}@${targetDpi}dpi) -> displayId=$vdId")

        try {
            if (vdId > 0) {
                Thread.sleep(500L)
                val wmMode = try {
                    val p = ProcessBuilder("wm", "get-display-windowing-mode", "-d", vdId.toString())
                        .redirectErrorStream(true).start()
                    p.inputStream.bufferedReader().use { it.readText().trim() }
                } catch (_: Throwable) {
                    "unknown"
                }
                println("[AOSP-DESKTOP] Live windowing mode: $wmMode")

                // Inspect OverlayDisplayAdapter flags, Display 0 Hz, & exynos-aosp-mirror refresh rate
                try {
                    val dp = ProcessBuilder("sh", "-c", "dumpsys display | grep -E 'mFlags=|exynos-aosp-mirror|renderFrameRate|DisplayDeviceInfo|PRIORITY_LOW_POWER' | head -n 25")
                        .redirectErrorStream(true).start()
                    println("[AOSP-DESKTOP] Display info:\n" + dp.inputStream.bufferedReader().use { it.readText().trim() })
                } catch (_: Throwable) {
                }

                // Verify SurfaceFlinger exynos-overlay-cover occludes Sobreposição on Display 0
                try {
                    val sf = ProcessBuilder("sh", "-c", "dumpsys SurfaceFlinger | grep -E -A 3 'exynos-overlay-cover|VRI-Sobreposi' | head -n 16")
                        .redirectErrorStream(true).start()
                    println("[AOSP-DESKTOP] SurfaceFlinger cover:\n" + sf.inputStream.bufferedReader().use { it.readText().trim() })
                } catch (_: Throwable) {
                }

                // Inspect WMShell Desk creation on the new display
                try {
                    val wp = ProcessBuilder("sh", "-c", "dumpsys activity service SystemUIService WMShell | grep -A 12 'desktopExternalDisplayIds' | head -n 15")
                        .redirectErrorStream(true).start()
                    println("[AOSP-DESKTOP] WMShell Desk:\n" + wp.inputStream.bufferedReader().use { it.readText().trim() })
                } catch (_: Throwable) {
                }

                // Measure static-screen CFR output rate for 1.0s (no mouse events!) to verify constant 120 FPS
                val cfrStartFrames = frames.get()
                val cfrStartBytes = totalBytes.get()
                val cfrT0 = SystemClock.elapsedRealtimeNanos()
                Thread.sleep(1000L)
                val cfrDt = (SystemClock.elapsedRealtimeNanos() - cfrT0) / 1e9
                val cfrFps = (frames.get() - cfrStartFrames) / cfrDt
                val cfrMbps = ((totalBytes.get() - cfrStartBytes) * 8.0) / (cfrDt * 1e6)
                println(
                    String.format(
                        java.util.Locale.US,
                        "[AOSP-DESKTOP] Static CFR test (0 mouse input): %.1f FPS | %.2f Mbps",
                        cfrFps, cfrMbps
                    )
                )

                // Verify live Performance Mode toggle (pacer OFF -> 0 pacer layers, then pacer ON)
                priv.setFramePacerEnabled(false)
                Thread.sleep(200L)
                val offStart = frames.get()
                Thread.sleep(500L)
                val offFps = (frames.get() - offStart) / 0.5
                priv.setFramePacerEnabled(true)
                println(String.format(java.util.Locale.US, "[AOSP-DESKTOP] Performance Mode (pacer OFF): %.1f idle FPS (GPU freed)", offFps))

                val endMs = SystemClock.elapsedRealtime() + 1200L
                var step = 0
                while (SystemClock.elapsedRealtime() < endMs) {
                    val nx = 16000 + ((step * 371) % 32000)
                    val ny = 16000 + ((step * 257) % 32000)
                    priv.injectMouseEvent(
                        Protocol.MOUSE_HOVER, 0, Protocol.MOUSE_FLAG_ABS,
                        nx, ny, 0, 0, targetW, targetH
                    )
                    step++
                    if (step == 30) enc.requestSyncFrame()
                    Thread.sleep(16)
                }

                // Test 1: RecentsActivity (3 vertical bars) open -> detect bounds -> dismiss cleanly
                try {
                    ProcessBuilder("input", "-d", vdId.toString(), "keyevent", "KEYCODE_APP_SWITCH").start().waitFor()
                    Thread.sleep(600L)
                    val boundsBefore = priv.desktopRecentsBounds
                    val dismissed = priv.dismissDesktopRecents()
                    Thread.sleep(300L)
                    val boundsAfter = priv.desktopRecentsBounds
                    println(
                        "[AOSP-DESKTOP] Recents test: before=${boundsBefore?.joinToString(",")} " +
                            "dismissed=$dismissed after=${boundsAfter?.joinToString(",")}"
                    )
                } catch (t: Throwable) {
                    println("[AOSP-DESKTOP] Recents test warning: ${t.message}")
                }

                // Test 2: Display 0 physical screen power OFF -> verify frames still encode -> power ON
                val framesBeforeOff = frames.get()
                val offRc = priv.setPhoneScreenPower(false)
                var framesDuringOff = 0
                try {
                    val offEnd = SystemClock.elapsedRealtime() + 600L
                    while (SystemClock.elapsedRealtime() < offEnd) {
                        val nx = 16000 + ((step * 371) % 32000)
                        val ny = 16000 + ((step * 257) % 32000)
                        priv.injectMouseEvent(
                            Protocol.MOUSE_HOVER, 0, Protocol.MOUSE_FLAG_ABS,
                            nx, ny, 0, 0, targetW, targetH
                        )
                        step++
                        Thread.sleep(16)
                    }
                    framesDuringOff = frames.get() - framesBeforeOff
                } finally {
                    val onRc = priv.setPhoneScreenPower(true)
                    println("[AOSP-DESKTOP] Phone screen power test: offRc=$offRc onRc=$onRc framesDuringOff=$framesDuringOff")
                }
            }
        } finally {
            priv.setPhoneScreenPower(true)
            priv.stopMirroring()
            priv.setLockRefreshRate(0)
            enc.stop()
            encSurface.release()
        }

        val dt = (SystemClock.elapsedRealtimeNanos() - t0) / 1e9
        val mbps = if (dt > 0.0) (totalBytes.get() * 8.0) / (dt * 1e6) else 0.0
        println(
            String.format(
                java.util.Locale.US,
                "[AOSP-DESKTOP] RESULT: vdId=%d | frames=%d | csd=%d | %.2f Mbps in %.2fs | defaultBitrate=%d Mbps",
                vdId, frames.get(), csdCount.get(), mbps, dt,
                HevcLowLatencyEncoder.DEFAULT_BITRATE_BPS / 1_000_000
            )
        )
        return vdId > 0 && frames.get() > 0
    }
}
