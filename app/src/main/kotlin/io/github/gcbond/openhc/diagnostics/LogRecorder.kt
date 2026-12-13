package io.github.gcbond.openhc.diagnostics

import android.content.Context
import android.os.Build
import android.os.Process
import io.github.gcbond.openhc.BuildConfig
import io.github.gcbond.openhc.platform.log.Log
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.io.Writer
import java.text.SimpleDateFormat
import java.util.ArrayList
import java.util.Date
import java.util.LinkedHashMap
import java.util.Locale
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * 按连接（会话）分目录记录日志，总量 100 MB 滚动：超过上限只删最旧的**完整会话**，当前会话永不删。
 *
 * 目录（优先应用外部私有目录，不可用时回退内部 `filesDir`）：
 * ```
 * Android/data/<包名>/files/diagnostics/sessions/20261212-233456-wired-1/
 *   meta.json       会话信息（开始/结束、版本、车机、连接参数）
 *   app.log         OpenHC 自己的日志（走 [Log]，不经 logcat）
 *   system.log      系统在本进程里打的日志（logcat 子进程按进程号过滤）
 *   stats.csv       预留给音频/视频统计
 *   README.txt      说明
 * files/diagnostics/crash.txt   上次启动时读到的系统崩溃缓冲
 * ```
 *
 * - 自己的日志：`Log.sink` → 内存队列（最多 [MAX_QUEUED_LINES] 行）→ 写文件线程。队列满时丢新行，
 *   写一行“丢了 N 行”的标记，不会覆盖已有日志。
 * - 系统日志：`logcat -v threadtime` 子进程按行读，按进程号过滤，批量写 `system.log`；7.0 起用 `--pid`，
 *   更早逐行看进程号。`logcat` 退出后最多重启 [MAX_RESTARTS] 次。
 * - 单段到 [MAX_APP_SEGMENT_BYTES]/[MAX_SYSTEM_SEGMENT_BYTES] 就分段（`app-2.log`、`system-2.log`），
 *   不覆盖旧段。
 * - 总量到 [MAX_TOTAL_BYTES] 时按目录修改时间删最旧的完整会话；当前会话和刚结束的会话受保护。
 * - 启动时把系统崩溃缓冲里本应用的记录存进 `crash.txt`。
 *
 * 线程：写文件线程、读 logcat 线程。锁顺序：先 [fileLock] 再 [queueLock]；打日志的线程只拿 [queueLock]。
 */
internal object LogRecorder {
    private const val TAG = "OpenHC-Diag"

    /** 日志根目录（应用私有 `files/diagnostics`）。 */
    const val DIR = "diagnostics"
    const val SESSIONS = "sessions"
    const val APP_LOG = "app.log"
    const val SYSTEM_LOG = "system.log"
    const val META = "meta.json"
    const val STATS = "stats.csv"
    const val README_FILE = "README.txt"
    const val CRASH = "crash.txt"

    /** 所有会话加起来的上限；超过只删最旧的完整会话，当前会话不删。 */
    const val MAX_TOTAL_BYTES = 100L * 1024 * 1024
    private const val MAX_APP_SEGMENT_BYTES = 32L * 1024 * 1024
    private const val MAX_SYSTEM_SEGMENT_BYTES = 32L * 1024 * 1024
    private const val MAX_CRASH_BYTES = 256 * 1024
    private const val MAX_RESTARTS = 20
    private const val RESTART_DELAY_MS = 5_000L

    /** 还没写进文件的自己的日志最多攒这么多行。 */
    private const val MAX_QUEUED_LINES = 20_000

    /** 系统日志一次写多少行再 flush。 */
    private const val SYSTEM_BATCH_LINES = 200

    private val fileLock = Any()
    private val queueLock = ReentrantLock()
    private val queueNotEmpty = queueLock.newCondition()

    @Volatile
    private var rootDir: File? = null

