package dev.savesync.mobile.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.savesync.mobile.emulator.WholeDirAdapter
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
    /**
     * 进页面是否立刻扫一遍（v1.65）。
     *
     * 首页的「扫描」要扫；「添加自定义」不要——它只要弹窗，背后扫一遍既没人要，也让人以为
     * "点一下添加，它自己乱扫"。false 时页面停在"还没扫描"，用户想扫再点「重新扫描」。
     */
    autoScan: Boolean = true,
    formatClock: (Long) -> String = { "" },
    /** 本地日历日序号：判"今天/昨天"用（见 [RelativeTime.evidence]），不按相隔 24 小时判。 */
    localDayIndex: (Long) -> Long = { it / 86_400_000L },
) {
    val state by controller.state.collectAsState()
    val scope = rememberCoroutineScope()

    LaunchedEffect(Unit) { if (autoScan) controller.start() else controller.skipInitialScan() }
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
                // 页级汇总（v0.54 / 0.3.32）：默认全选下，这是用户唯一能看出"将启用哪几家"的地方。
                // 没扫过 / 扫描中 / 扫描失败都不摆，免得对没扫过的页面说"没有可用的存档目录"。
                if (state.scanned && !state.loading && state.error == null) {
                    val groups = state.enabledEmulators
                    val headline = when {
                        state.selectableCount == 0 -> "没有可用的存档目录"
                        state.selectedCount == 0 -> "未选任何目录"
                        else -> EnabledEmulator.line(groups, state.selectedCount)
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            headline,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (state.selectedCount == 0) {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            } else {
                                MaterialTheme.colorScheme.onSurface
                            },
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        if (state.groupCount > 0) {
                            TextButton(
                                onClick = {
                                    if (state.selectedCount == 0) controller.selectAllRepresentatives()
                                    else controller.clearSelection()
                                },
                                enabled = !state.saving,
                            ) {
                                Text(
                                    if (state.selectedCount == 0) "全选可用（${state.groupCount} 个）"
                                    else "全不选",
                                )
                            }
                        }
                    }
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

                // 进来只为了「手动指定目录」：确实没扫过，就不能说"没有找到支持的模拟器"
                !state.scanned -> Column(
                    modifier = Modifier.fillMaxSize().padding(24.dp),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text("还没有扫描", style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "刚才只是要你指定一个目录，所以没有在背后扫一遍。点下面的「重新扫描」" +
                            "可以列出手机上已安装的模拟器。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                else -> {
                    val emulators = state.report?.emulators.orEmpty()
                    if (emulators.isEmpty()) {
                        // 手机上没有模拟器时就是这里进来——直接开弹窗，不再绕回主页
                        EmptyState { scope.launch { controller.openCustom() } }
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
                                EmulatorCard(e, controller, now, formatClock, localDayIndex)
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
            onName = controller::setCustomName,
            onOpenApps = { scope.launch { controller.openAppPicker() } },
            onCloseApps = controller::closeAppPicker,
            onAppQuery = controller::setAppQuery,
            onPickApp = controller::pickApp,
            onCheck = { scope.launch { controller.checkCustom() } },
            onConfirm = { scope.launch { controller.confirmCustom() } },
            onDismiss = {
                controller.dismissCustom()
                // 只为指定目录进来、又取消了：这一页既没扫过也没有内容，留着只是块空屏
                if (!state.scanned) onBack()
            },
        )
    }
}

/**
 * 自定义目录（v1.24；v1.35 简化为「名称 + 目录」）。
 *
 * 三处刻意的写法：
 * - 不再问"这是哪个模拟器"：整目录就是一份存档，规则不存在选错的问题
 * - 「检查这个目录」与「确认使用」分开：没跑过探针不许落库，避免把用户的手误当成事实
 * - 认出 0 个存档时按钮改说「仍然使用」（与「修改存档目录」页同一说法）：这是把难看的事实摆在按钮上，而不是藏进小字
 */
@Composable
private fun CustomRootDialog(
    state: CustomRootUiState,
    onType: (String) -> Unit,
    onName: (String) -> Unit,
    onPath: (String) -> Unit,
    onPick: () -> Unit,
    onCheck: () -> Unit,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    onOpenApps: () -> Unit,
    onCloseApps: () -> Unit,
    onAppQuery: (String) -> Unit,
    onPickApp: (InstalledApp) -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            // 锁定了类型就说明"指定的是哪个模拟器的目录"——用户在这一步关心的是对象，
            // 而不是"我在添加一个自定义目录"（v1.65）
            val t = state.type
            Text(
                when {
                    state.lockType && t != null && t.adapterId != WholeDirAdapter.ID ->
                        "指定「${t.label}」的目录"
                    state.lockType -> "修改自定义目录"
                    else -> "添加自定义存档目录"
                },
                fontWeight = FontWeight.SemiBold,
            )
        },
        text = {
            // 内容会长过弹窗（melonDS 的两种配置说明 + 识别口径 + 探针提示，v1.89）：
            // 不滚的话 AlertDialog 直接把最后一行裁掉（真机/模拟器实测「无法确认…」被切半）
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                CustomRootFormBody(
                    state = state,
                    onType = onType,
                    onPath = onPath,
                    onPick = onPick,
                    onName = onName,
                    onOpenApps = onOpenApps,
                    onCloseApps = onCloseApps,
                    onAppQuery = onAppQuery,
                    onPickApp = onPickApp,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onConfirm, enabled = state.canConfirm && !state.saving) {
                Text(
                    when {
                        state.saving -> "保存中…"
                        state.emptyLooking -> "仍然使用"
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
            "装一个受支持的模拟器再扫描，或者手动指定存档目录。",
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
    localDayIndex: (Long) -> Long,
) {
    val state by controller.state.collectAsState()
    val scope = rememberCoroutineScope()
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
                            // 有的模拟器 versionName 自带 v（PPSSPP 是 "v1.20.4"），再拼就成了 "vv1.20.4"
                            if (e.versionName!!.startsWith("v", ignoreCase = true)) e.versionName!!
                            else "v${e.versionName}",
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
                NoRootsHint(e) { scope.launch { controller.openSpecifyRoot(e.adapterId) } }
            }

            e.roots.forEach { c ->
                RootRow(
                    c,
                    checked = ScanController.keyOf(c.binding) in state.selected,
                    now = now,
                    formatClock = formatClock,
                    localDayIndex = localDayIndex,
                ) {
                    controller.toggle(c.binding)
                }
            }
        }
    }
}

/**
 * 一个根都没找到时的说明（v1.52；v1.65 补上当场能点的「手动指定」）。
 *
 * 换机用户第一次打开扫描页就是这一屏，而他**刚在模拟器里存过档**。原来只有一句
 * "先在模拟器里存一次档，或手动指定目录"，两个问题：
 *
 * 1. 不说找过哪儿，用户分不清"还没存过"和"存到别处去了"（SD 卡 / 改过 path / 双开空间）。
 *    所以把适配器实际探查过的位置原样列出来——这是他自己核对得动的唯一依据。
 * 2. "或手动指定目录"在那张卡上**没有任何按钮**，等于许诺了一个当场做不到的动作。
 *    v1.52 改成指路"回主页用「添加自定义」"，可那还有两个坑：要离开这一页重新找到入口，
 *    且 v1.35 起那个弹窗的类型固定是"整个目录"——对 melonDS 这种靠"ROM + 存档配对"
 *    识别的模拟器是**用错规则**（能绑上、能上传，但云端成了一整包文件，不再是每游戏一份）。
 *    现在按钮就长在这张卡里，类型锁成这个模拟器自己的（见 [ScanController.openSpecifyRoot]）。
 *
 * 顺带说清"目录由模拟器自己建"：我们**不替用户 mkdirs**——替用户建出来的空目录一旦绑上，
 * 下一轮巡检会读成"存档全没了"（M0 那个毁档形态）。
 */
@Composable
private fun NoRootsHint(e: EmulatorScan, onSpecify: () -> Unit) {
    Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
        Text("还没有存档目录", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
        Spacer(Modifier.height(4.dp))
        if (e.noRootsHint != null) {
            // v1.89：melonDS 这类"目录由用户在模拟器设置里自己挑"的，不能套用
            // "启动玩一下、目录由它自己建出来"——对它是假话，也没说该指定哪个目录
            Text(
                e.noRootsHint,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            Text(
                "先启动 ${e.displayName} 玩一下、在游戏内存档；目录由它自己建出来，然后点下面的「重新扫描」。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(Modifier.height(8.dp))
        // v1.62：melonDS 的自动探测要求"至少一对 .sav + 同名 ROM"，新设备只拷了 ROM、
        // 还没玩过时一个都认不出。这类用户其实 ROM 都齐了，只差把目录绑上——
        // 不点破这一句，他会一直卡在"启动玩一下"却不知道自己的 ROM 目录根本没被认到。
        Text(
            "已经拷好 ROM、还没玩出存档，或存档在 SD 卡 / 改过路径：直接把那个目录指定进来。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(4.dp))
        OutlinedButton(onClick = onSpecify) {
            Text("手动指定 ${e.displayName} 的目录")
        }
        Spacer(Modifier.height(4.dp))
        Text(
            // 说清"按谁识别"：这正是"整目录"和"这个模拟器"两种规则的分水岭
            "识别规则按「${e.displayName}」走——存档仍是每个游戏一份，之后恢复的存档也写到这里。",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            // 真机实测（AVD API 29）：PPSSPP 第一次启动会弹存储权限，拒绝就一个目录都建不出来，
            // 而用户此时看到的正是"还没有存档目录"——不说这一句，他会以为是我们扫错了
            "首次启动如果问存储权限，要允许，否则它写不出存档。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (e.candidatePaths.isNotEmpty()) {
            Spacer(Modifier.height(8.dp))
            Text(
                "找过这些位置：",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            e.candidatePaths.forEach {
                // 绝对路径全文，不缩写：SD 卡 / 双开空间下短路径会指向不同的目录却同名（v1.38）
                Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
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
    localDayIndex: (Long) -> Long,
    onToggle: () -> Unit,
) {
    // 探针没通过 / 路径与别人重叠，都不给勾：勾了也存不进去，而"勾上了却没保存"是最容易被忽略的假象
    val clickable = if (c.selectable) Modifier.clickable(onClick = onToggle) else Modifier
    Row(
        modifier = Modifier.fillMaxWidth().then(clickable).padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Checkbox(checked = checked, onCheckedChange = { onToggle() }, enabled = c.selectable)
        Column(modifier = Modifier.weight(1f)) {
            // 路径全文是用户判断对错的唯一锚点：不缩写（UI §4.2 第二条）。
            // 用**绝对路径**（v1.38）：`displayPath` 去掉了 `/storage/emulated/0`，
            // 在 SD 卡 / 双开（`emulated/10`）下两个不同目录会显示成同一个名字
            Text(c.binding.path, style = MaterialTheme.typography.bodyMedium)
            Spacer(Modifier.height(2.dp))
            Text(
                evidenceLine(c, now, formatClock, localDayIndex),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            // 适配器给的前提说明（"按目录骨架推断""请确认 Save next to ROM file 是打开的"）。
            // 扫描页是用户唯一能读到它的地方——写进数据里没人显示，等于没写（v1.63）。
            // 不能挂在 usable 上：真机 K80 的 melonDS 常年只拿到"无法确认能否写入"的 warning，
            // 而"开关要开着"这条前提恰恰要在能力未知时说；也不能读 binding.note——它会先被
            // 探针的 message/warning 顶掉（故 ScanService 单给了 caveat 字段）。
            // 与 warning / validationMessage 同文则不重复印。
            val caveat = c.caveat?.takeIf { it != c.warning && it != c.validationMessage }
            if (caveat != null) {
                Text(
                    caveat,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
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
            // 路径重叠（v1.37）：整条理由都说出来（谁占了、会怎样），用户才知道该换哪个目录
            c.conflict?.let {
                Text("⚠ $it", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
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
private fun evidenceLine(
    c: RootCandidate,
    now: Long,
    formatClock: (Long) -> String,
    localDayIndex: (Long) -> Long,
): String {
    val e = c.evidence
    val time = RelativeTime.evidence(now, e.latestModifiedAt, formatClock, localDayIndex)
    return "${e.entryCount} 个条目 · ${e.saveCount} 个存档 · $time"
}
