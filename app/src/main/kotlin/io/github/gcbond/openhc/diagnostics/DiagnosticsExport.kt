package io.github.gcbond.openhc.diagnostics

import android.annotation.TargetApi
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import io.github.gcbond.openhc.BuildConfig
import io.github.gcbond.openhc.IdentityLoader
import io.github.gcbond.openhc.connection.DeviceInfo
import io.github.gcbond.openhc.connection.UsbAutoConnect
import io.github.gcbond.openhc.settings.AppSettings
import io.github.gcbond.openhc.settings.WirelessPreferences
import io.github.gcbond.openhc.startup.BootStart
import io.github.gcbond.openhc.wireless.WirelessPermissionCheck
import io.github.gcbond.openhc.wireless.WirelessPermissions
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.io.Writer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 「导出诊断包」：一个 ZIP，里面有 `report.txt`（摘要 + 崩溃 + 最近/当前会话）和 `sessions/` 下所有会话的
 * `meta.json`、`app.log`、`system.log`、`stats.csv` 原始文件，车主报告问题时附上。
 *
 * 存到哪：安卓 10 起经系统的媒体库存进公共的「下载/OpenHC」（不要权限，文件管理里能看到）；
 * 更早的系统写公共下载目录要存储权限，所以存进本应用的外部目录（`Android/data/…/files/OpenHC`），那些系统的文件管理一般也看得到。
 *
 * 阻塞：要读写几 MB 文件，别在界面线程上调。
 */
internal object DiagnosticsExport {
    sealed class Result {
        /** 存好了；[location] 是给车主看的位置。 */
        class Saved(val location: String) : Result()

        class Failed(val reason: String) : Result()
    }