    @Volatile
    private var sessionsDir: File? = null

    // 以下由 fileLock 保护。
    private var session: Session? = null
    private var sessionSeq = 0

    /** 最近一个已经结束的会话目录：滚动删除时保护它，避免刚抓到的现场被下一轮清理掉。 */
    private var lastSessionDir: File? = null

    // 以下由 queueLock 保护。
    private var queued = ArrayList<String>()
    private var dropped = 0

    private val pid = Process.myPid()

    /** 一个连接（或进程/空闲）对应的日志目录。 */
    private class Session(
        val id: String,
        val label: String,
        val dir: File,
        val startedAtMillis: Long,
        val startedAt: String,
        val details: Map<String, String>,
        var app: BufferedWriter?,
        var appIndex: Int = 1,
        var appBytes: Long = 0L,
        var system: BufferedWriter?,
        var systemIndex: Int = 1,
        var systemBytes: Long = 0L,
    )

    /** 开始记（应用启动时调一次；再调不做什么）。 */
    fun start(context: Context) {
        synchronized(fileLock) {
            if (rootDir != null) return
            val base = try {
                context.getExternalFilesDir(null)
            } catch (e: RuntimeException) {
                null
            } ?: context.filesDir
            var root = File(base, DIR)
            if (!root.isDirectory && !root.mkdirs()) {
                // 外置存储不可写时回退内部目录，至少保证日志有地方落。
                root = File(context.filesDir, DIR)
                if (!root.isDirectory && !root.mkdirs()) {
                    Log.w(TAG, "建不了日志目录 ${root.absolutePath}")
                    return
                }
            }
            rootDir = root
            val sessions = File(root, SESSIONS)
            if (!sessions.isDirectory && !sessions.mkdirs()) {
                Log.w(TAG, "建不了会话目录 ${sessions.absolutePath}")
                rootDir = null
                return
            }
            sessionsDir = sessions
            if (openSessionLocked("app", linkedMapOf("事件" to "进程启动")) == null) {
                rootDir = null
                sessionsDir = null
                return
            }
        }
        // 先接上自己的日志，之后打的每一行都不再依赖 logcat。
        Log.sink = Log.Sink { priority, tag, message, error -> enqueue(priority, tag, message, error) }
        markEvent("进程 $pid 开始记录")
        Thread({ drainLoop() }, "OpenHC-LogWriter").apply { isDaemon = true }.start()
        Thread({ logcatLoop() }, "OpenHC-LogRecorder").apply { isDaemon = true }.start()
        // 100 MB 的旧会话清理放到后台，避免应用启动时在主线程扫/删日志目录。
        Thread({ synchronized(fileLock) { trimSessionsLocked(null) } }, "OpenHC-LogTrim").apply { isDaemon = true }.start()
    }

    /**
     * 开始一个新会话（连接开始/扫码开始）。返回会话 id，结束时要把它交给 [endSession]；
     * 返回 null 表示日志没启动成功，后续 [endSession] 不会误伤别的会话。
     *
     * 如果上一个会话还没结束（例如无线重连把有线挤掉），会先把它按“被新会话替换”结束掉，旧目录保留。
     */
    fun beginSession(label: String, details: Map<String, String> = emptyMap()): String? {
        synchronized(fileLock) {
            if (rootDir == null) return null
            writeQueuedLocked()
            if (session != null) closeSessionLocked("被新会话替换", trim = true)
            return openSessionLocked(label, details)?.id
        }
    }

    /** 结束 [sessionId] 这个会话；不是当前会话就什么都不做（另一个连接可能已经开了新会话）。 */
    fun endSession(sessionId: String?, reason: String) {
        if (sessionId == null) return
        synchronized(fileLock) {
            val current = session ?: return
            if (current.id != sessionId) return
            writeQueuedLocked()
            closeSessionLocked(reason, trim = true)
            // 连接结束后日志还要继续记：开一个空闲会话接住界面操作、下一次连接前的日志。
            openSessionLocked("idle", linkedMapOf("事件" to "连接结束：$reason"))
        }
    }

