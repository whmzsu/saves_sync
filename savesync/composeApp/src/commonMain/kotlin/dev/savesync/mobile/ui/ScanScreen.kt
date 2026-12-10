package dev.savesync.mobile.ui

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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.unit.sp
import dev.savesync.mobile.sync.EmulatorScan
import dev.savesync.mobile.sync.RootCandidate
import kotlinx.coroutines.launch

/**
 * 扫描与确认（UI §4.6）。
 *
 * **扫描是一步，确认是逐项**：每行都要让用户看到路径全文 + 证据 + 探针结论，
 * 不可写的根直接禁选并原样展示原因——探测错目录的后果是"同步 0 条而界面一切正常"。
 */
@Composable
fun ScanScreen(
    controller: ScanController,
    onBack: () -> Unit,
    onDone: () -> Unit,
    formatClock: (Long) -> String = { "" },
) {
    val state by controller.state.collectAsState()
    val scope = rememberCoroutineScope()

    LaunchedEffect(Unit) { controller.start() }
    LaunchedEffect(state.saved) { if (state.saved) onDone() }

    Scaffold(
        topBar = {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = onBack) { Text("返回") }
                Spacer(Modifier.weight(1f))
                Text("扫描模拟器", style = MaterialTheme.typography.titleMedium)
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
                        color = if (state.saved || state.autoConfirmed > 0) {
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
                        enabled = !state.loading && !state.saving,
                    ) { Text("重新扫描") }
                    Spacer(Modifier.weight(1f))
                    Button(
                        onClick = { scope.launch { controller.save() } },
                        enabled = state.selectedCount > 0 && !state.saving,
                        modifier = Modifier.height(48.dp),
                    ) {
                        Text(if (state.saving) "保存中…" else "确认 ${state.selectedCount} 个目录")
                    }
                }
            }
        },
    ) { inner ->
        Box(modifier = Modifier.padding(inner).fillMaxSize()) {
            when {
                state.loading -> Column(
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    CircularProgressIndicator()
                    Spacer(Modifier.height(12.dp))
                    Text("正在扫描已安装的模拟器…", style = MaterialTheme.typography.bodyMedium)
                }

                state.error != null -> Column(
                    modifier = Modifier.fillMaxSize().padding(24.dp),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text("扫描失败", style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.height(8.dp))
                    Text(
                        state.error!!,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }

                else -> {
                    val emulators = state.report?.emulators.orEmpty()
                    if (emulators.isEmpty()) {
                        // 手机上没有模拟器时就是这里进来——直接开弹窗，不再绕回主页
                        EmptyState { controller.openCustom() }
                    } else {
                        val now = state.report?.scannedAt ?: 0L
                        LazyColumn(
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = androidx.compose.foundation.layout.PaddingValues(
                                start = 16.dp, end = 16.dp, top = 8.dp, bottom = 8.dp,
                            ),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            items(emulators, key = { it.adapterId }) { e ->
                                EmulatorCard(e, controller, now, formatClock)
                            }
                        }
                    }
                }
            }
        }
    }

    if (state.custom.open) {
        CustomRootDialog(
            state = state.custom,
            onType = controller::selectCustomType,
            onPath = controller::setCustomPath,
            onPick = { scope.launch { controller.pickCustomPath() } },
            onCheck = { scope.launch { controller.checkCustom() } },
            onConfirm = { scope.launch { controller.confirmCustom() } },
            onDismiss = controller::dismissCustom,
        )
    }
}

/**
 * 手动指定目录（v1.24）。
 *
 * 三处刻意的写法：
 * - 先选类型再填路径：存档怎么识别跟着类型走，选错类型会得到"0 个存档"却一切正常
 * - 「检查这个目录」与「确认使用」分开：没跑过探针不许落库，避免把用户的手误当成事实
 * - 认出 0 个存档时按钮改说「仍然添加」：这是把难看的事实摆在按钮上，而不是藏进小字
 */