    fun export(context: Context): Result {
        val app = context.applicationContext ?: context
        LogRecorder.flush()
        val now = Date()
        val name = zipFileName(now)
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) saveZipToDownloads(app, name, now) else saveZipToAppFolder(app, name, now)
        } catch (e: IOException) {
            Result.Failed(describe(e))
        } catch (e: RuntimeException) {
            Result.Failed(describe(e))
        }
    }

    /** 导出时默认用的文件名，例如 `openhc-diagnostics-20261125-001234.zip`。 */
    fun zipFileName(now: Date = Date()): String =
        "openhc-diagnostics-${SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(now)}.zip"

    /** 分享/另存那份纯文本报告用的文件名（仍以 .txt 结尾）。 */
    fun fileName(now: Date = Date()): String =
        DiagnosticsReport.fileName(SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(now))

    /**
     * 整份报告的文字（和导出到文件里的内容一模一样）。
     *
     * 给「另存到指定目录」和「分享」用：车主在车机的文件选择器里自己挑 U 盘、内部存储都行，
     * 不用管分区存储和权限的差异。要读几 MB 文件，别在界面线程上调。
     */
    fun reportText(context: Context, now: Date = Date()): String {
        val app = context.applicationContext ?: context
        LogRecorder.flush()
        val out = CappedStringWriter(MAX_TEXT_REPORT_CHARS)
        writeReport(app, out, now)
        return out.toString()
    }

    @TargetApi(Build.VERSION_CODES.Q)
    private fun saveZipToDownloads(app: Context, name: String, now: Date): Result {
        val resolver = app.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "application/zip")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/${DiagnosticsReport.FOLDER}")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: return Result.Failed("系统不让在「下载」里建文件")
        try {
            val out = resolver.openOutputStream(uri) ?: throw IOException("打不开要写的文件")
            out.use { writeBundle(app, it, now) }
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
        } catch (e: IOException) {
            resolver.delete(uri, null, null)
            throw e
        }
        return Result.Saved("下载/${DiagnosticsReport.FOLDER}/$name")
    }

    private fun saveZipToAppFolder(app: Context, name: String, now: Date): Result {
        val base = app.getExternalFilesDir(null) ?: return Result.Failed("读不到存储（可能没挂载）")
        val dir = File(base, DiagnosticsReport.FOLDER)
        if (!dir.isDirectory && !dir.mkdirs()) return Result.Failed("建不了文件夹 ${dir.absolutePath}")
        val file = File(dir, name)
        FileOutputStream(file).use { writeBundle(app, it, now) }
        return Result.Saved(file.absolutePath)
    }

    /** ZIP：report.txt + sessions/ 下所有会话的原始文件 + 崩溃记录。 */
    private fun writeBundle(app: Context, out: OutputStream, now: Date) {
        ZipOutputStream(BufferedOutputStream(out)).use { zip ->
            zip.putNextEntry(ZipEntry("report.txt"))
            val writer = OutputStreamWriter(zip, Charsets.UTF_8)
            writeReport(app, writer, now)
            writer.flush()
            zip.closeEntry()

            for (dir in LogRecorder.sessionDirs()) {
                val files = dir.listFiles()?.filter { it.isFile }?.sortedBy { it.name } ?: continue
                for (file in files) {
                    zip.putNextEntry(ZipEntry("sessions/${dir.name}/${file.name}"))
                    file.inputStream().use { input -> input.copyTo(zip) }
                    zip.closeEntry()
                }
            }
            LogRecorder.crashFile()?.let { crash ->
                zip.putNextEntry(ZipEntry("crash.txt"))
                crash.inputStream().use { input -> input.copyTo(zip) }
                zip.closeEntry()
            }
        }
    }

    private fun writeReport(app: Context, out: OutputStream, now: Date) {
        writeReport(app, out.bufferedWriter(Charsets.UTF_8), now)
    }

    private fun writeReport(app: Context, writer: Writer, now: Date) {
        writer.write(DiagnosticsReport.header(facts(app, now)))
        LogRecorder.crashFile()?.let {
            writer.write(DiagnosticsReport.section("上次崩溃的记录"))
            copy(it, writer)
        }
        val recentDir = LogRecorder.recentSessionDir()
        val currentDir = LogRecorder.currentSessionDir()
        if (recentDir != null && recentDir != currentDir) {
            LogRecorder.recentMetaFile()?.let {
                writer.write(DiagnosticsReport.section("最近结束的会话信息"))
                copy(it, writer)
            }
            val recentApp = LogRecorder.recentAppLogFiles()
            writer.write(DiagnosticsReport.section(if (recentApp.isEmpty()) "最近结束的会话应用日志（没有记录）" else "最近结束的会话应用日志"))
            for (file in recentApp) copy(file, writer)
            val recentSystem = LogRecorder.recentSystemLogFiles()
            writer.write(DiagnosticsReport.section(if (recentSystem.isEmpty()) "最近结束的会话系统日志（没有记录）" else "最近结束的会话系统日志"))
            for (file in recentSystem) copy(file, writer)
        }
        LogRecorder.metaFile()?.let {
            writer.write(DiagnosticsReport.section("当前会话信息"))
            copy(it, writer)
        }
        val appLogs = LogRecorder.appLogFiles()
        writer.write(DiagnosticsReport.section(if (appLogs.isEmpty()) "应用日志（当前会话，没有记录）" else "应用日志（当前会话）"))
        for (file in appLogs) copy(file, writer)
        val systemLogs = LogRecorder.systemLogFiles()
        writer.write(DiagnosticsReport.section(if (systemLogs.isEmpty()) "系统日志（当前会话，没有记录：可能这台车机不让本应用读日志）" else "系统日志（当前会话）"))
        for (file in systemLogs) copy(file, writer)
        writer.flush()
    }

    /**
     * 分享/另存用的内存报告上限。100 MB 的会话日志整份拼成 String 会撑爆老车机，
     * 超过这个长度就截断并提示用「导出」保存完整 ZIP（[export] 是流式写盘，不受此限）。
     */
    private const val MAX_TEXT_REPORT_CHARS = 8_000_000

    private class CappedStringWriter(private val maxChars: Int) : Writer() {
        private val text = StringBuilder()
        private var truncated = false

        override fun write(cbuf: CharArray, off: Int, len: Int) {
            if (len <= 0) return
            val room = maxChars - text.length
            if (room <= 0) {
                appendTruncated()
                return
            }
            val take = minOf(len, room)
            text.append(cbuf, off, take)
            if (take < len) appendTruncated()
        }

        private fun appendTruncated() {
            if (truncated) return
            truncated = true
            text.append("\n……（报告过长，已截断；完整日志请用「导出」保存成文件）\n")
        }

        override fun flush() = Unit

        override fun close() = Unit

        override fun toString(): String = text.toString()
    }

    /** 逐行抄进导出文件，抄的时候遮掉完整地址（[DiagnosticsReport.redact]）。 */
    private fun copy(file: File, writer: Writer) {
        file.bufferedReader(Charsets.UTF_8).useLines { lines ->
            for (line in lines) {
                writer.write(DiagnosticsReport.redact(line))
                writer.write("\n")
            }
        }
    }

    private fun facts(app: Context, now: Date): List<Pair<String, String>> {
        val sdk = Build.VERSION.SDK_INT
        val wireless = WirelessPreferences(app)
        val metrics = app.resources.displayMetrics
        // 走 WirelessPermissionCheck：WRITE_SETTINGS 是 appop 权限，checkSelfPermission 对它恒返回拒绝，
        // 直接用会把「其实已经给了」写成「缺」，看诊断报告时被误导。
        val missing = WirelessPermissions.missing(sdk) { WirelessPermissionCheck.granted(app, it) }
        return listOf(
            "导出时间" to SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", Locale.US).format(now),
            "OpenHC" to "${BuildConfig.VERSION_NAME}（${BuildConfig.VERSION_CODE}，${BuildConfig.BUILD_TYPE}）",
            "系统" to "Android ${Build.VERSION.RELEASE}（API $sdk）",
            "车机" to "${Build.MANUFACTURER} / ${Build.BRAND} / ${Build.MODEL}（${Build.DEVICE}，${Build.HARDWARE}）",
            "固件" to Build.DISPLAY,
            "屏幕" to "${metrics.widthPixels}x${metrics.heightPixels}，${metrics.densityDpi} dpi",
            "界面大小" to "${AppSettings(app).uiScalePercent}%",
            "连接参数" to if (IdentityLoader.load(app) is IdentityLoader.Result.Loaded) "已带" else "缺",
            "系统读得到车机蓝牙地址" to yesNo(DeviceInfo.systemBluetoothAddress() != null),
            "只用数据线连接" to yesNo(wireless.wiredOnly),
            "无线方式" to when {
                wireless.carHotspot -> "车机自带热点（试验，${if (wireless.carHotspotFiveGhz) "5 GHz" else "2.4 GHz"}，" +
                    "名称密码${if (wireless.carHotspotSettings() != null) "已填" else "没填齐"}）"
                wireless.usesWifiDirect -> "WiFi 直连（试验）"
                wireless.wifiDirect -> "选了 WiFi 直连，但这台车机不支持，实际用热点"
                else -> "车机开热点"
            },
            "自动连接手机" to when (wireless.autoConnectMode) {
                io.github.gcbond.openhc.settings.AutoConnectMode.CLIENT -> "车机客户端模式"
                io.github.gcbond.openhc.settings.AutoConnectMode.BEACON -> "BLE 广播"
                io.github.gcbond.openhc.settings.AutoConnectMode.AUTO -> "自动"
                io.github.gcbond.openhc.settings.AutoConnectMode.OFF -> "关闭"
            },
            "用无线连成功过的手机" to "${wireless.knownPhones.size} 台",
            "插线时不再弹窗" to yesNo(UsbAutoConnect.isEnabled(app)),
            "开机自动打开" to yesNo(BootStart.isEnabled(app)),
            "悬浮窗权限" to yesNo(BootStart.canDrawOverlays(app)),
            "无线缺的权限" to if (missing.isEmpty()) "无" else missing.joinToString("、") { it.substringAfterLast('.') },
        )
    }

    private fun yesNo(value: Boolean) = if (value) "是" else "否"

    private fun describe(e: Throwable): String = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
}
