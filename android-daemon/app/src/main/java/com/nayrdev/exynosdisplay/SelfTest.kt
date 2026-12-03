package com.nayrdev.exynosdisplay

import android.os.Looper
import android.os.SystemClock
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * On-device uid=2000 hardware self-test callable via ADB:
 *   APK=$(adb shell pm path com.nayrdev.exynosdisplay | cut -d: -f2 | tr -d '\r')
 *   adb shell CLASSPATH="$APK" app_process / com.nayrdev.exynosdisplay.SelfTest
 *
 * Verifies:
 *   1. Native Display 0 metrics read (without modifying resolution)
 *   2. Android 14/15/16/17 DisplayManager zero-copy screen mirroring as uid=2000
 *   3. c2.exynos.hevc.encoder @ native WxH@Hz 100 Mbps CBR frame production + IDR request
 */
object SelfTest {
    @JvmStatic
    fun main(args: Array<String>) {
        if (Looper.getMainLooper() == null) {
            @Suppress("DEPRECATION")
            Looper.prepareMainLooper()
        }

        println("=== Exynos Xclipse Zero-Copy Mirror Self-Test (uid=${android.os.Process.myUid()}) ===")

        val priv = PrivilegedDisplayService()
        val info = priv.nativeDisplayInfo
        println("[1/4] Native Display 0: ${info.width}x${info.height} @ ${info.refreshRate}Hz rot=${info.rotation} dpi=${info.densityDpi}")

        val csdCount = AtomicInteger(0)
        val frameCount = AtomicInteger(0)
        val keyCount = AtomicInteger(0)
        val totalBytes = AtomicLong(0)
        val firstFrameNs = AtomicLong(0)
        val startNs = SystemClock.elapsedRealtimeNanos()

        val enc = HevcLowLatencyEncoder(
            nativeWidth = info.width,
            nativeHeight = info.height,
            fps = info.refreshRate,
            rotation = info.rotation,
            bitrateBps = HevcLowLatencyEncoder.DEFAULT_BITRATE_BPS,
            onCodecConfig = { w, h, fps, _, bps, csd ->
                val c = csdCount.incrementAndGet()
                println("[2/4] CSD #$c emitted: ${csd.size} bytes (${w}x${h}@${fps}Hz, ${bps / 1_000_000} Mbps)")
            },
            onEncodedFrame = { _, _, size, isKey, tsNs ->
                firstFrameNs.compareAndSet(0L, tsNs)
                val n = frameCount.incrementAndGet()
                if (isKey) keyCount.incrementAndGet()
                totalBytes.addAndGet(size.toLong())
                if (n <= 5 || isKey) {
                    val dtMs = (tsNs - startNs) / 1_000_000.0
                    println("      Frame #$n: ${size} bytes (key=$isKey) @ +${String.format("%.1f", dtMs)} ms")
                }
            },
            onError = { err ->
                System.err.println("[ERR] Encoder callback error: $err")
            }
        )

        val surface = enc.start()
        println("[2/4] Encoder started: ${enc.selectedCodecName} (${enc.encodedWidth}x${enc.encodedHeight})")

        val rc = priv.startMirroring(surface, enc.encodedWidth, enc.encodedHeight)
        if (rc != 0) {
            System.err.println("[FAIL] startMirroring returned rc=$rc")
            enc.stop()
            surface.release()
            kotlin.system.exitProcess(2)
        }
        println("[3/4] Zero-copy Display 0 mirror attached successfully (rc=0)")

        Thread.sleep(700)
        enc.requestSyncFrame()
        Thread.sleep(800)

        val elapsedSec = (SystemClock.elapsedRealtimeNanos() - startNs) / 1e9
        val frames = frameCount.get()
        val keys = keyCount.get()
        val bytes = totalBytes.get()
        val mbps = (bytes * 8.0) / (elapsedSec * 1e6)
        val firstMs = if (firstFrameNs.get() > 0) (firstFrameNs.get() - startNs) / 1e6 else -1.0

        priv.stopMirroring()
        enc.stop()
        surface.release()

        println(
            "[4/4] DONE in ${String.format("%.2f", elapsedSec)}s | " +
                "frames=$frames (keys=$keys, csd=${csdCount.get()}) | " +
                "first_frame=${String.format("%.1f", firstMs)}ms | " +
                "avg=${String.format("%.1f", mbps)} Mbps"
        )
        kotlin.system.exitProcess(if (frames > 0 && csdCount.get() > 0) 0 else 1)
    }
}
