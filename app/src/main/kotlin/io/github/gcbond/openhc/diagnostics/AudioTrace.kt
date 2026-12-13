package io.github.gcbond.openhc.diagnostics

import android.os.SystemClock
import io.github.gcbond.openhc.core.dmsdp.audio.AudioCodec
import io.github.gcbond.openhc.core.dmsdp.audio.AudioPacket
import io.github.gcbond.openhc.core.dmsdp.audio.AudioStreamInfo
import io.github.gcbond.openhc.platform.log.Log
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * 每个会话一份的逐帧二进制记录（`audio.trace`），给 PC 端分析用。文本日志里不再逐帧打印。
 *
 * 文件头 32 字节、每条记录 32 字节，全部小端；字段布局见 [LogRecorder] 写进会话 README 的说明。
 * 音频回调线程只做 [record]：编码成 32 字节放进环形队列，不碰文件；单独的写盘线程负责写和刷新。
 * 队列满时丢记录并计数，绝不阻塞音频线程。会话结束或导出前 [close]/[flush]。
 */
internal object AudioTrace {
    const val FILE_NAME = "audio.trace"

    /** 记录动作：[ACTION_ENQUEUE] 正常入队；其余为丢弃原因（PC 端按这个字段区分）。 */
    const val ACTION_ENQUEUE = 0
    const val ACTION_DROP_UNPLAYABLE = 1
    const val ACTION_DROP_DUPLICATE = 2
    const val ACTION_DROP_OVERFLOW = 3
    const val ACTION_DROP_STALE = 4
    const val ACTION_SESSION_END = 5

    private const val TAG = "OpenHC-AudioTrace"
    private const val MAGIC = "OHAUDIO1"
    private const val VERSION = 1
    private const val HEADER_SIZE = 32
    private const val RECORD_SIZE = 32
    private const val QUEUE_CAPACITY = 8192

    private val queue = ArrayBlockingQueue<ByteArray>(QUEUE_CAPACITY)
    private val writeLock = Any()

    @Volatile private var running = false
    @Volatile private var stream: BufferedOutputStream? = null
    @Volatile private var startElapsedUs = 0L
    @Volatile private var startNanoUs = 0L
    @Volatile private var lostRecords = 0L
    private var writer: Thread? = null

    /** 打开当前会话的 trace；已有旧的先关掉。会话目录由 [LogRecorder] 提供。 */
    @Synchronized
    fun open(dir: File) {
        close()
        try {
            val file = File(dir, FILE_NAME)
            val out = BufferedOutputStream(FileOutputStream(file, false), 64 * 1024)
            val now = elapsedUs()
            val header = ByteBuffer.allocate(HEADER_SIZE).order(ByteOrder.LITTLE_ENDIAN)
            header.put(MAGIC.toByteArray(Charsets.US_ASCII))
            header.putShort(VERSION.toShort())
            header.putShort(HEADER_SIZE.toShort())
            header.putShort(RECORD_SIZE.toShort())
            header.putShort(0)
            header.putLong(System.currentTimeMillis())
            header.putLong(now)
            out.write(header.array())
            out.flush()
            startElapsedUs = now
            startNanoUs = System.nanoTime() / 1000L
            stream = out
            running = true
            writer = Thread({ writeLoop(out) }, "OpenHC-AudioTrace").apply {
                isDaemon = true
                start()
            }
        } catch (e: IOException) {
            stream = null
            running = false
            Log.w(TAG, "打不开 ${File(dir, FILE_NAME).absolutePath}：${e.message}")
        }
    }

    /** 每次收到一个音频包调用一次；任意线程，不阻塞。 */
    fun record(packet: AudioPacket, queueBeforeMs: Long, queueAfterMs: Long, action: Int) {
        if (!running) return
        val arrival = if (packet.receivedAtUs > 0L) packet.receivedAtUs else System.nanoTime() / 1000L
        val buf = ByteBuffer.allocate(RECORD_SIZE).order(ByteOrder.LITTLE_ENDIAN)
        buf.putLong((arrival - startNanoUs).coerceAtLeast(0L))
        // 目前网络层没有把 wire 长度单独留到 AudioPacket；length 是解密后的 RTP 载荷长度。
        // wire_len 先填同一个值，PC 端以 payload_len 为准。
        buf.putInt(packet.length)
        buf.putInt(packet.length)
        buf.putShort((packet.sequence and 0xFFFF).toShort())
        buf.putShort(clampMillis(queueBeforeMs).toShort())
        buf.putShort(clampMillis(queueAfterMs).toShort())
        var flags = 0
        if (packet.codec == AudioCodec.AAC) flags = flags or 0x01
        if (packet.marker) flags = flags or 0x02
        if (packet.stream.dataSessionId.startsWith(AudioStreamInfo.CONTROL_SESSION_ID)) flags = flags or 0x04
        buf.put(packet.route.ordinal.toByte())
        buf.put(flags.toByte())
        buf.put(action.toByte())
        buf.put(0.toByte()) // reserved
        // 前面的字段共 26 字节，剩下的 6 字节保持 0。
        if (!queue.offer(buf.array())) {
            lostRecords++
        }
    }

    /** 会话结束标记：route=255、action=5，PC 端据此判断最后一帧到会话结束之间停了多久。 */
    fun markEnd() {
        if (!running) return
        val now = System.nanoTime() / 1000L
        val buf = ByteBuffer.allocate(RECORD_SIZE).order(ByteOrder.LITTLE_ENDIAN)
        buf.putLong((now - startNanoUs).coerceAtLeast(0L))
        buf.putInt(0)
        buf.putInt(0)
        buf.putShort(0)
        buf.putShort(0)
        buf.putShort(0)
        buf.put(255.toByte())
        buf.put(0.toByte())
        buf.put(ACTION_SESSION_END.toByte())
        buf.put(0.toByte())
        queue.offer(buf.array())
    }

    /** 导出前尽量把已有记录刷到文件；不阻塞音频线程，只等写盘锁。 */
    fun flush() {
        synchronized(writeLock) {
            try {
                stream?.flush()
            } catch (e: IOException) {
                // 刷不动就继续，文件里已有内容仍然可用。
            }
        }
    }

    /** 会话结束：停止写盘线程，排空队列并关闭文件。 */
    @Synchronized
    fun close() {
        running = false
        val t = writer
        writer = null
        try {
            t?.join(800)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        synchronized(writeLock) {
            try {
                stream?.flush()
                stream?.close()
            } catch (e: IOException) {
                // 关不掉也继续。
            }
            stream = null
        }
        queue.clear()
        startElapsedUs = 0L
        startNanoUs = 0L
        if (lostRecords > 0) {
            Log.w(TAG, "trace 队列满，丢了 $lostRecords 条记录")
            lostRecords = 0L
        }
    }

    private fun writeLoop(out: BufferedOutputStream) {
        var written = 0
        try {
            while (running || queue.isNotEmpty()) {
                val rec = queue.poll(200, TimeUnit.MILLISECONDS)
                if (rec != null) {
                    synchronized(writeLock) {
                        out.write(rec)
                        written++
                        if (written % 64 == 0) out.flush()
                    }
                } else {
                    synchronized(writeLock) { out.flush() }
                }
            }
            synchronized(writeLock) { out.flush() }
        } catch (e: IOException) {
            Log.w(TAG, "写 trace 失败：${e.message}")
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private fun elapsedUs(): Long = SystemClock.elapsedRealtimeNanos() / 1000L

    private fun clampMillis(value: Long): Int = value.coerceIn(0L, 65_535L).toInt()
}
