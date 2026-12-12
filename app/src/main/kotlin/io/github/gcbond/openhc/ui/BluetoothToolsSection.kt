package io.github.gcbond.openhc.ui

import android.os.Handler
import android.os.Looper
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.github.gcbond.openhc.R
import io.github.gcbond.openhc.connection.BluetoothAddressPolicy
import io.github.gcbond.openhc.diagnostics.LogRecorder
import io.github.gcbond.openhc.platform.bluetooth.RfcommListeners
import io.github.gcbond.openhc.wireless.PairedPhones
import java.io.File

/**
 * 「连接方式」组里的「蓝牙自检」：不开连接、不连手机，把车机给不给开 RFCOMM 监听试一遍。
 *
 * 给「扫码连不上」这类问题一个能自查的入口：安卓 4.4 上车机拒绝开监听只报一句 `Error: -1`，
 * 车主拿这句话没法判断是自己装错了用户、还是蓝牙没唤醒、还是这台车机就是不给开。
 * 自检把这些可能一次问清楚，结果直接显示在行下面，方便截图发出来。
 */
@Composable
internal fun BluetoothSelfTestRow() {
    val context = LocalContext.current
    var running by remember { mutableStateOf(false) }
    // 结果连同「是不是出错」一起放在一个状态里，避免在后台线程里改两个状态。
    var result by remember { mutableStateOf<Pair<String, Boolean>?>(null) }

    GroupRow(spacing = 8.dp) {
        RowHeader(
            stringResource(R.string.settings_bt_test),
            stringResource(R.string.settings_bt_test_summary),
        )
        ActionButton(
            text = stringResource(if (running) R.string.settings_bt_test_running else R.string.settings_bt_test_button),
            enabled = !running,
            onClick = {
                running = true
                result = null
                // 开监听要跟系统蓝牙服务打交道，最坏情况几秒，放后台线程，别卡住界面。
                val app = context.applicationContext
                val main = Handler(Looper.getMainLooper())
                Thread({
                    val outcome = try {
                        RfcommListeners.selfTest(app) to false
                    } catch (e: Exception) {
                        app.getString(R.string.settings_bt_test_failed, e.javaClass.simpleName) to true
                    }
                    main.post {
                        result = outcome
                        running = false
                    }
                }, "OpenHC-BluetoothSelfTest").start()
            },
        )
        result?.let { (text, failed) ->
            Text(
                text,
                style = MaterialTheme.typography.bodySmall,
                color = if (failed) Palette.Warn else Palette.Text2,
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(Palette.SegmentBackground)
                    .padding(horizontal = 14.dp, vertical = 10.dp),
            )
        }
    }
}

/**
 * 「连接方式」组里的「让车机连这台手机」：车机主动去连手机的蓝牙控制服务（RFCOMM 客户端方向）。
 *
 * 给开不了蓝牙服务端的车机用——有些车机拒绝 `listenUsingInsecureRfcommWithServiceRecord`，扫码那条路走不通，
 * 只能反过来让车机当客户端去拨手机。点开列出车机蓝牙里已配对的手机让车主选，也可以手填地址；
 * 点了马上拨，不看「连成功过的手机」记录。
 */
@Composable
internal fun ReconnectPhoneRow(onReconnectPhone: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    ValueRow(
        title = stringResource(R.string.settings_reconnect_phone),
        summary = stringResource(R.string.settings_reconnect_phone_hint),
        value = stringResource(R.string.settings_reconnect_phone_value),
    ) { open = true }
    if (open) {
        ReconnectPhoneDialog(
            onDial = { address ->
                open = false
                onReconnectPhone(address)
            },
            onClose = { open = false },
        )
    }
}

