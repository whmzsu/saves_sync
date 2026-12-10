package dev.savesync.mobile.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.savesync.mobile.sync.LocalPresence
import dev.savesync.mobile.sync.PullItem
import kotlinx.coroutines.launch

/**
 * 从云端恢复（换机下拉，UI §4.9）。
 *
 * 默认只勾"本地没有"的；"本地已有不同版本"要人主动勾——覆盖别人的档是唯一不可逆的动作，
 * 不能给默认值。每一项都显示云端版本时间与本地状态，让用户能自己判断该不该勾。
 */
@Composable
fun RestoreScreen(
    controller: RestoreController,
    onBack: () -> Unit,
    formatClock: (Long) -> String = { "" },
    /** 本机完整 deviceId；用于顶部显示 + 把本机上传的版本标出来。 */
    deviceId: String = "",
) {
    val state by controller.state.collectAsState()
    val scope = rememberCoroutineScope()

    LaunchedEffect(Unit) { controller.start() }

    Scaffold(
        topBar = {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = onBack) { Text("返回") }
                Spacer(Modifier.weight(1f))
                Text("从云端恢复", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.weight(1f))
                Spacer(Modifier.padding(horizontal = 24.dp))
            }
        },
        bottomBar = {
            Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                state.message?.let {
                    Text(
                        it,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (state.outcome?.clean == true) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        modifier = Modifier.padding(bottom = 8.dp),
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedButton(
                        onClick = { scope.launch { controller.start() } },
                        enabled = !state.loading && !state.pulling,
                    ) { Text(if (state.finished) "再看一次" else "重新扫描") }
                    Spacer(Modifier.weight(1f))
                    if (state.finished) {
                        Button(onClick = onBack, modifier = Modifier.height(48.dp)) { Text("完成") }
                    } else {
                        Button(
                            onClick = { scope.launch { controller.restore() } },
                            enabled = state.canRestore,
                            modifier = Modifier.height(48.dp),
                        ) {
                            Text(if (state.pulling) "恢复中…" else "恢复 ${state.selectedCount} 个存档")
                        }
                    }
                }
            }
        },
    ) { inner ->
        Box(modifier = Modifier.padding(inner).fillMaxSize()) {
            when {
                state.loading -> Centered {
                    CircularProgressIndicator()
                    Spacer(Modifier.height(12.dp))
                    Text("正在读取云端清单…", style = MaterialTheme.typography.bodyMedium)
                }

                state.error != null -> Centered {
                    Text("读取失败", style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.height(8.dp))
                    Text(
                        state.error!!,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }

                else -> {
                    val items = state.plan?.items.orEmpty()
                    if (items.isEmpty()) {
                        Centered {
                            Text("云端还没有可恢复的存档", style = MaterialTheme.typography.titleMedium)
                            Spacer(Modifier.height(8.dp))
                            Text(
                                "这个账号下还没有任何设备同步过。先在旧设备上跑一次同步，再回来。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    } else {
                        Column(modifier = Modifier.fillMaxSize()) {
                            LocalIdBanner(deviceId)
                            RestoreList(items, controller, state.selected, formatClock, deviceId)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Centered(content: @Composable () -> Unit) {
    Column(
        modifier = Modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) { content() }
}

/** 恢复页顶部横幅：告诉用户"本机 ID"，版本行里的"（本机）"标记才有对照。 */
@Composable
private fun LocalIdBanner(deviceId: String) {
    val short = DeviceLabel.shortId(deviceId)
    if (short.isEmpty()) return
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant,
        shape = RoundedCornerShape(10.dp),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
    ) {
        Text(
            "本机 ID：$short · 下方标「本机」的版本是这台设备传的",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
        )
    }
}

@Composable
private fun RestoreList(
    items: List<PullItem>,
    controller: RestoreController,
    selected: Set<String>,
    formatClock: (Long) -> String,
    deviceId: String,
) {
    val groups = items.groupBy { it.emulatorName }
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        items(groups.keys.toList(), key = { it }) { name ->
            val group = groups.getValue(name)
            GroupCard(name, group, controller, selected, formatClock, deviceId)
        }
    }
}

@Composable
private fun GroupCard(
    emulatorName: String,
    items: List<PullItem>,
    controller: RestoreController,
    selected: Set<String>,
    formatClock: (Long) -> String,
    deviceId: String,
) {
    val selectable = items.filter { it.selectable }
    val allSelected = selectable.isNotEmpty() && selectable.all { item ->
        item.versions.any { it.versionKey in selected }
    }
    Surface(
        color = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(16.dp),
        tonalElevation = 1.dp,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(vertical = 8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(emulatorName, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
                    Text(
                        "${items.size} 个存档 · 最近 ${items.mapNotNull { it.remote }.map { formatClock(it.modifiedAt) }.maxOrNull() ?: "—"}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (selectable.size > 1) {
                    TextButton(onClick = { controller.toggleGroup(emulatorName, !allSelected) }) {
                        Text(if (allSelected) "全不选" else "全选")
                    }
                }
            }
            items.forEach { item ->
                ItemRow(
                    item = item,
                    checked = item.versions.any { it.versionKey in selected },
                    selectedVersion = controller.chosenVersionOf(item),
                    controller = controller,
                    formatClock = formatClock,
                    deviceId = deviceId,
                )
            }
        }
    }
}

@Composable
private fun ItemRow(
    item: PullItem,
    checked: Boolean,
    selectedVersion: String?,
    controller: RestoreController,
    formatClock: (Long) -> String,
    deviceId: String,
) {
    // 一个槽位一行；多版本时点"N 个版本"展开，避免在列表里冒出好几行像多个存档。
    var expanded by remember { mutableStateOf(false) }
    val onToggle = { controller.toggle(item.key) }
    val clickable = if (item.selectable) Modifier.clickable(onClick = onToggle) else Modifier
    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp)) {
        Row(modifier = Modifier.fillMaxWidth().then(clickable), verticalAlignment = Alignment.Top) {
            Checkbox(checked = checked, onCheckedChange = { onToggle() }, enabled = item.selectable)
            Column(modifier = Modifier.weight(1f)) {
                Text(item.displayName, style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.height(2.dp))
                val status = RestoreController.statusText(item)
                Text(
                    status,
                    style = MaterialTheme.typography.bodySmall,
                    color = when {
                        item.problem != null -> MaterialTheme.colorScheme.error
                        item.local == LocalPresence.SAME -> MaterialTheme.colorScheme.onSurfaceVariant
                        item.local == LocalPresence.DIFFERENT -> MaterialTheme.colorScheme.tertiary
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
                // 单选摘要：没勾时不预告"将恢复哪一版"，免得界面看着像已经选了
                if (checked) {
                    item.versions.firstOrNull { it.versionKey == selectedVersion }?.let { r ->
                        Text(versionLine(r, formatClock, deviceId), style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                } else if (item.remote != null && item.versions.size == 1) {
                    Text(versionLine(item.remote!!, formatClock, deviceId), style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        if (item.versions.size > 1 && item.selectable) {
            TextButton(onClick = { expanded = !expanded }, modifier = Modifier.padding(start = 40.dp)) {
                Text(if (expanded) "收起版本" else "${item.versions.size} 个云端版本 · 选一版恢复")
            }
            if (expanded) {
                Column(modifier = Modifier.padding(start = 40.dp)) {
                    Text(
                        "同一存档有多台设备传上来的版本，一次只能恢复其中一版。",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    item.versions.forEach { v ->
                        val chosen = v.versionKey == selectedVersion
                        Row(
                            modifier = Modifier.fillMaxWidth().clickable {
                                controller.selectVersion(item.key, v.versionKey)
                            }.padding(vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(checked = chosen, onCheckedChange = {
                                controller.selectVersion(item.key, v.versionKey)
                            })
                            Text(
                                versionLine(v, formatClock, deviceId),
                                style = MaterialTheme.typography.labelSmall,
                                color = if (chosen) MaterialTheme.colorScheme.primary
                                        else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
    }
}

/** 版本摘要行：时间 · 大小 · 设备短 ID（本机版本追加"（本机）"）。 */
@Composable
private fun versionLine(
    v: dev.savesync.mobile.domain.RemoteSlot,
    formatClock: (Long) -> String,
    deviceId: String,
): String {
    val parts = mutableListOf("云端 ${formatClock(v.modifiedAt)}")
    if (v.sizeBytes > 0) parts += sizeText(v.sizeBytes)
    parts += DeviceLabel.sourceSuffix(v.deviceId, deviceId)
    return parts.joinToString(" · ")
}

private fun sizeText(bytes: Long): String = when {
    bytes <= 0 -> "—"
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> "${bytes / 1024} KB"
    else -> "${bytes / (1024 * 1024)} MB"
}
