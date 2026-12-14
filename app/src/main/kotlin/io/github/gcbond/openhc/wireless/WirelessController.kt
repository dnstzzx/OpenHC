package io.github.gcbond.openhc.wireless

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.net.TrafficStats
import android.net.wifi.WifiManager
import android.os.SystemClock
import androidx.core.content.ContextCompat
import io.github.gcbond.openhc.IdentityLoader
import io.github.gcbond.openhc.OpenHcApp
import io.github.gcbond.openhc.audio.AudioOutput
import io.github.gcbond.openhc.audio.MicInput
import io.github.gcbond.openhc.audio.MicPermission
import io.github.gcbond.openhc.connection.BluetoothAddressPolicy
import io.github.gcbond.openhc.connection.BluetoothSource
import io.github.gcbond.openhc.connection.CarHome
import io.github.gcbond.openhc.connection.DeviceInfo
import io.github.gcbond.openhc.connection.DisplayPlan
import io.github.gcbond.openhc.connection.VideoClarity
import io.github.gcbond.openhc.connection.withClarity
import io.github.gcbond.openhc.core.common.identity.HostIdentity
import io.github.gcbond.openhc.core.hisight.AccessUnit
import io.github.gcbond.openhc.core.hisight.AccessUnitSink
import io.github.gcbond.openhc.core.hisight.HiSightInput
import io.github.gcbond.openhc.core.nearby.BleAdvertisement
import io.github.gcbond.openhc.core.session.SessionEvent
import io.github.gcbond.openhc.core.session.SocketRunner
import io.github.gcbond.openhc.core.session.VideoParameters
import io.github.gcbond.openhc.core.session.WirelessEndReason
import io.github.gcbond.openhc.core.session.WirelessEvent
import io.github.gcbond.openhc.core.session.WirelessReceiverConfig
import io.github.gcbond.openhc.core.session.WirelessReceiverSession
import io.github.gcbond.openhc.diagnostics.LogRecorder
import io.github.gcbond.openhc.core.session.WirelessRunnerBridge
import io.github.gcbond.openhc.input.MediaKeys
import io.github.gcbond.openhc.platform.bluetooth.BleBeacon
import io.github.gcbond.openhc.platform.bluetooth.BluetoothStatus
import io.github.gcbond.openhc.platform.bluetooth.RfcommClient
import io.github.gcbond.openhc.platform.bluetooth.RfcommServer
import io.github.gcbond.openhc.platform.log.Log
import io.github.gcbond.openhc.platform.media.VideoDecoder
import io.github.gcbond.openhc.platform.wifi.CarHotspot
import io.github.gcbond.openhc.platform.wifi.CarHotspotSettings
import io.github.gcbond.openhc.platform.wifi.CarHotspotSwitch
import io.github.gcbond.openhc.platform.wifi.LocalHotspotOwner
import io.github.gcbond.openhc.platform.wifi.MacText
import io.github.gcbond.openhc.platform.wifi.WifiDirectGroupOwner
import io.github.gcbond.openhc.platform.wifi.WifiStatus
import io.github.gcbond.openhc.settings.AppSettings
import io.github.gcbond.openhc.settings.AudioPreferences
import io.github.gcbond.openhc.settings.AutoConnectMode
import io.github.gcbond.openhc.settings.ClarityPreferences
import io.github.gcbond.openhc.settings.MediaKeyPreferences
import io.github.gcbond.openhc.settings.WirelessNetworkPreferences
import io.github.gcbond.openhc.settings.WirelessPreferences
import io.github.gcbond.openhc.startup.BootStart
import io.github.gcbond.openhc.startup.BootStartPolicy
import io.github.gcbond.openhc.trust.FileTrustStore
import io.github.gcbond.openhc.trust.TrustStoreCorruptException
import io.github.gcbond.openhc.wifi.CarHotspotAuto
import io.github.gcbond.openhc.wifi.CarHotspotAutoPreferences
import io.github.gcbond.openhc.wifi.ScanPause
import io.github.gcbond.openhc.wifi.hotspotOpenFailure
import java.io.File
import java.io.IOException
import java.security.SecureRandom
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * 无线投屏（扫码 → 蓝牙 → 车机开热点 → 投屏）的总调度。进程内唯一（应用对象持有），有连接期间由前台服务
 * [WirelessService] 保活。和有线的 [io.github.gcbond.openhc.connection.ConnectionController] 互斥：同时只能有一种连接。
 *
 * 一次连接的接线：
 * 1. 检查条件（系统能开本地热点、身份资产、车机真实蓝牙地址、蓝牙开着、运行时权限、信任库、画布），
 *    建 [WirelessReceiverConfig]（声明接受触摸、声音按设置）；
 * 2. 起前台服务；[SocketRunner] 经 [WirelessRunnerBridge] 跑 [WirelessReceiverSession]：TCP 部分由执行器做，蓝牙、WiFi 动作
 *    交给 [WirelessPlatformExecutor] 接到平台层；
 * 3. 会话事件、无线事件归并成 [state]：PairingReady 时显示二维码和连接码；VideoNegotiated 时在协议线程上建 [VideoDecoder]，
 *    之后每帧同步送进解码器；声音沿用有线的 [AudioOutput]。
 *
 * 收尾：会话结束（WirelessEvent.Ended）或用户停止 → 执行器 close（会话按顺序发 TEARDOWN、关蓝牙、关热点）→ 声音、解码器关掉
 * → 平台资源兜底关闭 → 回到空闲，显示原因。和有线不同，没有「拔线重插」：结束后点开始就能再来一次（会出新的二维码）。
 *
 * 自动连接手机（设置「自动连接手机」，默认开；规则在 [ReconnectPolicy]、[ReconnectTriggers]）：只拨用无线连成功过的手机，
 * 由车机主动拨（车机当蓝牙客户端发起，[startReconnect][io.github.gcbond.openhc.core.session.WirelessReceiverSession.startReconnect]），
 * 手机热点关着时手机不弹框直接连。两个触发点：
 * - 手机的经典蓝牙连上车机（[onPhoneBluetooth]，系统广播经 [BluetoothConnectionReceiver] 转来，本应用没在运行时由系统拉起）；
 * - 界面回到前台（[onAppForeground]，含开机自动打开）：拨最近连成功的那台。一次蓝牙连接只拨一次，用户点了停止也不重拨。
 * 界面不在前台时先把它带到前台再拨（[surfaceUi]）：车主要看到投屏；而且安卓 10 起定位权限只在界面在前台时算数，否则开不了热点。
 * 有线在等插线时，认识的手机蓝牙连上就请有线停下、改走无线。拨号没成就回到空闲，界面上一行说明，不再等。
 * 用户点「开始无线连接」是扫码连接（新手机配对，配对过的手机扫码免输码）。被动等手机回连（「等已配对的手机回连」、BLE 广播）
 * 已不再自动进入，相关代码待删。
 *
 * WiFi（规则在 [WirelessNetworkPlan]）：车机开本地热点（[LocalHotspotOwner]，安卓 8.0 起才有，更早的车机用不了无线）。
 * 有连接在进行时就先把热点开好留着（车机主动回连要等车机连上手机的蓝牙控制通道之后才开，手机不在时不碰车机 WiFi），
 * 手机认证通过后直接用；连接结束就关（[syncHotspotStandby]），这期间车机自己的 WiFi 会被热点顶掉。
 * 「退出后恢复车机 WiFi」开着时，热点关掉后由 [wifiRestore] 把车机 WiFi 开回来（安卓 10 起改为提示车主）。
 *
 * 另一个设置：「只用数据线连接」开着时完全不做无线（不拨手机、开始不了，手机还没连上的扫码等待立刻停）。
 *
 * 线程：调度在自己的 [HandlerThread] 上串行执行，公开方法可以在任意线程调用（[sendInput] 在主线程，直接投到协议线程）。
 * 日志标签 `OpenHC-Wireless`。
 */
