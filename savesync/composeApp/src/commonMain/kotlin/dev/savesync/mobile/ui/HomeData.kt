package dev.savesync.mobile.ui

import dev.savesync.mobile.emulator.WholeDirAdapter
import dev.savesync.mobile.domain.CloudConfig
import dev.savesync.mobile.domain.RootCapability
import dev.savesync.mobile.domain.SaveKind
import dev.savesync.mobile.sync.AdapterRegistry
import dev.savesync.mobile.sync.Clock
import dev.savesync.mobile.sync.EmulatorNames
import dev.savesync.mobile.sync.LocalSnapshotStore
import dev.savesync.mobile.sync.RootBindingStore
import dev.savesync.mobile.sync.RootLabels
import dev.savesync.mobile.sync.SettingsStore
import dev.savesync.mobile.sync.SyncStateStore

/** 一行 = 一个模拟器（多个 root 合并到一行，路径逐条列出）。 */
data class EmulatorRow(
    val emulatorId: String,
    val displayName: String,
    /** 路径全文——UI 的唯一锚点，不缩写（UI §4.2）。 */
    val path: String,
    /**
     * 绝对路径（canonical）。
     *
     * [path] 是给人看的（`Documents/PSP`），行内「改」要把它填回输入框时必须是绝对路径，
     * 否则探针会以"要填绝对路径"拒绝——真机上就这么撞了一次。
     */
    val absolutePath: String = path,
    val rootCount: Int,
    val saveCount: Int,
    /**
     * 其中**即时存档**的个数（`SaveKind.STATE`）。
     *
     * 它们 v1.45 起也上传了（带着架构/系统/核心版本标签），但仍然**单独计数**：
     * 首页「云端 N 个存档」说的是可无条件用的电池存档，用户拿总数去对会永远对不上。
     * 真机上 PPSSPP 显示「14 个存档」，其中 9 个是 `.ppst`。
     */
    val stateSaveCount: Int = 0,
    val pendingCount: Int,
    val latestModifiedAt: Long?,
    val state: RowState,
    /** 探针给的提示（如"无法确认能否写入"）。 */
    val note: String? = null,
    /**
     * 确认过、但现在一个根都写不进去（v1.21 启动重验的产物）。
     *
     * 与 `state == UNKNOWN` 不是一回事：从没同步过的可写根也是 UNKNOWN。
     * 这个字段只表示"它坏了"，主页据此显示横幅——否则用户只会看到"0 个存档"，
     * 以为自己的档没了。
     */
    val needsReconfirm: Boolean = false,
    /**
     * 这一行名下的每个根（v1.46）。
     *
     * 为什么必须有：RetroArch 现在有两个根（`saves/` + `states/`）。只显示第一个路径时，
     * 第二个一旦坏掉（目录被删、权限被收回）界面上**一点痕迹都没有**——
     * 即时存档会静默停止同步，而卡片仍然写着"已同步"。所以每个根的路径与健康状态都要能看见。
     */
    val roots: List<RootRow> = emptyList(),
)

/**
 * 卡片里的一个存档根（v1.46）。
 *
 * @param label 用途（"游戏存档" / "即时存档"）；模拟器只有一个根时为 null——单根不需要区分。
 * @param writable 探针结论是否可写。`false` 且不是"从没确认过"时就是坏根。
 */
data class RootRow(
    val path: String,
    val label: String? = null,
    val writable: Boolean = true,
    val note: String? = null,
    /**
     * 这个根是否真的参与过同步（v1.68）。
     *
     * 判据是 `local_snapshot` 里有没有它的行——那是"上次同步时它长什么样"的唯一记录。
     * 为什么不能只看卡片的已同步绿点：绿点来自**模拟器粒度**的 `lastSuccessAt`，
     * 新加的根（RetroArch 新挂 `states/`、改目录后指向新路径）从没参与过任何一轮同步，
     * 却因为同名的旧记录照样显示"已同步"——用户以为它在传，其实一次都没传。
     * `false` 时卡片那一行会写「还没同步过」。
     */
    val everSynced: Boolean = true,
    /**
     * 这个根有"扫不到"的情况（v1.71）——目前只有 RetroArch 的布局不符会填。
     *
     * 与 [note] 分开存：`note` 会被探针的 warning 顶掉（`ScanService.caveat` 那次教训），
     * 而这句话是关于"为什么 N 个档没进来"，被顶掉就等于没写。
     */
    val layoutNotice: String? = null,
)