    /** 用户点“标记”时写一行带时间的锚点。 */
    fun markEvent(text: String) {
        synchronized(fileLock) { writeMarkerLocked(text) }
    }

    /** 当前会话的应用日志分段（按写入顺序）。 */
    fun appLogFiles(): List<File> = synchronized(fileLock) { currentFilesLocked().filter { it.name.startsWith("app") } }

    /** 当前会话的系统日志分段（按写入顺序）。 */
    fun systemLogFiles(): List<File> = synchronized(fileLock) { currentFilesLocked().filter { it.name.startsWith("system") } }

    /** 当前会话的全部日志文件（应用 + 系统），给旧的调用方用。 */
    fun logFiles(): List<File> = synchronized(fileLock) { appFilesLocked() + systemFilesLocked() }

    /** 当前会话的 meta.json。 */
    fun metaFile(): File? = synchronized(fileLock) {
        session?.let { File(it.dir, META) }?.takeIf { it.isFile }
    }

    /** 上次启动时读到的崩溃记录文件（没有就 null）。 */
    fun crashFile(): File? = rootDir?.let { File(it, CRASH) }?.takeIf { it.isFile && it.length() > 0 }

    /** 所有会话 + 崩溃记录占多少字节。 */
    fun totalBytes(): Long = synchronized(fileLock) { totalBytesLocked() }

    /** 当前会话占多少字节。 */
    fun currentSessionBytes(): Long = synchronized(fileLock) { session?.let { sizeOf(it.dir) } ?: 0L }

    /** 当前会话目录；没有会话时为 null。 */
    fun currentSessionDir(): File? = synchronized(fileLock) { session?.dir }

    /** 当前会话标签（wired/wireless/app/idle），没有会话时为 null。 */
    fun currentSessionLabel(): String? = synchronized(fileLock) { session?.label }

    /** 最近一个已经结束的会话目录；滚动删除时它受保护。 */
    fun recentSessionDir(): File? = synchronized(fileLock) { lastSessionDir }
    /** 所有会话目录（按名字/时间排序），导出完整 ZIP 用。 */
    fun sessionDirs(): List<File> = synchronized(fileLock) {
        sessionsDir?.listFiles()?.filter { it.isDirectory }?.sortedBy { it.name } ?: emptyList()
    }


    /** 最近结束会话的 meta.json。 */
    fun recentMetaFile(): File? = synchronized(fileLock) {
        lastSessionDir?.let { File(it, META) }?.takeIf { it.isFile }
    }

    /** 最近结束会话的应用日志分段。 */
    fun recentAppLogFiles(): List<File> = synchronized(fileLock) {
        filesIn(lastSessionDir).filter { it.name.startsWith("app") }
    }

    /** 最近结束会话的系统日志分段。 */
    fun recentSystemLogFiles(): List<File> = synchronized(fileLock) {
        filesIn(lastSessionDir).filter { it.name.startsWith("system") }
    }

    /**
     * 清空日志：关闭当前会话，删掉所有会话目录和崩溃记录，再开一个空会话接着记。返回清掉了多少字节。
     */
    fun clear(): Long = synchronized(fileLock) {
        val freed = totalBytesLocked()
        writeQueuedLocked()
        closeSessionLocked("用户清空日志", trim = false)
        sessionsDir?.listFiles()?.forEach { deleteTree(it) }
        rootDir?.let { File(it, CRASH).delete() }
        lastSessionDir = null
        openSessionLocked("app", linkedMapOf("事件" to "用户清空日志"))
        freed
    }

    /** 把队列里和缓冲里还没写进文件的行写进去（导出前调）。 */
    fun flush() {
        AudioTrace.flush()
        synchronized(fileLock) {
            writeQueuedLocked()
            flushQuietlyLocked()
        }
    }