class WirelessController(
    context: Context,
    private val wiredActive: () -> Boolean,
    /** 有线只是在等插线（手机还没插上）。 */
    private val wiredWaitingForPhone: () -> Boolean = { false },
    /** 请有线停下等插线（认识的手机蓝牙连上、要改走无线时）。 */
    private val stopWiredWaiting: () -> Unit = {},
    /** 让有线回到等插线（为无线让路之后，无线没拨成或连接结束时）。 */
    private val resumeWiredWaiting: () -> Unit = {},
    /**
     * 车机上插着能走有线的手机。插线会拉起有线，但有线的开始请求生效前有一小段时间状态还没变（[wiredActive] 为假），
     * 自动拨手机看这一项，免得和刚开始的有线同时进行。
     */
    private val phoneOnCable: () -> Boolean = { false },
) {

    /** 前台服务监听：要不要留在前台、通知内容要不要更新。在主线程上回调。 */
    fun interface HostListener {
        fun onControllerChanged()
    }

    private val app: Context = context.applicationContext ?: context

    /** 「连接时暂停车机 WiFi 扫描」；单元测试里没有应用对象时为 null。 */
    private val scanPause: ScanPause? get() = (app as? OpenHcApp)?.scanPause
    private val carHotspotAuto: CarHotspotAuto? get() = (app as? OpenHcApp)?.carHotspotAuto
    private val settings = AppSettings(app)
    private val worker = HandlerThread("OpenHC-Wireless").also { it.start() }
    private val handler = Handler(worker.looper)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val trustDir by lazy { File(app.noBackupFilesDir, TRUST_DIR) }

    private val mutableState = MutableStateFlow(WirelessUiState())

    /** 无线连接页看的状态。 */
    val state: StateFlow<WirelessUiState> = mutableState.asStateFlow()

    private val mutableDecoder = MutableStateFlow<VideoDecoder?>(null)

    /** 当前连接的解码器（协商出投屏参数后才有），投屏页把画面接到它上面。 */
    val decoder: StateFlow<VideoDecoder?> = mutableDecoder.asStateFlow()

    private val mutableTouchResets = MutableStateFlow(0)

    /** 每次加一，投屏视图就清一次本地触摸状态（回控刚就绪、或发送端报告状态对不上时）。 */
    val touchResets: StateFlow<Int> = mutableTouchResets.asStateFlow()

    /** 前台服务应该在前台：有连接期间为 true。 */
    @Volatile
    var wantsForeground: Boolean = false
        private set

    /** 前台服务真的进了前台（服务自己报）。开机静默连接据此判断后台等待建立起来没有。 */
    @Volatile
    var serviceInForeground: Boolean = false
        internal set

    /** 有一次无线连接在进行（含等已配对的手机回连）。 */
    val isActive: Boolean get() = state.value.active

    /** 有线要不要因为无线而不开始：扫码等待里手机还没连上时不挡（有线来了就让出）。 */
    val blocksWired: Boolean get() = ReconnectPolicy.blocksWired(state.value)

    /** 手机已经经蓝牙连上无线（正在连、投屏中）：这时插线不算数（多半是在充电），无线照常用。 */
    val phoneOnWireless: Boolean get() = ReconnectPolicy.phoneOnWireless(state.value)

    /** 自动回连排着下一次等待（两次等待之间）：前台服务的通知据此显示「正在等已配对的手机回连」。 */
    @Volatile
    var autoRetryPending: Boolean = false
        private set

    private val hostListeners = CopyOnWriteArrayList<HostListener>()
    private val wirelessPrefs = WirelessPreferences(app)
    private val networkPrefs = WirelessNetworkPreferences(app)

    /** 「退出后恢复车机 WiFi」：连接结束后复查车机 WiFi，安卓 10 起打不开时 [WifiRestorer.needsUser] 给无线页显示提示。 */
    internal val wifiRestore = WifiRestorer(app, handler, { networkPrefs.restoreWifiOnExit }) { Log.i(TAG, it) }

    // ---------------------------------------------------------------- 以下只在调度线程上访问

    private var attempt: Attempt? = null
    private var attemptCounter = 0
    /** 车机主动回连什么时候拨、拨谁（冷却、一次蓝牙连接只拨一次）。 */
    private val triggers = ReconnectTriggers(RECONNECT_COOLDOWN_MS)

    /** 有线在等插线时来了要拨的手机：先请有线停下，等它停好再拨（[onWiredChanged]）。 */
    private var pendingAfterWired: PendingReconnect? = null

    /** 用户点了停止：空闲说明显示「手机蓝牙重新连上时再自动连」，下次开始连接时清掉。 */
    private var userStopped = false

    /** 正在等界面带到前台再拨（那 1.5 秒里别的入口不拨，免得拨成另一台）。 */
    private var waitingForUi = false
    private var autoRetry: Runnable? = null
    private var lastWiredActive = false

    /**
     * 热点提前开好：认证通过才申请时正赶上手机关掉自己的热点、车机 WiFi 刚断，实测安卓 10 车机上系统一直不回话。
     * 什么时候开、什么时候关见 [syncHotspotStandby]。
     */
    private var hotspotStandby = false

    /** 最近一次无线停下是不是用户点了停止（给「退出后恢复车机 WiFi」）。 */
    private var lastEndByUser = false

    /** 广播序列号：进程起来时随机取初值，每发布一次加 1。 */
    private var beaconSequence = SecureRandom().nextInt(SEQUENCE_RANGE)

    init {
        // 蓝牙打开时看看要不要进入等待（车机开机时蓝牙常常比应用晚就绪）。这是只有系统能发的广播，导出也无妨。
        val bluetoothState = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                val on = intent?.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR) == BluetoothAdapter.STATE_ON
                if (on) post { refreshIdleStatus("蓝牙打开了") }
            }
        }
        try {
            ContextCompat.registerReceiver(
                app, bluetoothState, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED), ContextCompat.RECEIVER_EXPORTED,
            )
        } catch (e: RuntimeException) {
            Log.w(TAG, "注册不了蓝牙开关的广播：${e.message}")
        }
        // 清单里「手机蓝牙连上」的入口按设置启停（安装后第一次启动、设置在别处被改过时对齐）。
        handler.post { syncBluetoothReceiver() }
    }

    /** 发触摸用，主线程读。 */
    @Volatile
    private var inputTarget: Attempt? = null

    // ---------------------------------------------------------------- 对外操作（任意线程）

    /**
     * 「开始无线连接」：亮二维码等扫码；最近连成功的那台手机蓝牙正连着车机时，同时由车机去拨它，谁先连上走谁
     * （手机自己回连在断开后一段时间内不会来，车机拨号不受这个限制）。运行时权限由界面先申请好（见 [WirelessStartFlow]）。
     */
    fun start() = post {
        if (attempt != null) return@post
        cancelAutoRetry()
        begin(Kind.MANUAL, dial = manualDialTarget())
    }

    /**
     * 点「开始」时顺带拨的手机：最近连成功的那台、蓝牙正连着车机、读得到设备名才拨。是用户点的，不看「自动连接手机」开关、
     * 冷却和「一次蓝牙连接只拨一次」。
     */
    private fun manualDialTarget(): ReconnectTarget? {
        val last = wirelessPrefs.lastPhone ?: return null
        val adapter = BluetoothStatus.adapter(app) ?: return null
        if (phoneConnected(adapter, last) != true) return null
        val name = phoneName(adapter, last) ?: return null
        return ReconnectTarget(last, name)
    }

    /** 「停止」：按顺序收尾。之后这次蓝牙连接里不再自动拨（手机蓝牙重新连上车机时再拨）。 */
    fun stop() = post {
        val current = attempt
        apply(WirelessSignal.StopRequested)
        if (current == null) {
            releaseForeground()
            return@post
        }
        Log.i(TAG, "用户停止第 ${current.id} 次无线连接")
        userStopped = true
        current.stopReason = StopReason.USER
        current.causes.onUserStop()
        teardown(current)
    }

    /** 界面回到前台（含开机自动打开）：按「自动连接手机」的模式自动来一次（一次蓝牙连接只拨一次）。 */
    fun onAppForeground() = post {
        // 车主多半刚从系统设置页回来：权限已经给齐的话，把界面上那条过时的提示清掉。
        if (attempt == null && WirelessPermissions.missing(Build.VERSION.SDK_INT) { granted(it) }.isEmpty()) {
            apply(WirelessSignal.PermissionsSatisfied)
        }
        autoConnectFromUi("界面回到前台")
        // 在后台申请热点会被系统拒绝：回到前台时补一次（已经开着或在申请时什么都不做）。
        if (hotspotStandby) warmHotspot()
    }

    /**
     * 开机静默连接（开机广播接收器转来，没有界面）：不拨手机（没有界面开不了热点），只把「自动连接手机」现在能不能起作用
     * 记在 [WirelessUiState.autoHold]，开机那边据此决定待命（等手机蓝牙连上时系统把本应用叫起来）还是改为打开界面。
     */
    fun onSilentBoot() = post {
        refreshIdleStatus("开机静默连接")
    }

    /** 有线的状态变了（主线程回调转来）：有线开始时让出扫码等待；有线停下后接着拨等着的手机，或更新空闲说明。 */
    fun onWiredChanged() = post {
        val active = wiredActive()
        if (active == lastWiredActive) return@post
        lastWiredActive = active
        if (active) {
            yieldWaiting("有线连接开始了")
            if (attempt == null) {
                setAutoHold(AutoHold.WIRED_ACTIVE)
                releaseForeground()
            }
        } else {
            val pending = pendingAfterWired
            if (pending != null) {
                pendingAfterWired = null
                Log.i(TAG, "有线已经停下，接着拨手机（${pending.why}）")
                beginReconnect(pending.address, pending.why, preemptWired = false, resumeWiredAfter = true)
                return@post
            }
            refreshIdleStatus("有线连接结束了")
        }
    }

    /**
     * 有线马上要开始：手机还没连上的等待先让出。[plugged]（真插上了手机，插线优先）时扫码等待、车机在拨也让出；
     * 否则（点「开始」、开机等插线）只让出自动进入的等回连。
     */
    fun yieldToWired(plugged: Boolean = false) = post {
        yieldWaiting(if (plugged) "插上了手机" else "有线要开始", anyKind = plugged)
    }


    /** 从设置页回来：设置可能改了（例如刚打开「自动连接手机」），照界面回到前台一样按模式来一次。 */
    fun onSettingsClosed() = post {
        if (attempt == null) autoConnectFromUi("从设置页回来")
    }

    /** 设置里切了「只用数据线连接」：开 → 手机还没连上的无线（等扫码、在拨）立刻停，之后不做无线；关 → 刷新空闲说明。 */
    fun onWiredOnlyChanged() = post {
        syncBluetoothReceiver()
        cancelAutoRetry()
        if (!wirelessPrefs.wiredOnly) {
            refreshIdleStatus("关掉了只用数据线连接")
            return@post
        }
        val current = attempt
        if (current != null && isWaiting(current)) {
            Log.i(TAG, "打开了只用数据线连接，停止第 ${current.id} 次无线连接（手机还没连上）")
            current.stopReason = StopReason.AUTO_OFF
            current.causes.onUserStop()
            apply(WirelessSignal.StopRequested)
            teardown(current)
        } else if (current == null) {
            setAutoHold(AutoHold.WIRED_ONLY)
            releaseForeground()
        }
        // 手机已经连上的无线连接照常进行到结束，之后不再做无线。
    }

    /** 设置里切了「自动连接手机」的模式。 */
    fun onAutoConnectChanged() = post {
        syncBluetoothReceiver()
        refreshIdleStatus("切了自动连接手机的模式")
        val mode = effectiveAutoConnectMode()
        val current = attempt
        // 正在等手机回连（BLE 广播模式）：改了模式就停掉这次等待，按新模式重新来一次。
        if (current != null && current.kind == Kind.AUTO && isWaiting(current)) {
            Log.i(TAG, "改了自动连接手机的模式（$mode），停止第 ${current.id} 次等待")
            current.stopReason = StopReason.AUTO_OFF
            current.causes.onUserStop()
            apply(WirelessSignal.StopRequested)
            teardown(current)
            if (mode != AutoConnectMode.OFF) {
                handler.post { if (attempt == null) autoConnectFromUi("切了自动连接手机的模式") }
            }
            return@post
        }
        // 切成「关闭」：之后的自动触发都不再开始。
        if (mode == AutoConnectMode.OFF) return@post
        // 改成「BLE 广播」或「车机客户端模式」：立刻按新模式来一次，不用等下次回到前台。
        if (attempt == null && !waitingForUi) autoConnectFromUi("切了自动连接手机的模式")
    }

    /**
     * 手机的经典蓝牙连上 / 断开了车机（任意线程，[BluetoothConnectionReceiver] 转来，只报蓝牙设备类是手机的）。
     * 只在「自动连接手机」开着、没开「只用数据线连接」时有用：连上是一次新的蓝牙连接，认识的手机就拨（[ReconnectTriggers]）；
     * 断开清掉「这次蓝牙连接里拨过」。
     */
    fun onPhoneBluetooth(connected: Boolean, address: String) = post {
        if (!BluetoothTrigger.listens(wirelessPrefs.connectOnBluetooth, wirelessPrefs.wiredOnly)) return@post
        if (connected) onPhoneBluetoothConnected(address) else onPhoneBluetoothDisconnected(address)
    }

    /** 界面那边就开始不了（例如权限被拒）。 */
    fun reportBlocked(notice: WirelessNotice) = post {
        if (attempt == null) block(notice)
    }

    /** 用户确认清除损坏的配对记录：把文件改名留存，然后重新开始。 */
    fun resetTrustStoreAndStart() = post {
        if (attempt != null) return@post
        try {
            FileTrustStore.setAside(trustDir, System.currentTimeMillis())?.let {
                Log.w(TAG, "损坏的配对记录已改名留存为 ${it.name}，之后手机要重新配对")
            }
        } catch (e: IOException) {
            block(WirelessNotice.TrustStoreUnavailable(e.message ?: e.javaClass.simpleName))
            return@post
        }
        cancelAutoRetry()
        begin(Kind.MANUAL)
    }

    /** 投屏视图换算好的触摸（主线程）。回控就绪前不发；发送在协议线程上做，异常就地接住。 */
    fun sendInput(input: HiSightInput) {
        val current = inputTarget ?: return
        if (!current.inputReady) return
        current.runner.submit {
            try {
                current.bridge.sendInput(input)
            } catch (e: IllegalStateException) {
                Log.d(TAG, "触摸状态对不上，清掉重来：${e.message}")
                mutableTouchResets.update { it + 1 }
                emptyList()
            } catch (e: IllegalArgumentException) {
                Log.w(TAG, "触摸不合法，丢弃：${e.message}")
                emptyList()
            }
        }
    }

    fun addHostListener(listener: HostListener) {
        hostListeners += listener
    }

    fun removeHostListener(listener: HostListener) {
        hostListeners -= listener
    }

    /** 前台服务起不来。自动进入的等待安静放弃，等界面回到前台再试。 */
    fun onServiceStartFailed(message: String) = post {
        wantsForeground = false
        // 两次等待之间、或自动进入的等待：都是自动回连这边的，安静放弃。
        val automatic = autoRetry != null || state.value.autoReconnect
        cancelAutoRetry()
        val current = attempt
        if (current == null) {
            if (automatic) setAutoHold(AutoHold.FOREGROUND_UNAVAILABLE) else block(WirelessNotice.StartFailed(message))
        } else if (current.kind == Kind.AUTO) {
            Log.w(TAG, "前台服务起不来（$message），放弃这次等待，界面回到前台时再试")
            current.stopReason = StopReason.SERVICE_GONE
            current.causes.onUserStop()
            apply(WirelessSignal.StopRequested)
            teardown(current)
        } else {
            current.causes.onFailure(message)
            apply(WirelessSignal.StopRequested)
            teardown(current)
        }
    }

    /** 前台服务不是自己要退出、却被销毁了：没有保活，停掉连接（自动回连等界面回到前台再试）。 */
    fun onServiceDestroyed() = post {
        if (!wantsForeground) return@post
        Log.w(TAG, "前台服务被系统结束，停止无线连接")
        wantsForeground = false
        cancelAutoRetry()
        val current = attempt ?: return@post
        apply(WirelessSignal.StopRequested)
        current.stopReason = StopReason.SERVICE_GONE
        current.causes.onUserStop()
        teardown(current)
    }

    // ---------------------------------------------------------------- 开始

    /**
     * 开一次连接。[kind] 是 [Kind.AUTO]（自动进入的等待）时开始不了只记日志、界面上一行说明（[AutoHold]），不报错。
     */
    private fun begin(
        kind: Kind,
        bluetoothTrigger: String? = null,
        reconnect: ReconnectTarget? = null,
        resumeWiredAfter: Boolean = false,
        dial: ReconnectTarget? = null,
    ) {
        if (attempt != null) return
        userStopped = false
        // 熄火不一定结束进程：之前暂停的车机 WiFi 扫描没恢复成的，每次开始无线连接时补一次。
        scanPause?.recover("开始无线连接")
        carHotspotAuto?.recover("开始无线连接")
        if (wirelessPrefs.wiredOnly) return blocked(kind, WirelessNotice.WiredOnly, AutoHold.WIRED_ONLY)
        if (wiredActive()) return blocked(kind, WirelessNotice.WiredActive, AutoHold.WIRED_ACTIVE)
        // 本地热点安卓 8.0 起才有，更早的车机用不了无线。不要求车机 WiFi 开着：开热点时单射频车机自己的 WiFi 本来就会断。
        if (!WirelessNetworkPlan.hotspotSupported(Build.VERSION.SDK_INT)) {
            return blocked(kind, WirelessNotice.HotspotUnsupported, AutoHold.HOTSPOT_UNSUPPORTED)
        }
        val identity = when (val loaded = IdentityLoader.load(app)) {
            is IdentityLoader.Result.Loaded -> loaded.assets
            IdentityLoader.Result.Missing -> return blocked(kind, WirelessNotice.IdentityMissing, AutoHold.IDENTITY_MISSING)
            is IdentityLoader.Result.Invalid ->
                return blocked(kind, WirelessNotice.IdentityInvalid(loaded.reason), AutoHold.IDENTITY_MISSING)
        }
        // 二维码、握手、认证里的车机身份都由它推出。**和设置页那一行显示的是同一个函数**，
        // 设置页看到的是哪个地址，这里就一定是哪个地址（手填的优先，没填才用系统读到的）。
        val bluetooth = DeviceInfo.bluetoothChoice(app, settings.manualBluetoothAddress)
        val address = bluetooth.address
            ?: return blocked(kind, WirelessNotice.BluetoothAddressMissing, AutoHold.BLUETOOTH_ADDRESS_MISSING)
        // 手填的像编出来的地址时，界面提醒一句。
        val addressMismatch = bluetooth.source == BluetoothSource.MANUAL && BluetoothAddressPolicy.isLocallyAdministered(address)
        if (addressMismatch) {
            Log.w(TAG, "读不到系统里的蓝牙地址，用的是手填的；它像是编出来的地址，不是车机真实地址时扫码后不会有反应")
        }
        val adapter = BluetoothStatus.adapter(app)
            ?: return blocked(kind, WirelessNotice.BluetoothUnsupported, AutoHold.BLUETOOTH_OFF)
        if (BluetoothStatus.state(adapter) != BluetoothStatus.State.ON) {
            return blocked(kind, WirelessNotice.BluetoothOff, AutoHold.BLUETOOTH_OFF)
        }
        val wifi = WifiStatus.read(app)
        val missing = WirelessPermissions.missing(Build.VERSION.SDK_INT) { granted(it) }
        if (missing.isNotEmpty()) {
            return blocked(kind, WirelessNotice.PermissionsDenied(missing, permanently = false), AutoHold.PERMISSIONS_MISSING)
        }
        val trustStore = try {
            FileTrustStore.open(trustDir)
        } catch (e: TrustStoreCorruptException) {
            return blocked(kind, WirelessNotice.TrustStoreCorrupt(e.message ?: ""), AutoHold.START_FAILED)
        } catch (e: IOException) {
            return blocked(kind, WirelessNotice.TrustStoreUnavailable(e.message ?: e.javaClass.simpleName), AutoHold.START_FAILED)
        }
        if (kind != Kind.MANUAL && trustStore.peerCount == 0) {
            return blocked(kind, WirelessNotice.StartFailed("没有配对过的手机"), AutoHold.NO_PAIRED_PHONE)
        }
        val fullScreen = settings.fullScreen
        val display = try {
            DisplayPlan.resolve(
                io.github.gcbond.openhc.connection.DisplayArea.screenFor(app, fullScreen),
                io.github.gcbond.openhc.connection.ResolutionChoice.Auto,
                settings.fps,
                settings.uiScalePercent,
            )
        } catch (e: IllegalArgumentException) {
            return blocked(kind, WirelessNotice.StartFailed("屏幕参数不对：${e.message}"), AutoHold.START_FAILED)
        }
        io.github.gcbond.openhc.connection.DisplayArea.activeFullScreen = fullScreen
        Log.i(TAG, "画布 ${display.width}x${display.height}（全屏${if (fullScreen) "开" else "关"}）")
        val clarity = ClarityPreferences(app).clarity
        val audio = AudioPreferences(app).toSettings()
        val mic = AudioPreferences(app).micSettings(MicPermission.granted(app))
        val beacon = if (kind == Kind.RECONNECT) null else beaconPlan(kind, adapter)
        if (kind == Kind.AUTO && beacon == null) {
            return blocked(kind, WirelessNotice.StartFailed("发不了 BLE 广播"), AutoHold.ADVERTISING_UNSUPPORTED)
        }
        val config = try {
            WirelessReceiverConfig(
                identity = identity,
                bluetoothAddress = address,
                display = display.withClarity(clarity),
                trustStore = trustStore,
                supportsUsb = true,
                touchInput = true,
                mediaKeyInput = MediaKeyPreferences(app).enabled,
                timeouts = WirelessNetworkPlan.timeouts(),
                audio = audio,
                mic = mic,
            )
        } catch (e: IllegalArgumentException) {
            return blocked(kind, WirelessNotice.StartFailed("配置不合法：${e.message}"), AutoHold.START_FAILED)
        }
        if (!requestForeground()) {
            return blocked(kind, WirelessNotice.StartFailed(FOREGROUND_FAILED), AutoHold.FOREGROUND_UNAVAILABLE)
        }

        val carHotspot = wirelessPrefs.carHotspotSettings()
        if (wirelessPrefs.carHotspot && carHotspot == null) {
            return blocked(kind, WirelessNotice.StartFailed(CAR_HOTSPOT_MISSING), AutoHold.START_FAILED)
        }
        cancelAutoRetry()
        val directGroup = carHotspot == null && wirelessPrefs.usesWifiDirect
        // 和其他「下次连接生效」的设置一样，开始时读定。
        val carHotspotAutoOpen = carHotspot != null && CarHotspotAutoPreferences(app).enabled
        val current = Attempt(
            ++attemptCounter, kind, config, adapter, identity.host, beacon, bluetoothTrigger, reconnect, resumeWiredAfter, directGroup,
            carHotspot, carHotspotAutoOpen, dial,
        )
        attempt = current
        // 点「开始」顺带拨的也记进拨号规则：自动拨号不再叠着拨这台手机。
        (reconnect ?: dial)?.let { triggers.commitDial(it.address, SystemClock.elapsedRealtime()) }
        inputTarget = current
        // 每次连接单独一个日志会话：从扫码/回连到收尾都落在 sessions/<时间>-wireless-<n>/ 里。
        current.logSessionId = LogRecorder.beginSession(
            "wireless",
            linkedMapOf(
                "attempt" to current.id.toString(),
                "link" to "无线",
                "kind" to kind.name,
                "display" to "${display.width}x${display.height}@${display.fps}",
                "gop" to display.gop.toString(),
                "clarity" to clarity.key,
                "audio" to (audio?.toString() ?: "关"),
                "network" to when {
                    carHotspot != null -> "车机自带热点"
                    directGroup -> "WiFi 直连组"
                    else -> "本地热点"
                },
            ),
        )
        Log.i(
            TAG,
            "第 ${current.id} 次无线连接（${when (kind) { Kind.AUTO -> "等已配对的手机回连"; Kind.RECONNECT -> "车机主动回连"; Kind.MANUAL -> "用户开始" }}）：" +
                "蓝牙地址 $address（来源 ${bluetooth.source}），deviceId ${config.deviceId.take(4)}…，" +
                "画布 ${display.width}x${display.height}@${display.fps} dpi ${display.dpi}（界面大小 ${settings.uiScalePercent}%），系统 ${Build.VERSION.SDK_INT}，$wifi，" +
                "已配对手机 ${trustStore.peerCount} 台，声音 ${audio ?: "关"}，手机加入的网络 ${when { carHotspot != null -> "车机自带热点（$carHotspot${if (carHotspotAutoOpen) "，自动打开" else ""}）"; directGroup -> "WiFi 直连组"; else -> "本地热点" }}，" +
                "广播 ${beacon?.let { "开（重新发布 ${it.republishMillis / 1000} 秒，GATT ${if (it.gatt) "开" else "关"}${if (it.declareRandomAddress) "，声明随机地址" else ""}）" } ?: "不发"}" +
                (dial?.let { "，同时车机拨手机（${MacText.mask(it.address)}）" } ?: ""),
        )
        Log.i(TAG, "第 ${current.id} 次无线连接的清晰度：${clarity.key}，声明码率 ${VideoClarity.describe(config.display.bitrate)}")
        setAutoHold(null)
        apply(
            WirelessSignal.AttemptStarted(
                current.id,
                addressMismatch,
                autoReconnect = kind == Kind.AUTO,
                direct = directGroup,
                // 二维码里用的地址要显示在界面上：手机就是拿它去连车机的，地址错了手机永远连不上，
                // 而车机这边只会一直停在「等扫码」、不报任何错。
                bluetoothAddress = address,
                bluetoothSource = bluetooth.source,
            ),
        )
        current.runner.start()
        watchTermination(current)
    }

    /**
     * 权限有没有给。必须走 [WirelessPermissionCheck]：`WRITE_SETTINGS` 是 appop 权限，
     * `checkSelfPermission` 对它恒返回 DENIED，只有 `Settings.System.canWrite` 才是真的。
     * 这里和 [WirelessStartFlow] 用同一套判断，否则界面放行、调度又拦下，点「授权」会原地打转。
     */
    private fun granted(permission: String) = WirelessPermissionCheck.granted(app, permission)

    /** 第 [id] 次连接用的「自动打开车机热点」：只关这次连接自己打开的。 */
    private fun hotspotSwitch(id: Int): CarHotspotSwitch? {
        val auto = carHotspotAuto ?: return null
        return object : CarHotspotSwitch {
            override fun open(): String? = auto.open(id).hotspotOpenFailure()
            override fun close() = auto.close(id)
        }
    }

    /** 开始不了：回到空闲，显示原因。 */
    private fun block(notice: WirelessNotice) {
        Log.w(TAG, "无线连接不能开始：$notice")
        apply(WirelessSignal.Blocked(notice))
        releaseForeground()
    }

    /** 开始不了：用户开始的显示原因；自动进入的只记日志、界面上一行说明。 */
    private fun blocked(kind: Kind, notice: WirelessNotice, hold: AutoHold) {
        if (kind == Kind.MANUAL) return block(notice)
        Log.i(TAG, "自动回连这次不进入等待：$hold（$notice）")
        setAutoHold(hold)
        releaseForeground()
    }

    /**
     * 这次连接发不发广播、怎么发：等扫码（用户点开始）和被动等手机回连（已不再自动进入）时发：没配对过、或者删了这辆车的
     * 手机靠广播弹「发现车机」，点连接、输入屏幕上的连接码就能连，不一定要扫码；配对过的手机也能靠它自己连上来。
     * 车机主动回连不发。还要有广播权限、车机支持；用户点开始时发不了只是少一条路，照样能扫码。不发返回 null。
     */
    private fun beaconPlan(kind: Kind, adapter: BluetoothAdapter): ReconnectBeacon.Options? {
        if (kind == Kind.RECONNECT) return null
        val missing = WirelessPermissions.advertise(Build.VERSION.SDK_INT).filterNot { granted(it) }
        if (missing.isNotEmpty()) {
            Log.i(TAG, "没有蓝牙广播权限，这次不发广播（${if (kind == Kind.AUTO) "不进入等待" else "只能扫码"}）")
            return null
        }
        val support = BleBeacon.support(adapter)
        if (support !is BleBeacon.Support.Available) {
            Log.w(TAG, "这台车机发不了 BLE 广播：$support，已配对的手机不能自动回连，只能扫码")
            return null
        }
        return ReconnectBeacon.Options(
            gatt = wirelessPrefs.gattServer,
            republishMillis = wirelessPrefs.republishSeconds * 1000L,
            declareRandomAddress = wirelessPrefs.declareRandomAddress,
        )
    }

    // ---------------------------------------------------------------- 自动连接手机

    /** 更新空闲时的一行说明（「自动连接手机」能不能起作用）；没有连接时退出前台。 */
    private fun refreshIdleStatus(why: String) {
        if (attempt != null) return
        lastWiredActive = wiredActive()
        var hold = ReconnectPolicy.hold(reconnectConditions())
        if (hold == AutoHold.READY && userStopped) hold = AutoHold.PAUSED_BY_USER
        if (hold != state.value.autoHold) Log.i(TAG, "自动连接手机（$why）：$hold")
        setAutoHold(hold)
        releaseForeground()
    }

    /**
     * 界面在前台时按「自动连接手机」的模式自动来一次：
     * - 车机客户端模式（[AutoConnectMode.CLIENT]）：拨最近连成功的那台（[dialFromUi]）；
     * - BLE 广播（[AutoConnectMode.BEACON]）：进入等待，发广播等已配对的手机自己连上来（[begin] 的 Kind.AUTO）；
     * - 关闭：什么都不做。
     */
    private fun autoConnectFromUi(why: String) {
        refreshIdleStatus(why)
        if (attempt != null || waitingForUi || wirelessPrefs.wiredOnly) return
        when (effectiveAutoConnectMode()) {
            AutoConnectMode.CLIENT -> dialFromUi(why)
            AutoConnectMode.BEACON -> waitForBeacon(why)
            AutoConnectMode.OFF, AutoConnectMode.AUTO -> Unit
        }
    }

    /**
     * BLE 广播模式：进入等待，发广播、开蓝牙监听，等已配对的手机自己连上来。用户点过停止就不再自动进（和拨手机一致），
     * 手机蓝牙重新连上车机时由 [onPhoneBluetooth] 那条路恢复。
     */
    private fun waitForBeacon(why: String) {
        if (userStopped) {
            Log.i(TAG, "点过停止，回到界面不自动进入等待（$why）")
            return
        }
        if (wirelessPrefs.knownPhones.isEmpty()) {
            Log.i(TAG, "还没有用无线连成功过的手机，不进入等待（$why）")
            return
        }
        if (wiredActive()) {
            Log.i(TAG, "有线连接在进行，不进入等待（$why）")
            return
        }
        Log.i(TAG, "按 BLE 广播模式进入等待（$why）")
        begin(Kind.AUTO)
    }

    /**
     * 真正要走的自动连接模式：设置里选了「自动」时按车机能不能发 BLE 广播分流（支持就发广播，不支持就走车机客户端模式）。
     */
    private fun effectiveAutoConnectMode(): AutoConnectMode {
        val mode = wirelessPrefs.autoConnectMode
        if (mode != AutoConnectMode.AUTO) return mode
        val adapter = BluetoothStatus.adapter(app)
        val supported = adapter != null && BleBeacon.support(adapter) is BleBeacon.Support.Available
        val resolved = AutoConnectMode.resolve(mode, supported)
        if (resolved == AutoConnectMode.CLIENT) {
            Log.i(TAG, "自动连接手机选的是「自动」：这台车机发不了 BLE 广播，改走车机客户端模式")
        }
        return resolved
    }

    /**
     * 车机客户端模式：拨最近连成功的那台。应用启动、回到前台就拨（这是「自动连接手机」的主触发点，不看手机蓝牙连没连着车机：
     * 车机拨号本身就会建蓝牙链路，手机不在旁边就只是连不上）。手机蓝牙查得到没连着、而且有线正在用时让给有线。
     */
    private fun dialFromUi(why: String) {
        refreshIdleStatus(why)
        if (attempt != null || waitingForUi || !wirelessPrefs.connectOnBluetooth || wirelessPrefs.wiredOnly) return
        if (userStopped) {
            Log.i(TAG, "点过停止，回到界面不自动拨；手机蓝牙重新连上车机时再拨（$why）")
            return
        }
        val last = wirelessPrefs.lastPhone ?: return
        val connected = BluetoothStatus.adapter(app)?.let { phoneConnected(it, last) }
        if (connected == null && wiredActive()) {
            Log.i(TAG, "查不到手机蓝牙连没连着、有线在进行：不拨（$why）")
            return
        }
        if (connected == false) {
            // 手机蓝牙没连着车机也照拨：车主刚上车时手机可能还没连上蓝牙，先拨就能抢在前面连好。
            Log.i(TAG, "最近那台手机的蓝牙没连着车机，仍按设置去拨（$why）")
        }
        when (val decision = triggers.onUiShown(last, wirelessPrefs.knownPhones, SystemClock.elapsedRealtime())) {
            is ReconnectTriggers.Decision.Dial ->
                beginReconnect(decision.address, "$why（手机蓝牙${if (connected == true) "连着" else "连没连着查不到"}）", preemptWired = connected == true)
            is ReconnectTriggers.Decision.Skip -> Log.i(TAG, "不自动拨（$why）：${decision.reason}")
        }
    }

    private fun onPhoneBluetoothConnected(address: String) {
        Log.i(TAG, "手机蓝牙连上了车机（${MacText.mask(address)}）")
        // 车机客户端模式（默认）：车机主动拨这台手机。BLE 广播模式：不发拨号，等手机按广播自己连上来。
        if (effectiveAutoConnectMode() == AutoConnectMode.BEACON) {
            Log.i(TAG, "BLE 广播模式：不拨号，等手机按广播自己连上来")
            if (attempt == null && !waitingForUi) waitForBeacon("手机蓝牙连上了")
            return
        }
        when (val decision = triggers.onBluetoothConnected(address, wirelessPrefs.knownPhones, SystemClock.elapsedRealtime())) {
            is ReconnectTriggers.Decision.Dial -> beginReconnect(decision.address, "手机蓝牙连上了", preemptWired = true)
            is ReconnectTriggers.Decision.Skip -> Log.i(TAG, "手机蓝牙连上了，不拨：${decision.reason}")
        }
    }

    private fun onPhoneBluetoothDisconnected(address: String) {
        triggers.onBluetoothDisconnected(address)
        // 认识的手机蓝牙断开：点过的停止只管到这次蓝牙连接为止。
        if (userStopped && wirelessPrefs.knownPhones.any { it.equals(address, ignoreCase = true) }) {
            userStopped = false
            refreshIdleStatus("手机蓝牙断开了")
        }
    }

    /**
     * 车机主动回连（任意线程）：马上拨蓝牙地址为 [address] 的手机，不看「自动连接手机」开关和记录。给调试入口用；
     * 真的拨出去了同样计入冷却和这次蓝牙连接（[ReconnectTriggers.commitDial]，在 [begin] 里记）。
     */
    fun reconnectPhone(address: String, why: String) = post {
        beginReconnect(address, why, preemptWired = true)
    }

    /**
     * 拨 [address]：先判前置条件（不满足只在界面上一行说明，不弹界面），有线在等插线时按 [preemptWired] 请它让出，
     * 界面不在前台先带到前台、等 [SURFACE_WAIT_MS] 后确认界面真出来了再拨（出不来就不拨：开不了热点，拨了也白拨、手机还会记一次失败）。
     * [resumeWiredAfter]：有线是为这次让出来的，这次没拨成、或连接结束后让有线回到等插线。
     * 真的开始拨了才记进拨号规则（[begin] 里 [ReconnectTriggers.commitDial]），没拨成不占名额。
     */
    private fun beginReconnect(address: String, why: String, preemptWired: Boolean, resumeWiredAfter: Boolean = false) {
        fun giveUp() {
            if (resumeWiredAfter) {
                Log.i(TAG, "这次没拨成，让有线回到等插线")
                resumeWiredWaiting()
            }
        }
        if (attempt != null || waitingForUi) {
            Log.i(TAG, "已经有连接在进行或在等界面，不拨手机（$why）")
            return
        }
        val hold = ReconnectPolicy.hold(reconnectConditions(forDial = true)).takeUnless { it == AutoHold.READY }
        if (hold != null) {
            Log.i(TAG, "不拨手机（$why）：$hold")
            setAutoHold(hold)
            return giveUp()
        }
        if (wiredActive()) {
            if (preemptWired && wiredWaitingForPhone()) {
                Log.i(TAG, "有线在等插线：请它先停下，改为车机主动拨手机（$why）")
                pendingAfterWired = PendingReconnect(address, why)
                stopWiredWaiting()
            } else {
                Log.i(TAG, "有线连接在进行，不拨手机（$why）")
                setAutoHold(AutoHold.WIRED_ACTIVE)
            }
            return
        }
        if (phoneOnCable()) {
            Log.i(TAG, "手机插着数据线，有线优先，不拨手机（$why）")
            return giveUp()
        }
        val adapter = BluetoothStatus.adapter(app)
        val name = adapter?.let { phoneName(it, address) }
        if (name == null) {
            Log.i(TAG, "${if (adapter == null) "车机没有蓝牙" else "读不到这台手机的蓝牙名"}，不拨（$why）")
            return giveUp()
        }
        cancelAutoRetry()
        val target = ReconnectTarget(address, name)
        if (!surfaceUi(why)) {
            Log.i(TAG, "车机主动拨手机（${MacText.mask(address)}）：$why")
            begin(Kind.RECONNECT, reconnect = target, resumeWiredAfter = resumeWiredAfter)
            if (attempt == null) giveUp()
            return
        }
        Log.i(TAG, "车机主动拨手机（${MacText.mask(address)}）：$why；界面带到前台 $SURFACE_WAIT_MS 毫秒后再拨")
        waitingForUi = true
        handler.postDelayed({
            waitingForUi = false
            when {
                attempt != null -> Log.i(TAG, "等界面时已经有连接在进行，不拨了")
                !uiVisible() -> {
                    Log.i(TAG, "界面没能打开（多半缺悬浮窗权限或被系统拦了），这次不拨：开不了热点")
                    setAutoHold(AutoHold.UI_NOT_SHOWN)
                    giveUp()
                }
                else -> {
                    begin(Kind.RECONNECT, reconnect = target, resumeWiredAfter = resumeWiredAfter)
                    if (attempt == null) giveUp()
                }
            }
            syncHotspotStandby()
        }, SURFACE_WAIT_MS)
    }

    private fun uiVisible(): Boolean = (app as? OpenHcApp)?.uiVisibility?.visible != false

    /**
     * 车机主动回连前把界面带到前台；界面已经在前台返回 false，否则发出打开请求后返回 true。
     *
     * 一是车主要看到投屏；二是安卓 10 起定位权限是「使用期间允许」，只有界面在前台才算数（前台服务不算），
     * 界面不在前台时系统不让开热点（2026-11-22 实车：手机蓝牙连上触发、界面在后台，认证通过后开热点被拒
     * 「does not have Coarse/Fine Location permission」）。安卓 10 起后台打开界面要悬浮窗权限，没有时请求不报错、界面不出来。
     */
    private fun surfaceUi(why: String): Boolean {
        if (uiVisible()) return false
        Log.i(
            TAG,
            "车机主动回连：界面不在前台，先带到前台（$why）" + if (overlayGranted()) "" else "；没有悬浮窗权限，多半被系统拦下",
        )
        try {
            app.startActivity(BootStart.surfaceIntent(app))
        } catch (e: RuntimeException) {
            Log.w(TAG, "带不到前台：${e.javaClass.simpleName}：${e.message}")
        }
        return true
    }

    private fun overlayGranted(): Boolean = !BootStartPolicy.overlayRequired(Build.VERSION.SDK_INT) || BootStart.canDrawOverlays(app)

    /** 车机蓝牙记下的这台手机的名字（请手机开认证子通道时当业务标签；实车只验证过和手机蓝牙名一致的情况）。 */
    @SuppressLint("MissingPermission")
    private fun phoneName(adapter: BluetoothAdapter, address: String): String? = try {
        adapter.getRemoteDevice(address).name?.takeIf { it.isNotBlank() }
    } catch (e: IllegalArgumentException) {
        null
    } catch (e: SecurityException) {
        null
    }

    /**
     * 这台手机的经典蓝牙现在连没连着车机。用的是系统的隐藏接口（BluetoothDevice.isConnected），拿不到时返回 null（不知道）。
     */
    private fun phoneConnected(adapter: BluetoothAdapter, address: String): Boolean? = try {
        val device = adapter.getRemoteDevice(address)
        (android.bluetooth.BluetoothDevice::class.java.getMethod("isConnected").invoke(device) as? Boolean).also {
            Log.i(TAG, "手机蓝牙连着车机：$it（${MacText.mask(address)}）")
        }
    } catch (e: ReflectiveOperationException) {
        Log.i(TAG, "查不到手机蓝牙连没连着（${e.javaClass.simpleName}）")
        null
    } catch (e: RuntimeException) {
        Log.i(TAG, "查不到手机蓝牙连没连着（${e.javaClass.simpleName}）")
        null
    }

    /** 清单里「手机蓝牙连上」的入口：开关开着、没开只用数据线连接时启用。 */
    private fun syncBluetoothReceiver() {
        BluetoothConnectionReceiver.sync(app, BluetoothTrigger.listens(wirelessPrefs.connectOnBluetooth, wirelessPrefs.wiredOnly))
    }

    /**
     * 判断「自动连接手机」时的条件快照。[forDial]：马上要拨（触发规则已经定了拨谁），不再看开关、记录和悬浮窗（悬浮窗另看界面出没出来），
     * 有线在进行另外处理。
     */
    private fun reconnectConditions(forDial: Boolean = false): ReconnectPolicy.Conditions {
        val adapter = BluetoothStatus.adapter(app)
        val sdk = Build.VERSION.SDK_INT
        val address = DeviceInfo.bluetoothChoice(app, settings.manualBluetoothAddress).address
        return ReconnectPolicy.Conditions(
            enabled = forDial || wirelessPrefs.connectOnBluetooth,
            wiredOnly = wirelessPrefs.wiredOnly,
            wiredActive = !forDial && wiredActive(),
            hotspotSupported = WirelessNetworkPlan.hotspotSupported(sdk),
            identityLoaded = IdentityLoader.load(app) is IdentityLoader.Result.Loaded,
            bluetoothAddressKnown = address != null,
            bluetoothOn = BluetoothStatus.state(adapter) == BluetoothStatus.State.ON,
            permissionsGranted = WirelessPermissions.missing(sdk) { granted(it) }.isEmpty(),
            knownPhones = if (forDial) 1 else wirelessPrefs.knownPhones.size,
            overlayGranted = forDial || overlayGranted(),
        )
    }

    private fun cancelAutoRetry() {
        val retry = autoRetry ?: return
        handler.removeCallbacks(retry)
        autoRetry = null
        autoRetryPending = false
    }

    private fun setAutoHold(hold: AutoHold?) {
        apply(WirelessSignal.AutoHoldChanged(hold))
    }

    /** 这次连接还在等手机经蓝牙连上（没在收尾）。 */
    private fun isWaiting(current: Attempt): Boolean = !current.phoneSeen && !current.tearingDown

    /** 让出还在等手机的无线连接：默认只让自动进入的等回连，[anyKind] 时扫码等待、车机在拨也让；让了返回 true。 */
    private fun yieldWaiting(why: String, anyKind: Boolean = false): Boolean {
        val current = attempt ?: return false
        if (!anyKind && current.kind != Kind.AUTO) return false
        if (!isWaiting(current)) return false
        Log.i(TAG, "$why，停止第 ${current.id} 次无线连接（${current.kind}，手机还没连上），让给有线")
        current.stopReason = StopReason.YIELD
        current.causes.onUserStop()
        apply(WirelessSignal.StopRequested)
        teardown(current)
        return true
    }

    /** 下一个广播序列号。 */
    private fun nextBeaconSequence(): Int {
        beaconSequence = BleAdvertisement.nextSequence(beaconSequence)
        return beaconSequence
    }

    // ---------------------------------------------------------------- 一次连接

    /** 这次连接是怎么开始的。 */
    private enum class Kind {
        /** 用户点了开始（或清除配对记录后重新开始）。 */
        MANUAL,

        /** 自动进入的「等已配对的手机回连」。 */
        AUTO,

        /** 车机主动回连：车机去拨已配对的手机（手机蓝牙连上车机时、或调试入口），不发广播、不出二维码。 */
        RECONNECT,
    }

    /** 车机主动回连要拨的手机：蓝牙地址和设备名（请手机开认证子通道时的业务标签）。 */
    private class ReconnectTarget(val address: String, val name: String)

    /** 有线在等插线时来了要拨的手机：等有线停好后再拨。 */
    private class PendingReconnect(val address: String, val why: String)

    /** 本机为什么停掉这次连接（会话自己结束的为 null）。决定之后自动回连多久再来。 */
    private enum class StopReason {
        USER,

        /** 让给有线。 */
        YIELD,

        /** 按新设置重开等待。 */
        RESTART,

        /** 关掉了自动回连。 */
        AUTO_OFF,

        /** 前台服务起不来或被系统结束：等界面回到前台再试。 */
        SERVICE_GONE,

        /** 音视频长时间没有数据，看门狗主动重连。 */
        STALL,
    }

    private inner class Attempt(
        val id: Int,
        val kind: Kind,
        config: WirelessReceiverConfig,
        adapter: BluetoothAdapter,
        host: HostIdentity,
        beaconOptions: ReconnectBeacon.Options?,
        /** 这次等待是这台手机的经典蓝牙连上才开始的（地址），其他为 null。 */
        val bluetoothTrigger: String?,
        /** 车机主动回连的目标（[Kind.RECONNECT]），其他为 null。 */
        reconnect: ReconnectTarget?,
        /** 有线是为这次让出来的：结束后让有线回到等插线。 */
        val resumeWiredAfter: Boolean = false,
        /** 这次不开本地热点，改建 WiFi 直连组（设置里「无线方式」选了直连）。 */
        val directGroup: Boolean = false,
        /** 这次不开本地热点，用车主已经打开的车机自带热点（设置里「无线方式」选了车机自带热点）。 */
        val carHotspot: CarHotspotSettings? = null,
        /** 车机自带热点没开着时经车机本机 ADB 自动打开、结束时关掉（设置里「自动打开车机热点」）。 */
        val carHotspotAutoOpen: Boolean = false,
        /** 扫码等待时同时由车机去拨的手机（[Kind.MANUAL] 点「开始」时），其他为 null。 */
        val dial: ReconnectTarget? = null,
    ) {
        /** 投屏开始过。 */
        var projected = false

        /** 这次连的手机的蓝牙地址：主动回连时是拨的那台，扫码时手机经蓝牙连上来才知道；投屏开始后记进「连成功过的手机」。 */
        var phoneAddress: String? = reconnect?.address

        val sink = ForwardingSink()

        /** 投影期间的 WiFi 锁、扫描控制和 p2p 链路读数。 */
        val linkGuard = LinkGuard(app)

        /** 这次连接对应的日志会话 id；[LogRecorder.beginSession] 失败时为 null。 */
        var logSessionId: String? = null
        val startedAt = SystemClock.elapsedRealtime()

        /** 车机媒体键的去处（[MediaKeys]）：按键在主线程上转进来，投到协议线程上经桥接发给手机。 */
        val keys = MediaKeys.Target("无线 #$id") { key ->
            if (!tearingDown) runner.submit { MediaKeys.sendNow("无线 #$id", key, bridge::sendInput) }
        }
        val mediaKeysDeclared = config.mediaKeyInput

        /**
         * 声音出口：音频回调在协议线程上，收尾时在执行器停下之后关。日志里的连接编号加上偏移，和有线的区分开。
         * 车机这边的焦点变化投到协议线程上经桥接发给手机。
         */
        val audio: AudioOutput = AudioOutput(
            app, AUDIO_ID_BASE + id,
            wireless = true,
            mediaFocusChanged = { held -> MediaKeys.mediaFocus(keys, held) },
        ) { change -> runner.submit { bridge.sendAudioFocus(change) } }
        /**
         * 车机麦克风入口：之前无线路径只把 [audio] 传下去、没传麦克风，手机开了麦克风会话车机却没人采集
         * （日志里只有 MicSessionEstablished，没有任何 OpenHC-Mic 记录），微信语音只能靠手机自己的麦克风，
         * 车机扬声器的声音被手机麦克风收进去再送回来，就成了回音。有线一直有传，无线漏了。
         */
        val mic: MicInput = MicInput(app, AUDIO_ID_BASE + id)
        val session: WirelessReceiverSession = WirelessReceiverSession(config, sink, audio, mic)
        init {
            // 认证通过才记住通道号：连上不等于通道对（rk3399 实测通道 26 能连上但手机 1 秒就关）。
            // 记住的是真正跑通握手的那一个，下次回连直接按它连。
            session.onControlChannelWorked = { address, channel ->
                wirelessPrefs.rememberChannel(address, channel)
            }
        }
        private val results = RunnerResults()
        val executor = WirelessPlatformExecutor(
            openRfcomm = { name, uuid, events -> RfcommServer(adapter, name, uuid, events, "OpenHC-Rfcomm-$id") },
            dialRfcomm = { address, uuid, channel, secure, events ->
                val byChannel = channel.takeUnless { DebugOverrides.forceRfcommSdp }
                if (channel != null && byChannel == null) Log.i(TAG, "[$id] 调试开关：认证子通道改按 SDP 查")
                RfcommClient(adapter, address, uuid, events, "OpenHC-Wireless-$id-dial", byChannel, secure)
            },
            // 会话在手机认证通过后才要热点；无线开着时热点已经先开好留着，这里直接接手。之前排的「恢复车机 WiFi」作废。
            startHotspot = { events ->
                val car = carHotspot
                if (car != null) {
                    // 车机自带热点是车主开的：不开本地热点，也不排「恢复车机 WiFi」。
                    CarHotspot(app, car, events, if (carHotspotAutoOpen) hotspotSwitch(id) else null) {
                        Log.i(TAG, "[$id] 车机热点：$it")
                    }
                } else {
                    // 收尾已经开始（停止之前排着的认证通过才走到这里）：别把收尾马上要排的复查取消掉。
                    if (!tearingDown) wifiRestore.onHotspotRequested()
                    LocalHotspotOwner.get(app).also { it.preferFiveGhz(wirelessPrefs.localHotspotFiveGhz) }
                        .create(events) { Log.i(TAG, "[$id] 热点：$it") }
                }
            },
            // 直连：不开热点、不动车机自己的 WiFi，所以也不排「恢复车机 WiFi」。
            // 直连：不开热点、不动车机自己的 WiFi，所以也不排「恢复车机 WiFi」。
            directFactory = { events -> WifiDirectGroupOwner(app, events) { Log.i(TAG, "[$id] 直连：$it") } },
            useDirect = directGroup,
            results = results,
            onEvent = { event -> onWirelessEvent(this, event) },
            log = { Log.i(TAG, "[$id] $it") },
        )
        val bridge: WirelessRunnerBridge = WirelessRunnerBridge(
            session,
            reconnect?.let { target ->
                // 有记住的通道号就直连：跳过 SDP，避开同 UUID 的鸿蒙 Nearby 记录。
                val known = wirelessPrefs.channel(target.address).takeIf { it > 0 }
                val start: (Long) -> List<io.github.gcbond.openhc.core.session.WirelessOutput> =
                    { now -> session.startReconnect(target.address, target.name, now, known) }
                start
            }
                ?: dial?.let { target ->
                    val known = wirelessPrefs.channel(target.address).takeIf { it > 0 }
                    val start: (Long) -> List<io.github.gcbond.openhc.core.session.WirelessOutput> =
                        { now -> session.startWithDial(target.address, target.name, now, known) }
                    start
                }
                ?: session::start,
        ) { output -> executor.execute(output) }
        val runner: SocketRunner = SocketRunner(
            bridge,
            { event -> onProtocolEvent(this, event) },
            SocketRunner.Options(threadName = "OpenHC-Wireless-$id", log = { Log.i(TAG, "[$id] 执行器：$it") }),
        )
        val causes = WirelessEndTracker()
        var touchNegotiated = false
        var keyNegotiated = false
        @Volatile
        var tearingDown = false
        var finished = false

        /** 音视频无数据看门狗；投屏开始后启动，收尾时停。 */
        @Volatile private var watchdogRunning = false
        private var watchdogThread: Thread? = null

        /** 这是第几次看门狗重连；每次 Attempt 最多自动重连一次。 */
        @Volatile private var stallRecoveryDone = false
        private var lastLinkStatsAt = 0L
        private var lastRxBytes = -1L
        private var lastRxErrors = -1L
        private var lastRxDropped = -1L
        private var lastScanEvents = -1L

        fun startStallWatchdog() {
            if (watchdogRunning) return
            watchdogRunning = true
            watchdogThread = Thread({
                var stalledSince = 0L
                while (watchdogRunning && !tearingDown && !finished) {
                    try {
                        Thread.sleep(1_000L)
                    } catch (e: InterruptedException) {
                        Thread.currentThread().interrupt()
                        break
                    }
                    if (!projected) {
                        stalledSince = 0L
                        continue
                    }
                    val now = SystemClock.elapsedRealtime()
                    val audioAt = audio.lastAudioDataAt()
                    // ForwardingSink 的回调在协议线程；这里是 volatile 读。
                    val videoAt = sink.lastAccessAt
                    if (audioAt <= 0L || videoAt <= 0L) {
                        stalledSince = 0L
                        continue
                    }
                    LogRecorder.stats("audio_age_ms", now - audioAt)
                    LogRecorder.stats("video_age_ms", now - videoAt)
                    if (now - lastLinkStatsAt >= 5_000L) {
                        lastLinkStatsAt = now
                        sampleLinkStats()
                    }
                    val lastData = maxOf(audioAt, videoAt)
                    if (now - lastData >= 3_000L) {
                        if (stalledSince == 0L) {
                            stalledSince = now
                            Log.w(TAG, "无线 #$id 音视频 ${now - lastData}ms 没有新数据（音频 ${now - audioAt}ms，视频 ${now - videoAt}ms）")
                            logStallLink()
                        }
                        if (!stallRecoveryDone && now - stalledSince >= 8_000L) {
                            stallRecoveryDone = true
                            LogRecorder.stats("stall_event", 1)
                            Log.w(TAG, "无线 #$id 音视频持续无数据，触发自动重连")
                            post { recoverFromStall(this) }
                            break
                        }
                    } else {
                        stalledSince = 0L
                    }
                }
            }, "OpenHC-StallWatch-${id}").apply {
                isDaemon = true
                start()
            }
        }

        private fun sampleLinkStats() {
            val snap = linkGuard.snapshot()
            snap.rssiDbm?.let { LogRecorder.stats("wifi_rssi_dbm", it.toLong()) }
            snap.linkQuality?.let { LogRecorder.stats("wifi_link_quality", it.toLong()) }
            snap.noiseDbm?.let { LogRecorder.stats("wifi_noise_dbm", it.toLong()) }
            LogRecorder.stats("wifi_scan_always_enabled", snap.scanAlways.toLong())
            snap.rxBytes?.let {
                if (lastRxBytes >= 0 && it >= lastRxBytes) LogRecorder.stats("wifi_rx_bytes_delta", it - lastRxBytes)
                lastRxBytes = it
            }
            snap.rxErrors?.let {
                if (lastRxErrors >= 0 && it >= lastRxErrors) LogRecorder.stats("wifi_rx_errors_delta", it - lastRxErrors)
                lastRxErrors = it
            }
            snap.rxDropped?.let {
                if (lastRxDropped >= 0 && it >= lastRxDropped) LogRecorder.stats("wifi_rx_dropped_delta", it - lastRxDropped)
                lastRxDropped = it
            }
            if (lastScanEvents >= 0 && snap.scanEvents >= lastScanEvents) {
                LogRecorder.stats("wifi_scan_events_delta", snap.scanEvents - lastScanEvents)
            }
            lastScanEvents = snap.scanEvents
        }

        private fun logStallLink() {
            val snap = linkGuard.snapshot()
            Log.w(TAG, "无线 #$id 停流链路: iface=${snap.interfaceName ?: "无"} rssi=${snap.rssiDbm ?: "不可读"}dBm " +
                "quality=${snap.linkQuality ?: "?"} noise=${snap.noiseDbm ?: "?"}dBm " +
                "scanAlways=${snap.scanAlways} scans=${snap.scanEvents} lastScan=${snap.lastScanAgeMs ?: "无"}ms " +
                "rxDrop=${snap.rxDropped ?: "?"} rxErr=${snap.rxErrors ?: "?"}")
        }

        fun stopStallWatchdog() {
            watchdogRunning = false
            watchdogThread?.interrupt()
            watchdogThread = null
        }

        /** 手机经蓝牙连上过。 */
        var phoneSeen = false
        var stopReason: StopReason? = null

        /** BLE 广播和 GATT 服务端；这次不发广播为 null。只在调度线程上用。 */
        val beacon: ReconnectBeacon? = beaconOptions?.let { options ->
            ReconnectBeacon(
                context = app,
                adapter = adapter,
                host = host,
                options = options,
                sequence = { nextBeaconSequence() },
                handler = handler,
                onStatus = { status -> onBeaconStatus(this, status) },
                log = { Log.i(TAG, "[$id] 广播：$it") },
            )
        }

        /**
         * 协议线程建、调度线程收尾时关，两边都在 [decoderLock] 里改。收尾在关执行器之前就置了 [tearingDown]：
         * 执行器关闭超时、强行放弃时协议线程可能还在建解码器，靠这把锁保证建了的一定被收尾关掉，收尾之后不再建。
         */
        @Volatile
        var videoDecoder: VideoDecoder? = null
        val decoderLock = Any()

        @Volatile
        var inputReady = false

        init {
            results.runner = runner
            results.bridge = bridge
            bridge.attach(runner)
            // 车机麦克风采到的声音经协议线程送给手机。之前无线路径漏了这一步（只在有线 ConnectionController 里接过），
            // 结果是手机开了麦克风会话、车机也采了音，却一个字节都没送出去：手机等不到车机麦克风的声音，
            // 就退回用手机自己的麦克风，车机扬声器放出来的声音又被手机麦克风收进去送回来，成了回音。
            mic.attach { bytes, done ->
                runner.submit { now ->
                    done()
                    bridge.sendMicAudio(bytes, 0, bytes.size, now)
                }
            }
        }
    }

    /** 视频回调的转接：解码器要等协商出参数才建，建好前到的帧丢掉（第一帧总在 PLAY 之后）。 */
    private class ForwardingSink : AccessUnitSink {
        @Volatile
        var target: AccessUnitSink? = null

        /** 最近收到一个视频访问单元的 uptime；看门狗用它判断视频是否停流。 */
        @Volatile
        var lastAccessAt = 0L

        /** 最近 5 秒实际收到的视频载荷字节数，用来核对手机真实码率是否按 4Mbps 编码。 */
        @Volatile private var rateBytes = 0L
        @Volatile private var rateAt = 0L

        override fun onAccessUnit(unit: AccessUnit) {
            val now = SystemClock.elapsedRealtime()
            lastAccessAt = now
            if (rateAt == 0L) rateAt = now
            rateBytes += unit.length
            if (now - rateAt >= 5_000L) {
                val kbps = (rateBytes * 8 / (now - rateAt)).toInt()
                LogRecorder.stats("video_kbps", kbps.toLong())
                Log.i(TAG, "视频实际载荷码率约 $kbps kbps（最近 ${now - rateAt}ms）")
                rateBytes = 0L
                rateAt = now
            }
            target?.onAccessUnit(unit)
        }
    }

    /** 会话事件（TCP 段与认证），在协议线程上。 */
    private fun onProtocolEvent(current: Attempt, event: SessionEvent) {
        if (event is SessionEvent.Diagnostic) Log.d(TAG, "[${current.id}] $event") else Log.i(TAG, "[${current.id}] $event")
        // 在协议线程上同步建好解码器：之后的帧也在这个线程上送，保证第一帧到时解码器已经接上。
        if (event is SessionEvent.VideoNegotiated) prepareDecoder(current, event.video)
        post { onSessionEvent(current, event) }
    }

    /** 无线事件，在协议线程上（经执行器转来）。 */
    private fun onWirelessEvent(current: Attempt, event: WirelessEvent) {
        Log.i(TAG, "[${current.id}] $event")
        // 结束原因按发生的先后记，不等调度线程排到。
        if (event is WirelessEvent.Ended) current.causes.onSessionEnded(event.reason)
        post {
            if (current !== attempt || current.finished) return@post
            when (event) {
                // 蓝牙控制监听开好了，手机连上来有地方接：这时才挂 GATT、发广播。
                is WirelessEvent.PairingReady -> current.beacon?.onListenerReady()
                is WirelessEvent.PhoneBluetoothConnected -> {
                    current.phoneSeen = true
                    current.phoneAddress = event.address
                    current.beacon?.stop("手机经蓝牙连上了")
                }
                is WirelessEvent.RememberedChannelStale -> {
                    // 手机端 App 重启过、通道号变了：忘掉，等这次按 SDP 连上后重新记。
                    Log.i(TAG, "[${current.id}] 记住的通道 ${event.channel} 已失效（${MacText.mask(event.address)}），忘掉它")
                    wirelessPrefs.forgetChannel(event.address)
                }
                is WirelessEvent.Ended -> current.beacon?.stop("连接结束")
                else -> Unit
            }
            apply(WirelessSignal.Wireless(event))
            if (event is WirelessEvent.Ended) {
                if (current.tearingDown) maybeFinish(current) else teardown(current)
            }
        }
    }

    /** 广播的情况（调度线程上，ReconnectBeacon 回调）。 */
    private fun onBeaconStatus(current: Attempt, status: BeaconStatus) {
        if (current !== attempt || current.finished) return
        if (status is BeaconStatus.Failed) Log.w(TAG, "[${current.id}] 广播发不了：${status.reason}，已配对的手机不能自动回连，只能扫码")
        apply(WirelessSignal.Beacon(status))
    }

    private fun onSessionEvent(current: Attempt, event: SessionEvent) {
        if (current !== attempt || current.finished) return
        apply(WirelessSignal.Session(event))
        when (event) {
            // 投屏开始了才算连成功：记下这台手机，之后「自动连接手机」就会拨它。
            is SessionEvent.VideoStarted -> {
                current.projected = true
                current.startStallWatchdog()
                current.linkGuard.start()
                // 直连投屏期间车机 WiFi 没连网络、系统会定时扫描；用车机自带热点时，有的车机自己的 WiFi 还开着、没连网络，
                // 也会一边开热点一边搜（多数车机开热点时 WiFi 是关的，就不用管）。设置打开时暂停（见 [ScanPause]）。
                val searchingBesideHotspot = current.carHotspot != null && WifiStatus.clientSearching(app)
                if (current.carHotspot != null) {
                    Log.i(TAG, "[${current.id}] 投屏开始：车机自己的 WiFi${if (searchingBesideHotspot) "开着、没连网络（会一直搜）" else "没在搜"}")
                }
                if (current.directGroup || searchingBesideHotspot) scanPause?.sessionStarted(current.id)
                current.phoneAddress?.let { address ->
                    if (wirelessPrefs.rememberPhone(address)) Log.i(TAG, "记下连成功的手机（${MacText.mask(address)}），之后会自动连它")
                }
            }
            is SessionEvent.VideoNegotiated -> {
                current.touchNegotiated = event.video.touchInput
                current.keyNegotiated = event.video.keyInput
                MediaKeys.negotiated(current.keys, current.mediaKeysDeclared, event.video.keyInput)
            }
            // PLAY 只在回控连上后才发：手机接受了 PLAY，回控就绪。
            SessionEvent.PlayAccepted -> {
                current.inputReady = current.touchNegotiated && !current.tearingDown
                if (current.keyNegotiated && !current.tearingDown) MediaKeys.ready(app, current.keys)
            }
            is SessionEvent.DeviceSessionReady -> CarHome.onDeviceSessionReady()
            SessionEvent.ProjectionPaused -> CarHome.onProjectionPaused("无线 #${current.id}")
            else -> Unit
        }
    }

    private fun prepareDecoder(current: Attempt, video: VideoParameters) {
        val decoder = synchronized(current.decoderLock) {
            if (current.tearingDown) return
            current.videoDecoder ?: VideoDecoder(DecoderListener(current.id)).also {
                current.videoDecoder = it
                current.sink.target = it
                mutableDecoder.value = it
            }
        }
        // 有视频流了：让音频改用薄缓冲。视频解码到上屏只要 13ms，音频厚缓冲却要 1000ms，
        // 差一秒就是音画不同步（实测安卓 9 车机播视频时很明显）。
        current.audio.onVideoActive(true)
        decoder.prepare(video.width, video.height, video.fps)
    }

    private inner class DecoderListener(private val attemptId: Int) : VideoDecoder.Listener {
        override fun onVideoSizeChanged(width: Int, height: Int) {
            post { if (attempt?.id == attemptId) apply(WirelessSignal.VideoSize(width, height)) }
        }

        override fun onDecoderUnavailable(detail: String) {
            post { if (attempt?.id == attemptId) apply(WirelessSignal.DecoderProblem(detail)) }
        }
    }

    /** 执行器意外退出（不会有 Ended 事件）时也要能收尾：另开一个线程等它结束。 */
    private fun watchTermination(current: Attempt) {
        thread(name = "OpenHC-WirelessWatch-${current.id}", isDaemon = true) {
            try {
                while (!current.runner.awaitTermination(WATCH_SLICE_MS)) {
                    // 一直等到执行器结束。
                }
            } catch (e: InterruptedException) {
                return@thread
            }
            post { onRunnerTerminated(current) }
        }
    }

    private fun onRunnerTerminated(current: Attempt) {
        if (current.finished) return
        current.runner.failure?.let { failure ->
            Log.e(TAG, "第 ${current.id} 次无线连接的执行器意外结束", failure)
            current.causes.onFailure("执行器意外结束：${failure.javaClass.simpleName}：${failure.message}")
        }
        if (current.tearingDown) {
            maybeFinish(current)
        } else {
            apply(WirelessSignal.StopRequested)
            teardown(current)
        }
    }

    /** 按顺序收尾，见类注释。可重复调用。 */
    private fun teardown(current: Attempt) {
        current.stopStallWatchdog()
        current.linkGuard.stop()
        if (current.tearingDown) return
        current.tearingDown = true
        current.inputReady = false
        MediaKeys.gone(current.keys)
        // 0. 先停广播：收尾可能要几秒，别让手机这时再按广播连过来。
        current.beacon?.stop("连接收尾")
        // 1. 协议层：会话按顺序收尾（TEARDOWN、关蓝牙、拆 WiFi 网络）；已经结束时立即返回，否则最多阻塞几秒。
        current.runner.close()
        // 2. 声音、解码器：执行器停了就不会再有回调；关闭超时、强行放弃时协议线程可能还在建解码器，见 [Attempt.decoderLock]。
        current.audio.close()
        current.mic.close()
        val decoder = synchronized(current.decoderLock) {
            current.sink.target = null
            mutableDecoder.value = null
            current.videoDecoder.also { current.videoDecoder = null }
        }
        decoder?.close()
        // 3. 平台资源兜底：正常收尾时会话已经逐个关过，这里什么都不剩；执行器意外退出时靠这一步撤掉服务记录、拆 WiFi 网络。
        current.executor.closeAll()
        maybeFinish(current)
    }

    /**
     * 音视频同时长时间没有数据：按用户手动停止的路径收尾，然后自动重新开始一次。
     * 只由看门狗在调度线程上触发；每次 Attempt 最多一次。
     */
    private fun recoverFromStall(current: Attempt) {
        if (current !== attempt || current.finished || current.tearingDown) return
        Log.w(TAG, "第 ${current.id} 次无线连接无数据，自动断开重连")
        current.stopReason = StopReason.STALL
        LogRecorder.stats("stall_reconnect", 1)
        teardown(current)
        val retry = object : Runnable {
            private var tries = 0
            override fun run() {
                tries++
                if (attempt == null && !userStopped && !wirelessPrefs.wiredOnly && !wiredActive()) {
                    Log.i(TAG, "看门狗自动重连：开始")
                    start()
                } else if (tries < 3 && !userStopped) {
                    handler.postDelayed(this, 2_000L)
                } else {
                    Log.w(TAG, "看门狗自动重连：上一次还没收尾完，放弃自动重连")
                }
            }
        }
        handler.postDelayed(retry, 2_500L)
    }

    private fun maybeFinish(current: Attempt) {
        if (current.finished || !current.tearingDown || !current.runner.isTerminated) return
        current.finished = true
        scanPause?.sessionEnded(current.id)
        // 兜底：广播、GATT、定时一样不留。
        current.beacon?.stop("兜底")
        if (current.beacon?.isClean == false) Log.e(TAG, "[${current.id}] 广播资源没有收干净")
        if (attempt === current) {
            attempt = null
            inputTarget = null
        }
        val cause = current.causes.result()
        Log.i(TAG, "第 ${current.id} 次无线连接已收尾：$cause")
        LogRecorder.endSession(current.logSessionId, "无线 #${current.id}：$cause")
        apply(WirelessSignal.AttemptFinished(cause))
        afterAttempt(current)
    }

    /** 一次连接收尾之后：回到空闲（更新空闲说明、退出前台）。 */
    private fun afterAttempt(current: Attempt) {
        // 热点跟着连接走：连接结束就关、复查车机 WiFi（见 [syncHotspotStandby]）。不再自动回到等待。
        lastEndByUser = current.stopReason == StopReason.USER
        current.phoneAddress?.let { triggers.onSessionEnded(it, current.projected, stoppedByUser = lastEndByUser) }
        if (current.resumeWiredAfter && !wirelessPrefs.wiredOnly && !wiredActive()) {
            Log.i(TAG, "无线连接结束，让有线回到等插线（之前为无线让出来的）")
            resumeWiredWaiting()
        }
        if (current.stopReason == StopReason.SERVICE_GONE) {
            setAutoHold(AutoHold.FOREGROUND_UNAVAILABLE)
            releaseForeground()
            return
        }
        // 点「开始」时车机拨通了手机、手机却没跟着连（没确认、要输码……）：再亮一次二维码等扫码，这次不拨，不会来回重复。
        val reason = (current.causes.result() as? WirelessEndCause.Session)?.reason
        if (current.dial != null && current.stopReason == null && !current.projected && reason is WirelessEndReason.ReconnectFailed &&
            !wirelessPrefs.wiredOnly && !wiredActive()
        ) {
            Log.i(TAG, "车机拨通了手机但没连成（$reason），改为只等扫码")
            begin(Kind.MANUAL)
            if (attempt != null) return
        }
        refreshIdleStatus("上一次连接结束")
    }

    // ---------------------------------------------------------------- 前台服务

    private fun requestForeground(): Boolean {
        if (wantsForeground) return true
        wantsForeground = true
        return try {
            ContextCompat.startForegroundService(app, Intent(app, WirelessService::class.java))
            true
        } catch (e: RuntimeException) {
            // 例如安卓 12 起应用在后台时不能起前台服务。
            Log.e(TAG, "起不了前台服务", e)
            wantsForeground = false
            false
        }
    }

    private fun releaseForeground() {
        if (!wantsForeground) return
        wantsForeground = false
        notifyHost()
    }

    private fun notifyHost() {
        mainHandler.post { for (listener in hostListeners) listener.onControllerChanged() }
    }

    // ---------------------------------------------------------------- 工具

    private fun apply(signal: WirelessSignal) {
        val before = mutableState.value
        val after = WirelessReducer.reduce(before, signal)
        if (after == before) return
        mutableState.value = after
        // 回控刚就绪：清一次本地触摸状态，就绪前按下的手指不会接着发 MOVE。
        if (after.inputReady && !before.inputReady) mutableTouchResets.update { it + 1 }
        if (after.phase != before.phase || after.step != before.step) {
            Log.i(TAG, "状态 ${before.phase}/${before.step} → ${after.phase}/${after.step}")
            notifyHost()
        }
    }

    private fun post(block: () -> Unit) {
        handler.post {
            block()
            syncHotspotStandby()
        }
    }

    /**
     * 按现在的情况开着或关掉留着的热点。有连接在进行就开着（车机主动回连要等连上手机的蓝牙控制通道）；连接结束
     * （或切到仅有线、有线接手）就关掉，「退出后恢复车机 WiFi」开着时复查车机 WiFi（下一次又开热点时作废）。
     */
    private fun syncHotspotStandby() {
        val current = attempt
        // 车机主动回连要等车机连上手机的蓝牙控制通道才开：手机不在旁边时不顶掉车机自己的 WiFi。
        // 建直连组的连接不开热点（开热点会停掉车机 WiFi，组就建不起来了）。
        // 用车机自带热点的连接也不开：开本地热点会把车主开的热点挤掉。
        val wanted = current != null && !current.directGroup && current.carHotspot == null &&
            (current.kind != Kind.RECONNECT || current.phoneSeen) &&
            !wirelessPrefs.wiredOnly && !wiredActive()
        if (wanted == hotspotStandby) return
        hotspotStandby = wanted
        if (wanted) {
            warmHotspot()
        } else {
            LocalHotspotOwner.existing()?.coolDown()
            wifiRestore.onConnectionOver(userStopped = lastEndByUser)
        }
    }

    /** 申请把热点开好留着；之前排的「恢复车机 WiFi」复查作废（WiFi 马上又会被热点顶掉）。 */
    private fun warmHotspot() {
        wifiRestore.onHotspotRequested()
        LocalHotspotOwner.get(app).also { it.preferFiveGhz(wirelessPrefs.localHotspotFiveGhz) }
            .keepWarm { Log.i(TAG, "热点：$it") }
    }

    private companion object {
        /** 选了车机自带热点却没填名称密码。 */
        const val CAR_HOTSPOT_MISSING = "无线方式选了「车机自带热点」，但还没在设置里填热点名和密码"

        /** 同一台手机两次车机主动回连之间至少隔这么久。 */
        const val RECONNECT_COOLDOWN_MS = 60_000L

        /** 车机主动回连时界面不在前台：带到前台后等这么久再拨（界面一般 1 秒内出来；出不来也照拨）。 */
        const val SURFACE_WAIT_MS = 1_500L

        const val TAG = "OpenHC-Wireless"

        /** 与有线共用同一份配对记录：同一台手机有线、无线配一次就行。 */
        const val TRUST_DIR = "trust"

        /** 声音日志里的连接编号：无线的从 1001 起，和有线的 1、2、3… 分开。 */
        const val AUDIO_ID_BASE = 1000

        /** 广播序列号的取值个数（1 字节）。 */
        const val SEQUENCE_RANGE = 256
        const val WATCH_SLICE_MS = 60_000L
        const val FOREGROUND_FAILED = "前台服务启动失败"
    }
}