@Composable
private fun ReconnectPhoneDialog(onDial: (String) -> Unit, onClose: () -> Unit) {
    val context = LocalContext.current
    val paired = remember { PairedPhones.list(context) }
    var manual by remember { mutableStateOf("") }
    val normalized = BluetoothAddressPolicy.normalize(manual)
    val invalid = manual.isNotBlank() && normalized == null

    Dialog(onDismissRequest = onClose, properties = DialogProperties(dismissOnClickOutside = false)) {
        Column(
            Modifier
                .widthIn(max = 640.dp)
                .fillMaxWidth()
                .clip(RoundedCornerShape(Dimens.CardRadius))
                .background(Palette.Raised)
                .border(1.dp, Palette.CardBorder, RoundedCornerShape(Dimens.CardRadius))
                .padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Text(stringResource(R.string.settings_reconnect_phone), style = UiType.status, color = Palette.Text)
            Column(
                Modifier
                    .weight(1f, fill = false)
                    .heightIn(max = 360.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    stringResource(R.string.settings_reconnect_phone_dialog_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = Palette.Muted,
                )
                if (paired.isEmpty()) {
                    Text(
                        stringResource(R.string.settings_reconnect_phone_none),
                        style = MaterialTheme.typography.bodySmall,
                        color = Palette.Warn,
                    )
                } else {
                    for (phone in paired) {
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .clickable { onDial(phone.address) }
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                        ) {
                            Text(phone.name, style = UiType.rowTitle(LocalCompact.current), color = Palette.Text)
                            Text(phone.address, style = UiType.value(LocalCompact.current), color = Palette.Muted)
                        }
                    }
                }
                Text(
                    stringResource(R.string.settings_reconnect_phone_manual),
                    style = MaterialTheme.typography.bodySmall,
                    color = Palette.Muted,
                )
                OutlinedTextField(
                    value = manual,
                    onValueChange = { if (it.length <= 17) manual = it },
                    label = { Text(stringResource(R.string.settings_bt_manual_label)) },
                    isError = invalid,
                    supportingText = if (invalid) {
                        { Text(stringResource(R.string.settings_bt_invalid)) }
                    } else {
                        null
                    },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            Row(Modifier.align(Alignment.End), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                ActionButton(stringResource(R.string.settings_tools_cancel), onClick = onClose)
                ActionButton(
                    text = stringResource(R.string.settings_reconnect_phone_dial),
                    kind = ActionKind.PRIMARY,
                    enabled = normalized != null,
                    onClick = { normalized?.let(onDial) },
                )
            }
        }
    }
}

/**
 * 「诊断」组里的「查看连接日志」：直接在车机上看 [LogRecorder] 记下的内容，不用先导出。
 *
 * 导出那条路要求车机有文件选择器（或能写外置存储），老车机上不一定走得通；先在应用里看一眼能省一轮折腾。
 */
@Composable
internal fun LogViewRow() {
    var open by remember { mutableStateOf(false) }
    ValueRow(
        title = stringResource(R.string.settings_log_view),
        summary = stringResource(R.string.settings_log_view_hint),
        value = stringResource(R.string.settings_log_view_button),
    ) { open = true }
    if (open) LogViewDialog(onClose = { open = false })
}

@Composable
private fun LogViewDialog(onClose: () -> Unit) {
    val context = LocalContext.current
    // 读文件可能有几 MB，只在打开对话框时读一次。
    val text = remember {
        runCatching {
            val files = if (LogRecorder.currentSessionLabel() == "idle" && LogRecorder.recentAppLogFiles().isNotEmpty()) {
                LogRecorder.recentAppLogFiles()
            } else {
                LogRecorder.appLogFiles().ifEmpty { LogRecorder.recentAppLogFiles().ifEmpty { LogRecorder.logFiles() } }
            }
            if (files.isEmpty()) {
                context.getString(R.string.settings_log_empty)
            } else {
                // 只显示当前会话最后一段应用日志，系统日志不在这里展开。
                readTail(files.last(), LOG_VIEW_MAX_CHARS)
            }
        }.getOrElse { e ->
            context.getString(R.string.settings_bt_test_failed, e.javaClass.simpleName)
        }
    }
    Dialog(onDismissRequest = onClose, properties = DialogProperties(dismissOnClickOutside = false)) {
        Column(
            Modifier
                .widthIn(max = 900.dp)
                .fillMaxWidth()
                .clip(RoundedCornerShape(Dimens.CardRadius))
                .background(Palette.Raised)
                .border(1.dp, Palette.CardBorder, RoundedCornerShape(Dimens.CardRadius))
                .padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Text(stringResource(R.string.settings_log_view), style = UiType.status, color = Palette.Text)
            Text(
                text,
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                color = Palette.Text2,
                modifier = Modifier
                    .weight(1f, fill = false)
                    .heightIn(max = 520.dp)
                    .verticalScroll(rememberScrollState()),
            )
            Row(Modifier.align(Alignment.End), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                ActionButton(stringResource(R.string.reconnect_reminder_ok), onClick = onClose, kind = ActionKind.PRIMARY)
            }
        }
    }
}

/** 日志窗口最多显示这么多字，再多滚起来就卡了。 */
private const val LOG_VIEW_MAX_CHARS = 200_000

/** 只读文件末尾，避免 32 MB 的分段日志整份读进内存把老车机撑爆。 */
private fun readTail(file: File, maxChars: Int): String {
    val maxBytes = maxChars.toLong() * 3
    if (file.length() <= maxBytes) return file.readText(Charsets.UTF_8).takeLast(maxChars)
    java.io.RandomAccessFile(file, "r").use { raf ->
        raf.seek(file.length() - maxBytes)
        val bytes = ByteArray(maxBytes.toInt())
        raf.readFully(bytes)
        return String(bytes, Charsets.UTF_8).takeLast(maxChars)
    }
}