    /** 在打日志的线程上调：只排队，不碰文件。 */
    private fun enqueue(priority: Int, tag: String, message: String, error: Throwable?) {
        val stack = error?.stackTraceToString()
        val lines = DiagnosticsReport.ownLines(now(), pid, Process.myTid(), priority, tag, message, stack)
        enqueueLines(lines)
    }

    private fun enqueueLines(lines: List<String>) {
        queueLock.withLock {
            if (queued.size + lines.size > MAX_QUEUED_LINES) {
                dropped += lines.size
            } else {
                queued.addAll(lines)
            }
            queueNotEmpty.signal()
        }
    }

    /** 写文件线程：有新行就写，写完一批 flush 一次。 */
    private fun drainLoop() {
        while (true) {
            try {
                queueLock.withLock {
                    while (queued.isEmpty() && dropped == 0) queueNotEmpty.await()
                }
            } catch (e: InterruptedException) {
                return
            }
            synchronized(fileLock) {
                writeQueuedLocked()
                flushQuietlyLocked()
            }
        }
    }

    /** 调用时持有 [fileLock]：把队列里的行整批取出来写掉，保证先排队的先写。 */
    private fun writeQueuedLocked() {
        val batch: List<String>
        val lost: Int
        queueLock.withLock {
            batch = queued
            lost = dropped
            queued = ArrayList()
            dropped = 0
        }
        if (lost > 0) writeLine(markLine("写文件跟不上，丢了 $lost 行日志"))
        for (line in batch) writeLine(line)
    }

    private fun logcatLoop() {
        saveCrashBuffer()
        var restarts = 0
        while (true) {
            val why = pump(tailOnly = restarts > 0)
            if (restarts >= MAX_RESTARTS) {
                markEvent("读系统日志的 logcat 退出了（$why），已经重启 $MAX_RESTARTS 次，不再读（OpenHC 自己的日志照记）")
                return
            }
            restarts++
            markEvent("读系统日志的 logcat 退出了（$why），${RESTART_DELAY_MS / 1000} 秒后重启（OpenHC 自己的日志照记）")
            try {
                Thread.sleep(RESTART_DELAY_MS)
            } catch (e: InterruptedException) {
                return
            }
        }
    }

    /** 跑一个 `logcat` 直到它退出，返回退出原因。[tailOnly]：重启时只接着记新日志，不把缓冲里的旧行再记一遍。 */
    private fun pump(tailOnly: Boolean): String {
        val command = mutableListOf("logcat", "-v", "threadtime")
        if (tailOnly) command += listOf("-T", "1")
        val ownPid = pid.toString()
        // 安卓 7.0 起 logcat 自己按进程号过滤；更早的系统逐行看进程号（[DiagnosticsReport.fromProcess]）。
        val filterLines = Build.VERSION.SDK_INT < Build.VERSION_CODES.N
        if (!filterLines) command += "--pid=$ownPid"
        val process = try {
            ProcessBuilder(command).redirectErrorStream(true).start()
        } catch (e: IOException) {
            Log.w(TAG, "起不来 logcat，系统日志不记：${e.message}")
            return "起不来：${e.message}"
        }
        try {
            BufferedReader(InputStreamReader(process.inputStream, Charsets.UTF_8)).use { reader ->
                val batch = ArrayList<String>(SYSTEM_BATCH_LINES)
                while (true) {
                    val line = reader.readLine() ?: break
                    if (filterLines && !DiagnosticsReport.fromProcess(line, ownPid)) continue
                    if (DiagnosticsReport.writtenDirectly(line)) continue
                    batch.add(line)
                    // 攒够一批，或者管道暂时没新行（低速率时）就落盘；避免逐行 flush 拖慢 logcat 读取。
                    if (batch.size >= SYSTEM_BATCH_LINES || !reader.ready()) {
                        appendSystemBatch(batch)
                        batch.clear()
                    }
                }
                appendSystemBatch(batch)
            }
        } catch (e: IOException) {
            return "读失败：${e.message}"
        } finally {
            process.destroy()
        }
        return "输出结束"
    }

