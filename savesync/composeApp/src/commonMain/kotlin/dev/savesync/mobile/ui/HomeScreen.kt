package dev.savesync.mobile.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.unit.sp

/**
 * 主页（UI §4.2）：**启动即主页，不走向导**。
 *
 * 三项待办是「建议顺序」不是「强制顺序」——未完成项高亮、完成项打勾，但都不拦路。
 * 所有状态来自 [HomeData]（事实表投影），这里不做任何乐观显示。
 */
@Composable
fun HomeScreen(
    state: HomeData,
    now: Long,
    formatClock: (Long) -> String = { "" },
    /** 本地日历日序号：判"今天/昨天"用，不能按"相隔 24 小时"判（见 [RelativeTime.evidence]）。 */
    localDayIndex: (Long) -> Long = { it / 86_400_000L },
    /** 本机完整 deviceId；非空时在顶部显示短 ID，方便对照云端版本来自哪台设备。 */
    deviceId: String = "",
    syncing: Boolean = false,
    syncingLabel: String? = null,
    onConnectCloud: () -> Unit = {},
    onScan: () -> Unit = {},
    onAddCustom: () -> Unit = {},
    /** 改某个模拟器的目录：带上它的 emulatorId、当前绝对路径、显示名，进独立的改目录页（v1.26）。 */
    onEditRoot: (String, String, String) -> Unit = { _, _, _ -> },
    /** 换机下拉（UI §4.9）：云端有、本机没有的存档。 */
    onRestore: () -> Unit = {},
    onSyncAll: () -> Unit = {},
    onSyncOne: (String) -> Unit = {},
    onToggleAuto: (Boolean) -> Unit = {},
    onSettings: () -> Unit = {},
) {
    Scaffold(
        topBar = {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("存档同步", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                    // 本机 ID（短格式，与云端版本列表一致）：换机恢复时用它认出哪台设备传的版本。
                    // deviceId 为空（未注入/降级）时整行不显示，不摆一个假的 "未知"
                    val localShort = DeviceLabel.shortId(deviceId)
                    if (localShort.isNotEmpty()) {
                        Text(
                            "本机 ID：$localShort",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                TextButton(onClick = onSettings) { Text("设置") }
            }
        },
        bottomBar = {
            Column(modifier = Modifier.padding(16.dp)) {
                if (!state.ready && !state.loading) {
                    Text(
                        missingHint(state),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(bottom = 6.dp),
                    )
                }
                // 底部 = 数据往返的两个方向：上（同步存档，主）/ 下（从云端恢复，次）。
                // 恢复在换机场景是第一件要做的事，所以它必须一直在，且不能只在
                // 列表非空时出现——新设备列表空空如也时，恰恰最需要它。
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedButton(
                        onClick = onRestore,
                        modifier = Modifier.height(56.dp),
                    ) {
                        Text("从云端恢复")
                    }
                    Spacer(Modifier.width(12.dp))
                    Button(
                        onClick = onSyncAll,
                        enabled = state.ready && !syncing,
                        modifier = Modifier.weight(1f).height(56.dp),
                    ) {
                        Text(
                            when {
                                syncing -> syncingLabel ?: "同步中…"
                                state.pendingTotal > 0 -> "同步存档（${state.pendingTotal}）"
                                else -> "同步存档"
                            }
                        )
                    }
                }
            }
        },
    ) { inner ->
        Column(
            modifier = Modifier
                .padding(inner)
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp),
        ) {
            CloudLine(state, onConnectCloud)
            Spacer(Modifier.height(8.dp))
            RhythmBar(state, now, syncing, onToggleAuto)
            // 坏掉的根必须先于列表出现：否则用户只看到"N 个存档"变成 0，以为档没了
            BrokenBanner(state.brokenRows, onScan)
            Spacer(Modifier.height(16.dp))

            when {
                state.loading -> Box(Modifier.fillMaxWidth().height(120.dp), Alignment.Center) {
                    CircularProgressIndicator()
                }

                state.error != null -> Text(
                    state.error!!,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                )

                state.rows.isEmpty() -> ChecklistCard(state, onConnectCloud, onScan, onAddCustom)

                else -> {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        state.rows.forEach { row ->
                            EmulatorRowCard(
                                row = row,
                                now = now,
                                formatClock = formatClock,
                                localDayIndex = localDayIndex,
                                syncing = syncing,
                                onSyncOne = { onSyncOne(row.emulatorId) },
                                // 「改」= 改这个模拟器的存档目录（v1.26）。现在进独立页，只针对这一个模拟器，
                                // 不再复用扫描页（那会在背景里列出一堆无关的模拟器）
                                onEdit = { onEditRoot(row.emulatorId, row.absolutePath, row.displayName) },
                            )
                            HorizontalDivider(
                                color = MaterialTheme.colorScheme.outlineVariant,
                                modifier = Modifier.padding(start = 16.dp),
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            // 这两个都是"维护这一屏列表"的动作：一个全机重扫，一个手动补一个。
                            // 「从云端恢复」不在这里（v1.34）——它是数据搬运（云端→本机），
                            // 与底部的「同步存档」才是一对；和三步引导里"扫描模拟器"并排，
                            // 会被读成"再扫一遍"的同类动作。
                            TextButton(onClick = onAddCustom) { Text("添加自定义") }
                            TextButton(onClick = onScan) { Text("重新扫描") }
                            Spacer(Modifier.weight(1f))
                        }
                    }
                }
            }
        }
    }
}

