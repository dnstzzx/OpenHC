import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

val localProperties = Properties().apply {
    val file = rootProject.file("local.properties")
    if (file.isFile) file.inputStream().use { load(it) }
}

// 发布签名：密钥不进仓库。环境变量 OPENHC_SIGNING 或 local.properties 里的 openhc.signing 指向一份配置文件
// （storeFile、storePassword、keyAlias、keyPassword）；都没有时正式包不签名，调试包照常用调试密钥。
val signingProperties: Properties? = (
    providers.environmentVariable("OPENHC_SIGNING").orNull
        ?: localProperties.getProperty("openhc.signing")
    )
    ?.takeIf { it.isNotBlank() }
    ?.let { path -> Properties().apply { file(path).inputStream().use { load(it) } } }

// 连接参数（openhc-identity.json，格式见 docs/identity.example.json）：不进仓库，构建时从本机目录打进 assets。
// 环境变量 OPENHC_IDENTITY_DIR 优先，其次 local.properties 的 openhc.identity.dir；都没有就不打包，装上后首页提示缺少。
val identityFileName = "openhc-identity.json"
val identityDir: File? = (
    providers.environmentVariable("OPENHC_IDENTITY_DIR").orNull
        ?: localProperties.getProperty("openhc.identity.dir")
    )
    ?.takeIf { it.isNotBlank() }
    ?.let { file(it) }
    ?.also { dir ->
        val names = dir.listFiles()?.map { it.name }?.sorted()
        require(names == listOf(identityFileName)) {
            "连接参数目录 $dir 里必须只有 $identityFileName（实际：$names），防止把别的私有文件打进安装包"
        }
    }