    /** 把一批系统日志写进当前会话的 system.log；调用时可能在 logcat 线程。 */
    private fun appendSystemBatch(lines: List<String>) {
        if (lines.isEmpty()) return
        synchronized(fileLock) {
            val s = session ?: return
            val w = s.system ?: openWriter(File(s.dir, systemFileName(s)), append = true)?.also { s.system = it } ?: return
            try {
                for (line in lines) {
                    w.write(line)
                    w.write("\n")
                    s.systemBytes += line.toByteArray(Charsets.UTF_8).size + 1L
                }
                w.flush()
            } catch (e: IOException) {
                // 写失败：丢这一批，下一批再试。
            }
            if (s.systemBytes >= MAX_SYSTEM_SEGMENT_BYTES) rotateSystemLocked(s)
        }
    }

    private fun markLine(text: String): String = "===== ${now()} OpenHC 诊断记录：$text ====="

    private fun now(): String = formatDate("MM-dd HH:mm:ss.SSS", System.currentTimeMillis())

    private fun formatDate(pattern: String, millis: Long): String =
        SimpleDateFormat(pattern, Locale.US).format(Date(millis))

    /** 调用时持有 [fileLock]。 */
    private fun flushQuietlyLocked() {
        try {
            session?.app?.flush()
        } catch (e: IOException) {
            // 下次再试。
        }
        try {
            session?.system?.flush()
        } catch (e: IOException) {
            // 下次再试。
        }
    }

    /** 调用时持有 [fileLock]。写自己的日志；不 flush，由写文件线程按批 flush。 */
    private fun writeLine(line: String) {
        val s = session ?: return
        val w = s.app ?: return
        try {
            w.write(line)
            w.write("\n")
            s.appBytes += line.toByteArray(Charsets.UTF_8).size + 1L
        } catch (e: IOException) {
            // 写失败：丢这一行，下一行再试。
            return
        }
        if (s.appBytes >= MAX_APP_SEGMENT_BYTES) rotateAppLocked(s)
    }

    /** 调用时持有 [fileLock]。写一行标记并立即 flush，用于会话开始/结束。 */
    private fun writeMarkerLocked(text: String) {
        val s = session ?: return
        val w = s.app ?: return
        val line = markLine(text)
        try {
            w.write(line)
            w.write("\n")
            s.appBytes += line.toByteArray(Charsets.UTF_8).size + 1L
            w.flush()
        } catch (e: IOException) {
            return
        }
        if (s.appBytes >= MAX_APP_SEGMENT_BYTES) rotateAppLocked(s)
    }

    /** 调用时持有 [fileLock]。 */
    private fun rotateAppLocked(s: Session) {
        closeQuietly(s.app)
        s.app = null
        s.appIndex++
        s.appBytes = 0L
        s.app = openWriter(File(s.dir, appFileName(s)), append = false)
        writeMarkerLocked("应用日志分段：${appFileName(s)}")
        trimSessionsLocked(s.dir)
    }

    /** 调用时持有 [fileLock]。 */
    private fun rotateSystemLocked(s: Session) {
        closeQuietly(s.system)
        s.system = null
        s.systemIndex++
        s.systemBytes = 0L
        s.system = openWriter(File(s.dir, systemFileName(s)), append = false)
        writeMarkerLocked("系统日志分段：${systemFileName(s)}")
        trimSessionsLocked(s.dir)
    }

    private fun appFileName(s: Session): String = if (s.appIndex <= 1) APP_LOG else "app-${s.appIndex}.log"

    private fun systemFileName(s: Session): String = if (s.systemIndex <= 1) SYSTEM_LOG else "system-${s.systemIndex}.log"

