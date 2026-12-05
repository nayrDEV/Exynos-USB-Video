package com.nayrdev.exynosdisplay

import android.hardware.usb.UsbAccessory
import android.hardware.usb.UsbManager
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import android.util.Log
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Bidirectional raw USB Bulk transport over Android Open Accessory 2.0 (ParcelFileDescriptor).
 *
 * Non-blocking TX architecture (Zero SurfaceFlinger/MediaCodec stall):
 *   - MediaCodec callback copies encoded NALU into a pre-allocated pooled slot (<0.1ms) and
 *     releases the MediaCodec output buffer IMMEDIATELY.
 *   - Dedicated high-priority `aoa-usb-tx` thread drains slots over USB Bulk IN so USB 2.0
 *     backpressure NEVER slows down the phone's UI or games.
 *   - Enforces USB 2.0 short-packet termination (pads 1 Annex-B trailing_zero_8bits byte if
 *     total transfer is an exact multiple of 512 bytes) to eliminate +8-16ms ZLP stalls.
 */
class UsbAoaTransport(
    private val usbManager: UsbManager,
    private val accessory: UsbAccessory,
    private val listener: Listener
) {
    interface Listener {
        fun onMouseInput(action: Int, buttons: Int, flags: Int, x: Int, y: Int, vscroll: Int, hscroll: Int)
        fun onKeyInput(action: Int, repeat: Int, androidKeyCode: Int, metaState: Int)
        fun onIdrRequested()
        fun onBenchmarkToggle(mode: Int)
        fun onRemoteStop()
        fun onDisconnected(reason: String)
    }

    private class TxPacket(initialCap: Int, val isAudioSlot: Boolean = false) {
        var data: ByteArray = ByteArray(initialCap)
        var length: Int = 0
        var isControl: Boolean = false

        fun ensureCapacity(needed: Int) {
            if (needed > data.size) {
                val newCap = ((needed + 65535) / 65536) * 65536
                data = ByteArray(newCap)
            }
        }
    }

    companion object {
        private const val TAG = "UsbAoaTransport"
        private const val VIDEO_POOL_SLOTS = 6
        private const val AUDIO_POOL_SLOTS = 16
        private const val INITIAL_VIDEO_CAP = 384 * 1024
        private const val INITIAL_AUDIO_CAP = 8192
        private const val USB_HS_MAX_PKT = 512
    }

    private var pfd: ParcelFileDescriptor? = null
    private var inputStream: FileInputStream? = null
    private var outputStream: FileOutputStream? = null
    private var txThread: Thread? = null
    private var rxThread: Thread? = null

    private val running = AtomicBoolean(false)
    private val txSeq = AtomicInteger(0)
    private val needIdrSync = AtomicBoolean(false)

    // Separate video & audio zero-GC pools feeding the single USB Bulk IN writer thread
    private val freePool = ArrayBlockingQueue<TxPacket>(VIDEO_POOL_SLOTS)
    private val audioFreePool = ArrayBlockingQueue<TxPacket>(AUDIO_POOL_SLOTS)
    private val txQueue = ArrayBlockingQueue<TxPacket>(VIDEO_POOL_SLOTS + AUDIO_POOL_SLOTS + 4)

    init {
        repeat(VIDEO_POOL_SLOTS) {
            freePool.offer(TxPacket(INITIAL_VIDEO_CAP, isAudioSlot = false))
        }
        repeat(AUDIO_POOL_SLOTS) {
            audioFreePool.offer(TxPacket(INITIAL_AUDIO_CAP, isAudioSlot = true))
        }
    }

    fun open(): Boolean {
        val opened = usbManager.openAccessory(accessory)
        if (opened == null) {
            Log.e(TAG, "UsbManager.openAccessory returned null (permission missing or detached)")
            return false
        }

        pfd = opened
        val fd = opened.fileDescriptor
        inputStream = FileInputStream(fd)
        outputStream = FileOutputStream(fd)
        running.set(true)

        txThread = Thread({ runTxLoop() }, "aoa-usb-tx").apply {
            isDaemon = true
            start()
        }

        rxThread = Thread({ runRxLoop() }, "aoa-usb-rx").apply {
            isDaemon = true
            start()
        }

        Log.i(TAG, "USB AOA 2.0 Async Bulk transport opened (${accessory.manufacturer}/${accessory.model})")
        return true
    }

    fun sendVideoConfig(
        width: Int,
        height: Int,
        fps: Int,
        rotation: Int,
        bitrateBps: Int,
        csd: ByteArray?
    ) {
        val payload = Protocol.buildVideoConfigPayload(width, height, fps, rotation, bitrateBps, csd)
        enqueueControlPacket(
            type = Protocol.PKT_VIDEO_CONFIG,
            flags = Protocol.FLAG_CODEC_CONFIG,
            payload = payload,
            timestampNs = SystemClock.elapsedRealtimeNanos()
        )
    }

    /**
     * Non-blocking copy from MediaCodec's direct ByteBuffer into a pooled TX slot.
     * Always returns immediately so caller can release the MediaCodec buffer in <0.1ms.
     */
    fun sendVideoFrame(
        src: ByteBuffer,
        offset: Int,
        size: Int,
        isKeyframe: Boolean,
        timestampNs: Long
    ) {
        if (!running.get()) return

        // If a previous P-frame was dropped due to USB saturation, wait for the requested IDR
        if (needIdrSync.get()) {
            if (!isKeyframe) {
                return
            }
            needIdrSync.set(false)
        }

        var slot = freePool.poll()
        if (slot == null) {
            // Queue saturated: drop oldest non-control video frame & trigger clean IDR recovery
            val dropped = txQueue.poll()
            if (dropped != null && !dropped.isControl) {
                slot = dropped
                if (!isKeyframe) {
                    needIdrSync.set(true)
                    listener.onIdrRequested()
                    freePool.offer(slot)
                    return
                }
            } else {
                if (dropped != null) {
                    txQueue.offer(dropped)
                }
                needIdrSync.set(true)
                listener.onIdrRequested()
                return
            }
        }

        // Pad 1 Annex-B trailing_zero_8bits byte if exact multiple of 512B to guarantee USB 2.0 short packet
        val pad = if ((Protocol.HEADER_SIZE + size) % USB_HS_MAX_PKT == 0) 1 else 0
        val payloadLen = size + pad
        val total = Protocol.HEADER_SIZE + payloadLen

        slot.ensureCapacity(total)
        slot.isControl = false
        slot.length = total

        val seq = txSeq.incrementAndGet()
        val flags = if (isKeyframe) Protocol.FLAG_KEYFRAME else Protocol.FLAG_NONE
        Protocol.writeHeader(slot.data, 0, Protocol.PKT_VIDEO_FRAME, flags, seq, payloadLen, timestampNs)

        src.position(offset)
        src.limit(offset + size)
        src.get(slot.data, Protocol.HEADER_SIZE, size)
        if (pad == 1) {
            slot.data[Protocol.HEADER_SIZE + size] = 0
        }

        if (!txQueue.offer(slot)) {
            freePool.offer(slot)
            needIdrSync.set(true)
            listener.onIdrRequested()
        }
    }

    fun sendAudioConfig(configPayload12B: ByteArray) {
        enqueueControlPacket(
            type = Protocol.PKT_AUDIO_CONFIG,
            flags = Protocol.FLAG_CODEC_CONFIG,
            payload = configPayload12B,
            timestampNs = SystemClock.elapsedRealtimeNanos()
        )
    }

    /**
     * Non-blocking zero-GC enqueue of 5ms uncompressed LPCM audio chunk onto USB Bulk IN.
     */
    fun sendAudioFrame(pcm: ByteArray, offset: Int, size: Int, timestampNs: Long) {
        if (!running.get() || size <= 0) return
        val slot = audioFreePool.poll() ?: return // Drop silently if USB momentarily stalled
        val total = Protocol.HEADER_SIZE + size
        slot.ensureCapacity(total)
        slot.isControl = false
        slot.length = total

        val seq = txSeq.incrementAndGet()
        Protocol.writeHeader(slot.data, 0, Protocol.PKT_AUDIO_FRAME, Protocol.FLAG_NONE, seq, size, timestampNs)
        System.arraycopy(pcm, offset, slot.data, Protocol.HEADER_SIZE, size)

        if (!txQueue.offer(slot)) {
            audioFreePool.offer(slot)
        }
    }

    private fun releaseSlot(pkt: TxPacket) {
        if (pkt.isAudioSlot) {
            audioFreePool.offer(pkt)
        } else {
            freePool.offer(pkt)
        }
    }

    private fun enqueueControlPacket(
        type: Byte,
        flags: Short,
        payload: ByteArray,
        timestampNs: Long
    ) {
        if (!running.get()) return
        val slot = audioFreePool.poll() ?: TxPacket(Protocol.HEADER_SIZE + payload.size, isAudioSlot = true)
        val total = Protocol.HEADER_SIZE + payload.size
        slot.ensureCapacity(total)
        slot.isControl = true
        slot.length = total

        val seq = txSeq.incrementAndGet()
        Protocol.writeHeader(slot.data, 0, type, flags, seq, payload.size, timestampNs)
        if (payload.isNotEmpty()) {
            System.arraycopy(payload, 0, slot.data, Protocol.HEADER_SIZE, payload.size)
        }

        if (!txQueue.offer(slot)) {
            txQueue.poll()?.let { releaseSlot(it) }
            txQueue.offer(slot)
        }
    }

    private fun runTxLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY)
        val out = outputStream ?: return

        try {
            while (running.get()) {
                val pkt = txQueue.take()
                if (!running.get()) {
                    releaseSlot(pkt)
                    break
                }
                try {
                    out.write(pkt.data, 0, pkt.length)
                } finally {
                    releaseSlot(pkt)
                }
            }
        } catch (_: InterruptedException) {
            // Normal shutdown
        } catch (e: IOException) {
            if (running.get()) {
                handleIoDisconnect("USB Bulk write failed: ${e.message}")
            }
        }
    }

    private fun runRxLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY)
        val inp = inputStream ?: return
        val raw = ByteArray(16384)
        val hdrBuf = ByteArray(Protocol.HEADER_SIZE)
        var hdrPos = 0
        var activeHdr: Protocol.PacketHeader? = null
        var payloadBuf = ByteArray(4096)
        var payloadPos = 0

        try {
            while (running.get()) {
                val n = inp.read(raw)
                if (n < 0) {
                    handleIoDisconnect("USB Bulk EOF")
                    break
                }
                if (n == 0) continue

                var off = 0
                while (off < n) {
                    val cur = activeHdr
                    if (cur == null) {
                        val take = minOf(Protocol.HEADER_SIZE - hdrPos, n - off)
                        System.arraycopy(raw, off, hdrBuf, hdrPos, take)
                        hdrPos += take
                        off += take
                        if (hdrPos < Protocol.HEADER_SIZE) continue

                        val parsed = Protocol.parseHeader(hdrBuf, 0)
                        if (parsed == null) {
                            System.arraycopy(hdrBuf, 1, hdrBuf, 0, Protocol.HEADER_SIZE - 1)
                            hdrPos = Protocol.HEADER_SIZE - 1
                            continue
                        }

                        hdrPos = 0
                        if (parsed.payloadLen == 0) {
                            dispatchRxPacket(parsed, payloadBuf, 0)
                        } else {
                            if (payloadBuf.size < parsed.payloadLen) {
                                payloadBuf = ByteArray(parsed.payloadLen)
                            }
                            payloadPos = 0
                            activeHdr = parsed
                        }
                    } else {
                        val take = minOf(cur.payloadLen - payloadPos, n - off)
                        System.arraycopy(raw, off, payloadBuf, payloadPos, take)
                        payloadPos += take
                        off += take
                        if (payloadPos == cur.payloadLen) {
                            dispatchRxPacket(cur, payloadBuf, cur.payloadLen)
                            activeHdr = null
                            payloadPos = 0
                        }
                    }
                }
            }
        } catch (e: IOException) {
            if (running.get()) {
                handleIoDisconnect("USB Bulk read failed: ${e.message}")
            }
        }
    }

    private fun dispatchRxPacket(hdr: Protocol.PacketHeader, payload: ByteArray, len: Int) {
        when (hdr.type) {
            Protocol.PKT_HID_MOUSE -> {
                if (len >= Protocol.HID_MOUSE_SIZE) {
                    val bb = ByteBuffer.wrap(payload, 0, len).order(ByteOrder.LITTLE_ENDIAN)
                    val action = bb.get().toInt() and 0xFF
                    val buttons = bb.get().toInt() and 0xFF
                    val flags = bb.short.toInt() and 0xFFFF
                    val x = bb.int
                    val y = bb.int
                    val vscroll = bb.int
                    val hscroll = bb.int
                    listener.onMouseInput(action, buttons, flags, x, y, vscroll, hscroll)
                }
            }

            Protocol.PKT_HID_KEY -> {
                if (len >= Protocol.HID_KEY_SIZE) {
                    val bb = ByteBuffer.wrap(payload, 0, len).order(ByteOrder.LITTLE_ENDIAN)
                    val action = bb.get().toInt() and 0xFF
                    val repeat = bb.get().toInt() and 0xFF
                    bb.short // reserved
                    val keyCode = bb.int
                    val meta = bb.int
                    listener.onKeyInput(action, repeat, keyCode, meta)
                }
            }

            Protocol.PKT_CTRL_IDR_REQ -> listener.onIdrRequested()

            Protocol.PKT_CTRL_BENCH -> {
                val mode = if (len >= 1) (payload[0].toInt() and 0xFF) else 2
                listener.onBenchmarkToggle(mode)
            }

            Protocol.PKT_HEARTBEAT -> {
                if (len >= 8) {
                    val echo = payload.copyOfRange(0, 8)
                    enqueueControlPacket(
                        type = Protocol.PKT_HEARTBEAT_ACK,
                        flags = Protocol.FLAG_NONE,
                        payload = echo,
                        timestampNs = SystemClock.elapsedRealtimeNanos()
                    )
                }
            }

            Protocol.PKT_CTRL_STOP -> listener.onRemoteStop()
        }
    }

    private fun handleIoDisconnect(reason: String) {
        if (running.compareAndSet(true, false)) {
            Log.w(TAG, reason)
            closeStreams()
            listener.onDisconnected(reason)
        }
    }

    fun close() {
        running.set(false)
        txThread?.interrupt()
        closeStreams()
    }

    private fun closeStreams() {
        try {
            inputStream?.close()
        } catch (_: Throwable) {
        }
        try {
            outputStream?.close()
        } catch (_: Throwable) {
        }
        try {
            pfd?.close()
        } catch (_: Throwable) {
        }
        inputStream = null
        outputStream = null
        pfd = null
    }
}
