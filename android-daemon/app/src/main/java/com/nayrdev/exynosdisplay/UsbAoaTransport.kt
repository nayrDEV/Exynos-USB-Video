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
import java.util.ArrayDeque
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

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

    internal class TxPacket(initialCap: Int, val isAudioSlot: Boolean = false) {
        var data: ByteArray = ByteArray(initialCap)
        var length: Int = 0
        var isControl: Boolean = false
        var isKeyframe: Boolean = false

        fun ensureCapacity(needed: Int) {
            if (needed > data.size) {
                val newCap = ((needed + 65535) / 65536) * 65536
                data = ByteArray(newCap)
            }
        }
    }

    /**
     * Strictly isolated zero-GC video/audio slot pool & dual-priority TX queue.
     * Guarantees under USB 2.0 saturation:
     *   - Control & Audio packets ALWAYS preempt queued video frames so 100-120 Mbps bursts
     *     never starve 5ms studio audio chunks (eliminates audio crackles/underruns).
     *   - Video saturation ONLY reclaims oldest queued video slots in O(1) (never touches audio/control!).
     *   - Video slots ALWAYS return to videoFreePool; audio/control slots ALWAYS return to audioFreePool.
     */
    internal class TxPoolQueue(
        val videoSlots: Int = VIDEO_POOL_SLOTS,
        val audioSlots: Int = AUDIO_POOL_SLOTS,
        initialVideoCap: Int = INITIAL_VIDEO_CAP,
        initialAudioCap: Int = INITIAL_AUDIO_CAP
    ) {
        val videoFreePool = ArrayBlockingQueue<TxPacket>(videoSlots)
        val audioFreePool = ArrayBlockingQueue<TxPacket>(audioSlots)

        private val qLock = ReentrantLock()
        private val qNotEmpty = qLock.newCondition()
        private val priorityQueue = ArrayDeque<TxPacket>(audioSlots + 8)
        private val videoQueue = ArrayDeque<TxPacket>(videoSlots + 2)

        init {
            repeat(videoSlots) {
                videoFreePool.offer(TxPacket(initialVideoCap, isAudioSlot = false))
            }
            repeat(audioSlots) {
                audioFreePool.offer(TxPacket(initialAudioCap, isAudioSlot = true))
            }
        }

        fun acquireVideoSlotOrReclaim(): Pair<TxPacket?, Boolean> {
            val fresh = videoFreePool.poll()
            if (fresh != null) return fresh to false
            val reclaimed = reclaimOldestVideoSlot()
            return reclaimed to true
        }

        fun reclaimOldestVideoSlot(): TxPacket? = qLock.withLock {
            // Prefer evicting oldest non-keyframe (P-frame) so queued IDR keyframes are preserved
            val iter = videoQueue.iterator()
            while (iter.hasNext()) {
                val cand = iter.next()
                if (!cand.isKeyframe) {
                    iter.remove()
                    return@withLock cand
                }
            }
            videoQueue.pollFirst()
        }

        fun acquireAudioSlot(): TxPacket? = audioFreePool.poll()

        fun acquireControlSlot(minCap: Int): TxPacket =
            audioFreePool.poll() ?: TxPacket(minCap, isAudioSlot = true)

        fun offerVideoOrAudio(pkt: TxPacket): Boolean {
            qLock.withLock {
                if (pkt.isAudioSlot || pkt.isControl) {
                    priorityQueue.addLast(pkt)
                } else {
                    videoQueue.addLast(pkt)
                }
                qNotEmpty.signal()
            }
            return true
        }

        fun offerControl(pkt: TxPacket): Boolean {
            qLock.withLock {
                priorityQueue.addLast(pkt)
                qNotEmpty.signal()
            }
            return true
        }

        fun takeNext(): TxPacket = qLock.withLock {
            while (priorityQueue.isEmpty() && videoQueue.isEmpty()) {
                qNotEmpty.await()
            }
            // Strict priority: always drain tiny control & 5ms audio packets before next video frame
            priorityQueue.pollFirst() ?: videoQueue.removeFirst()
        }

        fun pollNextNonBlocking(): TxPacket? = qLock.withLock {
            priorityQueue.pollFirst() ?: videoQueue.pollFirst()
        }

        fun isQueueEmpty(): Boolean = qLock.withLock {
            priorityQueue.isEmpty() && videoQueue.isEmpty()
        }

        fun releaseSlot(pkt: TxPacket) {
            if (pkt.isAudioSlot) {
                audioFreePool.offer(pkt)
            } else {
                videoFreePool.offer(pkt)
            }
        }

        /**
         * Drops all queued stale video P-frames immediately when entering IDR recovery,
         * freeing slots and emptying the USB wire so the upcoming clean IDR never triggers an IDR storm.
         */
        fun clearQueuedVideoFrames() {
            qLock.withLock {
                while (videoQueue.isNotEmpty()) {
                    val stale = videoQueue.removeFirst()
                    videoFreePool.offer(stale)
                }
            }
        }
    }

    companion object {
        private const val TAG = "UsbAoaTransport"
        // Short TX video ring (1 frame on USB wire + max 3 staged): eliminates +80-130ms FIFO lag
        // while still absorbing a single 120 Mbps IDR keyframe (~20ms on USB 2.0) without IDR storms
        internal const val VIDEO_POOL_SLOTS = 4
        internal const val AUDIO_POOL_SLOTS = 16
        internal const val INITIAL_VIDEO_CAP = 384 * 1024
        internal const val INITIAL_AUDIO_CAP = 8192
        private const val USB_HS_MAX_PKT = 512
        private const val IDR_REQ_COOLDOWN_MS = 350L
    }

    private var pfd: ParcelFileDescriptor? = null
    private var inputStream: FileInputStream? = null
    private var outputStream: FileOutputStream? = null
    private var txThread: Thread? = null
    private var rxThread: Thread? = null

    private val running = AtomicBoolean(false)
    private val txSeq = AtomicInteger(0)
    private val needIdrSync = AtomicBoolean(false)
    @Volatile
    private var lastIdrReqMs: Long = 0L

    // Strictly isolated video & audio zero-GC pools feeding the single USB Bulk IN writer thread
    private val pool = TxPoolQueue()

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

        val (slot, saturated) = pool.acquireVideoSlotOrReclaim()
        if (slot == null) {
            enterIdrRecovery()
            return
        }
        if (saturated && !isKeyframe) {
            // Dropped a queued video P-frame: return slot, flush stale P-frames, and request throttled IDR
            pool.releaseSlot(slot)
            enterIdrRecovery()
            return
        }

        // Pad 1 Annex-B trailing_zero_8bits byte if exact multiple of 512B to guarantee USB 2.0 short packet
        val pad = if ((Protocol.HEADER_SIZE + size) % USB_HS_MAX_PKT == 0) 1 else 0
        val payloadLen = size + pad
        val total = Protocol.HEADER_SIZE + payloadLen

        slot.ensureCapacity(total)
        slot.isControl = false
        slot.isKeyframe = isKeyframe
        slot.length = total

        val flags = if (isKeyframe) Protocol.FLAG_KEYFRAME else Protocol.FLAG_NONE
        // Sequence is stamped exclusively on the single USB TX thread right before write()
        Protocol.writeHeader(slot.data, 0, Protocol.PKT_VIDEO_FRAME, flags, 0, payloadLen, timestampNs)

        src.position(offset)
        src.limit(offset + size)
        src.get(slot.data, Protocol.HEADER_SIZE, size)
        if (pad == 1) {
            slot.data[Protocol.HEADER_SIZE + size] = 0
        }

        if (!pool.offerVideoOrAudio(slot)) {
            enterIdrRecovery()
        }
    }

    private fun enterIdrRecovery() {
        needIdrSync.set(true)
        pool.clearQueuedVideoFrames()
        val now = SystemClock.uptimeMillis()
        if (now - lastIdrReqMs >= IDR_REQ_COOLDOWN_MS) {
            lastIdrReqMs = now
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
        val slot = pool.acquireAudioSlot() ?: return // Drop silently if USB momentarily stalled
        val total = Protocol.HEADER_SIZE + size
        slot.ensureCapacity(total)
        slot.isControl = false
        slot.isKeyframe = false
        slot.length = total

        Protocol.writeHeader(slot.data, 0, Protocol.PKT_AUDIO_FRAME, Protocol.FLAG_NONE, 0, size, timestampNs)
        System.arraycopy(pcm, offset, slot.data, Protocol.HEADER_SIZE, size)

        pool.offerVideoOrAudio(slot)
    }

    private fun enqueueControlPacket(
        type: Byte,
        flags: Short,
        payload: ByteArray,
        timestampNs: Long
    ) {
        if (!running.get()) return
        val total = Protocol.HEADER_SIZE + payload.size
        val slot = pool.acquireControlSlot(total)
        slot.ensureCapacity(total)
        slot.isControl = true
        slot.length = total

        Protocol.writeHeader(slot.data, 0, type, flags, 0, payload.size, timestampNs)
        if (payload.isNotEmpty()) {
            System.arraycopy(payload, 0, slot.data, Protocol.HEADER_SIZE, payload.size)
        }

        pool.offerControl(slot)
    }

    private fun runTxLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_MORE_FAVORABLE)
        val out = outputStream ?: return

        try {
            while (running.get()) {
                val pkt = pool.takeNext()
                if (!running.get()) {
                    pool.releaseSlot(pkt)
                    break
                }
                try {
                    // Single-thread monotonic wire sequence prevents false PC IDR storms when
                    // 200Hz audio + 120Hz video + control threads enqueue concurrently.
                    Protocol.patchSeq(pkt.data, txSeq.incrementAndGet(), 0)
                    out.write(pkt.data, 0, pkt.length)
                } finally {
                    pool.releaseSlot(pkt)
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
        Process.setThreadPriority(Process.THREAD_PRIORITY_MORE_FAVORABLE)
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
