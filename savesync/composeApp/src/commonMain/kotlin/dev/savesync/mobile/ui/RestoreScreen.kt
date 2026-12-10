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
import androidx.compose.runtime.rememberCoroutineScope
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
                        RestoreList(items, controller, state.selected, formatClock)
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

@Composable
private fun RestoreList(
    items: List<PullItem>,
    controller: RestoreController,
    selected: Set<String>,
    formatClock: (Long) -> String,
) {
    val groups = items.groupBy { it.emulatorName }
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        items(groups.keys.toList(), key = { it }) { name ->
            val group = groups.getValue(name)
            GroupCard(name, group, controller, selected, formatClock)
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
) {
    val selectable = items.filter { it.selectable }
    val allSelected = selectable.isNotEmpty() && selectable.all { it.key in selected }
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
                ItemRow(item, checked = item.key in selected, formatClock) { controller.toggle(item.key) }
            }
        }
    }
}

@Composable
private fun ItemRow(
    item: PullItem,
    checked: Boolean,
    formatClock: (Long) -> String,
    onToggle: () -> Unit,
) {
    val clickable = if (item.selectable) Modifier.clickable(onClick = onToggle) else Modifier
    Row(
        modifier = Modifier.fillMaxWidth().then(clickable).padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.Top,
    ) {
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
            item.remote?.let { r ->
                // 目录槽位没有单文件大小（后端给 0），别显示成 "— · 来自…"
                val parts = mutableListOf("云端 ${formatClock(r.modifiedAt)}")
                if (r.sizeBytes > 0) parts += sizeText(r.sizeBytes)
                parts += "来自 ${r.deviceId}"
                Text(
                    parts.joinToString(" · "),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

private fun sizeText(bytes: Long): String = when {
    bytes <= 0 -> "—"
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> "${bytes / 1024} KB"
    else -> "${bytes / (1024 * 1024)} MB"
}
