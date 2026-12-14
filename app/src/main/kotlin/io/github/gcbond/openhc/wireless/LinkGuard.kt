package io.github.gcbond.openhc.wireless

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import androidx.core.content.ContextCompat
import io.github.gcbond.openhc.diagnostics.LogRecorder
import io.github.gcbond.openhc.platform.log.Log
import java.io.File

/**
 * 投影期间的链路保护和诊断：WifiLock/唤醒锁、可选关闭系统扫描、p2p0 RSSI/错误计数。
 * 不主动 startScan，避免诊断本身把直连扫停。
 */
internal class LinkGuard(context: Context) {
    private val app = context.applicationContext
    private val wifi = app.getSystemService(Context.WIFI_SERVICE) as? WifiManager
    private val power = app.getSystemService(Context.POWER_SERVICE) as? PowerManager
    private var wifiLock: WifiManager.WifiLock? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var scanReceiver: BroadcastReceiver? = null

    @Volatile private var started = false
    @Volatile private var scanEvents = 0L
    @Volatile private var lastScanAt = 0L
    @Volatile private var previousScanAlways: Int? = null
    @Volatile private var scanChangedByUs = false
    @Volatile private var procWirelessReadable = true

    @Synchronized
    fun start() {
        if (started) return
        started = true
        acquireLocks()
        registerScanReceiver()
        disableAlwaysScan()
        Log.i(TAG, "链路保护：WifiLock/唤醒锁已请求；扫描关闭=$scanChangedByUs；p2p=${p2pInterface() ?: "未找到"}")
    }

    @Synchronized
    fun stop() {
        if (!started) return
        started = false
        unregisterScanReceiver()
        restoreAlwaysScan()
        releaseLocks()
    }

    fun snapshot(): Snapshot {
        val wireless = readProcWireless()
        val iface = wireless?.first ?: p2pInterface()
        val sys = iface?.let { readSysfs(it) }
        val scanAlways = try {
            Settings.Global.getInt(app.contentResolver, Settings.Global.WIFI_SCAN_ALWAYS_AVAILABLE, 1)
        } catch (e: RuntimeException) {
            -1
        }
        return Snapshot(
            rssiDbm = wireless?.second?.second,
            linkQuality = wireless?.second?.first,
            noiseDbm = wireless?.second?.third,
            interfaceName = iface,
            rxBytes = sys?.get("rx_bytes"),
            rxErrors = sys?.get("rx_errors"),
            rxDropped = sys?.get("rx_dropped"),
            scanAlways = scanAlways,
            scanEvents = scanEvents,
            lastScanAgeMs = if (lastScanAt > 0) SystemClock.elapsedRealtime() - lastScanAt else null,
        )
    }