android {
    namespace = "io.github.gcbond.openhc"
    compileSdk = libs.versions.compileSdk.get().toInt()

    defaultConfig {
        // 这是 dnstzzx 的独立分支包：换 applicationId，避免和原版/其它分支互相覆盖。
        // namespace 仍是 io.github.gcbond.openhc（源码包名不改，R/BuildConfig 也跟着它）。
        applicationId = "io.github.dnstzzx.openhc"
        minSdk = libs.versions.minSdk.get().toInt()
        targetSdk = libs.versions.targetSdk.get().toInt()
        // versionCode = 主版本 × 10000 + 次版本 × 100 + 补丁号。
        // 这个分支是「上游 + 安卓 6.0/7.x 车机适配」的衍生版：跟上游一样加 100 区分开，
        // 装到车机上时一眼能看出跑的是哪个包（上游 0.3.0 是 300，本分支是 400）。
        // 400 起：合并上游 0.3.0——本分支相对上游只剩「下探到安卓 6.0」（旧接口开热点、蓝牙地址多路探测、
        // 设置页自动读取本机蓝牙地址）和诊断日志导出的增强。
        // 此前 main 是 308（上游 0.2.7 衍生版）、android4 分支是 40210。
        // 401 起：0.3.0 之后的两个小修（播视频音画不同步、语音助手回答声音变小）合成一次小版本。
        // 402 起：鸿蒙 2.0（HiCar 13.x / 14.x）扫码后一直卡在「正在连接」，连不上。这台车机的热点网卡没烧录 MAC，
        // BSSID 是 `00:00:8c:2b:4e:2c` 这种默认值；但 BSSID 无效不是充分原因——鸿蒙 NEXT / 4.2 走同一个热点
        // 能正常连，只有老 HiCar 连不上。改用 WiFi 直连（组主 MAC 由系统分配 `02:…:0e:2c`）老 HiCar 就能连，
        // Mate 20 X 和 P20 Pro 都验证过，5 GHz 解码延迟 11~14 ms、丢帧 0。
        // 所以这一版给首页「扫码连接」卡片右上角加一个切换图标，点一下在「扫码连接（热点）」和「扫码连接（直连）」
        // 之间换，卡片标题跟着变（卡片里的说明两种模式共用一条，免得切换后高度跳动），模式相关的提示放在卡片下方
        // （热点模式下提醒鸿蒙 2.0 的手机只能用直连）。设置页的「无线方式」照旧，两边是同一项；选着「车机自带热点」
        // 时不显示这个图标，免得一键把配置顶掉。另外热点 BSSID 像没烧录的默认值时在诊断日志里写明原因。
        // 不做自动切换：开热点时系统已把车机 WiFi 关了，建直连组却要求 WiFi 开着，自动切必然失败（实测踩过）。
        // 403 起：对齐 GitHub 上最新发布（v-0.3.2-android6-v402）递增——这一版把「快速连接」改成设置项、
        // 默认开着，首页两个按钮照上面两张卡片的宽度各占一半；另外补上蓝牙自检、让车机连这台手机、查看连接日志、
        // 诊断日志另存到指定目录等几项（这些只在本地做过，没单独发过版）。
        // 404 起：有线连接补上「用户态协议栈」这条路（原来只有 TUN），并加三档「有线连接方式」——
        // 自动（默认，有 VPN 授权走 TUN、没有就降级到用户态协议栈）/ 总是 TUN / 总是用户态协议栈。
        // 车机上常开代理（Clash 之类）时选用户态协议栈，两者不抢 VPN。首页「快速回连」默认改成关闭；
        // 405：文案「快速连接」→「快速回连」（拨的是上次连成功过的那台，叫回连才准）。
        // 406：修「总是 TUN」档点「授权 VPN（必须）」不弹系统授权页（continueStart 里按档位补上授权，
        // 用户态协议栈档不再白弹一次）；有线路由只在 beginAttempt 算一次，避免两个执行器都启撞
        // 「start 只能调用一次」；认证失败 NotTrusted 不再被「这次插入已经用过，要拔线重插」盖住。
        // 407：修用户态协议栈档下触摸完全没反应——sendInput 还在直接 runner.submit，而 runner 在该档从未启动。
        // 408：加「服务声明探测」调试开关（默认关）。通话声音传不到车机，手机的 104 掩码 0x33f 要 1、3、5、6、9
        // 号服务而我们一直没声明，打开后把这些号都声明出去，看手机为通话音频触发哪一个。
        // 409：探测开关和麦克风声明也接到无线路径（WirelessReceiverConfig 原来只传了 audio，mic 一直没传过）。
        // 410：微信语音一句话重复播好几遍——VoIP 的用途位在一句话中间来回抖，按用途换声道会建出两个播放器，
        // 用 LaneRouteStickiness 钉住原来的声道。
        // 411：播放器放空后恢复时没清音轨残留的旧数据，听感抢拍、重复一小段，补 flush。
        // 412：无线路径创建了 MicInput 却从没 attach，车机麦克风采到数据一个字节都没送出去。
        // 413：微信语音期间控制连接和数据连接在送同一份声音，两个播放器各放一遍（糊、闷、像被压住），
        // 数据连接在送时丢掉控制连接那一路（ControlAudioSupersede）。
        // 414（0.3.5）：把 407~413 这几项一起发出去——GitHub 上 android6 最新是 0.3.4（v406），
        // 这次按 0.3.5 递增；内容与 407~413 相同，没有额外代码改动。
        // 415（0.3.6）：自动连接改成四选一（自动 / 车机客户端模式 / BLE 广播 / 关闭，默认车机客户端模式），
        // 并把安卓4分支「快速回连」的经验搬到 main：按记住的通道号直连、逐个通道号扫（30→1）、
        // 连上没握手就被关也继续往下扫、通道号等认证通过后才记。
        // rk3399（安卓 7.1.2）+ Mate 80 实测：首次连接扫到通道 7 成功、投屏 1920x1080@60；
        // 第二次直接用记住的通道 7，1 秒内连上。
        // 416（0.3.7）：把安卓4分支 322 的通话音频（虚拟 Modem）同步到 main。
        // 以前在车机上打 HiCar 电话，声音始终留在手机本体：手机判定「车机能不能接通话音频」只看服务声明里
        // 有没有 256（virmodemmic1）和 512（virmodemspeaker1），两个都在它才把通话声音挪到车机。
        // 本版补齐：声明 256/512（跟随麦克风开关）+ 回 523 能力询问 + 双向数据会话（上下行各一条 UDP）
        // + 上行 Codec 按 paraValue 走 AAC。同时删掉 408 加的「服务声明探测」开关——那只是查 256/512 的
        // 排查工具，真因已找到，留着反而多声明几个类型号。
        // 无线侧在 rk3399（安卓 7.1.2）实测双向通过；有线侧三层代码共享，用户态协议栈也实现了 SendDatagramTo。
        // 417（0.3.8）：快速回连的通道号记忆补一个漏：retryChannelFallback 只在「按记住的通道号连不上」时清号，
        // 而「连上了又被手机立刻关掉」（撞上 PBAP/MAP 这类系统服务通道、用户点了「不允许」）或「连上后握手超时」
        // 走的是逐通道扫描，并不清号。结果每次回连都先在那个错号上白撞一次，撞上系统服务通道时手机上还要再弹一次
        // 授权框。现在 retryByChannel 放弃当前通道时，若它正是记住的那个，就发 RememberedChannelStale 让调用方清掉。
        // 418（0.3.8）：车机音量键在通话中没反应。通话那一路按 USAGE_VOICE_COMMUNICATION 建音轨，系统把它算在
        // STREAM_VOICE_CALL 上；但我们没走通话模式（不调 setMode），车机以为在放媒体，音量键只调 STREAM_MUSIC。
        // rk3399 实测：通话中按三次音量加，STREAM_MUSIC 1→3，STREAM_VOICE_CALL 一直是 1，通话声音大小动不了。
        // 现在通话声音在响时（手机报来电/通话中，或通话那一路的音轨在响），前台窗口把音量键接住，
        // 改成调 STREAM_VOICE_CALL；其余情况照旧交还系统调媒体音量。417 的包没正式发布（已撤回），内容也变了，故递增到 418。
        versionCode = 431
        versionName = "0.3.8-android6-dnstzzx-hotspot-fallback"
    }

    sourceSets {
        getByName("main") {
            identityDir?.let { assets.srcDir(it) }
        }
    }

    signingConfigs {
        // 固定 debug 签名：keystore/debug.jks 只用于 debug 安装包，CI 第一次构建时生成并提交。
        getByName("debug") {
            val fixed = rootProject.file("keystore/debug.jks")
            if (fixed.isFile) {
                storeFile = fixed
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
            }
        }
        signingProperties?.let { props ->
            create("release") {
                storeFile = file(props.getProperty("storeFile"))
                storePassword = props.getProperty("storePassword")
                keyAlias = props.getProperty("keyAlias")
                keyPassword = props.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            // 代码压缩等协议层稳定后再开；开之前要先补齐保留规则。
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        resources {
            // BouncyCastle（core:auth 用）和 jspecify 都带了这份 OSGi 清单，打包时重名；安卓用不到 OSGi 清单。
            excludes += "META-INF/versions/9/OSGI-INF/MANIFEST.MF"
        }
    }
}

dependencies {
    implementation(project(":core:common"))
    // 会话编排：把四个协议层串成一次有线连接，执行器用 java.net，安卓上直接用。
    implementation(project(":core:session"))
    implementation(project(":platform"))
    // 连接状态用 StateFlow 交给界面。
    implementation(libs.kotlinx.coroutines.core)
    // 无线连接页显示配对二维码（Apache-2.0）。
    implementation(libs.zxing.core)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.ui.tooling.preview)
    debugImplementation(libs.androidx.compose.ui.tooling)
    implementation(libs.androidx.core.ktx)

    testImplementation(libs.kotlin.test)
    testImplementation(libs.junit)
}
