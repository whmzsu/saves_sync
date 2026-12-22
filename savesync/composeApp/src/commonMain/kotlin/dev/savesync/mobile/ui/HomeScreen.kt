package dev.savesync.mobile.ui

import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.savesync.mobile.emulator.WholeDirAdapter
import dev.savesync.mobile.sync.SyncProgress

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
    /** 同步实时进度（v0.3.48）：仅在 [syncing] 期间由回调写入；null 时退回阶段标签/「同步中…」。 */
    syncProgress: SyncProgress? = null,
    /** 已请求停止、当前传输收尾中（v0.3.49）：取消按钮禁用并显示「正在停止…」。 */
    syncingStopping: Boolean = false,
    /** 上一轮同步被用户停止后的节奏带文案（v0.3.49）：显示到下次同步开始。 */
    syncStoppedText: String? = null,
    /** 请求在阶段边界停止同步（v0.3.49）。 */
    onCancelSync: () -> Unit = {},
    onConnectCloud: () -> Unit = {},
    onScan: () -> Unit = {},
    onAddCustom: () -> Unit = {},
    /** 改某个模拟器的目录：带上它的 emulatorId、当前绝对路径、显示名，进独立的改目录页（v1.26）。 */
    onEditRoot: (String, String, String) -> Unit = { _, _, _ -> },
    /**
     * 移除某个模拟器（v1.37）：只撤本机绑定，本地存档与云端版本都不动。
     *
     * 每种模拟器都要有入口——以前只有「加」没有「减」，一个配错的目录会永远留在列表里，
     * 自定义目录的名字还会被永久占住（名字即身份）。
     */
    onRemove: (EmulatorRow) -> Unit = {},
    /** 换机下拉（UI §4.9）：云端有、本机没有的存档。 */
    onRestore: () -> Unit = {},
    /**
     * 「N 个待确认删除」点进来（v1.67）。
     *
     * 以前这个数只能看不能点：它是"快照里记过、磁盘上没了"的槽位，同步不会替人做删除决定，
     * 于是每轮对账都算出同一个数、永远不归零。参数是 emulatorId（那一行是哪个模拟器）。
     */
    onPending: (String) -> Unit = {},
    onSyncAll: () -> Unit = {},
    onSyncOne: (String) -> Unit = {},
    onToggleAuto: (Boolean) -> Unit = {},
    onSettings: () -> Unit = {},
) {
    // 「移除」要先问一次：它是这一屏唯一会改变"同步哪些目录"的动作，误触的代价是
    // "以为还在同步、其实早就没同步了"——这类失败最晚才被发现。
    var pendingRemove by remember { mutableStateOf<EmulatorRow?>(null) }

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
                    // v0.3.49：同步中给显式「取消」，已请求停止后禁用并显示「正在停止…」。
                    // 阶段边界才生效：当前传输完整跑完才停，不中途掐断 HTTP 流或写盘。
                    if (syncing) {
                        TextButton(
                            onClick = onCancelSync,
                            enabled = !syncingStopping,
                            modifier = Modifier.height(56.dp),
                        ) { Text(ProgressText.homeCancelLabel(syncingStopping)) }
                        Spacer(Modifier.width(8.dp))
                    }
                    Button(
                        onClick = onSyncAll,
                        enabled = state.ready && !syncing,
                        modifier = Modifier.weight(1f).height(56.dp),
                    ) {
                        Text(
                            // v0.3.48：同步中按钮固定「同步中…」；具体进度句在节奏带那一行。
                            // 还没进同步（首次相遇预检）时沿用阶段标签「检查云端…」。
                            // 按钮上**不带数字**（v1.66）：原来印的是 `pendingDelete` 的总数
                            // （`同步存档（2）`），点下去并不会处理那 2 个——同步只上下传，
                            // 不替用户决定删不删。数字挂在这儿，用户就会一直等它归零（K80 真事）。
                            // 待确认的条数在卡片上写着，那里才有上下文。
                            ProgressText.homeButtonLabel(syncing, syncProgress, syncingLabel),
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
            RhythmBar(
                state, now, syncing, syncProgress, syncingLabel, onToggleAuto,
                syncingStopping = syncingStopping, syncStoppedText = syncStoppedText,
                transfers = syncProgress?.transferOrdinal ?: 0,
            )
            // 坏掉的根必须先于列表出现：否则用户只看到"N 个存档"变成 0，以为档没了
            BrokenBanner(state.brokenRoots, onScan)
            // 并列版本（v1.76）：不主动去恢复页就永远发现不了的事，主页得提一句
            ParallelBanner(state, onRestore)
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
                                onRemove = { pendingRemove = row },
                                onPending = { onPending(row.emulatorId) },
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

    pendingRemove?.let { row ->
        RemoveDialog(
            row = row,
            onDismiss = { pendingRemove = null },
            onConfirm = {
                pendingRemove = null
                onRemove(row)
            },
        )
    }
}

/**
 * 「移除这个模拟器」的确认框（v1.37）。
 *
 * 必须逐条说清**不动什么**：用户点"移除"时最怕的是"会不会把存档删了"。
 * 三件事各自成立——本地文件不删、云端版本不删、只是这台设备不再同步它。
 * 自定义目录还要多说一句名字被释放：名字即身份，用户靠这句话才敢放心重加。
 */
@Composable
private fun RemoveDialog(row: EmulatorRow, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    val custom = WholeDirAdapter.isCustomEmulatorId(row.emulatorId)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("移除「${row.displayName}」？") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    if (row.rootCount > 1) {
                        "这台设备以后不再同步这 ${row.rootCount} 个目录。本地存档文件不会被删除，云端版本也都还在。"
                    } else {
                        "这台设备以后不再同步这个目录。本地存档文件不会被删除，云端版本也都还在。"
                    },
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    row.path,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    if (custom) {
                        "名字「${row.displayName}」会被释放，可以再用。想要回来：重新添加同名目录，" +
                            "云端那批版本会重新对上。"
                    } else {
                        "想要回来：重新扫描并确认这个模拟器即可。"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text("移除", color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

/**
 * 坏掉的根（v1.21；v1.46 起逐根列出）。
 *
 * 用 `errorContainer` 而不是普通提示色：这是"同步会静默跳过你的存档"级别的事实，
 * 与"还没连云盘"那种待办不是同一类。文案必须说清**已确认的目录现在打不开**，
 * 而不是笼统的"出错了"——否则用户会去查云盘、查网络，唯独不会想到目录。
 *
 * 按根列出而不是按模拟器：RetroArch 有 `saves/` 与 `states/` 两个根，
 * 只有 `states/` 坏掉时，按模拟器报会被"另一个根还好好的"吞掉。
 */
@Composable
private fun BrokenBanner(roots: List<BrokenRootRow>, onScan: () -> Unit) {
    if (roots.isEmpty()) return
    Surface(
        color = MaterialTheme.colorScheme.errorContainer,
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
    ) {
        Column(modifier = Modifier.padding(start = 12.dp, end = 12.dp, top = 10.dp)) {
            Text(
                "有 ${roots.size} 个存档目录现在打不开，同步会跳过它们",
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onErrorContainer,
            )
            roots.take(2).forEach { r ->
                Spacer(Modifier.height(2.dp))
                Text(
                    listOfNotNull(r.displayName, r.label, r.path).joinToString(" · "),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                )
                Text(
                    r.note,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                )
            }
            TextButton(onClick = onScan) { Text("重新扫描并确认") }
        }
    }
}

/**
 * 「N 个存档在云端有两份不同内容」（v1.76）。
 *
 * 与 [BrokenBanner] 同位置、不同语义：坏根是**故障**（红），这条是**需要人来挑一次**（tertiary）。
 * 文案由 [ParallelHintText] 决定，这里只管画——判据不许在 composable 里就地拼。
 */
@Composable
private fun ParallelBanner(state: HomeData, onRestore: () -> Unit) {
    val text = ParallelHintText.of(
        configured = state.cloudConfigured,
        conflictSlots = state.conflictSlots,
        lastResult = state.lastResult,
        // 与 CloudLineText 同一条判据：同步发生在测量之后就说明这个数是旧账
        stale = state.lastFullSuccessAt?.let { it > state.cloudMeasuredAt } ?: false,
    ) ?: return
    Surface(
        color = MaterialTheme.colorScheme.tertiaryContainer,
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
    ) {
        Column(modifier = Modifier.padding(start = 12.dp, end = 12.dp, top = 10.dp)) {
            Text(
                text,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onTertiaryContainer,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                ParallelHintText.DETAIL,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onTertiaryContainer,
            )
            TextButton(onClick = onRestore) { Text("去挑一版") }
        }
    }
}

/** 顶部一行：连没连云盘 + 云端存档数（UI §4.2 态 B 的第一行）。 */
@Composable
private fun CloudLine(state: HomeData, onConnect: () -> Unit) {    Row(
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
            // 云端存档数可能是旧测量（同步成功才回写、且不是每轮都重数）——
            // 新旧口径见 CloudLineText，不要在这里就地拼字符串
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
private fun RhythmBar(
    state: HomeData,
    now: Long,
    syncing: Boolean,
    syncProgress: SyncProgress?,
    syncingLabel: String?,
    onToggleAuto: (Boolean) -> Unit,
    syncingStopping: Boolean = false,
    syncStoppedText: String? = null,
    transfers: Int = 0,
) {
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
                // 原来这里是"同步中… 剩 N"，N 取的是待确认删除数——同步进度里混进一个
                // 跟同步无关的数，读起来像"还剩 2 个没传完"（v1.66 去掉）。
                // v0.3.48：同步中显示实时进度句（数量口径，见 ProgressText）；未同步时照旧是节奏文案
                text = ProgressText.homeSyncLine(
                    syncing, syncProgress, syncingLabel, state.rhythm(now),
                    stoppedText = syncStoppedText, stopping = syncingStopping, transfers = transfers,
                ),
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
                hint = "自动找出手机上已装的模拟器及其存档目录，逐个确认",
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
    onRemove: () -> Unit,
    onPending: () -> Unit,
) {
    Surface(
        color = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(12.dp),
        tonalElevation = 1.dp,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                // 标题可压缩：右侧三个动作文案较长，窄屏时让标题先让步（超长名字省略，路径下面有全文）、
                // 按钮不被挤掉。三个按钮统一收紧内边距，省下的宽度全给标题
                Text(
                    row.displayName,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                val dense = PaddingValues(horizontal = 6.dp)
                // v0.54：只禁用"打不开"的行；"未同步"（刚确认、还没跑过第一轮）放行，
                // 否则用户刚在扫描页确认完，回主页连单独同步这一家都点不了
                TextButton(
                    onClick = onSyncOne,
                    enabled = !syncing && row.state != RowState.BROKEN,
                    contentPadding = dense,
                ) {
                    Text("同步")
                }
                TextButton(onClick = onEdit, contentPadding = dense) { Text("修改存档目录") }
                // 移除放在最后、用错误色：它是这一行唯一不可撤销的动作（撤了不会自动回来）
                TextButton(onClick = onRemove, contentPadding = dense) {
                    Text("移除", color = MaterialTheme.colorScheme.error)
                }
            }
            // 路径全文：优先折行，不省略（UI §4.2 第二条）。
            // 多根时逐条列出并带上用途（v1.46）：RetroArch 的 `states/` 排在第二行，
            // 只显示第一个路径的话，第二个根坏掉在界面上完全看不出来
            if (row.roots.size > 1) {
                row.roots.forEach { root ->
                    Text(
                        text = buildString {
                            append(listOfNotNull(root.label, root.path).joinToString(" · "))
                            append(
                                when {
                                    // v0.54：后缀前留一个空格——紧贴路径时像路径本身的一部分
                                    !root.writable -> " （打不开）"
                                    // v1.68：新加的根没参与过任何一轮同步。卡片是绿点（模拟器级），
                                    // 只看颜色会以为这行也在传——必须在路径上点名
                                    !root.everSynced -> " （还没同步过）"
                                    else -> ""
                                }
                            )
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = if (root.writable) {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        } else {
                            MaterialTheme.colorScheme.error
                        },
                    )
                    // 根级说明紧跟它自己那一条路径（v1.71）：RetroArch 布局不符时下面写
                    // "N 个存档是平铺的、没采集"。放在整块末尾会分不清是哪个根的
                    root.layoutNotice?.let { notice ->
                        Text(
                            notice,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.tertiary,
                        )
                    }
                }
            } else {
                Text(
                    text = row.path + if (row.roots.firstOrNull { !it.everSynced && it.writable } != null) {
                        " （还没同步过）"
                    } else {
                        ""
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                row.roots.firstOrNull()?.layoutNotice?.let { notice ->
                    Text(
                        notice,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.tertiary,
                    )
                }
            }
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
            // 待确认删除做成可点的一行（v1.67）：以前它只出现在上面那行小字里，
            // 既没人知道点哪儿，也没人知道点进去能做什么——那 2 个数字就这么挂了半个月
            if (row.pendingCount > 0) {
                Spacer(Modifier.height(2.dp))
                Text(
                    "${row.pendingCount} 个待确认删除 · 点这里处理",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.tertiary,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(onClick = onPending)
                        .padding(vertical = 2.dp),
                )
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
        // 打不开 = 红色故障（与"出错"同色，用文案区分）；未同步只是还没跑过第一轮，灰色
        RowState.BROKEN -> MaterialTheme.colorScheme.error
        RowState.NOT_SYNCED -> MaterialTheme.colorScheme.outline
    }
    // v1.64：PENDING 这个数来自 `pendingDelete`——本地存档消失了、云端那份先留着等用户决定，
    // 跟"上传"正好相反。原来写"待上传"，用户就一直在等它自己传上去（真机 K80 上等了半小时）。
    // v0.54："未确认"改成"未同步"——原来的词和扫描页的"确认目录"撞词，刚确认完回来像没保存
    val label = when (state) {
        RowState.SYNCED -> "已同步"
        RowState.PENDING -> "待确认"
        RowState.ERROR -> "出错"
        RowState.BROKEN -> "打不开"
        RowState.NOT_SYNCED -> "未同步"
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
    // 存档数分两种口径：即时存档（v1.45 起也上传，但带架构/系统标签、恢复默认只列同构的），
    // 混在一起用户拿去对云端"可恢复的版本数"永远对不上
    val battery = row.saveCount - row.stateSaveCount
    when {
        row.stateSaveCount == 0 -> parts += "${row.saveCount} 个存档"
        battery > 0 -> {
            parts += "$battery 个游戏存档"
            parts += "${row.stateSaveCount} 个即时存档"
        }
        else -> parts += "${row.stateSaveCount} 个即时存档"
    }
    // 「待确认删除」**不在这行里**（v1.67）：它是个能点进去处理的入口，混在这串小字里
    // 只会被当成又一个统计数字（真机上用户就是这么理解"2 个待确认删除"的）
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