    private fun acquireLocks() {
        try {
            if (wifiLock == null) wifiLock = wifi?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "OpenHC:projection")
            wifiLock?.let { if (!it.isHeld) it.acquire() }
        } catch (e: RuntimeException) {
            Log.w(TAG, "WifiLock 获取失败：${e.javaClass.simpleName}：${e.message}")
        }
        try {
            if (wakeLock == null) {
                wakeLock = power?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "OpenHC:projection")
                wakeLock?.setReferenceCounted(false)
            }
            wakeLock?.let { if (!it.isHeld) it.acquire() }
        } catch (e: RuntimeException) {
            Log.w(TAG, "唤醒锁获取失败：${e.javaClass.simpleName}：${e.message}")
        }
    }

    private fun releaseLocks() {
        try { wifiLock?.let { if (it.isHeld) it.release() } } catch (e: RuntimeException) {}
        try { wakeLock?.let { if (it.isHeld) it.release() } } catch (e: RuntimeException) {}
        wifiLock = null
        wakeLock = null
    }

    private fun registerScanReceiver() {
        if (scanReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action != WifiManager.SCAN_RESULTS_AVAILABLE_ACTION) return
                scanEvents++
                lastScanAt = SystemClock.elapsedRealtime()
                Log.i(TAG, "系统 WiFi 扫描结果到达（累计 $scanEvents）")
                LogRecorder.stats("wifi_scan_event", 1)
            }
        }
        try {
            ContextCompat.registerReceiver(
                app, receiver, IntentFilter(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION), ContextCompat.RECEIVER_EXPORTED,
            )
            scanReceiver = receiver
        } catch (e: RuntimeException) {
            Log.w(TAG, "注册扫描广播失败：${e.javaClass.simpleName}：${e.message}")
        }
    }

    private fun unregisterScanReceiver() {
        val r = scanReceiver ?: return
        scanReceiver = null
        try { app.unregisterReceiver(r) } catch (e: RuntimeException) {}
    }

    private fun disableAlwaysScan() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        if (app.checkSelfPermission(android.Manifest.permission.WRITE_SECURE_SETTINGS) != PackageManager.PERMISSION_GRANTED) {
            Log.i(TAG, "没有 WRITE_SECURE_SETTINGS，跳过关闭系统扫描；USB ADB 授权后生效")
            return
        }
        try {
            val previous = Settings.Global.getInt(app.contentResolver, Settings.Global.WIFI_SCAN_ALWAYS_AVAILABLE, 1)
            previousScanAlways = previous
            if (previous != 0) {
                Settings.Global.putInt(app.contentResolver, Settings.Global.WIFI_SCAN_ALWAYS_AVAILABLE, 0)
                scanChangedByUs = true
                Log.i(TAG, "投影期间已关闭系统「始终允许扫描」")
            }
        } catch (e: RuntimeException) {
            Log.w(TAG, "关闭系统扫描失败：${e.javaClass.simpleName}：${e.message}")
        }
    }

    private fun restoreAlwaysScan() {
        if (!scanChangedByUs) return
        scanChangedByUs = false
        val previous = previousScanAlways ?: 1
        previousScanAlways = null
        try {
            Settings.Global.putInt(app.contentResolver, Settings.Global.WIFI_SCAN_ALWAYS_AVAILABLE, previous)
            Log.i(TAG, "投影结束，系统扫描设置已恢复为 $previous")
        } catch (e: RuntimeException) {
            Log.w(TAG, "恢复系统扫描设置失败：${e.javaClass.simpleName}：${e.message}")
        }
    }

    private fun readProcWireless(): Pair<String, Triple<Int?, Int?, Int?>>? {
        if (!procWirelessReadable) return null
        return try {
            for (raw in File("/proc/net/wireless").readLines()) {
                val colon = raw.indexOf(':')
                if (colon <= 0) continue
                val iface = raw.substring(0, colon).trim()
                if (iface != "p2p0" && !iface.startsWith("p2p")) continue
                val parts = raw.substring(colon + 1).trim().split(Regex("\\s+"))
                if (parts.size < 3) continue
                return iface to Triple(number(parts[0]), number(parts[1]), number(parts[2]))
            }
            null
        } catch (e: Exception) {
            procWirelessReadable = false
            Log.w(TAG, "/proc/net/wireless 读不到：${e.javaClass.simpleName}：${e.message}")
            null
        }
    }

    private fun p2pInterface(): String? = try {
        File("/sys/class/net").list()?.firstOrNull { it == "p2p0" || it.startsWith("p2p") }
    } catch (e: Exception) {
        null
    }

    private fun readSysfs(iface: String): Map<String, Long>? = try {
        listOf("rx_bytes", "rx_errors", "rx_dropped").associateWith {
            File("/sys/class/net/$iface/statistics/$it").readText().trim().toLong()
        }
    } catch (e: Exception) {
        null
    }

    private fun number(text: String): Int? {
        val v = text.trim().trimEnd('.').toIntOrNull() ?: return null
        return if (v in -120..100) v else null
    }

    data class Snapshot(
        val rssiDbm: Int?,
        val linkQuality: Int?,
        val noiseDbm: Int?,
        val interfaceName: String?,
        val rxBytes: Long?,
        val rxErrors: Long?,
        val rxDropped: Long?,
        val scanAlways: Int,
        val scanEvents: Long,
        val lastScanAgeMs: Long?,
    )

    private companion object {
        const val TAG = "OpenHC-Link"
    }
}