    /** 开一个新会话目录并写 meta/README/stats。调用时持有 [fileLock]。 */
    private fun openSessionLocked(label: String, details: Map<String, String>): Session? {
        val sd = sessionsDir ?: return null
        val nowMillis = System.currentTimeMillis()
        val stamp = formatDate("yyyyMMdd-HHmmss", nowMillis)
        sessionSeq++
        val safeLabel = label.replace(Regex("[^0-9A-Za-z_-]"), "_").take(24).ifEmpty { "session" }
        val id = "$stamp-$safeLabel-$sessionSeq"
        val dir = File(sd, id)
        if (!dir.isDirectory && !dir.mkdirs()) {
            Log.w(TAG, "建不了会话目录 ${dir.absolutePath}")
            return null
        }
        val s = Session(
            id = id,
            label = label,
            dir = dir,
            startedAtMillis = nowMillis,
            startedAt = formatDate("yyyy-MM-dd HH:mm:ss.SSS", nowMillis),
            details = LinkedHashMap(details),
            app = openWriter(File(dir, APP_LOG), append = false),
            system = openWriter(File(dir, SYSTEM_LOG), append = false),
        )
        session = s
        AudioTrace.open(dir)
        writeReadmeLocked(s)
        writeStatsHeaderLocked(s)
        writeMetaLocked(s, endReason = null, endedAtMillis = null)
        writeMarkerLocked("会话开始：$label")
        return s
    }

    /** 结束当前会话：写结束标记、关文件、补 meta，然后按上限删最旧的完整会话。调用时持有 [fileLock]。 */
    private fun closeSessionLocked(reason: String, trim: Boolean) {
        val s = session ?: return
        writeMarkerLocked("会话结束：$reason")
        AudioTrace.markEnd()
        AudioTrace.close()
        closeQuietly(s.app)
        closeQuietly(s.system)
        s.app = null
        s.system = null
        writeMetaLocked(s, endReason = reason, endedAtMillis = System.currentTimeMillis())
        session = null
        if (s.label != "idle" && s.label != "app") lastSessionDir = s.dir
        if (trim) trimSessionsLocked(s.dir)
    }

    /** 写会话信息。调用时持有 [fileLock]。 */
    private fun writeMetaLocked(s: Session, endReason: String?, endedAtMillis: Long?) {
        val json = buildString {
            append("{\n")
            append("  \"id\": ").append(jsonString(s.id)).append(",\n")
            append("  \"label\": ").append(jsonString(s.label)).append(",\n")
            append("  \"startedAt\": ").append(jsonString(s.startedAt)).append(",\n")
            append("  \"startedAtMillis\": ").append(s.startedAtMillis).append(",\n")
            if (endedAtMillis != null) {
                append("  \"endedAt\": ").append(jsonString(formatDate("yyyy-MM-dd HH:mm:ss.SSS", endedAtMillis))).append(",\n")
                append("  \"endedAtMillis\": ").append(endedAtMillis).append(",\n")
            }
            if (endReason != null) append("  \"endReason\": ").append(jsonString(endReason)).append(",\n")
            append("  \"pid\": ").append(pid).append(",\n")
            append("  \"app\": ").append(jsonString("${BuildConfig.VERSION_NAME}（${BuildConfig.VERSION_CODE}，${BuildConfig.BUILD_TYPE}）")).append(",\n")
            append("  \"device\": ").append(jsonString("${Build.MANUFACTURER} / ${Build.BRAND} / ${Build.MODEL}（${Build.DEVICE}）")).append(",\n")
            append("  \"android\": ").append(jsonString("${Build.VERSION.RELEASE}（API ${Build.VERSION.SDK_INT}）")).append(",\n")
            append("  \"details\": {")
            var first = true
            for ((key, value) in s.details) {
                if (!first) append(",")
                append("\n    ").append(jsonString(key)).append(": ").append(jsonString(value))
                first = false
            }
            if (!first) append("\n  ")
            append("}\n")
            append("}\n")
        }
        val meta = File(s.dir, META)
        val tmp = File(s.dir, "$META.tmp")
        try {
            // 先写临时文件再改名：导出线程正好在读 meta.json 时，不会读到写了一半的 JSON。
            tmp.writeText(json, Charsets.UTF_8)
            if (!tmp.renameTo(meta)) {
                meta.delete()
                if (!tmp.renameTo(meta)) {
                    meta.writeText(json, Charsets.UTF_8)
                    tmp.delete()
                }
            }
        } catch (e: IOException) {
            Log.w(TAG, "写不了会话信息 ${s.id}：${e.message}")
            tmp.delete()
        }
    }

