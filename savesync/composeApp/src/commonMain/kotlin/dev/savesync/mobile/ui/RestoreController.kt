package dev.savesync.mobile.ui

import dev.savesync.mobile.sync.CancelSignal
import dev.savesync.mobile.sync.LocalPresence
import dev.savesync.mobile.spi.RemoteSlotRef
import dev.savesync.mobile.domain.GameIds
import dev.savesync.mobile.domain.SaveKind
import dev.savesync.mobile.sync.PullItem
import dev.savesync.mobile.sync.PullOutcome
import dev.savesync.mobile.sync.PullPlan
import dev.savesync.mobile.sync.PullProgress
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 换机恢复页的状态与逻辑（UI §4.9「新设备接入」）。
 *
 * 三条产品判断写在这里（与 Compose 解耦，可单测）：
 * 1. **进页一项都不预勾**（v0.54 / 0.3.32）。从前默认勾"本地没有"的全部项；多模拟器手机上
 *    "本地没有"不再等于"用户想要"（razr 真机 82 条默认勾 21 条、跨 5 家）。写盘必须人主动勾；
 *    "本机没有的"收成一个显式动作 [selectSuggested]（页级「全选本机没有的（S）」）。
 * 2. **不可选中的项点了也没反应**：同意的动作只针对"有明确去处"的条目。
 * 3. **一个都没勾时明确提示**，不发请求、不发布清单（空操作不该往云端写东西）。
 *
 * `selected` 里存的是**版本键**（`versionKey`）不是槽位键：同一槽位可能有多台设备的
 * 并列版本，一个槽位一次只恢复一版，选中哪一版必须是确定的。
 */
data class RestoreUiState(
    val loading: Boolean = true,
    val plan: PullPlan? = null,
    val error: String? = null,
    val selected: Set<String> = emptySet(),
    val pulling: Boolean = false,
    val outcome: PullOutcome? = null,
    val message: String? = null,
    /** 正在删除的版本键（v1.74）；非空时该行的删除按钮禁用、整页不许恢复。 */
    val deletingKey: String? = null,
    /**
     * 恢复页搜索词（v0.56 / 0.3.47）：空串 / 纯空白 = 不过滤。
     *
     * 只决定"看得见什么"，**不碰选择集**：被筛掉的已勾选项仍在 [selected] 里、照样恢复；
     * UI 用 [hiddenSelectedCount] 把这件事实说出来，不制造"筛掉=取消"的假象。
     */
    val query: String = "",
    /**
     * 折叠的分组 id（v0.56）：`RestoreGroup.id`（`模拟器名|存档种类`）。空集 = 全部展开。
     *
     * 纯视图状态：不改变任何选择；重扫 / 删除刷新时保留（组还在就还折着），
     * 离开恢复页再进会随控制器重建回到全部展开。
     */
    val collapsedGroups: Set<String> = emptySet(),
    /**
     * 恢复进度（v0.3.48）：只在 [pulling] 期间非空，操作结束（成功/失败）立即清空。
     *
     * 数量口径：`index/total` 来自 `CloudPullService.pull` 的实时回调；不做字节/百分比。
     */
    val pullProgress: PullProgress? = null,
    /**
     * 已请求停止、当前份正在收尾（v0.3.49）：[pulling] 仍为 true，控件继续锁定、
     * 返回键仍拦截；这一份完整写回后才结束，随后显示停止结果并保留选择集。
     */
    val stopping: Boolean = false,
) {
    val selectedCount: Int get() = selected.size
    /** 「本机没有的」条数（v0.54）：页级「全选本机没有的（S）」上的数字。 */
    val suggestedCount: Int get() = plan?.suggestedSelection?.size ?: 0
    val canRestore: Boolean get() = plan != null && !pulling && !loading && deletingKey == null && selected.isNotEmpty()
    val finished: Boolean get() = outcome != null

    /** 搜索生效时的匹配条目；无搜索词时就是清单全部（顺序不变）。 */
    val visibleItems: List<PullItem>
        get() {
            val q = query.trim()
            val all = plan?.items.orEmpty()
            return if (q.isEmpty()) all else all.filter { RestoreController.matchesQuery(it, q) }
        }

    /** 当前可见范围内的「本机没有的」条数：搜索时只算匹配项，无搜索词时等于 [suggestedCount]。 */
    val visibleSuggestedCount: Int
        get() {
            val all = plan ?: return 0
            if (query.isBlank()) return suggestedCount
            val suggested = all.suggestedSelection
            return visibleItems.mapNotNull { it.defaultVersionKey }.count { it in suggested }
        }

    /** 已勾选但被搜索词筛掉的条数：底部状态行据此说清"筛掉不等于取消"。 */
    val hiddenSelectedCount: Int
        get() {
            if (query.isBlank()) return 0
            val visibleKeys = visibleItems.flatMap { it.versions }.map { v -> v.versionKey }.toSet()
            return selected.count { it !in visibleKeys }
        }
}