/**
 * 一个打不开的根（v1.46）：横幅要能点名到"哪个模拟器的哪个目录"。
 *
 * 以前只有一个根时，只要它坏了就等于整个模拟器坏了；现在 RetroArch 有两个根，
 * 坏的是 `states/` 而 `saves/` 正常——按模拟器粒度报会漏掉，所以这里按根列。
 */
data class BrokenRootRow(
    val displayName: String,
    val label: String?,
    val path: String,
    val note: String,
)

/**
 * 状态点：绿=已同步 / 黄=待确认删除 / 红=出错、打不开 / 灰=未同步（UI §4.2）。
 *
 * PENDING 的来源只有一个：`sync_state.pendingCount`，写的是 `pendingDelete`——
 * 本地存档消失了、云端那份先留着等用户决定。**不是"有东西等着传"**（v1.64 改文案）。
 *
 * v0.54 / 0.3.32：原来的 `UNKNOWN` 一个枚举背了两件事——"没有可写根"和"可写但从没同步过"，
 * 界面一律写「未确认」，和扫描页的"确认目录"撞词：用户刚确认完，回主页却看到自己没确认。
 * 现在拆开：[BROKEN] 写「打不开」（行内同步禁用），[NOT_SYNCED] 写「未同步」（行内同步可用）。
 */
enum class RowState { SYNCED, PENDING, ERROR, NOT_SYNCED, BROKEN }

/**
 * 主页一次性快照。所有字段都来自事实表（`root_binding` / `sync_state`），
 * **不做乐观状态**：UI 显示"已同步"必须意味着 `lastSuccessAt` 真的非空。
 */
data class HomeData(
    val cloudConfigured: Boolean = false,
    /**
     * 云端存档版本份数；-1 = 从未数过。
     *
     * v1.56 起不只来自「测试连接」：同步成功后协调器会按真实枚举回写
     * （见 [dev.savesync.mobile.sync.RemoteCounts]），所以这个数新鲜的时候可以当真。
     */
    val remoteCount: Int = -1,
    /**
     * 上次数云端时，有**两份以上不同内容**的槽位数（v1.76）；**-1 = 从未量过**。
     *
     * 与 [remoteCount] 同一次遍历得来（`DavVersionCounter.stats`），共用 [cloudMeasuredAt]
     * 当新鲜度。-1 是"不知道"，0 是"量过、没有冲突"——混成一个数会让主页永远不提示。
     */
    val conflictSlots: Int = -1,
    /**
     * [remoteCount] 那次测量的时刻（`CloudConfig.connectedAt`）。
     *
     * 单看 [remoteCount] 不知道新旧，只有和 `lastFullSuccessAt` 比较才能判断它是否已经过期
     * （见 [CloudLineText]）。默认 0 = 不知道，按"过期"处理。
     */
    val cloudMeasuredAt: Long = 0L,
    val autoSyncEnabled: Boolean = true,
    val periodMinutes: Int = SettingsStore.DEFAULT_PERIOD_MINUTES,
    /**
     * 被单独关掉自动同步的模拟器（设置页"各模拟器同步开关"那组，v1.28）。
     *
     * 与主页行内的 [EmulatorRow.state] 不是一回事：那是"上次同步结果"，这是"用户意愿"。
     * 主页行**不**因它变色——关掉自动同步的模拟器仍然可以被手动同步，状态点照旧反映事实。
     */
    val disabledEmulatorIds: Set<String> = emptySet(),
    val rows: List<EmulatorRow> = emptyList(),
    val lastFullSuccessAt: Long? = null,
    val lastLocalCheckAt: Long? = null,
    val lastSingleName: String? = null,
    val lastSingleAt: Long? = null,
    val lastResult: String = "NEVER",
    val lastErrorMessage: String? = null,
    /** 上次全量失败的时刻（`sync_state['*'].updatedAt`）；只有 [lastResult] 为 FAILED 时有意义。 */
    val lastFailedAt: Long? = null,
    /**
     * 等你决定的条数（各行的 `pendingDelete` 之和）——**不是待上传**（v1.66 改名）。
     *
     * 语义是"本地这份没了、云端那份先留着，要不要恢复/清掉由你定"。它有两个性质，
     * 一眼看名字看不出来的都写在这儿：
     * - 点「同步存档」**不会**处理它（那条链路只上下传，不替用户做删除决定）；
     * - 每轮对账都会重新算出同一个数，所以不清掉记录它就永远不会归零。
     *
     * 原来叫 `pendingTotal`，被当成"待同步数"印在按钮上（`同步存档（2）`），
     * 用户在真机上等了半小时等它自己消失（K80，0.3.12）。
     */
    val pendingDecisionTotal: Int = 0,
    val loading: Boolean = false,
    val error: String? = null,
) {
    /** 已确认的 root 数（不是模拟器数）——决定 `[同步存档]` 能不能点。 */
    val confirmedRootCount: Int get() = rows.sumOf { it.rootCount }

    /**
     * 坏掉的根（确认过但当前写不进去），逐**根**列出（v1.46）。
     *
     * 主页要显式提示：一个都不提示的话，用户看到的只是"N 个存档"变成 0，
     * 而"0"在同步工具里是最吓人的数字。按根而不是按模拟器，是因为 RetroArch 有两个根，
     * 只有 `states/` 坏掉时按模拟器粒度会被 `saves/` 正常这件事盖掉。
     */
    val brokenRoots: List<BrokenRootRow>
        get() = rows.flatMap { r ->
            r.roots.filter { !it.writable }.map { root ->
                BrokenRootRow(
                    displayName = r.displayName,
                    label = root.label,
                    path = root.path,
                    note = root.note ?: "目录不可用",
                )
            }
        }

    /** 还有可写的根吗——决定 `[同步存档]` 是否只剩一个错误提示。 */
    val hasWritableRoot: Boolean get() = rows.any { r -> r.roots.any { it.writable } }

    val ready: Boolean get() = cloudConfigured && hasWritableRoot

    fun rhythm(now: Long): String = RhythmText.of(
        RhythmText.Input(
            now = now,
            autoSyncEnabled = autoSyncEnabled,
            periodMinutes = periodMinutes,
            lastFullSuccessAt = lastFullSuccessAt,
            lastLocalCheckAt = lastLocalCheckAt,
            lastSingleName = lastSingleName,
            lastSingleAt = lastSingleAt,
            lastResult = lastResult,
            errorMessage = lastErrorMessage,
            lastFailedAt = lastFailedAt,
        )
    )
}