    private fun writeReadmeLocked(s: Session) {
        val text = "OpenHC 会话日志\n" +
            "id: ${s.id}\n" +
            "label: ${s.label}\n" +
            "started: ${s.startedAt}\n\n" +
            "app.log     OpenHC 自己的日志\n" +
            "system.log  本进程的系统日志（logcat，按进程号过滤）\n" +
            "meta.json   会话信息（开始/结束、版本、车机、连接参数）\n" +
            "stats.csv   每秒统计：音频/视频最后数据年龄、卡死/重连事件\n" +
            "audio.trace 逐帧二进制记录：32 字节文件头 + 每帧 32 字节，小端；字段见 docs/audio-trace.md\n"
        try {
            File(s.dir, README_FILE).writeText(text, Charsets.UTF_8)
        } catch (e: IOException) {
            // 说明文件写不下不影响日志。
        }
    }

    /** 写一条统计：watchdog 每秒记录音频/视频最后数据年龄，卡死时记事件。文件很小，按行追加。 */
    fun stats(metric: String, value: Long) {
        synchronized(fileLock) {
            val s = session ?: return
            val line = formatDate("HH:mm:ss.SSS", System.currentTimeMillis()) + "," + metric + "," + value + "\n"
            try {
                File(s.dir, STATS).appendText(line, Charsets.UTF_8)
            } catch (e: IOException) {
                // 统计写不下不影响连接。
            }
        }
    }

    private fun writeStatsHeaderLocked(s: Session) {
        try {
            File(s.dir, STATS).writeText("time,metric,value\n", Charsets.UTF_8)
        } catch (e: IOException) {
            // 统计文件写不下不影响日志。
        }
    }

    /** 打开文件写入器；失败返回 null（日志丢，但不抛到调用方）。 */
    private fun openWriter(file: File, append: Boolean): BufferedWriter? = try {
        BufferedWriter(OutputStreamWriter(FileOutputStream(file, append), Charsets.UTF_8), 64 * 1024)
    } catch (e: IOException) {
        Log.w(TAG, "打不开日志文件 ${file.absolutePath}：${e.message}")
        null
    }

    private fun closeQuietly(writer: Writer?) {
        try {
            writer?.close()
        } catch (e: IOException) {
            // 关不掉也继续。
        }
    }

    /** 调用时持有 [fileLock]。当前会话里的日志文件，按写入顺序。 */
    private fun currentFilesLocked(): List<File> {
        val s = session ?: return emptyList()
        return s.dir.listFiles()
            ?.filter { it.isFile && (it.name.startsWith("app") || it.name.startsWith("system")) }
            ?.sortedBy { it.lastModified() }
            ?: emptyList()
    }

    private fun appFilesLocked(): List<File> = currentFilesLocked().filter { it.name.startsWith("app") }

    private fun systemFilesLocked(): List<File> = currentFilesLocked().filter { it.name.startsWith("system") }

    /** 某个会话目录下的文件，按写入顺序；目录不存在返回空。 */
    private fun filesIn(dir: File?): List<File> {
        if (dir == null) return emptyList()
        return dir.listFiles()?.filter { it.isFile }?.sortedBy { it.lastModified() } ?: emptyList()
    }