/**
 * 坏掉的根（v1.21）：确认过、现在探针不通过。
 *
 * 用 `errorContainer` 而不是普通提示色：这是"同步会静默跳过你的存档"级别的事实，
 * 与"还没连云盘"那种待办不是同一类。文案必须说清**已确认的目录现在打不开**，
 * 而不是笼统的"出错了"——否则用户会去查云盘、查网络，唯独不会想到目录。
 */
@Composable
private fun BrokenBanner(rows: List<EmulatorRow>, onScan: () -> Unit) {
    if (rows.isEmpty()) return
    Surface(
        color = MaterialTheme.colorScheme.errorContainer,
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
    ) {
        Column(modifier = Modifier.padding(start = 12.dp, end = 12.dp, top = 10.dp)) {
            Text(
                "有 ${rows.size} 个存档目录现在打不开，同步会跳过它们",
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onErrorContainer,
            )
            rows.take(2).forEach { r ->
                Spacer(Modifier.height(2.dp))
                Text(
                    "${r.displayName} · ${r.path}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                )
                Text(
                    r.note ?: "目录不可用",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                )
            }
            TextButton(onClick = onScan) { Text("重新扫描并确认") }
        }
    }
}

/** 顶部一行：连没连云盘 + 云端存档数（UI §4.2 态 B 的第一行）。 */
@Composable
private fun CloudLine(state: HomeData, onConnect: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(8.dp)
                .background(
                    color = if (state.cloudConfigured) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.outline,
                    shape = CircleShape,
                ),
        )
        Spacer(Modifier.width(8.dp))
        Text(
            // 云端存档数是"上次测试连接"时的旧测量，同步过之后就不成立了——
            // 具体口径见 CloudLineText，不要在这里就地拼字符串
            text = CloudLineText.of(
                configured = state.cloudConfigured,
                remoteCount = state.remoteCount,
                measuredAt = state.cloudMeasuredAt,
                lastFullSuccessAt = state.lastFullSuccessAt,
            ),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
        // 与模拟器行的「修改存档目录」对称（v1.33）：单个"改"字看不出改的是什么，
        // 而这行左边只有状态文字（"已连接 · 云端 12 份存档版本"），不写对象就得靠猜。
        TextButton(onClick = onConnect) {
            Text(if (state.cloudConfigured) "修改云盘" else "连接")
        }
    }
}

/** 节奏带（UI §4.2）：文案由 [RhythmText] 决定，右侧是总闸。 */
@Composable
private fun RhythmBar(state: HomeData, now: Long, syncing: Boolean, onToggleAuto: (Boolean) -> Unit) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant,
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = if (syncing) "同步中… ${state.pendingTotal.takeIf { it > 0 }?.let { "剩 $it" } ?: ""}".trim()
                else state.rhythm(now),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            Text("自动", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.width(6.dp))
            Switch(checked = state.autoSyncEnabled, onCheckedChange = onToggleAuto, enabled = !syncing)
        }
    }
}

@Composable
private fun ChecklistCard(
    state: HomeData,
    onConnectCloud: () -> Unit,
    onScan: () -> Unit,
    onAddCustom: () -> Unit,
) {
    Surface(
        color = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(16.dp),
        tonalElevation = 1.dp,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column {
            StepRow(
                index = 1,
                title = "连接云盘",
                hint = if (state.cloudConfigured) "已连接" else "填 WebDAV 地址与应用密码，零部署",
                done = state.cloudConfigured,
                onClick = onConnectCloud,
            )
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            StepRow(
                index = 2,
                title = "扫描已安装模拟器",
                hint = "自动找出 RetroArch / PPSSPP 及其存档目录，逐个确认",
                done = false,
                onClick = onScan,
            )
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            StepRow(
                index = 3,
                title = "添加自定义模拟器",
                hint = "扫描不到的，手动指定存档目录",
                done = false,
                optional = true,
                onClick = onAddCustom,
            )
        }
    }
}

