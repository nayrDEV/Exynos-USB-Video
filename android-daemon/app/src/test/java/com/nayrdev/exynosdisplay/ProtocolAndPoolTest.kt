package com.nayrdev.exynosdisplay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Headless JVM unit & stress tests for binary wire protocol and Bug B1 TX pool isolation.
 */
class ProtocolAndPoolTest {

    @Test
    fun headerRoundtripAndValidation() {
        val buf = ByteArray(Protocol.HEADER_SIZE)
        Protocol.writeHeader(
            dst = buf,
            offset = 0,
            type = Protocol.PKT_VIDEO_FRAME,
            flags = Protocol.FLAG_KEYFRAME,
            seq = 42,
            payloadLen = 123456,
            timestampNs = 9876543210123L
        )
        val parsed = Protocol.parseHeader(buf, 0)
        assertNotNull(parsed)
        assertEquals(Protocol.PKT_VIDEO_FRAME, parsed!!.type)
        assertEquals(Protocol.FLAG_KEYFRAME, parsed.flags)
        assertEquals(42, parsed.seq)
        assertEquals(123456, parsed.payloadLen)
        assertEquals(9876543210123L, parsed.timestampNs)

        // Verify zero-alloc in-place sequence patching (used by single-thread USB TX loop)
        Protocol.patchSeq(buf, 0x12345678, 0)
        val patched = Protocol.parseHeader(buf, 0)
        assertNotNull(patched)
        assertEquals(0x12345678, patched!!.seq)
        assertEquals(Protocol.PKT_VIDEO_FRAME, patched.type)
        assertEquals(123456, patched.payloadLen)

        // Corrupt magic must be rejected cleanly
        buf[0] = 0x00
        assertNull(Protocol.parseHeader(buf, 0))
    }

    @Test
    fun videoAndAudioConfigPayloadExactByteLayout() {
        val csd = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x40, 0x01)
        val vbuf = Protocol.buildVideoConfigPayload(1080, 2340, 120, 0, 100_000_000, csd)
        assertEquals(Protocol.VIDEO_CONFIG_SIZE + csd.size, vbuf.size)
        val vbb = ByteBuffer.wrap(vbuf).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(1080, vbb.int)
        assertEquals(2340, vbb.int)
        assertEquals(120, vbb.short.toInt() and 0xFFFF)
        assertEquals(0, vbb.get().toInt())
        assertEquals(Protocol.CODEC_HEVC, vbb.get())
        assertEquals(100_000_000, vbb.int)

