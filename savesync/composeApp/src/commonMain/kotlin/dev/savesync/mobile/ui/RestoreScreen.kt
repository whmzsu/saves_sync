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
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import dev.savesync.mobile.domain.DeviceName
import dev.savesync.mobile.domain.SaveKind
import dev.savesync.mobile.emulator.DrasticAdapter
import dev.savesync.mobile.sync.LocalPresence
import dev.savesync.mobile.sync.PullItem
import dev.savesync.mobile.sync.PullProgress
import kotlinx.coroutines.launch

/**
 * 带秒的时间格式（v1.68），只供"多版本"行使用。
 *
 * 默认空串：单测 / 预览里没人注入时，多版本行会退化成 [formatClock]——
 * 宁可少一点精度，也不能在这里自己算时区（commonMain 不做时区运算）。
 */
private val LocalExactClock = compositionLocalOf<(Long) -> String> { { "" } }

/**
 * 云端版本删除能力（v1.74）：`null` = 当前装配不支持（老构造器 / 自测），版本行不显示删除按钮。
 * 与 [LocalExactClock] 一样走局部传递，避免给四层组件都加参数。
 *
 * 回调参数是 `(itemKey, versionKey)`：槽位键与版本键都要，缺一无法精确删掉某一版。
 */
private val LocalCloudDelete = compositionLocalOf<((String, String) -> Unit)?> { null }

/**
 * 别的设备的名字（v0.3.39）：`设备目录名（短 ID）→ 设备名`，来自 [dev.savesync.mobile.sync.PullPlan.deviceNames]
 * （进页枚举设备清单时顺手读到的）。空表 = 未升级 / 读不到，版本行退回「来自另一台设备（短ID）」。
 * 与上面两个一样走局部传递，免得给四层组件都加参数。
 */
private val LocalDeviceNames = compositionLocalOf<Map<String, String>> { emptyMap() }

/**
 * 恢复进行中（v0.3.48）：勾选与版本单选只读。
 *
 * 恢复一旦开始，`CloudPullService.pull` 的 `chosen` 就已锁定；这时若还让人勾/改版本，
 * 用户会以为改了本次恢复清单，实际下一份仍按旧清单走——直接锁住选择，只留纯视图操作
 * （搜索、折叠、展开版本列表）可用。
 */