@Composable
private fun StepRow(
    index: Int,
    title: String,
    hint: String,
    done: Boolean,
    onClick: () -> Unit,
    optional: Boolean = false,
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .width(28.dp)
                .height(28.dp)
                .background(
                    color = if (done) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.surfaceVariant,
                    shape = RoundedCornerShape(14.dp),
                ),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = if (done) "✓" else index.toString(),
                fontSize = 13.sp,
                color = if (done) MaterialTheme.colorScheme.onPrimary
                else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(title, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
                if (optional) {
                    Spacer(Modifier.width(6.dp))
                    Text(
                        "可选",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Spacer(Modifier.height(2.dp))
            Text(hint, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.width(8.dp))
        // 标题已经写着"连接云盘"，按钮不必重复"云盘"二字；只把含糊的"改"换成动作
        TextButton(onClick = onClick) { Text(if (done) "修改" else "去") }
    }
}

/** 一行 = 一个模拟器（UI §4.2.2 的 dp 规格：路径优先折行、按钮 48dp）。 */
@Composable
private fun EmulatorRowCard(
    row: EmulatorRow,
    now: Long,
    formatClock: (Long) -> String,
    localDayIndex: (Long) -> Long,
    syncing: Boolean,
    onSyncOne: () -> Unit,
    onEdit: () -> Unit,
) {
    Surface(
        color = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(12.dp),
        tonalElevation = 1.dp,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                // 标题可压缩：右侧「同步」「修改存档目录」文案较长，窄屏时让标题先让步、按钮不被挤掉
                Text(
                    row.displayName,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = onSyncOne, enabled = !syncing && row.state != RowState.UNKNOWN) {
                    Text("同步")
                }
                TextButton(onClick = onEdit) { Text("修改存档目录") }
            }
            // 路径全文：优先折行，不省略（UI §4.2 第二条）
            Text(
                row.path + if (row.rootCount > 1) "（${row.rootCount} 个目录）" else "",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            // 坏掉的根：原样展示探针给的原因，不翻译成"出错了"
            if (row.needsReconfirm && row.note != null) {
                Text(
                    row.note!!,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            Spacer(Modifier.height(4.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    evidence(row, now, formatClock, localDayIndex),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                StatusDot(row.state)
            }
        }
    }
}

@Composable
private fun StatusDot(state: RowState) {
    val color = when (state) {
        RowState.SYNCED -> MaterialTheme.colorScheme.primary
        RowState.PENDING -> MaterialTheme.colorScheme.tertiary
        RowState.ERROR -> MaterialTheme.colorScheme.error
        RowState.UNKNOWN -> MaterialTheme.colorScheme.outline
    }
    val label = when (state) {
        RowState.SYNCED -> "已同步"
        RowState.PENDING -> "待上传"
        RowState.ERROR -> "出错"
        RowState.UNKNOWN -> "未确认"
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(8.dp).background(color, CircleShape))
        Spacer(Modifier.width(4.dp))
        Text(label, style = MaterialTheme.typography.labelSmall, color = color)
    }
}

private fun evidence(
    row: EmulatorRow,
    now: Long,
    formatClock: (Long) -> String,
    localDayIndex: (Long) -> Long,
): String {
    val parts = mutableListOf<String>()
    // 存档数分两种口径：即时存档默认不上传，混在一起用户拿去对云端永远对不上
    val syncable = row.saveCount - row.localOnlySaveCount
    when {
        row.localOnlySaveCount == 0 -> parts += "${row.saveCount} 个存档"
        syncable > 0 -> {
            parts += "$syncable 个游戏存档"
            parts += "${row.localOnlySaveCount} 个即时存档"
        }
        else -> parts += "${row.localOnlySaveCount} 个即时存档"
    }
    if (row.pendingCount > 0) parts += "${row.pendingCount} 个待上传"
    parts += RelativeTime.evidence(now, row.latestModifiedAt, formatClock, localDayIndex)
    return parts.joinToString(" · ")
}

private fun missingHint(state: HomeData): String = when {
    !state.cloudConfigured && state.rows.isEmpty() -> "还差：连接云盘、确认存档目录"
    !state.cloudConfigured -> "还差：连接云盘"
    state.rows.isEmpty() -> "还差：确认存档目录"
    // 有绑定但一个都写不进去：按钮置灰是对的，但不能只说"还差"，得说清是目录坏了
    !state.hasWritableRoot -> "存档目录现在都打不开，按上方提示重新扫描"
    else -> ""
}