class RestoreController(
    private val planner: suspend () -> Result<PullPlan>,
    /**
     * @param onProgress 实时恢复进度（v0.3.48）：由 `CloudPullService.pull` 按份数与阶段上报。
     * @param cancel 阶段边界取消信号（v0.3.49）：每份开始前检查，当前份完整跑完才停。
     */
    private val puller: suspend (
        PullPlan,
        Set<String>,
        suspend (PullProgress) -> Unit,
        CancelSignal?,
    ) -> PullOutcome,
    /** 删除云端版本（v1.74）；null = 不支持（老装配/自测），UI 会隐藏删除入口。 */
    private val deleter: (suspend (RemoteSlotRef, String) -> Result<Unit>)? = null,
) {
    val canDeleteCloud: Boolean get() = deleter != null

    private val _state = MutableStateFlow(RestoreUiState())
    val state: StateFlow<RestoreUiState> = _state.asStateFlow()

    /** 当前恢复的取消信号（v0.3.49）：只在 [RestoreUiState.pulling] 期间非空。 */
    private var activeCancel: CancelSignal? = null

    /** 请求在阶段边界停止：当前份完整跑完才结束，期间不可重复请求。 */
    fun requestCancel() {
        val signal = activeCancel ?: return
        val cur = _state.value
        if (!cur.pulling || cur.stopping) return
        signal.request()
        _state.value = cur.copy(stopping = true)
    }

    suspend fun start() {
        // v0.56：重扫 / 删除刷新不改视图状态——搜索词与折叠分组原样保留（组还在就还折着），
        // 不把用户刚收起的长清单又全部弹开。首次进页两者本来就是空的。
        val prev = _state.value
        _state.value = RestoreUiState(loading = true, query = prev.query, collapsedGroups = prev.collapsedGroups)
        planner().fold(
            onSuccess = { plan ->
                _state.value = if (plan.guardMessage != null) {
                    // 整体被拦（云端槽位数异常）时不显示成一堆"不可恢复的项"：
                    // 列表是空的，用户会以为云端真没东西。走 error 位，原样展示原因。
                    RestoreUiState(
                        loading = false,
                        plan = plan,
                        error = plan.guardMessage,
                        query = prev.query,
                        collapsedGroups = prev.collapsedGroups,
                    )
                } else {
                    RestoreUiState(
                        loading = false,
                        plan = plan,
                        selected = plan.defaultSelection,
                        message = when {
                            plan.items.isEmpty() -> "云端还没有可恢复的存档"
                            plan.items.all { it.problem != null } -> "云端有存档，但没有一个能落到本机（先扫描确认目录）"
                            else -> null
                        },
                        query = prev.query,
                        collapsedGroups = prev.collapsedGroups,
                    )
                }
            },
            onFailure = {
                _state.value = RestoreUiState(
                    loading = false,
                    error = it.message ?: "读取云端清单失败",
                    query = prev.query,
                    collapsedGroups = prev.collapsedGroups,
                )
            },
        )
    }

    /** 设置搜索词（v0.56）：只过滤显示与"可见范围"选择动作，不动已选集合。 */
    fun setQuery(query: String) {
        val current = _state.value
        if (current.query == query) return
        _state.value = current.copy(query = query)
    }

    /** 点组头折叠 / 展开（v0.56）。纯视图状态，不碰选择集。 */
    fun toggleGroupCollapsed(groupId: String) {
        val current = _state.value
        val next = if (groupId in current.collapsedGroups) {
            current.collapsedGroups - groupId
        } else {
            current.collapsedGroups + groupId
        }
        _state.value = current.copy(collapsedGroups = next)
    }

    /**
     * 点整行的勾选框：选中该槽位的**默认版本**（最新一版），已选则取消。
     *
     * 参数仍是槽位键（`item.key`），保持旧的调用契约；具体选了哪一版由 [selectVersion] 决定。
     * 点整行时如果用户之前选过旧版，这里先把该槽位的旧选择清掉，再落回最新版——
     * 否则"取消再勾"会因为旧版还留在集合里而表现为没反应。
     */
    fun toggle(key: String) {
        val current = _state.value
        val plan = current.plan ?: return
        val item = plan.items.firstOrNull { it.key == key } ?: return
        if (!item.selectable) return
        val default = item.defaultVersionKey ?: return
        val wasChosen = item.versions.any { it.versionKey in current.selected }
        val withoutThis = current.selected - item.versions.map { it.versionKey }.toSet()
        val next = if (wasChosen) withoutThis else withoutThis + default
        _state.value = current.copy(selected = next, message = null)
    }

    /**
     * 在展开的版本列表里单选某一版（互斥：同一槽位只保留一个版本键）。
     * 版本键不属于该槽位时直接忽略，防止 UI 传错导致张冠李戴。
     */
    fun selectVersion(key: String, versionKey: String) {
        val current = _state.value
        val plan = current.plan ?: return
        val item = plan.items.firstOrNull { it.key == key } ?: return
        if (!item.selectable || item.versions.none { it.versionKey == versionKey }) return
        val withoutThis = current.selected - item.versions.map { it.versionKey }.toSet()
        _state.value = current.copy(selected = withoutThis + versionKey, message = null)
    }

    /** 某个槽位当前选中的版本键（未选返回 null）。UI 用它决定展开区哪一项打勾。 */
    fun chosenVersionOf(item: PullItem): String? =
        item.versions.firstOrNull { it.versionKey in _state.value.selected }?.versionKey

    /**
     * 按「模拟器 + 存档种类」整组勾选。
     *
     * 必须带种类：一个模拟器在恢复页可能拆成两张卡（RetroArch 的 saves/ 与 states/、
     * PPSSPP 的 SAVEDATA 与 PPSSPP_STATE），只按名字勾会把另一张卡也一起选中——
     * 用户想"只恢复游戏存档"，结果连 86 MB 的即时存档一起拉了下来。
     */
    fun toggleGroup(emulatorName: String, saveKind: SaveKind, select: Boolean) {
        val current = _state.value
        val plan = current.plan ?: return
        val q = current.query.trim()
        // v0.56：搜索时「全选」只覆盖当前匹配得到的可见项——不能把被筛掉、用户看不见的项一起勾上
        val inGroup = plan.items.filter { it.emulatorName == emulatorName && it.saveKind == saveKind }
            .let { list -> if (q.isEmpty()) list else list.filter { matchesQuery(it, q) } }
        val keys = inGroup
            .filter { it.selectable }
            .mapNotNull { it.defaultVersionKey }
            .toSet()
        if (keys.isEmpty()) return
        val allKeys = inGroup
            .flatMap { it.versions.map { v -> v.versionKey } }
            .toSet()
        val next = if (select) current.selected + keys else current.selected - allKeys
        _state.value = current.copy(selected = next, message = null)
    }

    /**
     * 页级「全选本机没有的（S）」（v0.54 / 0.3.32）：一键选中 [PullPlan.suggestedSelection]。
     *
     * 与旧默认勾选同一批（可勾 + 本地没有 + 默认版同架构同系统）。它现在是用户按出来的一步，
     * 不再随进页发生；换机标准场景仍是"点一下全取回"。
     */
    fun selectSuggested() {
        val current = _state.value
        val plan = current.plan ?: return
        val suggested = plan.suggestedSelection
        // v0.56：搜索时只选当前匹配到的「本机没有」项，与按钮上显示的可见数字一致
        val keys = if (current.query.isBlank()) suggested else {
            val visibleKeys = current.visibleItems.flatMap { it.versions }.map { v -> v.versionKey }.toSet()
            suggested.filterTo(mutableSetOf()) { it in visibleKeys }
        }
        if (keys.isEmpty()) return
        _state.value = current.copy(selected = keys, message = null)
    }

    /** 页级「全不选」（v0.54 / 0.3.32）：清空选择，不碰列表与云端。 */
    fun clearSelection() {
        val current = _state.value
        if (current.selected.isEmpty()) return
        _state.value = current.copy(selected = emptySet(), message = null)
    }

    /**
     * 删除一个云端版本（v1.74）：二次确认在 UI 层做，这里只管执行与刷新。
     *
     * 成功后重新拉一次清单（删除改了云端事实，本地快照必须跟着重取），再给出明确说明：
     * 进回收站可回滚；**别的设备本地还留着同一份时，v1.77 起同步会跟着这次删除、不会传回来**
     * （收敛窗口 = 回收站保留期），所以这句按"跟着删除"说，不能再写"下次同步会重新上传"。
     */
    suspend fun deleteVersion(itemKey: String, versionKey: String): Boolean {
        val current = _state.value
        val plan = current.plan ?: return false
        val item = plan.items.firstOrNull { it.key == itemKey } ?: return false
        val delete = deleter ?: return false
        if (item.problem != null) return false
        if (item.versions.none { it.versionKey == versionKey }) return false
        if (current.deletingKey != null) return false

        _state.value = current.copy(deletingKey = versionKey, message = null)
        val result = runCatching { delete(item.ref, versionKey) }.getOrElse { Result.failure(it) }
        return result.fold(
            onSuccess = {
                start()
                _state.value = _state.value.copy(
                    message = "这一版已移入回收站（90 天内可找回）。" +
                        // v1.77：同步链会读回收站，别的设备跟着删除、不会再传回来，
                        // 这句必须跟着改——否则"删了又回来"的旧说法会让用户放弃这个功能
                        "别的设备本地还留着同一份时，同步会跟着这次删除，不会马上传回来。",
                )
                true
            },
            onFailure = {
                _state.value = _state.value.copy(
                    deletingKey = null,
                    message = "删除失败：${it.message ?: "未知原因"}",
                )
                false
            },
        )
    }

    /** 返回是否全部成功；失败明细留在 [RestoreUiState.outcome]。 */
    suspend fun restore(): Boolean {
        val current = _state.value
        val plan = current.plan ?: return false
        if (current.selected.isEmpty()) {
            _state.value = current.copy(message = "请至少勾选一个存档")
            return false
        }
        val signal = CancelSignal()
        activeCancel = signal
        _state.value = current.copy(pulling = true, stopping = false, message = null, pullProgress = null, outcome = null)
        val outcome = runCatching {
            puller(plan, current.selected, { p ->
                // v0.3.48：只认 pulling 期间的进度——操作已结束后的迟到回调不能把进度写回来
                if (_state.value.pulling) {
                    _state.value = _state.value.copy(pullProgress = p)
                }
            }, signal)
        }.getOrElse {
            activeCancel = null
            _state.value = _state.value.copy(
                pulling = false,
                stopping = false,
                pullProgress = null,
                message = it.message ?: "恢复失败",
            )
            return false
        }
        activeCancel = null
        if (outcome.cancelled) {
            // v0.3.49：用户主动停止。不是失败，也不是"已恢复完"——
            // 保留原选择集便于续恢复，不重扫（重扫会清掉选择），不写 outcome（不进完成态）。
            _state.value = _state.value.copy(
                pulling = false,
                stopping = false,
                pullProgress = null,
                outcome = null,
                message = ProgressText.pullStopped(outcome.downloaded, outcome.total),
            )
            return false
        }
        _state.value = _state.value.copy(
            pulling = false,
            pullProgress = null,
            outcome = outcome,
            selected = emptySet(),
            message = when {
                outcome.downloaded == 0 && outcome.failed == 0 -> "没有恢复到任何存档"
                outcome.clean -> {
                    // 云端有、但没落到本机的项（未绑目录 / 路径不安全等）也要报个数：
                    // 否则"已恢复 8 个"会让人以为云端的都回来了，其实还有一堆压根没处放。
                    // 只报数不报原因——原因逐条挂在列表里，堆在这句话里会很长且各不相同。
                    val blocked = plan.blockedCount
                    val skipped = if (blocked > 0) "，跳过 $blocked 个" else ""
                    "已恢复 ${outcome.downloaded} 个存档$skipped"
                }
                // 说得出"为什么失败"：只报个数字，用户既没法判断要不要重试，也没法自己处理。
                // 多条时只点第一条，剩下的在结果页里列全（PullOutcome.errors 本来就逐条保留）
                else -> "恢复了 ${outcome.downloaded} 个，${outcome.failed} 个失败：" +
                    (outcome.errors.firstOrNull() ?: "原因未记录")
            },
        )
        // 列表跟着事实走：不重扫的话，恢复完这一行还写着"本地没有"——
        // 用户会以为没成功（结果提示与列表自相矛盾）。重扫失败就保留旧列表，不清空。
        // 重扫被守卫拦下（guardMessage）也不覆盖：那条消息比"恢复完成"更重要。
        // v0.54：刷新后**清空选择**——原来回勾 defaultSelection，会把没恢复的"本地没有"又勾上，
        // 用户以为操作被重置、误点恢复会再写一批。
        runCatching { planner().getOrThrow() }.getOrNull()
            ?.takeIf { it.guardMessage == null }
            ?.let { fresh ->
                _state.value = _state.value.copy(plan = fresh, selected = emptySet())
            }
        return outcome.clean
    }

    companion object {
        /**
         * 搜索匹配（v0.56）：不区分大小写的子串，命中任一字段即可——显示名、原 ID / 原文件名
         * （被离线库换过名时才有）、模拟器名。空串 / 纯空白视为不筛选（返回 true）。
         *
         * 只读展示字段，不碰 key / gameId / 槽位路径：搜索是找东西的入口，不是身份判据。
         */
        fun matchesQuery(item: PullItem, query: String): Boolean {
            val q = query.trim()
            if (q.isEmpty()) return true
            return item.displayName.contains(q, ignoreCase = true) ||
                item.nameOriginal?.contains(q, ignoreCase = true) == true ||
                item.emulatorName.contains(q, ignoreCase = true)
        }

        fun statusText(item: PullItem): String = when {
            item.problem != null -> item.problem
            // v1.68：云端挂着两份不同内容。这是"两台设备各改一次"留下的并列版本，
            // 两边本地都各自显示"已同步"、永远不收敛——不说出来的话，用户只会觉得"怎么又不一样了"。
            // 出口就在这一行下面：展开能逐份看见，挑一份恢复即可（另一份仍留在云端，不会自动删）
            item.hasParallelVersions -> buildString {
                // 云端可能挂着 3 条记录、其中 2 条内容相同（重传/重试）。只说"N 份不同内容"，
                // 用户数到列表里 3 行会对不上；两个数都摆出来
                if (item.versions.size > item.distinctContentCount) {
                    append("云端 ${item.versions.size} 份版本里有 ${item.distinctContentCount} 份内容不同")
                } else {
                    append("云端有 ${item.distinctContentCount} 份不同内容")
                }
                append("（两台设备各改过一次）")
                append(
                    when (item.local) {
                        LocalPresence.MISSING -> "，本机没有"
                        LocalPresence.SAME -> "，本机与其中一份一致"
                        LocalPresence.DIFFERENT -> "，本机这份也是改过的"
                        LocalPresence.UNREADABLE -> "，本机读不出来"
                    }
                )
                append(" · 展开挑一份")
                if (item.local == LocalPresence.DIFFERENT) append("；勾选会覆盖本机，覆盖前会备份")
            }
            item.local == LocalPresence.MISSING -> "云端有 · 本地没有"
            item.local == LocalPresence.SAME -> "已一致"
            // 自定义目录（整目录一份存档）的备份**不能落在这个目录里**：`savesync-bak/`
            // 会被当成存档内容一起上传，hash 每轮都变、云端版本爆炸。所以落应用私有目录——
            // 有备份，但用户自己翻不到，卸载应用会一起删掉。这两件事都得说出来
            item.local == LocalPresence.DIFFERENT &&
                item.ref.gameId.startsWith("${GameIds.PLATFORM_CUSTOM}:") ->
                "本地已有不同版本（勾选会按文件覆盖，多出来的文件保留；覆盖前的副本存在应用私有目录，卸载应用会一起删掉）"
            item.local == LocalPresence.DIFFERENT ->
                "本地已有不同版本（勾选会覆盖，覆盖前会备份到 savesync-bak/）"
            else -> "本地读不出来"
        }
    }
}