@Composable
private fun CustomRootDialog(
    state: CustomRootUiState,
    onType: (String) -> Unit,
    onPath: (String) -> Unit,
    onPick: () -> Unit,
    onCheck: () -> Unit,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val checked = state.checked
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("手动指定存档目录", fontWeight = FontWeight.SemiBold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    "选这个目录属于哪个模拟器——存档怎么识别跟着它走。",
                    fontSize = 13.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    state.types.forEach { t ->
                        if (t.adapterId == state.typeId) {
                            Button(onClick = { onType(t.adapterId) }) { Text(t.label) }
                        } else {
                            OutlinedButton(onClick = { onType(t.adapterId) }) { Text(t.label) }
                        }
                    }
                }
                OutlinedTextField(
                    value = state.path,
                    onValueChange = onPath,
                    singleLine = true,
                    label = { Text("目录完整路径") },
                    placeholder = { Text(state.type?.pathHint ?: "/storage/emulated/0/…") },
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedButton(onClick = onPick, modifier = Modifier.fillMaxWidth()) {
                    Text("从文件管理器选择目录")
                }
                Text(
                    "也可以手动填完整路径。目录要先在文件管理器里建好——应用不会替你创建。",
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                state.pickerNote?.let {
                    Text(it, fontSize = 12.sp, color = MaterialTheme.colorScheme.error)
                }

                when {
                    state.checking -> Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(modifier = Modifier.height(16.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("正在检查（会写一个探针文件）…", fontSize = 13.sp)
                    }

                    state.refused != null -> Text(
                        state.refused,
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.error,
                    )

                    checked != null && !checked.usable -> Text(
                        checked.validationMessage ?: "这个目录现在不能用",
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.error,
                    )

                    checked != null -> Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            "探针通过：一级 ${checked.evidence.entryCount} 个条目，" +
                                "认出 ${checked.evidence.saveCount} 个存档",
                            fontSize = 13.sp,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        if (checked.evidence.saveCount == 0) {
                            Text(
                                "一个存档都没认出来。路径没错的话，可能是这个模拟器还没玩过游戏，" +
                                    "或者你选错了模拟器类型。",
                                fontSize = 12.sp,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                        checked.warning?.let {
                            Text(it, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onConfirm, enabled = state.canConfirm && !state.saving) {
                Text(
                    when {
                        state.saving -> "保存中…"
                        state.emptyLooking -> "仍然添加"
                        else -> "确认使用"
                    },
                )
            }
        },
        dismissButton = {
            Row {
                TextButton(
                    onClick = onCheck,
                    enabled = !state.checking && state.path.isNotBlank() && state.typeId != null,
                ) { Text("检查这个目录") }
                TextButton(onClick = onDismiss) { Text("取消") }
            }
        },
    )
}

@Composable
private fun EmptyState(onAddCustom: () -> Unit) {
    Column(
        modifier = Modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text("没有找到支持的模拟器", style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(8.dp))
        Text(
            "装一个 RetroArch 或 PPSSPP 再扫描，或者手动指定存档目录。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(16.dp))
        OutlinedButton(onClick = onAddCustom) { Text("添加自定义模拟器") }
    }
}

@Composable
private fun EmulatorCard(
    e: EmulatorScan,
    controller: ScanController,
    now: Long,
    formatClock: (Long) -> String,
) {
    val state by controller.state.collectAsState()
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
                    Text(e.displayName, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
                    if (e.versionName != null) {
                        Text(
                            "v${e.versionName}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                if (e.usableRoots.size > 1) {
                    val allSelected = e.usableRoots.all {
                        ScanController.keyOf(it.binding) in state.selected
                    }
                    TextButton(onClick = { controller.toggleAll(e.adapterId, !allSelected) }) {
                        Text(if (allSelected) "全不选" else "全选")
                    }
                }
            }

            if (e.error != null) {
                Text(
                    "扫描出错：${e.error}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                )
            }

            if (e.roots.isEmpty() && e.error == null) {
                Text(
                    "没有找到存档目录。先在模拟器里存一次档，或手动指定目录。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                )
            }

            e.roots.forEach { c ->
                RootRow(c, checked = ScanController.keyOf(c.binding) in state.selected, now, formatClock) {
                    controller.toggle(c.binding)
                }
            }
        }
    }
}

@Composable
private fun RootRow(
    c: RootCandidate,
    checked: Boolean,
    now: Long,
    formatClock: (Long) -> String,
    onToggle: () -> Unit,
) {
    val clickable = if (c.usable) Modifier.clickable(onClick = onToggle) else Modifier
    Row(
        modifier = Modifier.fillMaxWidth().then(clickable).padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Checkbox(checked = checked, onCheckedChange = { onToggle() }, enabled = c.usable)
        Column(modifier = Modifier.weight(1f)) {
            // 路径全文是用户判断对错的唯一锚点：不缩写（UI §4.2 第二条）
            Text(c.binding.displayPath.ifEmpty { c.binding.path }, style = MaterialTheme.typography.bodyMedium)
            Spacer(Modifier.height(2.dp))
            Text(
                evidenceLine(c, now, formatClock),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (!c.usable && c.validationMessage != null) {
                Text(
                    c.validationMessage,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            c.warning?.let {
                Text("⚠ $it", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.tertiary)
            }
            if (c.alreadyActive) {
                Text(
                    "已启用",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        }
    }
}

/** "7 个文件夹 · 0 个存档 · 今天 11:54"——证据行，让"0 个存档"也能被确认为正确。 */
private fun evidenceLine(c: RootCandidate, now: Long, formatClock: (Long) -> String): String {
    val e = c.evidence
    val time = RelativeTime.evidence(now, e.latestModifiedAt, formatClock)
    return "${e.entryCount} 个条目 · ${e.saveCount} 个存档 · $time"
}