private val LocalRestoring = compositionLocalOf { false }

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
    /** 本机生效设备名（v0.3.39）；空串 = 未注入，顶部横幅保持旧文案。 */
    deviceName: String = "",
    /**
     * 与 [formatClock] 同义，但**带秒**（v1.68）。
     *
     * 只在"同一槽位有多份版本"时用：两台设备各改一次，两次上传常常落在同一分钟里，
     * `HH:mm` 两行一模一样，用户根本分不清哪份更新——而这正是他要挑的时刻。
     * 默认退回 [formatClock]（单测/预览不必关心精度）。
     */
    formatClockExact: (Long) -> String = formatClock,
) {
    val state by controller.state.collectAsState()
    val scope = rememberCoroutineScope()
    /** 待二次确认的删除目标：`(itemKey, versionKey)`。null = 没有待确认项。 */
    var confirmDelete by remember { mutableStateOf<Pair<String, String>?>(null) }

    LaunchedEffect(Unit) { controller.start() }

    // v0.3.48：恢复中拦截系统返回——进度只活在这一页的协程里，退页会取消协程、把半截操作丢下。
    // 与按钮同样不可取消：本版不设取消按钮（取消要先设计"停在哪个安全边界"）。
    PlatformBackHandler(enabled = state.pulling) { /* 恢复中不可取消 */ }

    confirmDelete?.let { (itemKey, versionKey) ->
        AlertDialog(
            onDismissRequest = { confirmDelete = null },
            title = { Text("删除这一版云端存档？") },
            text = {
                Text(
                    "这一版会移入回收站，90 天内可找回。本机文件不会动，同槽位的其它版本也不动。\n\n" +
                        // v1.77 改口：以前说"下次同步会重新上传"，那是事实；现在同步会读回收站、
                        // 跟着这次删除。说旧话就是让用户以为删了也会回来，反而不敢删
                        "别的设备本地还留着同一份、又没改过时，同步会跟着这次删除，不会把它传回来——" +
                        "直到回收站到期被清掉（90 天）为止。这是可回滚的清理，不是永久删除。",
                    style = MaterialTheme.typography.bodySmall,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = null
                    scope.launch { controller.deleteVersion(itemKey, versionKey) }
                }) { Text("删除") }
            },
            dismissButton = {
                TextButton(onClick = { confirmDelete = null }) { Text("取消") }
            },
        )
    }

    Scaffold(
        topBar = {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = onBack, enabled = !state.pulling) { Text("返回") }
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
                // 页级选择状态行（v0.54 / 0.3.32）：进页不再替用户预勾，
                // "本机没有的"收成一个显式按钮；已勾任意项时给一个全不选出口。
                // v0.3.48：恢复中这一行换成实时进度块（数量口径，不做字节）
                if (state.pulling) {
                    PullProgressBlock(state.pullProgress, state.stopping)
                } else if (state.plan != null && !state.loading && state.error == null && !state.finished) {
                    // v0.56：搜索时「本机没有的」计数与一键全选都只算当前匹配到的项；
                    // 已选总数仍是全局的——被筛掉的已选项不会悄悄取消，用括号明说有几个看不见
                    val visibleSuggested = state.visibleSuggestedCount
                    val hidden = state.hiddenSelectedCount
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            when {
                                state.selectedCount == 0 && visibleSuggested > 0 ->
                                    "未选任何存档 · 本机没有的 $visibleSuggested 个"
                                state.selectedCount == 0 -> "未选任何存档"
                                hidden > 0 -> "已选 ${state.selectedCount} 个（其中 $hidden 个不在当前结果中）"
                                else -> "已选 ${state.selectedCount} 个"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = if (state.selectedCount == 0) {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            } else {
                                MaterialTheme.colorScheme.onSurface
                            },
                            modifier = Modifier.weight(1f),
                        )
                        when {
                            state.selectedCount > 0 -> TextButton(
                                onClick = { controller.clearSelection() },
                                enabled = !state.pulling,
                            ) { Text("全不选") }
                            visibleSuggested > 0 -> TextButton(
                                onClick = { controller.selectSuggested() },
                                enabled = !state.pulling,
                            ) { Text("全选本机没有的（$visibleSuggested 个）") }
                        }
                    }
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
                            onClick = {
                                if (state.pulling) controller.requestCancel()
                                else scope.launch { controller.restore() }
                            },
                            // v0.3.49：恢复中主按钮转为「取消恢复」；已请求停止后禁用，
                            // 当前份完整写回才收尾（返回键仍拦截，不能靠退页中止）。
                            enabled = if (state.pulling) !state.stopping else state.canRestore,
                            modifier = Modifier.height(48.dp),
                        ) {
                            Text(ProgressText.restoreButtonLabel(state.pulling, state.stopping, state.selectedCount))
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
                        val q = state.query.trim()
                        val visibleItems = state.visibleItems
                        Column(modifier = Modifier.fillMaxSize()) {
                            LocalIdBanner(deviceId, deviceName)
                            // v0.56：搜索框只在清单非空时出现（加载/读取失败/云端为空不显示）；
                            // 它只筛"看得见什么"，已选集合不受影响
                            RestoreSearchField(query = state.query, onQuery = controller::setQuery)
                            if (q.isNotEmpty() && visibleItems.isNotEmpty()) {
                                Text(
                                    "匹配 ${visibleItems.size} / 共 ${items.size} 个存档",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 2.dp),
                                )
                            }
                            // 精确时刻只往下递给"多版本"的版本行（见 [versionLine]）；
                            // 走局部传递而不是给 RestoreList/GroupCard/ItemRow 各加一个参数，
                            // 少改四处签名、也不会漏传某一层
                            CompositionLocalProvider(
                                LocalExactClock provides formatClockExact,
                                LocalDeviceNames provides state.plan?.deviceNames.orEmpty(),
                                LocalRestoring provides state.pulling,
                                LocalCloudDelete provides (
                                    if (controller.canDeleteCloud && state.deletingKey == null && !state.pulling) {
                                        { itemKey, versionKey -> confirmDelete = itemKey to versionKey }
                                    } else null
                                    ),
                            ) {
                                if (q.isNotEmpty() && visibleItems.isEmpty()) {
                                    // v0.56：0 匹配给明确文案与清空出口，不说成"云端没有"
                                    Centered {
                                        Text(
                                            "没有匹配「$q」的存档",
                                            style = MaterialTheme.typography.titleMedium,
                                        )
                                        Spacer(Modifier.height(8.dp))
                                        Text(
                                            "换个关键词，或清空搜索看全部 ${items.size} 个云端存档。",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                        Spacer(Modifier.height(4.dp))
                                        TextButton(onClick = { controller.setQuery("") }) { Text("清空搜索") }
                                    }
                                } else {
                                    RestoreList(
                                        items = visibleItems,
                                        controller = controller,
                                        selected = state.selected,
                                        searching = q.isNotEmpty(),
                                        collapsed = state.collapsedGroups,
                                        formatClock = formatClock,
                                        deviceId = deviceId,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * 恢复中的进度块（v0.3.48，v0.3.49 加停止态）。
 *
 * 主句 `正在恢复 k/N：名字` + 份内阶段副行 + 确定进度条 = 已完成份数 / 总份数。
 * 还没有第一份的回报时只写「正在恢复…」，不画确定条（不编造 0% 以外的数）。
 * [stopping] 时主句换「正在停止…（已完成 k/N）」，阶段副行留着说明当前份还在收尾。
 */
@Composable
private fun PullProgressBlock(progress: PullProgress?, stopping: Boolean = false) {
    Column(modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
        if (progress == null) {
            Text(
                if (stopping) "正在停止…" else "正在恢复…",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            Text(
                if (stopping) ProgressText.pullStopping(progress) else ProgressText.pull(progress),
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.fillMaxWidth(),
            )
            Text(
                ProgressText.pullPhase(progress.phase),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(6.dp))
            LinearProgressIndicator(
                progress = { ProgressText.pullFraction(progress) },
                modifier = Modifier.fillMaxWidth(),
            )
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

/** 恢复页顶部横幅：告诉用户"本机是谁（名字 + ID）"，版本行里的「来自本机 / 另一台设备」才有对照。 */
@Composable
private fun LocalIdBanner(deviceId: String, deviceName: String) {
    val short = DeviceLabel.shortId(deviceId)
    if (short.isEmpty()) return
    // 本机名与本机上传到设备清单的 name 同源（v0.3.39）；名字为空时逐字保持旧文案
    val name = DeviceName.display(deviceName)
    val text = if (name.isEmpty()) {
        "本机 ID：$short · 版本行写「来自本机」的是这台设备传的，写「另一台设备」的是别的设备传的"
    } else {
        "本机：$name · ID：$short · 版本行写「来自本机」的是这台设备传的，写「另一台设备」的是别的设备传的"
    }
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant,
        shape = RoundedCornerShape(10.dp),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
    ) {
        Text(
            text,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
        )
    }
}

/**
 * 恢复页的一格：一个模拟器 + 一种存档。
 *
 * 为什么要拆到种类这一层：RetroArch 的 `saves/` 与 `states/`、PPSSPP 的 `SAVEDATA` 与
 * `PPSSPP_STATE` 都是两种完全不同的东西。混在一张卡里时，"即时存档换机后可能读不出"
 * 这条提醒会被几十个电池存档稀释掉，用户勾一整组就把 86 MB 内存快照也一起拉下来了。
 */
private data class RestoreGroup(
    val emulatorName: String,
    val saveKind: SaveKind,
    /** 认模拟器用（决定要不要挂专属提醒）；名字只是给人看的，可能被改。 */
    val emulatorId: String? = null,
) {
    val id: String get() = "$emulatorName|${saveKind.code}"
}

/**
 * 恢复页搜索框（v0.56 / 0.3.47）：按显示名 / 原 ID / 模拟器名找存档。
 *
 * 搜索词存在 [RestoreController] 状态里（可单测），这里只负责输入与清空；
 * 过滤逻辑不碰选择集，筛掉的已选项仍在选。
 */
@Composable
private fun RestoreSearchField(query: String, onQuery: (String) -> Unit) {
    val focus = LocalFocusManager.current
    OutlinedTextField(
        value = query,
        onValueChange = onQuery,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
        singleLine = true,
        placeholder = { Text("搜索存档名或模拟器名", style = MaterialTheme.typography.bodyMedium) },
        trailingIcon = {
            if (query.isNotEmpty()) {
                TextButton(onClick = {
                    onQuery("")
                    focus.clearFocus()
                }) { Text("清空") }
            }
        },
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { focus.clearFocus() }),
        textStyle = MaterialTheme.typography.bodyMedium,
    )
}

@Composable
private fun RestoreList(
    items: List<PullItem>,
    controller: RestoreController,
    selected: Set<String>,
    searching: Boolean,
    collapsed: Set<String>,
    formatClock: (Long) -> String,
    deviceId: String,
) {
    // 组顺序：模拟器名 → 电池存档在前、即时存档在后（即时存档是要多看一眼的那一半，
    // 排后面而不是藏起来）
    val groups = items.groupBy { RestoreGroup(it.emulatorName, it.saveKind, it.emulatorId) }
        .entries
        .sortedWith(compareBy({ it.key.emulatorName }, { if (it.key.saveKind == SaveKind.STATE) 1 else 0 }))
    // 只有一个种类的模拟器不挂后缀，免得凭空多出"自定义目录 · 游戏存档"这种废话
    val kindsPerEmulator = items.groupBy { it.emulatorName }
        .mapValues { (_, v) -> v.map { it.saveKind }.distinct().size }
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        items(groups, key = { it.key.id }) { entry ->
            GroupCard(
                group = entry.key,
                items = entry.value,
                showKind = kindsPerEmulator[entry.key.emulatorName]!! > 1,
                searching = searching,
                collapsed = entry.key.id in collapsed,
                onToggleCollapsed = { controller.toggleGroupCollapsed(entry.key.id) },
                controller = controller,
                selected = selected,
                formatClock = formatClock,
                deviceId = deviceId,
            )
        }
    }
}

@Composable
private fun GroupCard(
    group: RestoreGroup,
    items: List<PullItem>,
    showKind: Boolean,
    searching: Boolean,
    collapsed: Boolean,
    onToggleCollapsed: () -> Unit,
    controller: RestoreController,
    selected: Set<String>,
    formatClock: (Long) -> String,
    deviceId: String,
) {
    val selectable = items.filter { it.selectable }
    val allSelected = selectable.isNotEmpty() && selectable.all { item ->
        item.versions.any { it.versionKey in selected }
    }
    // v0.56：搜索时忽略折叠（命中却藏在折起来的卡片里等于没搜到）；清空搜索后恢复原折叠状态
    val isCollapsed = collapsed && !searching
    val selectedInGroup = items.count { item -> item.versions.any { it.versionKey in selected } }
    Surface(
        color = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(16.dp),
        tonalElevation = 1.dp,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(vertical = 8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth()
                    // 组头整行可点折叠；搜索时不可折叠（也不画箭头）。「全选」按钮自己消费点击，
                    // 不会把点按钮误当成折叠组头
                    .then(if (searching) Modifier else Modifier.clickable(onClick = onToggleCollapsed))
                    .padding(horizontal = 12.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (!searching) {
                    Text(
                        if (isCollapsed) "▸" else "▾",
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(end = 6.dp),
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    val title = if (showKind) {
                        "${group.emulatorName} · ${kindLabel(group.saveKind)}"
                    } else {
                        group.emulatorName
                    }
                    Text(title, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
                    // 折叠时把"里面已经勾了 k 个"写在组头：不展开也能看见已选没丢
                    val selectedSuffix = if (isCollapsed && selectedInGroup > 0) " · 已选 $selectedInGroup 个" else ""
                    Text(
                        "${items.size} 个${kindLabel(group.saveKind)} · " +
                            "最近 ${items.mapNotNull { it.remote }.map { formatClock(it.modifiedAt) }.maxOrNull() ?: "—"}" +
                            selectedSuffix,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                // v0.54：只有 1 个可选项的组也显示「全选/全不选」——原来 >1 才显示，
                // 单条组想勾/取消只能逐条点精确命中，组头反而没有动作（razr 验收时就是卡在这）。
                // v0.56：折叠状态下仍然可用，整组勾选不必先展开
                if (selectable.isNotEmpty()) {
                    // v0.3.48：恢复中改选择没有意义（本次清单已锁定），组头全选也一并禁用
                    TextButton(
                        onClick = { controller.toggleGroup(group.emulatorName, group.saveKind, !allSelected) },
                        enabled = !LocalRestoring.current,
                    ) {
                        Text(if (allSelected) "全不选" else "全选")
                    }
                }
            }
            if (!isCollapsed) {
                // 即时存档的"能不能用不保证"必须写在卡片上，不能只藏在展开的版本列表里：
                // 用户勾的是整行，看到的就是这张卡
                if (group.saveKind == SaveKind.STATE) {
                    Text(
                        "内存快照。只有同架构、同系统的版本才读得出；与本机不同的折叠在条目里的「其它平台」。",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 2.dp),
                    )
                }
                // DraStic 的即时存档里默认**内嵌了电池存档**（设置 → Advanced →
                // "Store in-game Saves in Savestates" 默认开）。真机实测：加载一个 .dss 会把
                // 电池存档一起写回 .dsv，哪怕用户只想回滚即时存档。
                // 这件事必须写在卡上——用户勾的是整行，结果游戏内存档也退回去了
                if (group.saveKind == SaveKind.STATE && group.emulatorId == DrasticAdapter.ID) {
                    Text(
                        "DraStic 默认把电池存档一起存进即时存档：恢复它时，游戏内的存档也会回到那一刻。",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 2.dp),
                    )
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
}

private fun kindLabel(kind: SaveKind): String = if (kind == SaveKind.STATE) "即时存档" else "游戏存档"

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
    // v1.68：云端有两份不同内容时**默认展开**——这正是"两台设备各改一次、谁也不收敛"的现场，
    // 折起来的话用户只看到一行"已一致"，永远不会去挑
    var expanded by remember(item.key) { mutableStateOf(item.hasParallelVersions) }
    // v1.45：不同架构/系统的版本折叠起来，默认不占据视线（但必须能展开看到）
    var showOthers by remember { mutableStateOf(false) }
    val onToggle = { controller.toggle(item.key) }
    // v0.3.48：恢复中锁定选择（本次要恢复的清单在开始时已锁定），只留展开/搜索这类纯视图操作
    val locked = LocalRestoring.current
    val clickable = if (item.selectable && !locked) Modifier.clickable(onClick = onToggle) else Modifier
    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp)) {
        Row(modifier = Modifier.fillMaxWidth().then(clickable), verticalAlignment = Alignment.Top) {
            Checkbox(checked = checked, onCheckedChange = { onToggle() }, enabled = item.selectable && !locked)
            Column(modifier = Modifier.weight(1f)) {
                Text(item.displayName, style = MaterialTheme.typography.bodyMedium)
                // v1.82：名字被离线库换掉时留一行原 ID —— 用户还要拿它去模拟器里找存档目录。
                if (item.nameOriginal != null) {
                    Text(
                        item.nameOriginal!!,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(2.dp))
                }
                Spacer(Modifier.height(2.dp))
                val status = RestoreController.statusText(item)
                    Text(
                        status,
                        style = MaterialTheme.typography.bodySmall,
                        color = when {
                            item.problem != null -> MaterialTheme.colorScheme.error
                            // 并列版本要人来挑：这不是"出错了"，但也不能当普通状态灰着
                            item.hasParallelVersions -> MaterialTheme.colorScheme.tertiary
                            item.local == LocalPresence.SAME -> MaterialTheme.colorScheme.onSurfaceVariant
                            item.local == LocalPresence.DIFFERENT -> MaterialTheme.colorScheme.tertiary
                            else -> MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                // 单选摘要：没勾时不预告"将恢复哪一版"，免得界面看着像已经选了。
                // 只有一版时用**默认那一版**而不是 `remote`——默认版本已按平台同构挑过，
                // 显示最新一版会把"将恢复哪一版"说错。
                // v1.74：单版本行也得能删——绝大多数存档只有一个版本，只有展开区能删等于功能对它们失效。
                val summary = if (checked) {
                    item.versions.firstOrNull { it.versionKey == selectedVersion }
                } else if (item.versions.size == 1) {
                    item.versions.firstOrNull { it.versionKey == item.defaultVersionKey }
                } else null
                if (summary != null) {
                    VersionSummaryWithDelete(summary, item, formatClock, deviceId)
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
                        if (item.hasParallelVersions) {
                            // 挑完也不会有"收敛"的假象：另一份仍在云端，这是刻意的（不静默删档）
                            "同一存档有多台设备传上来的不同内容，一次只能恢复其中一版。" +
                                "没被选的那些仍留在云端，不会自动删除。"
                        } else {
                            "同一存档有多台设备传上来的版本，一次只能恢复其中一版。"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    // v1.45：默认先给"同架构 + 同系统"的。模拟器版本不同的**仍然留在这里**
                    // （用户要的是"能看到、能选"，只是逐条标出来），架构/系统不同的才折叠
                    item.samePlatformVersions.forEach { v ->
                        VersionPickRow(v, v.versionKey == selectedVersion, item, controller, formatClock, deviceId)
                    }
                    val others = item.otherPlatformVersions
                    if (others.isNotEmpty()) {
                        TextButton(
                            onClick = { showOthers = !showOthers },
                            modifier = Modifier.padding(start = 0.dp),
                        ) {
                            Text(
                                if (showOthers) "收起其它平台的版本"
                                else "另有 ${others.size} 个不同架构/系统的版本（可能读不出）",
                                style = MaterialTheme.typography.labelSmall,
                            )
                        }
                        if (showOthers) {
                            Text(
                                "这些版本来自别的架构或系统。即时存档是内存镜像，跨架构/系统大概率读不出，" +
                                    "能不能用不保证——只有在确认过对方设备信息时才选。",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                            others.forEach { v ->
                                VersionPickRow(v, v.versionKey == selectedVersion, item, controller, formatClock, deviceId)
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * 单版本条目的摘要行（v1.74）：文字与展开区的版本行同源，右侧同样挂「删除这版」。
 *
 * 不这么做的话，绝大多数"云端只有一版"的存档根本没有展开区，删除入口对它们整体失效——
 * 而那正是最常见的情形。两处共用 [versionLine] 生成文字，避免排版/文案漂移。
 */
@Composable
private fun VersionSummaryWithDelete(
    v: dev.savesync.mobile.domain.RemoteSlot,
    item: PullItem,
    formatClock: (Long) -> String,
    deviceId: String,
) {
    val onDelete = LocalCloudDelete.current
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(
            versionLine(v, item, formatClock, deviceId),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
        if (onDelete != null && item.problem == null) {
            TextButton(onClick = { onDelete(item.key, v.versionKey) }) {
                Text("删除这版", style = MaterialTheme.typography.labelSmall)
            }
        }
    }
}

/** 版本列表里的一行（单选）。展开区与"其它平台"共用，避免两处排版漂移。 */
@Composable
private fun VersionPickRow(
    v: dev.savesync.mobile.domain.RemoteSlot,
    chosen: Boolean,
    item: PullItem,
    controller: RestoreController,
    formatClock: (Long) -> String,
    deviceId: String,
) {
    val onDelete = LocalCloudDelete.current
    // v0.3.48：恢复中版本单选锁定（同 LocalRestoring）；「删除这版」由 LocalCloudDelete=null 一并藏掉
    val locked = LocalRestoring.current
    Row(
        modifier = Modifier.fillMaxWidth().then(
            if (locked) Modifier else Modifier.clickable { controller.selectVersion(item.key, v.versionKey) }
        ).padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked = chosen, onCheckedChange = {
            controller.selectVersion(item.key, v.versionKey)
        }, enabled = !locked)
        Text(
            versionLine(v, item, formatClock, deviceId),
            style = MaterialTheme.typography.labelSmall,
            color = if (chosen) MaterialTheme.colorScheme.primary
            else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
        // 被拦的条目（无落点/路径不安全）不给删：连恢复都不能，删了只会让条目凭空消失；
        // 删除能力未装配（老构造器/自测）时也不显示。
        if (onDelete != null && item.problem == null) {
            TextButton(onClick = { onDelete(item.key, v.versionKey) }) {
                Text("删除这版", style = MaterialTheme.typography.labelSmall)
            }
        }
    }
}

/**
 * 版本摘要行：时间 · 大小 · 设备（本机 / 另一台设备）· 平台段。
 *
 * 平台段是 v1.45 加的：即时存档要让人一眼看出"这是不是我这台机器/这个核心存的"。
 * 与本机不同构时把差异**直接写进这一行**，而不是藏在图例里——用户在挑版本，
 * 挑的那一刻就得知道。
 *
 * v1.68：同一槽位有多份版本时时间带秒。两台设备各改一次、两次上传常常落在同一分钟，
 * `HH:mm` 两行一模一样，用户没法判断哪份更新——而这正是他挑版本的那一刻。
 */
@Composable
private fun versionLine(
    v: dev.savesync.mobile.domain.RemoteSlot,
    item: PullItem,
    formatClock: (Long) -> String,
    deviceId: String,
): String {
    val exact = LocalExactClock.current
    val time = if (item.versions.size > 1) {
        // 注入进来的精确格式为空串 = 没注入（单测/预览），退回短格式而不是显示空
        exact(v.modifiedAt).ifEmpty { formatClock(v.modifiedAt) }
    } else {
        formatClock(v.modifiedAt)
    }
    val parts = mutableListOf("云端 $time")
    if (v.sizeBytes > 0) parts += sizeText(v.sizeBytes)
    parts += DeviceLabel.sourceSuffix(v.deviceId, deviceId, LocalDeviceNames.current[v.deviceId])
    val p = v.platform
    when {
        p != null -> {
            parts += p.label()
            val local = item.localPlatform
            if (local != null) {
                when {
                    !p.samePlatformAs(local) -> parts += "不同架构/系统"
                    !p.sameVariantAs(local) -> parts += "模拟器版本不同"
                }
            }
        }
        // 云端这个槽位里有的版本带平台段、这一版没有 = 老客户端传的，得说出来
        item.tagged -> parts += "没记录架构/系统"
    }
    return parts.joinToString(" · ")
}

private fun sizeText(bytes: Long): String = when {
    bytes <= 0 -> "—"
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> "${bytes / 1024} KB"
    else -> "${bytes / (1024 * 1024)} MB"
}
