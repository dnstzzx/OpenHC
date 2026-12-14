package io.github.gcbond.openhc.settings

import android.content.Context
import androidx.core.content.edit
import io.github.gcbond.openhc.platform.wifi.CarHotspotSettings
import io.github.gcbond.openhc.platform.wifi.WifiBand

/**
 * 无线连接方式与自动连接手机的设置（单独一个 SharedPreferences 文件）。开关切换立即生效。
 * 任意线程可读写。
 */
class WirelessPreferences(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /**
     * 只用数据线连接（默认关）：开着时完全不做无线——不发 BLE 广播、不等手机回连、不理会手机蓝牙连上，
     * 「开始无线连接」也开始不了。只影响无线，有线照常。
     */
    var wiredOnly: Boolean
        get() = prefs.getBoolean(KEY_WIRED_ONLY, false)
        set(value) = prefs.edit { putBoolean(KEY_WIRED_ONLY, value) }

    /**
     * 自动连接手机的模式（默认 [AutoConnectMode.CLIENT]：车机客户端模式，即快速回连）。
     *
     * - 车机客户端模式：应用启动、回到前台时，车机主动去拨用无线连成功过的手机（[knownPhones]）；
     *   手机蓝牙连上车机时也拨（由系统广播拉起，见 BluetoothConnectionReceiver）。
     * - BLE 广播：车机发广播、开蓝牙监听，等已配对的手机自己连上来。
     * - 自动：车机支持 BLE 广播就走广播，不支持就走车机客户端模式。
     * - 关闭：什么都不做。
     *
     * 旧版本只有一个开关（键 [KEY_CONNECT_ON_BLUETOOTH]，默认开）：没写过新模式时按它迁移，开 → 车机客户端模式，关 → 关闭。
     */
    var autoConnectMode: AutoConnectMode
        get() {
            if (prefs.contains(KEY_AUTO_CONNECT_MODE)) return AutoConnectMode.fromName(prefs.getString(KEY_AUTO_CONNECT_MODE, null))
            // 老版本只存过一个布尔开关（默认开）：开着的按「车机客户端模式」算，关着的按「关闭」。
            return if (prefs.getBoolean(KEY_CONNECT_ON_BLUETOOTH, true)) AutoConnectMode.CLIENT else AutoConnectMode.OFF
        }
        set(value) {
            prefs.edit {
                putString(KEY_AUTO_CONNECT_MODE, value.name)
                // 旧键一起写：老版本（或回退到老版本）读到的仍然是「开 / 关」，不会因为新模式看不懂而变成开。
                putBoolean(KEY_CONNECT_ON_BLUETOOTH, value.enabled)
            }
        }

    /** 自动连接开着（不是「关闭」）。旧代码按布尔开关判断的地方改看这个。 */
    val connectOnBluetooth: Boolean get() = autoConnectMode.enabled

    /**
     * 首页显示「快速回连」按钮（默认开）：开着时首页在「开始连接」左边多一个「快速回连」，一点就拨上次连成功的那台手机。
     * 和「自动连接手机」的模式无关——模式是启动 / 回前台时自动连，这个按钮是车主自己点。
     */
    var quickConnect: Boolean
        get() = prefs.getBoolean(KEY_QUICK_CONNECT, true)
        set(value) = prefs.edit { putBoolean(KEY_QUICK_CONNECT, value) }

    /**
     * 无线方式选「WiFi 直连」（默认关，即车机开热点；试验）：手机认证通过后车机建 WiFi 直连组让手机加入、不开本地热点，
     * 优先 5 GHz。下一次无线连接生效（见 [usesWifiDirect]）。
     */
    var wifiDirect: Boolean
        get() = prefs.getBoolean(KEY_WIFI_DIRECT, false)
        set(value) = prefs.edit { putBoolean(KEY_WIFI_DIRECT, value) }

    /** 下一次无线连接真的走 WiFi 直连：选了直连（没选车机自带热点），而且系统支持（[wifiDirectSupported]）。 */
    val usesWifiDirect: Boolean get() = wifiDirect && !carHotspot && wifiDirectSupported

    /**
     * 无线方式选「车机自带热点」（试验，默认关）：车主先在车机设置里打开车机自带的热点，OpenHC 不开本地热点，
     * 用车主填的热点名、密码和频段（[carHotspotSettings]）。和 [wifiDirect] 二选一，设置页保证只开一个。
     */
    var carHotspot: Boolean
        get() = prefs.getBoolean(KEY_CAR_HOTSPOT, false)
        set(value) = prefs.edit { putBoolean(KEY_CAR_HOTSPOT, value) }

    /** 车机自带热点的名称（车主填的，原样）。 */
    var carHotspotName: String
        get() = prefs.getString(KEY_CAR_HOTSPOT_NAME, null).orEmpty()
        set(value) = prefs.edit { putString(KEY_CAR_HOTSPOT_NAME, value) }

    /** 车机自带热点的密码（车主填的，原样；不写日志）。 */
    var carHotspotPassword: String
        get() = prefs.getString(KEY_CAR_HOTSPOT_PASSWORD, null).orEmpty()
        set(value) = prefs.edit { putString(KEY_CAR_HOTSPOT_PASSWORD, value) }

    /** 本应用自己开热点时优先 5 GHz（仅安卓 6～7 的隐藏接口有效；系统不支持时会回落/失败）。 */
    var localHotspotFiveGhz: Boolean
        get() = prefs.getBoolean(KEY_LOCAL_HOTSPOT_5G, false)
        set(value) = prefs.edit { putBoolean(KEY_LOCAL_HOTSPOT_5G, value) }

    /** 车机自带热点开在 5 GHz（默认）还是 2.4 GHz：报给手机的频率按它推测。 */
    var carHotspotFiveGhz: Boolean
        get() = prefs.getBoolean(KEY_CAR_HOTSPOT_5G, true)
        set(value) = prefs.edit { putBoolean(KEY_CAR_HOTSPOT_5G, value) }

    /** 下一次无线连接用的车机自带热点；没选这种方式、或名称密码没填时为 null。 */
    fun carHotspotSettings(): CarHotspotSettings? {
        if (!carHotspot) return null
        val name = carHotspotName
        val password = carHotspotPassword
        if (name.isEmpty() || password.isEmpty()) return null
        return CarHotspotSettings(name, password, if (carHotspotFiveGhz) WifiBand.GHZ_5 else WifiBand.GHZ_2)
    }

    /** 用无线连成功过（投屏开始过）的手机的蓝牙地址（大写），最近连成功的在最后。「自动连接手机」只拨这些手机。 */
    val knownPhoneList: List<String>
        get() = prefs.getString(KEY_KNOWN_PHONES, null)?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() } ?: emptyList()

    val knownPhones: Set<String> get() = knownPhoneList.toSet()

    /** 最近一次用无线连成功的手机（大写的蓝牙地址）：打开本应用时拨它。 */
    val lastPhone: String? get() = knownPhoneList.lastOrNull()

    /** 记下一台连成功的手机，当作最近那台；最多记 [MAX_KNOWN_PHONES] 台，多了丢掉最早的。返回这台手机是不是第一次记下。 */
    @Synchronized
    fun rememberPhone(address: String): Boolean {
        val key = address.trim().uppercase()
        val known = knownPhoneList
        val next = (known - key + key).takeLast(MAX_KNOWN_PHONES)
        prefs.edit { putString(KEY_KNOWN_PHONES, next.joinToString(",")) }
        return key !in known
    }

    /**
     * 这台手机上次连通的蓝牙控制通道 RFCOMM 通道号（按蓝牙地址存，大写；没记过为 0）。
     *
     * 为什么记它：手机的 0xFE35 这个 UUID 不止 OpenHC 在用，鸿蒙系统的 Nearby（一碰传/多设备协同）也拿它登记了一条
     * `NearbyServerSocket` 记录。车机按 UUID 查 SDP 会查到两条，系统挑哪条由它决定——挑错了就连不上，报的却是
     * `read failed, socket might closed or timeout`，看着像信号或加密问题，其实是连到了别的服务。
     *
     * 记下真实通道号以后，快速回连直接按通道号连（[RfcommClient] 的 channel 参数），不再查 SDP，也就不会再被那条记录带偏。
     * 通道号由系统在监听时分配，手机端 App 重启后可能变；连不上时清掉重记（见 [forgetChannel]）。
     */
    fun channel(address: String): Int = prefs.getInt(channelKey(address), 0)

    fun rememberChannel(address: String, channel: Int) {
        if (channel <= 0) return
        prefs.edit { putInt(channelKey(address), channel) }
    }

    fun forgetChannel(address: String) {
        prefs.edit { remove(channelKey(address)) }
    }

    private fun channelKey(address: String) = "$KEY_PHONE_CHANNEL${address.trim().uppercase()}"

    /**
     * 旧设置「无线自动回连」：车机空闲时发 BLE 广播、开蓝牙监听，等手机自己连上来。已不再自动进入，设置页去掉了这一项，
     * 相关代码待删。
     */
    var autoReconnect: Boolean
        get() = prefs.getBoolean(KEY_AUTO_RECONNECT, true)
        set(value) = prefs.edit { putBoolean(KEY_AUTO_RECONNECT, value) }

    /**
     * 调试：每隔多少秒换一个序列号重新发布广播，0 表示不重发。默认 120 秒：手机把序列号变了的广播当成新的发现，
     * 第一次没连上时会再处理一次；代价是旁边没配对过的手机每次都会再弹一次「发现车机」。
     */
    var republishSeconds: Int
        get() = prefs.getInt(KEY_REPUBLISH_SECONDS, DEFAULT_REPUBLISH_SECONDS).coerceIn(0, MAX_REPUBLISH_SECONDS)
        set(value) = prefs.edit { putInt(KEY_REPUBLISH_SECONDS, value.coerceIn(0, MAX_REPUBLISH_SECONDS)) }

    /**
     * 调试：广播里声明「车机用随机地址广播」（默认关）。只在确认车机的广播发送地址不是真实蓝牙地址时试，
     * 手机看到它以后怎么找车机没有验证。
     */
    var declareRandomAddress: Boolean
        get() = prefs.getBoolean(KEY_RANDOM_ADDRESS, false)
        set(value) = prefs.edit { putBoolean(KEY_RANDOM_ADDRESS, value) }

    /** 调试：和广播一起挂 GATT 服务（默认开）。实测的手机回连不用它；关掉用来对照。 */
    var gattServer: Boolean
        get() = prefs.getBoolean(KEY_GATT, true)
        set(value) = prefs.edit { putBoolean(KEY_GATT, value) }

    companion object {
        const val DEFAULT_REPUBLISH_SECONDS = 120
        const val MAX_REPUBLISH_SECONDS = 3600

        /** 设置页给的几个重新发布间隔（秒）。 */
        val REPUBLISH_CHOICES = intArrayOf(0, 30, 120, 600)

        private const val FILE = "openhc-wireless"
        private const val KEY_WIRED_ONLY = "wired_only"
        private const val KEY_QUICK_CONNECT = "quick_connect"
        private const val KEY_WIFI_DIRECT = "wifi_direct"
        private const val KEY_CAR_HOTSPOT = "car_hotspot"
        private const val KEY_CAR_HOTSPOT_NAME = "car_hotspot_name"
        private const val KEY_CAR_HOTSPOT_PASSWORD = "car_hotspot_password"
        private const val KEY_CAR_HOTSPOT_5G = "car_hotspot_5g"
        private const val KEY_LOCAL_HOTSPOT_5G = "local_hotspot_5g"
        private const val KEY_CONNECT_ON_BLUETOOTH = "connect_on_bluetooth"
        private const val KEY_AUTO_CONNECT_MODE = "auto_connect_mode"
        private const val KEY_AUTO_RECONNECT = "auto_reconnect"
        private const val KEY_KNOWN_PHONES = "known_phones"
        /** 每台手机一条：`phone_channel_<大写蓝牙地址>` → RFCOMM 通道号。 */
        private const val KEY_PHONE_CHANNEL = "phone_channel_"

        /** 「连成功过的手机」最多记几台。 */
        const val MAX_KNOWN_PHONES = 5

        /**
         * 系统支持「WiFi 直连」这种无线方式：要按指定频率建组。安卓 10 起有公开接口；安卓 6～9 靠系统内部的设信道接口，
         * 有的车机不认，建组时会明说（见 WifiDirectGroupOwner）。所以 OpenHC 支持的系统（安卓 6 起）都算支持。
         */
        val wifiDirectSupported: Boolean get() = true
        private const val KEY_REPUBLISH_SECONDS = "debug_beacon_republish_seconds"
        private const val KEY_RANDOM_ADDRESS = "debug_beacon_random_address"
        private const val KEY_GATT = "debug_beacon_gatt"
    }
}