    /** 调用时持有 [fileLock]。所有会话 + 崩溃记录的字节数。 */
    private fun totalBytesLocked(): Long {
        var total = 0L
        sessionsDir?.listFiles()?.forEach { total += sizeOf(it) }
        rootDir?.let { total += File(it, CRASH).length() }
        return total
    }

    /** 调用时持有 [fileLock]。总量超过上限时按修改时间删最旧的完整会话；[keep] 和当前会话不删。 */
    private fun trimSessionsLocked(keep: File?) {
        var total = totalBytesLocked()
        if (total <= MAX_TOTAL_BYTES) return
        val dirs = sessionsDir?.listFiles()?.filter { it.isDirectory }?.sortedBy { it.lastModified() } ?: return
        for (dir in dirs) {
            if (total <= MAX_TOTAL_BYTES) break
            if (dir == keep || dir == session?.dir || dir == lastSessionDir) continue
            val size = sizeOf(dir)
            if (deleteTree(dir)) {
                total -= size
                Log.i(TAG, "日志超过 ${MAX_TOTAL_BYTES / 1024 / 1024} MB，删除最旧会话 ${dir.name}（${size / 1024} KB）")
            }
        }
        if (total > MAX_TOTAL_BYTES) {
            // 只剩当前/刚结束的会话：保护它，只提示，不删。
            val text = "日志总量 ${total / 1024 / 1024} MB 超过上限 ${MAX_TOTAL_BYTES / 1024 / 1024} MB，" +
                "当前会话受保护，未删除"
            if (session != null) writeMarkerLocked(text) else Log.w(TAG, text)
        }
    }

    private fun sizeOf(file: File): Long {
        if (file.isFile) return file.length()
        var total = 0L
        file.listFiles()?.forEach { total += sizeOf(it) }
        return total
    }

    private fun deleteTree(file: File): Boolean {
        if (file.isDirectory) file.listFiles()?.forEach { deleteTree(it) }
        return file.delete()
    }

    /** 系统崩溃缓冲里本应用的记录（普通应用只读得到自己的）存进 `crash.txt`，有上限。 */
    private fun saveCrashBuffer() {
        val d = rootDir ?: return
        val out = StringBuilder()
        try {
            val process = ProcessBuilder("logcat", "-d", "-b", "crash", "-v", "threadtime").redirectErrorStream(true).start()
            try {
                BufferedReader(InputStreamReader(process.inputStream, Charsets.UTF_8)).use { reader ->
                    while (out.length < MAX_CRASH_BYTES) {
                        val line = reader.readLine() ?: break
                        out.append(line).append('\n')
                    }
                }
            } finally {
                process.destroy()
            }
        } catch (e: IOException) {
            return
        }
        val text = out.toString().trim()
        val file = File(d, CRASH)
        if (text.isEmpty() || text.startsWith("logcat:")) {
            file.delete()
            return
        }
        try {
            val time = formatDate("MM-dd HH:mm:ss", System.currentTimeMillis())
            file.writeText("（$time 应用启动时读到的系统崩溃记录）\n$text\n", Charsets.UTF_8)
        } catch (e: IOException) {
            // 存不下就算了。
        }
    }

    private fun jsonString(value: String): String = "\"" + jsonEscape(value) + "\""

    private fun jsonEscape(value: String): String {
        val out = StringBuilder(value.length + 8)
        for (c in value) {
            when (c) {
                '\\' -> out.append("\\\\")
                '"' -> out.append("\\\"")
                '\n' -> out.append("\\n")
                '\r' -> out.append("\\r")
                '\t' -> out.append("\\t")
                else -> {
                    val code = c.code
                    if (code < 0x20) out.append(String.format(Locale.US, "\\u%04x", code)) else out.append(c)
                }
            }
        }
        return out.toString()
    }
}