        val abuf = Protocol.buildAudioConfigPayload(48000, 2, Protocol.AUDIO_FMT_F32LE, 240, 3_072_000)
        assertEquals(Protocol.AUDIO_CONFIG_SIZE, abuf.size)
        val abb = ByteBuffer.wrap(abuf).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(48000, abb.int)
        assertEquals(2, abb.get().toInt() and 0xFF)
        assertEquals(Protocol.AUDIO_FMT_F32LE, abb.get())
        assertEquals(240, abb.short.toInt() and 0xFFFF)
        assertEquals(3_072_000, abb.int)
    }

    @Test
    fun bugB1_txPoolStrictIsolationUnderExtremeUsbSaturation() {
        val pool = UsbAoaTransport.TxPoolQueue(
            videoSlots = 6,
            audioSlots = 16,
            initialVideoCap = 1024,
            initialAudioCap = 256
        )

        // Interleave control packets, 16 audio packets, and 6 video packets so video pool is 100% saturated
        val ctrl1 = pool.acquireControlSlot(64).apply { isControl = true; length = 64 }
        assertTrue(pool.offerControl(ctrl1))

        repeat(10) {
            val a = pool.acquireAudioSlot()
            assertNotNull("Audio slot should be available", a)
            assertTrue(a!!.isAudioSlot)
            a.isControl = false
            a.length = 1920
            assertTrue(pool.offerVideoOrAudio(a))
        }

        repeat(6) {
            val (v, saturated) = pool.acquireVideoSlotOrReclaim()
            assertNotNull(v)
            assertFalse(saturated)
            assertFalse("Video slot must not be audio slot", v!!.isAudioSlot)
            v.isControl = false
            v.length = 500
            assertTrue(pool.offerVideoOrAudio(v))
        }

        // Hammer 500 saturated video frames while audio & control packets sit in txQueue!
        repeat(500) { iter ->
            val (v, saturated) = pool.acquireVideoSlotOrReclaim()
            assertTrue("Pool must report saturation", saturated)
            assertNotNull("Must reclaim a video slot", v)
            assertFalse("CRITICAL B1: Must NEVER steal an audio slot for video!", v!!.isAudioSlot)
            assertFalse("CRITICAL B1: Must NEVER steal a control packet for video!", v.isControl)

            if (iter % 5 == 0) {
                // Keyframe re-enqueued
                v.isControl = false
                v.length = 700
                assertTrue(pool.offerVideoOrAudio(v))
            } else {
                // Non-keyframe returned to pool
                pool.releaseSlot(v)
                // Re-acquire immediately to keep pool full
                val (v2, _) = pool.acquireVideoSlotOrReclaim()
                assertNotNull(v2)
                assertFalse(v2!!.isAudioSlot)
                pool.offerVideoOrAudio(v2)
            }
        }

        // Verify control + audio packets strictly preempt queued video frames (zero audio crackles!)
        var drainedCtrl = 0
        var drainedAudio = 0
        var drainedVideo = 0
        var sawVideo = false
        while (!pool.isQueueEmpty()) {
            val p = pool.pollNextNonBlocking()!!
            when {
                p.isControl -> {
                    assertFalse("Control packet must drain BEFORE video frames", sawVideo)
                    drainedCtrl++
                }
                p.isAudioSlot -> {
                    assertFalse("Audio packet must strictly preempt queued video frames", sawVideo)
                    drainedAudio++
                }
                else -> {
                    sawVideo = true
                    drainedVideo++
                }
            }
            pool.releaseSlot(p)
        }

        assertEquals("Control packet must NEVER be dropped during video saturation", 1, drainedCtrl)
        assertEquals("Audio packets must NEVER be stolen during video saturation", 10, drainedAudio)
        assertEquals("All 6 video slots must be accounted for", 6, drainedVideo)

        // Verify ZERO slot leak and ZERO pool cross-contamination!
        assertEquals(6, pool.videoFreePool.size)
        assertEquals(16, pool.audioFreePool.size)
        assertTrue(pool.videoFreePool.all { !it.isAudioSlot })
        assertTrue(pool.audioFreePool.all { it.isAudioSlot })
    }

    @Test
    fun defaultBitrate120MbpsAndDisplayModeConstants() {
        assertEquals(120_000_000, HevcLowLatencyEncoder.DEFAULT_BITRATE_BPS)
        assertEquals(120, MirrorForegroundService.configuredBitrateMbps)
        assertEquals(120, MirrorForegroundService.configuredTargetFps)
        assertEquals(120, MirrorForegroundService.StreamTelemetry().bitrateMbps)
        assertEquals(4, UsbAoaTransport.VIDEO_POOL_SLOTS)

        assertEquals(0, Protocol.DISPLAY_MODE_NATIVE)
        assertEquals(1, Protocol.DISPLAY_MODE_16X9)
        assertEquals(2, Protocol.DISPLAY_MODE_AOSP_DESKTOP)

        assertEquals(1920, MirrorForegroundService.AOSP_DESKTOP_WIDTH)
        assertEquals(1080, MirrorForegroundService.AOSP_DESKTOP_HEIGHT)
        assertEquals(200, MirrorForegroundService.AOSP_DESKTOP_DPI)
    }

    @Test
    fun txPoolPreservesQueuedKeyframesDuringSaturation() {
        val pool = UsbAoaTransport.TxPoolQueue(videoSlots = 3, audioSlots = 2)

        // Slot 1: Keyframe, Slots 2-3: P-frames
        val (k1, _) = pool.acquireVideoSlotOrReclaim()
        k1!!.isKeyframe = true; k1.length = 111
        pool.offerVideoOrAudio(k1)

        val (p1, _) = pool.acquireVideoSlotOrReclaim()
        p1!!.isKeyframe = false; p1.length = 222
        pool.offerVideoOrAudio(p1)

        val (p2, _) = pool.acquireVideoSlotOrReclaim()
        p2!!.isKeyframe = false; p2.length = 333
        pool.offerVideoOrAudio(p2)

        // Pool is now full; reclaiming must evict oldest P-frame (222), NOT the queued Keyframe (111)
        val (reclaimed, saturated) = pool.acquireVideoSlotOrReclaim()
        assertTrue(saturated)
        assertNotNull(reclaimed)
        assertFalse("Must evict P-frame before evicting queued IDR keyframe", reclaimed!!.isKeyframe)
        assertEquals(222, reclaimed.length)
        pool.releaseSlot(reclaimed)

        // Remaining queue must still start with the preserved Keyframe (111)
        val first = pool.pollNextNonBlocking()!!
        assertTrue(first.isKeyframe)
        assertEquals(111, first.length)
        pool.releaseSlot(first)

        val second = pool.pollNextNonBlocking()!!
        assertFalse(second.isKeyframe)
        assertEquals(333, second.length)
        pool.releaseSlot(second)
    }

    @Test
    fun directByteBufferHeaderAndSilenceDetector() {
        val direct = ByteBuffer.allocateDirect(64).order(ByteOrder.LITTLE_ENDIAN)
        assertTrue(direct.isDirect)
        Protocol.writeHeader(
            dst = direct,
            type = Protocol.PKT_VIDEO_FRAME,
            flags = Protocol.FLAG_KEYFRAME,
            seq = 7,
            payloadLen = 65432,
            timestampNs = 11223344556677L
        )
        Protocol.patchSeq(direct, 999)

        val arr = ByteArray(Protocol.HEADER_SIZE)
        direct.position(0)
        direct.get(arr, 0, Protocol.HEADER_SIZE)
        val parsed = Protocol.parseHeader(arr, 0)
        assertNotNull(parsed)
        assertEquals(Protocol.PKT_VIDEO_FRAME, parsed!!.type)
        assertEquals(Protocol.FLAG_KEYFRAME, parsed.flags)
        assertEquals(999, parsed.seq)
        assertEquals(65432, parsed.payloadLen)
        assertEquals(11223344556677L, parsed.timestampNs)

        // Zero-allocation silence detector (10ms LPCM chunks)
        val zeros = ByteArray(3840)
        assertTrue(Protocol.isSilentPcmChunk(zeros, zeros.size))
        zeros[3839] = 1
        assertFalse(Protocol.isSilentPcmChunk(zeros, zeros.size))
        zeros[3839] = 0
        zeros[123] = -1
        assertFalse(Protocol.isSilentPcmChunk(zeros, zeros.size))
    }
}
