package dev.savesync.mobile.ui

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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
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
import dev.savesync.mobile.sync.PendingEntry
import kotlinx.coroutines.launch

/**
 * 待确认删除（v1.67）：把主页那个"2 个待确认删除"变成能看懂、能收口的一页。
 *
 * 这一页存在的唯一理由：**那个数字以前没有出口**。它来自"快照里记过、磁盘上没有了"，
 * 而同步只负责上下传，不替人做删除决定，于是每轮对账都算出同一个数，永远不归零
 * （K80 上挂了半个月，用户以为"还有 2 个没传完"）。
 *
 * 两种处境两个动作，绝不能合成一个按钮：
 * - 云端没版本 → 「清理记录」：只删本机那一行记录，**不碰任何文件**；
 * - 云端有版本 → 「从云端恢复」：走换机恢复那条路（那边默认已勾"本地没有"的项）。
 */
@Composable
fun PendingScreen(
    controller: PendingController,
    onBack: () -> Unit,
    onRestoreCloud: () -> Unit,
    formatDateTime: (Long) -> String = { "" },
) {
    val state by controller.state.collectAsState()
    val scope = rememberCoroutineScope()
    /** 待确认的清理动作；null = 没弹窗。带上要清的那几条，确认框里逐个念出来。 */
    var confirm by remember { mutableStateOf<List<PendingEntry>?>(null) }

    LaunchedEffect(Unit) { controller.start() }

    Scaffold(
        topBar = {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // 与「从云端恢复」页同一套表头：返回在左、标题靠右，两页来回切不跳位置
                TextButton(onClick = onBack) { Text("返回") }
                Spacer(Modifier.weight(1f))
                Text("待确认删除", style = MaterialTheme.typography.titleMedium)
            }
        },
        bottomBar = {
            // 只在"确实有云端没有版本的条目"时出现。云端有版本的那些只能恢复，
            // 把它们混进一个"全部清理"里，等于一条命令删掉可恢复的档
            if (state.clearable.isNotEmpty()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Button(
                        onClick = { confirm = state.clearable },
                        enabled = !state.clearing,
                        modifier = Modifier.fillMaxWidth().height(52.dp),
                    ) {
                        Text(
                            if (state.clearing) "清理中…"
                            else "清理 ${state.clearable.size} 条记录"
                        )
                    }
                    Text(
                        // 别写"云端没有这些槽位的版本"（v1.67 真机改）：文件还在的条目云端往往**有**版本，
                        // 那句话会让用户以为清理顺手删了云端，或者反过来以为不必清理
                        "只清本机的记录：本地文件不会被删，云端版本也照旧保留",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
            }
        },
    ) { padding ->
        Column(modifier = Modifier.fillMaxSize().padding(padding)) {
            Explanation()

            when {
                state.loading -> Box(Modifier.fillMaxWidth().padding(32.dp), Alignment.Center) {
                    CircularProgressIndicator()
                }

                state.error != null -> Text(
                    state.error!!,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(horizontal = 16.dp),
                )

                else -> {
                    state.report?.let { report ->
                        if (report.allGoneRoots.isNotEmpty()) {
                            AllGoneWarning(report.allGoneRoots)
                        }
                        if (report.missingRoots.isNotEmpty()) {
                            MissingRoots(report.missingRoots)
                        }
                    }
                    state.message?.let {
                        Text(
                            it,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                        )
                    }
                    if (state.isEmpty) {
                        Text(
                            "没有待确认的槽位",
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.padding(16.dp),
                        )
                    } else {
                        LazyColumn(
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            items(state.entries, key = { it.key + it.rootPath }) { e ->
                                PendingRow(
                                    entry = e,
                                    busy = state.clearing,
                                    formatDateTime = formatDateTime,
                                    onClear = { confirm = listOf(e) },
                                    onRestore = onRestoreCloud,
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    confirm?.let { targets ->
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text("清理 ${targets.size} 条记录？") },
            text = {
                Column {
                    Text(
                        "这些槽位本机同步记录里还留着，但现在认不出对应的存档了。" +
                            "清理只删掉本机的这条记录：本地文件不会被删，云端版本也照旧保留" +
                            "（以后可以从「从云端恢复」页取回）。"
                    )
                    Spacer(Modifier.height(8.dp))
                    targets.take(5).forEach {
                        Text("· ${it.displayName}", style = MaterialTheme.typography.bodySmall)
                    }
                    if (targets.size > 5) {
                        Text("…等 ${targets.size} 条", style = MaterialTheme.typography.bodySmall)
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirm = null
                        scope.launch {
                            if (targets.size == 1) controller.clear(targets.first())
                            else controller.clearAllClearable()
                        }
                    },
                ) { Text("清理") }
            },
            dismissButton = {
                TextButton(onClick = { confirm = null }) { Text("取消") }
            },
        )
    }
}

@Composable
private fun Explanation() {
    Text(
        "主页上的「待确认删除」就是这里：本机记录里还认得这个存档，但这台机器现在认不出它了" +
            "——可能文件被删了，也可能只是配对的 ROM 被移走、设置变了。" +
            "它不会是「还没传完」：同步不会自己处理这种情况，所以一直挂着等你决定。",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
    )
}

@Composable
private fun AllGoneWarning(paths: List<String>) {
    Surface(
        color = MaterialTheme.colorScheme.tertiaryContainer,
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Text(
                "这个目录里的存档一个都没认出来",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onTertiaryContainer,
            )
            paths.forEach {
                Text(
                    it,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onTertiaryContainer,
                )
            }
            Text(
                "整批消失通常不是删档，而是设置或路径变了（例如 melonDS 关掉了 " +
                    "\"Save next to ROM file\"、ROM 被移走，或者 RetroArch 的存档没有按核心" +
                    "分文件夹排序）。先去原来的设置/目录看一眼，" +
                    "确认真的不要了再清理——清理会把这批同步记录一起抹掉。",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onTertiaryContainer,
            )
        }
    }
}

@Composable
private fun MissingRoots(paths: List<String>) {
    Surface(
        color = MaterialTheme.colorScheme.errorContainer,
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Text(
                "有目录现在打不开，里面的槽位没列出来",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onErrorContainer,
            )
            paths.forEach {
                Text(
                    it,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                )
            }
            Text(
                "目录打不开和存档被删在这份记录里长得一样。先修好目录（插卡 / 改回路径 / 重新指定），" +
                    "再来这里——否则清掉的可能是还好好躺在那儿的档。",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onErrorContainer,
            )
        }
    }
}

@Composable
private fun PendingRow(
    entry: PendingEntry,
    busy: Boolean,
    formatDateTime: (Long) -> String,
    onClear: () -> Unit,
    onRestore: () -> Unit,
) {
    Surface(
        color = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(16.dp),
        tonalElevation = 1.dp,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            // v1.82：库命中时主标题显示游戏名，副标题保留槽位原名（用户要能对上文件）。
            Text(
                entry.resolvedName,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Medium,
            )
            if (entry.nameResolved != null) {
                Text(
                    entry.displayName,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(
                "${entry.emulatorName} · ${entry.rootPath}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                statusLine(entry),
                style = MaterialTheme.typography.bodySmall,
                color = if (entry.hasCloudCopy) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
            entry.lastSyncedAt?.let {
                Text(
                    "上次同步：${formatDateTime(it)}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.height(8.dp))
            HorizontalDivider()
            Spacer(Modifier.height(4.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    when {
                        entry.canRestore -> "云端还有版本，可以恢复"
                        // 文件还在时最该说的不是"能不能清"，而是"清它不会删东西、以及怎么让它自己好"。
                        // 不写具体动作（v1.71）：成因有两类——配对的 ROM 被移走（melonDS）、
                        // 存档布局不符合支持范围（RetroArch 平铺）。写死"把 ROM 放回去"对后一类是错的，
                        // 逐类给指引放在主页那张卡上
                        entry.filePresent ->
                            "文件还在，不会被删除；目录或模拟器设置改好之后会自动重新认出"
                        else -> "只有一条记录，没有可恢复的版本"
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(8.dp))
                if (entry.canRestore) {
                    OutlinedButton(onClick = onRestore) { Text("从云端恢复") }
                } else {
                    OutlinedButton(onClick = onClear, enabled = entry.canClearRecord && !busy) {
                        Text("清理记录")
                    }
                }
            }
        }
    }
}

private fun statusLine(e: PendingEntry): String = buildString {
    // 判"消失"用的是"适配器还认不认得"，所以必须把"文件其实还在"这种情形单独说清：
    // 否则用户看着一条"文件明明还在"的记录去点清理，会以为自己在删存档
    append(if (e.filePresent) "文件还在，但这里认不出它" else "本地已删除")
    append(
        when {
            e.cloudVersions > 0 -> " · 云端有 ${e.cloudVersions} 个版本"
            e.cloudVersions == 0 -> " · 云端没有版本"
            // -1：断网 / 云盘没连。绝不能写成"云端没有"——那正好是允许清理的前提
            else -> " · 云端版本数未知（未连接云盘）"
        }
    )
}
