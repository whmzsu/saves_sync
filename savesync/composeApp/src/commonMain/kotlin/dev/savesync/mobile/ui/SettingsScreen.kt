package dev.savesync.mobile.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.savesync.mobile.domain.CloudConfig
import dev.savesync.mobile.sync.SettingsStore

/**
 * 设置页（v1.28，UI §4.10 的最小可用子集）。
 *
 * 只放**已经有存储支撑、且改完立刻生效**的项：云盘连接、自动同步总闸、检查周期、各模拟器开关、本机信息。
 * 文档里还有"数据导出 / 关于里的存活时长 / 通知 / 陈旧阈值"——那些要么没有实现，要么没有对应的事实来源，
 * 摆上来就会变成一个点了没反应、或显示假数字的控件。界面永不说假话，所以这版先不做。
 *
 * 所有开关都是**意愿**（`app_setting`），不做乐观更新：回调跑完由调用方重新读主页快照，
 * 再回传新的 [state]，显示的永远是库里真实的值。
 */
@Composable
fun SettingsScreen(
    state: HomeData,
    cloud: CloudConfig?,
    deviceId: String,
    appVersion: String,
    onBack: () -> Unit,
    onOpenCloud: () -> Unit,
    onToggleAuto: (Boolean) -> Unit,
    onPickPeriod: (Int) -> Unit,
    onToggleEmulator: (String, Boolean) -> Unit,
) {
    Scaffold(
        topBar = {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = onBack) { Text("‹ 返回") }
                Text(
                    "设置",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
            }
        },
    ) { inner ->
        Column(
            modifier = Modifier
                .padding(inner)
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            CloudSection(cloud, onOpenCloud)
            SyncSection(state, onToggleAuto, onPickPeriod)
            EmulatorSection(state, onToggleEmulator)
            DeviceSection(deviceId, appVersion)
            Spacer(Modifier.height(8.dp))
        }
    }
}

/** 分组卡片：标题在卡片外，卡片里是一行行设置。 */
@Composable
private fun SectionCard(title: String, content: @Composable () -> Unit) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            title,
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 4.dp, bottom = 6.dp),
        )
        Surface(
            color = MaterialTheme.colorScheme.surface,
            shape = RoundedCornerShape(16.dp),
            tonalElevation = 1.dp,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) { content() }
        }
    }
}

@Composable
private fun CloudSection(cloud: CloudConfig?, onOpenCloud: () -> Unit) {
    SectionCard("云盘") {
        InfoLine("地址", cloud?.baseUrl?.takeIf { it.isNotBlank() } ?: "未连接")
        Spacer(Modifier.height(4.dp))
        InfoLine("账号", cloud?.username?.takeIf { it.isNotBlank() } ?: "—")
        Spacer(Modifier.height(4.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                // 说实话：换地址只是"以后往哪传"，不会搬档、也不会删档
                "换地址不会搬移已有存档，也不会删除任何一方",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = onOpenCloud) { Text(if (cloud == null) "连接" else "修改") }
        }
    }
}

@Composable
private fun SyncSection(state: HomeData, onToggleAuto: (Boolean) -> Unit, onPickPeriod: (Int) -> Unit) {
    SectionCard("同步") {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Text("自动同步", style = MaterialTheme.typography.bodyLarge)
                Text(
                    if (state.autoSyncEnabled) "按下面的周期自动检查并上传"
                    else "已关闭：只在打开应用和手动点「同步」时传输",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(checked = state.autoSyncEnabled, onCheckedChange = onToggleAuto)
        }

        HorizontalDivider(
            color = MaterialTheme.colorScheme.outlineVariant,
            modifier = Modifier.padding(vertical = 10.dp),
        )

        Text("检查周期", style = MaterialTheme.typography.bodyLarge)
        Spacer(Modifier.height(2.dp))
        Text(
            "单位：分钟 · 关 = 不定时检查",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(8.dp))
        PeriodChips(current = state.periodMinutes, onPick = onPickPeriod)
        Spacer(Modifier.height(8.dp))
        Text(
            // 文档 §4.10 要求必须写清的那句实话：别让用户把"周期"当成实时
            "应用被系统关掉后检查会停止——这是不做常驻后台的代价，换来不耗电、不留通知。下次打开时会自动补上。",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** 周期选择：0/5/10/30/60，与 `SettingsStore.ALLOWED_PERIODS` 同源，不在这里另写一份可选值。 */
@Composable
private fun PeriodChips(current: Int, onPick: (Int) -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
        SettingsStore.ALLOWED_PERIODS.forEach { minutes ->
            val selected = minutes == current
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(36.dp)
                    .background(
                        color = if (selected) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.surfaceVariant,
                        shape = RoundedCornerShape(10.dp),
                    )
                    .clickable(enabled = !selected) { onPick(minutes) },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    if (minutes == 0) "关" else minutes.toString(),
                    style = MaterialTheme.typography.labelLarge,
                    color = if (selected) MaterialTheme.colorScheme.onPrimary
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun EmulatorSection(state: HomeData, onToggleEmulator: (String, Boolean) -> Unit) {
    SectionCard("各模拟器") {
        if (state.rows.isEmpty()) {
            // 没有确认过目录就没有可关的对象——直接说清为什么这里是空的
            Text(
                "还没有确认存档目录。先扫描并确认，这里才会出现各模拟器的开关。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            state.rows.forEachIndexed { index, row ->
                if (index > 0) {
                    HorizontalDivider(
                        color = MaterialTheme.colorScheme.outlineVariant,
                        modifier = Modifier.padding(vertical = 6.dp),
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(row.displayName, style = MaterialTheme.typography.bodyLarge)
                        if (row.emulatorId in state.disabledEmulatorIds) {
                            Text(
                                "自动同步已关闭 · 只能手动同步",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    Switch(
                        checked = row.emulatorId !in state.disabledEmulatorIds,
                        onCheckedChange = { onToggleEmulator(row.emulatorId, it) },
                    )
                }
            }
            Spacer(Modifier.height(6.dp))
            Text(
                // 这组的作用是故障隔离，不是节流（文档 §4.10），所以文案也别写成"节省流量"
                "某个模拟器的目录坏了又暂时不想管，可以关掉它的自动同步，不影响其它模拟器。",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun DeviceSection(deviceId: String, appVersion: String) {
    SectionCard("本机") {
        val short = DeviceLabel.shortId(deviceId)
        InfoLine("本机 ID", short.ifEmpty { "未生成" })
        Spacer(Modifier.height(4.dp))
        Text(
            // 云端版本列表显示的就是这个短 ID，两边必须同一个口径
            "云端版本号里的设备段就是这个 ID，恢复时用它认出哪台机传的档。",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(10.dp))
        InfoLine("版本", appVersion.ifBlank { "—" })
    }
}

@Composable
private fun InfoLine(label: String, value: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(72.dp),
        )
        Text(value, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
    }
}
