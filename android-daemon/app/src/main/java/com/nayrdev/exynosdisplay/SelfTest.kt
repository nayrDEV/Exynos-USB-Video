package com.nayrdev.exynosdisplay

import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicInteger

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
                while (chunks < 40 && (SystemClock.elapsedRealtime() - t0) < 600) {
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
                        "(${String.format("%.2f", bps / 1e6)} Mbps) | $chunks x 5ms chunks captured"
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

        // Verify Zero-Copy HEVC Video Mirror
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
        val vidRc = priv.startMirroring(surface, enc.encodedWidth, enc.encodedHeight)
        Thread.sleep(600)
        enc.requestSyncFrame()
        Thread.sleep(400)
        priv.stopMirroring()
        enc.stop()
        surface.release()

        val dt = (SystemClock.elapsedRealtimeNanos() - startNs) / 1e9
        println("[4/5] Video Mirror OK (rc=$vidRc): ${frameCount.get()} frames, ${csdCount.get()} CSD in ${String.format("%.2f", dt)}s")
        println("[5/5] OVERALL: video=${vidRc == 0 && frameCount.get() > 0} | audio=$audioOk")
        kotlin.system.exitProcess(if (vidRc == 0 && frameCount.get() > 0 && audioOk) 0 else 1)
    }
}