/**
 * 主页数据装配：把四张事实表 + 适配器枚举拼成一行行 UI 数据。
 *
 * 放在 commonMain 是为了能用内存假实现单测——"待传数从 sync_state 读、不是现算"
 * 这条如果错了，界面会一直显示 0 个待传，用户根本不知道有东西没传。
 */
class HomeRepository(
    private val bindings: RootBindingStore,
    private val stateStore: SyncStateStore,
    private val settings: SettingsStore,
    private val adapters: AdapterRegistry,
    /**
     * 只用来回答一个问题：这个根**同步过没有**（[RootRow.everSynced]）。
     *
     * 必填而不是可空：真机上忘了接线，卡片就会继续把新根说成"已同步"，
     * 而这正是这条判据要修的毛病——宁可编译期报错。
     */
    private val snapshots: LocalSnapshotStore,
    private val cloud: suspend () -> CloudConfig?,
    private val clock: Clock,
    /** 允许测试注入固定的显示名映射。 */
    private val nameOf: (String) -> String = EmulatorNames::of,
) {

    suspend fun load(): HomeData {
        val config = cloud()
        val auto = settings.autoSyncEnabled()
        val period = settings.periodMinutes()
        // 读失败按"全开"处理：这是故障隔离开关，读不到就退回默认行为，不让整页数据跟着挂
        val disabled = runCatching { settings.disabledEmulatorIds() }.getOrDefault(emptySet())
        val global = stateStore.get(SYNC_ALL)
        val active = runCatching { bindings.activeAll() }.getOrDefault(emptyList())

        val rows = active.groupBy { it.emulatorId }.map { (emulatorId, group) ->
            val adapter = adapters.byEmulatorId(emulatorId)
            val writable = group.filter { it.capability == RootCapability.READ_WRITE }
            var saves = 0
            var stateSaves = 0
            var latest: Long? = null
            for (b in writable) {
                val slots = runCatching { adapter?.identify(b) }.getOrNull().orEmpty()
                saves += slots.size
                stateSaves += slots.count { it.saveKind == SaveKind.STATE }
                slots.maxOfOrNull { it.modifiedAt }?.let { m ->
                    if (latest == null || m > latest!!) latest = m
                }
            }
            val st = stateStore.get(emulatorId)
            // 多根时给每个根标用途（RetroArch 的 saves/states）；单根不标，省一行噪音
            val multi = group.size > 1
            val roots = group.map { b ->
                RootRow(
                    path = b.path,
                    label = if (multi) RootLabels.of(emulatorId, b.rootKey) else null,
                    writable = b.capability == RootCapability.READ_WRITE,
                    note = b.note,
                    // 快照行 = 这个根参与过至少一轮同步。读失败按"同步过"处理：
                    // 这是缓存表，读挂了不该把整页刷成灰点吓人
                    everSynced = runCatching { snapshots.byRoot(b.path) }
                        .map { it.isNotEmpty() }
                        .getOrDefault(true),
                    // 扫不到的原因要能看见：布局不符时这个根贡献 0 个槽位，
                    // 只显示"0 个存档"会被读成"我的档没了"
                    layoutNotice = if (b.capability == RootCapability.READ_WRITE) {
                        runCatching { adapter?.rootNotice(b) }.getOrNull()
                    } else {
                        null
                    },
                )
            }
            // 全量成功会同时写 per-emulator 行；但若那行是旧版本写的（只有 '*' 有值），
            // 回落到全局成功时间——**前提是这台设备真的同步过东西**（v1.68）。
            // 无条件回落会让"刚新建、一次都没同步过"的根顶上旧时间，卡片谎称已同步
            val everSyncedAny = roots.any { it.everSynced }
            val effectiveSuccess = st.lastSuccessAt
                ?: global.lastSuccessAt?.takeIf { everSyncedAny }
            EmulatorRow(
                emulatorId = emulatorId,
                // 自定义目录优先用用户起的名字；没起名退回目录名。
                // 不能落到 EmulatorNames 的兜底——那会显示成 "Custom:ab12cd34" 这种乱码
                displayName = group.first().customLabel?.takeIf { it.isNotBlank() }
                    ?: if (WholeDirAdapter.isCustomEmulatorId(emulatorId)) {
                        val p = group.first().displayPath.ifBlank { group.first().path }
                        p.trimEnd('/').substringAfterLast('/').ifBlank { EmulatorNames.CUSTOM_FALLBACK }
                    } else {
                        nameOf(emulatorId)
                    },
                // 显示绝对路径（v1.38）：`displayPath` 是去掉 `/storage/emulated/0` 的短版本，
                // 在 SD 卡、双开（`emulated/10`）下会指向不同位置却长得一样；
                // "这是不是我那个目录"必须看全路径，短路径在这一步帮不上忙
                path = group.first().path,
                absolutePath = group.first().path,
                rootCount = group.size,
                saveCount = saves,
                stateSaveCount = stateSaves,
                pendingCount = st.pendingCount,
                latestModifiedAt = latest,
                state = rowState(writable.isEmpty(), st.lastResult, st.pendingCount, effectiveSuccess),
                note = group.firstOrNull { it.note != null }?.note,
                // 有 ACTIVE 行却一个都写不进去 = 确认过、现在坏了（从没确认过的行根本不在 rows 里）
                needsReconfirm = writable.isEmpty(),
                roots = roots,
            )
        }.sortedBy { it.displayName }

        // 单模拟器同步不改写"上次全量"（§4.2.1 规则 4）：找出比全量更晚的单模拟器成功
        val single = rows.mapNotNull { r ->
            stateStore.get(r.emulatorId).lastSuccessAt?.let { r.emulatorId to it }
        }.maxByOrNull { it.second }
        val singleIsNewer = single != null && (global.lastSuccessAt == null || single.second > global.lastSuccessAt!!)

        return HomeData(
            cloudConfigured = config != null,
            remoteCount = config?.remoteCount ?: -1,
            conflictSlots = config?.conflictSlots ?: -1,
            cloudMeasuredAt = config?.connectedAt ?: 0L,
            autoSyncEnabled = auto,
            periodMinutes = period,
            disabledEmulatorIds = disabled,
            rows = rows,
            lastFullSuccessAt = global.lastSuccessAt,
            lastLocalCheckAt = global.lastLocalCheckAt,
            lastSingleName = if (singleIsNewer) rows.firstOrNull { it.emulatorId == single!!.first }?.displayName else null,
            lastSingleAt = if (singleIsNewer) single?.second else null,
            lastResult = global.lastResult,
            lastErrorMessage = global.lastErrorMessage,
            // 只有"当前状态是失败"时这个时刻才有意义（成功之后它就是旧账）
            lastFailedAt = if (global.lastResult == "FAILED") global.updatedAt.takeIf { it > 0L } else null,
            pendingDecisionTotal = rows.sumOf { it.pendingCount },
        )
    }

    private fun rowState(
        noneWritable: Boolean,
        lastResult: String,
        pendingCount: Int,
        lastSuccessAt: Long?,
    ): RowState = when {
        noneWritable -> RowState.BROKEN
        lastResult == "FAILED" -> RowState.ERROR
        pendingCount > 0 -> RowState.PENDING
        lastSuccessAt != null -> RowState.SYNCED
        else -> RowState.NOT_SYNCED
    }

    private companion object {
        const val SYNC_ALL = "*"
    }
}
