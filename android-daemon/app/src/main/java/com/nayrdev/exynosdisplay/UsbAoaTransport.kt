package com.nayrdev.exynosdisplay

import android.hardware.usb.UsbAccessory
import android.hardware.usb.UsbManager
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import java.io.FileDescriptor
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
 * Path A Direct-Syscall Zero-JNI-Copy TX Architecture (v0.4.0):
 *   - Uses pooled off-heap DirectByteBuffers + android.system.Os.write(fd, directBuf) directly,
 *     bypassing FileOutputStream's 8 KiB chunking loop and JNI GetByteArrayRegion heap copies,
 *     aligning writes cleanly with Android kernel f_accessory's 16 KiB BULK_BUFFER_SIZE.
 *   - MediaCodec callback copies directly from MediaCodec's DirectByteBuffer into a pooled
 *     off-heap DirectByteBuffer (<0.05 ms) and releases the MediaCodec buffer IMMEDIATELY.
 *   - Strictly isolated video/audio pools (Bug B1) + USB 2.0 512B short-packet pad (H5).
 *   - PC Mouse/Touch RX forwarding removed (zero Binder IPC overhead); lightweight event-driven
 *     PC Keyboard, IDR, Heartbeat, and Control packets remain active.
 */
class UsbAoaTransport(
    private val usbManager: UsbManager,
    private val accessory: UsbAccessory,
    private val listener: Listener
) {
    interface Listener {
        fun onKeyInput(action: Int, repeat: Int, androidKeyCode: Int, metaState: Int)
        fun onIdrRequested()
        fun onBenchmarkToggle(mode: Int)
        fun onRemoteStop()
        fun onDisconnected(reason: String)
    }

    internal class TxPacket(initialCap: Int, val isAudioSlot: Boolean = false) {
        var buf: ByteBuffer = ByteBuffer.allocateDirect(initialCap).order(ByteOrder.LITTLE_ENDIAN)
        var length: Int = 0
        var isControl: Boolean = false
        var isKeyframe: Boolean = false

        fun ensureCapacity(needed: Int) {
            if (needed > buf.capacity()) {
                val newCap = ((needed + 65535) / 65536) * 65536
                buf = ByteBuffer.allocateDirect(newCap).order(ByteOrder.LITTLE_ENDIAN)
            }
        }
    }

    /**
     * Strictly isolated zero-GC video/audio slot pool & dual-priority TX queue.
     * Guarantees under USB 2.0 saturation:
     *   - Control & Audio packets ALWAYS preempt queued video frames so 100-120 Mbps bursts
     *     never starve studio audio chunks (eliminates audio crackles/underruns).
     *   - Video saturation ONLY reclaims oldest queued non-keyframe video slots in O(1)
     *     (never touches audio/control slots!).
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
        internal const val VIDEO_POOL_SLOTS = 4
        internal const val AUDIO_POOL_SLOTS = 16
        internal const val INITIAL_VIDEO_CAP = 384 * 1024
        internal const val INITIAL_AUDIO_CAP = 8192
        private const val USB_HS_MAX_PKT = 512
        private const val IDR_REQ_COOLDOWN_MS = 350L
    }

    private var pfd: ParcelFileDescriptor? = null
    private var usbFd: FileDescriptor? = null
    private var txThread: Thread? = null
    private var rxThread: Thread? = null

    private val running = AtomicBoolean(false)
    private val txSeq = AtomicInteger(0)
    private val needIdrSync = AtomicBoolean(false)
    @Volatile
    private var lastIdrReqMs: Long = 0L

    private val pool = TxPoolQueue()

    fun open(): Boolean {
        val opened = usbManager.openAccessory(accessory)
        if (opened == null) {
            Log.e(TAG, "UsbManager.openAccessory returned null (permission missing or detached)")
            return false
        }

        pfd = opened
        usbFd = opened.fileDescriptor
        running.set(true)

        txThread = Thread({ runTxLoop() }, "aoa-usb-tx").apply {
            isDaemon = true
            start()
        }

        rxThread = Thread({ runRxLoop() }, "aoa-usb-rx").apply {
            isDaemon = true
            start()
        }

        Log.i(TAG, "USB AOA 2.0 Direct-Syscall Bulk transport opened (${accessory.manufacturer}/${accessory.model})")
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
     * Non-blocking direct-to-direct copy from MediaCodec's DirectByteBuffer into a pooled
     * off-heap DirectByteBuffer (zero heap allocation, zero JNI pinning).
     */
    fun sendVideoFrame(
        src: ByteBuffer,
        offset: Int,
        size: Int,
        isKeyframe: Boolean,
        timestampNs: Long
    ) {
        if (!running.get()) return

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
            pool.releaseSlot(slot)
            enterIdrRecovery()
            return
        }

        // H5: Pad 1 Annex-B trailing_zero_8bits byte if exact multiple of 512B to guarantee USB 2.0 short packet
        val pad = if ((Protocol.HEADER_SIZE + size) % USB_HS_MAX_PKT == 0) 1 else 0
        val payloadLen = size + pad
        val total = Protocol.HEADER_SIZE + payloadLen

        slot.ensureCapacity(total)
        slot.isControl = false
        slot.isKeyframe = isKeyframe
        slot.length = total

        val flags = if (isKeyframe) Protocol.FLAG_KEYFRAME else Protocol.FLAG_NONE
        val dst = slot.buf
        Protocol.writeHeader(dst, Protocol.PKT_VIDEO_FRAME, flags, 0, payloadLen, timestampNs)

        src.position(offset)
        src.limit(offset + size)
        dst.position(Protocol.HEADER_SIZE)
        dst.limit(total)
        dst.put(src)
        if (pad == 1) {
            dst.put(0.toByte())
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

    fun sendAudioFrame(pcm: ByteArray, offset: Int, size: Int, timestampNs: Long) {
        if (!running.get() || size <= 0) return
        val slot = pool.acquireAudioSlot() ?: return
        val total = Protocol.HEADER_SIZE + size
        slot.ensureCapacity(total)
        slot.isControl = false
        slot.isKeyframe = false
        slot.length = total

        val dst = slot.buf
        Protocol.writeHeader(dst, Protocol.PKT_AUDIO_FRAME, Protocol.FLAG_NONE, 0, size, timestampNs)
        dst.position(Protocol.HEADER_SIZE)
        dst.limit(total)
        dst.put(pcm, offset, size)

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

        val dst = slot.buf
        Protocol.writeHeader(dst, type, flags, 0, payload.size, timestampNs)
        if (payload.isNotEmpty()) {
            dst.position(Protocol.HEADER_SIZE)
            dst.limit(total)
            dst.put(payload, 0, payload.size)
        }

        pool.offerControl(slot)
    }

    @Throws(IOException::class)
    private fun writeDirectFully(fd: FileDescriptor, buf: ByteBuffer, totalLen: Int) {
        buf.position(0)
        buf.limit(totalLen)
        while (buf.hasRemaining()) {
            try {
                val written = Os.write(fd, buf)
                if (written <= 0) {
                    throw IOException("Os.write returned $written")
                }
            } catch (e: ErrnoException) {
                if (e.errno == OsConstants.EINTR) continue
                throw IOException("Os.write errno=${e.errno}: ${e.message}", e)
            }
        }
    }

    private fun runTxLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_MORE_FAVORABLE)
        val fd = usbFd ?: return

        try {
            while (running.get()) {
                val pkt = pool.takeNext()
                if (!running.get()) {
                    pool.releaseSlot(pkt)
                    break
                }
                try {
                    Protocol.patchSeq(pkt.buf, txSeq.incrementAndGet())
                    writeDirectFully(fd, pkt.buf, pkt.length)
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
        val fd = usbFd ?: return
        val rxDirect = ByteBuffer.allocateDirect(16384)
        val raw = ByteArray(16384)
        val hdrBuf = ByteArray(Protocol.HEADER_SIZE)
        var hdrPos = 0
        var activeHdr: Protocol.PacketHeader? = null
        var payloadBuf = ByteArray(4096)
        var payloadPos = 0

        try {
            while (running.get()) {
                rxDirect.clear()
                val n = try {
                    Os.read(fd, rxDirect)
                } catch (e: ErrnoException) {
                    if (e.errno == OsConstants.EINTR) continue
                    throw IOException("Os.read errno=${e.errno}: ${e.message}", e)
                }
                if (n < 0) {
                    handleIoDisconnect("USB Bulk EOF")
                    break
                }
                if (n == 0) continue

                rxDirect.flip()
                rxDirect.get(raw, 0, n)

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
            // PC mouse/touch injection removed in v0.4.0 for zero input/IPC overhead
            Protocol.PKT_HID_MOUSE -> Unit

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
            pfd?.close()
        } catch (_: Throwable) {
        }
        usbFd = null
        pfd = null
    }
}
