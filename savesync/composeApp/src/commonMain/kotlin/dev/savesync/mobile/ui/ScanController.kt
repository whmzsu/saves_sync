package dev.savesync.mobile.ui

import dev.savesync.mobile.domain.RootBinding
import dev.savesync.mobile.emulator.WholeDirAdapter
import dev.savesync.mobile.sync.ConfirmOutcome
import dev.savesync.mobile.sync.CustomProbeResult
import dev.savesync.mobile.sync.CustomRootType
import dev.savesync.mobile.sync.RootCandidate
import dev.savesync.mobile.sync.ScanReport
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 已安装应用的一条（v1.66）：名称候选列表的输入。
 *
 * 只需要名字和包名两样：名字填进名称框，包名留着给小字显示（同名应用靠它分辨）。
 * 图标不取——这个列表只用来挑一个字符串，加载 200 个图标只会让它慢半拍。
 */
data class InstalledApp(val label: String, val packageName: String)

/**
 * 「从应用列表选名称」的弹窗状态（v1.66）。
 *
 * 为什么要有它：自定义目录的名字就是身份（云端 `gameId` = `custom:<名字>`），
 * 让用户凭空想一个既好认、又不和已有目录重名的名字，实际上很难——
 * 他手上唯一现成的、天然不重名的词就是"那个模拟器叫什么"。
 *
 * [query] 是本地过滤，不打乱 [items] 的顺序（见 [filtered]）：对同一个词反复改，
 * 列表不该跟着跳。
 */
data class AppPickerState(
    val open: Boolean = false,
    val loading: Boolean = true,
    val items: List<InstalledApp> = emptyList(),
    val query: String = "",
    /** 拿不到列表时的原因（权限/异常），原样显示，不假装"没有应用"。 */
    val error: String? = null,
) {
    /** 过滤后的列表：应用名或包名命中即可（包名命中是为了"我知道它叫 com.xxx"的人）。 */
    val filtered: List<InstalledApp>
        get() {
            val q = query.trim()
            if (q.isEmpty()) return items
            return items.filter {
                it.label.contains(q, ignoreCase = true) || it.packageName.contains(q, ignoreCase = true)
            }
        }
}

/**
 * 「手动指定目录」弹窗的状态（v1.24）。
 *
 * 与扫描列表分开，因为它是**一条独立的决定**：用户在看到探针结论之前不该被允许确认，
 * 所以 [checked] 为 null 时确认按钮就是灰的。
 */
data class CustomRootUiState(
    val open: Boolean = false,
    val types: List<CustomRootType> = emptyList(),
    val typeId: String? = null,
    val path: String = "",
    val checking: Boolean = false,
    /** 探针结果；null = 还没检查过。 */
    val checked: RootCandidate? = null,
    val refused: String? = null,
    /** 目录选择器的说明：不支持 / 取消 / 拿不到绝对路径时给用户看，不假装选成功。 */
    val pickerNote: String? = null,
    val saving: Boolean = false,
    /**
     * 自定义目录的名字（v1.35）。只对"整个目录"这种类型有效；
     * 内置模拟器（PPSSPP / RetroArch）的标题由适配器决定，这里永远是空串。
     */
    val name: String = "",
    /** 是否允许改名：只有自定义目录可以。 */
    val allowRename: Boolean = false,
    /**
     * 改目录场景：类型由目标模拟器固定，**不显示类型选择**。
     * 首页「修改存档目录」进来时置 true——让用户重选类型既多余、又容易选错（选错=存档识别规则错）。
     */
    val lockType: Boolean = false,
    /**
     * 已经在用的自定义名字（打开表单时取的快照，v1.36）。
     *
     * 改目录场景已把**自己那条**剔掉：它当然"用过"这个名字，否则一进页面就报重名。
     */
    val takenNames: List<String> = emptyList(),
    /**
     * 能不能"从应用列表选名字"（v1.66）。装配处没给端口就是 false，按钮不出现——
     * 显示一个点了没反应的按钮，比不显示更糟。
     */
    val appPickerAvailable: Boolean = false,
    /** 「从应用列表选名称」弹窗（v1.66）。 */
    val appPicker: AppPickerState = AppPickerState(),
) {
    val type: CustomRootType? get() = types.firstOrNull { it.adapterId == typeId }

    /**
     * 名字和已有自定义目录撞车——**不允许同名**（v1.36）。
     *
     * 名字就是身份（云端 `gameId` = `custom:<名字>`），重名的后果不是"看着重复"：
     * 落库时同 `emulatorId` 的旧行会被 `SUPERSEDED`，原来那张卡片静悄悄消失，
     * 云端旧版本则留在同一个 `gameId` 下被新目录接管。所以这里必须拦住，且要说人话。
     */
    val nameTaken: Boolean
        get() = allowRename && name.isNotBlank() &&
            takenNames.any { WholeDirAdapter.sameName(it, name) }

    /** 可以落库：探针通过、不是"宽得不像存档目录"、且名字没被占用。 */
    val canConfirm: Boolean
        get() = checked?.let { it.usable && !it.broad } == true && !nameTaken

    /** 可以跑探针：路径非空；自定义目录还要求有名字（名字就是它的身份）且不重名。 */
    val canCheck: Boolean
        get() = !checking && path.isNotBlank() && typeId != null && !nameTaken &&
            (!allowRename || name.isNotBlank())

    /** 探针通过但一个存档都没认出来——大概率选错目录，确认按钮要换个说法。 */
    val emptyLooking: Boolean get() = checked?.let { it.usable && it.evidence.saveCount == 0 } == true
}

/**
 * 扫描确认页的状态与逻辑（UI §4.6）。
 *
 * 与 Compose 解耦，纯 Kotlin 可单测——这里有三条产品判断，写错了界面照样"看起来正常"：
 * 1. 不可用的根**不能选中**（探针失败还存进去 = 以后每轮同步都在这失败）
 * 2. 只有 [ScanReport.autoConfirm] 非空才自动确认，且必须留痕（用户要能看出来"已经替我确认了"）
 * 3. 保存时只提交"可用且被选中"的，一条都没有要明确告诉用户，不能静默返回
 */
data class ScanUiState(
    val loading: Boolean = true,
    val report: ScanReport? = null,
    val error: String? = null,
    /**
     * 扫描真的跑过一次并且成功了（v1.65）。
     *
     * 不是为了状态好看：进这一页有两个入口，「添加自定义」只要弹窗、不要在背后扫一遍，
     * 那种情况下 [report] 是 null，界面就分不清"还没扫"和"扫过但一个都没有"——
     * 对着没扫过的页面说"没有找到支持的模拟器"就是假话（我们根本没找）。
     */
    val scanned: Boolean = false,
    /** 选中的根，key 见 [ScanController.keyOf]。 */
    val selected: Set<String> = emptySet(),
    /** 自动确认的条数（0 = 没有自动确认）。 */
    val autoConfirmed: Int = 0,
    val saving: Boolean = false,
    val saved: Boolean = false,
    val message: String? = null,
    /** 「手动指定目录」弹窗（v1.24）。 */
    val custom: CustomRootUiState = CustomRootUiState(),
) {
    /** 能勾选的根数：探针通过**且**路径不与已确认的目录重叠。 */
    val selectableCount: Int get() = report?.emulators?.sumOf { it.usableRoots.size } ?: 0
    val selectedCount: Int get() = selected.size

    /**
     * 「每组一条代表」的数量（v0.54 / 0.3.32）：按 `(模拟器, rootKey)` 分组后的组数。
     *
     * 页级「全选可用（G 个）」点完后的选中数就是它，也是「全勾」的判定上界
     * （同组候选互斥，任意时刻每组至多选中一条，见 [ScanController.toggle]）。
     */
    val groupCount: Int
        get() = report?.emulators?.flatMap { it.usableRoots }
            ?.map { "${it.binding.emulatorId}|${it.binding.rootKey}" }
            ?.distinct()
            ?.size ?: 0

    /**
     * 已选目录按模拟器聚合（v0.54 / 0.3.32）：底部汇总行「将启用 N 个目录：Vita3K（1 个存档）…」用。
     *
     * 为什么必须做出来：扫描页默认全选，页面原来只在按钮上报总数——用户看不见自己
     * 到底要启用哪几家（razr 上就是这样把 PPSSPP / RetroArch 连带绑上的）。
     * 排序按显示名，界面直接拼接，不再自己算口径。
     */
    val enabledEmulators: List<EnabledEmulator>
        get() {
            val report = report ?: return emptyList()
            val picked = report.emulators.flatMap { e ->
                e.usableRoots.filter { ScanController.keyOf(it.binding) in selected }
                    .map { e.displayName to it.evidence.saveCount }
            }
            return picked.groupBy({ it.first }, { it.second })
                .map { (name, saves) -> EnabledEmulator(name, saves.size, saves.sum()) }
                .sortedBy { it.name }
        }
}

/**
 * 扫描页汇总行的一段：一家模拟器已选几个目录、一共多少个存档（v0.54 / 0.3.32）。
 *
 * 文案规则见 `docs/设计-UI旅程优化.md` §1.2：单个目录只报存档数；0 个存档明说「暂无存档」
 * （它仍是以后恢复的落点，所以不劝退，只让它可见）。
 */
data class EnabledEmulator(val name: String, val dirCount: Int, val saveCount: Int) {
    fun fragment(): String = when {
        dirCount <= 1 && saveCount > 0 -> "$name（$saveCount 个存档）"
        dirCount <= 1 -> "$name（暂无存档）"
        saveCount > 0 -> "$name（$dirCount 个目录 · $saveCount 个存档）"
        else -> "$name（$dirCount 个目录 · 暂无存档）"
    }

    companion object {
        /** 汇总行整句：`将启用 N 个目录：A（…）、B（…）`。 */
        fun line(groups: List<EnabledEmulator>, selectedDirCount: Int): String =
            "将启用 $selectedDirCount 个目录：" + groups.joinToString("、") { it.fragment() }
    }
}

class ScanController(
    private val scanner: suspend () -> ScanReport,
    /**
     * 落库。返回 [ConfirmOutcome] 而不是条数（v1.37）：被拒的条目必须带着原因回来，
     * 否则"勾了 2 个、只写了 1 个"在界面上完全看不出来。
     */
    private val confirmer: suspend (List<RootBinding>) -> ConfirmOutcome = { ConfirmOutcome() },
    /** 可手动指定目录的类型；空 = 这个构建不支持（老装配处不用改）。 */
    private val customTypes: () -> List<CustomRootType> = { emptyList() },
    /**
     * 探针：适配器 id、目录路径、用户起的名字、以及**是否允许重名**（见 [checkCustom]）。
     * 最后一个参数是"改已有这条的目录"（[CustomRootUiState.lockType]），
     * 新增时一律 false——名字是身份，重名会静默取代旧的那条。
     */
    private val customProber: suspend (String, String, String, Boolean) -> CustomProbeResult =
        { _, _, _, _ -> CustomProbeResult.Refused("这个版本还不支持手动指定目录") },
    /**
     * 系统调用目录选择器，返回用户选中的**绝对路径**；null = 取消 / 不支持 / 拿不到绝对路径。
     * 默认 null 端口：老装配处与单测不受影响（按钮会显示"不支持"而不是崩）。
     *
     * 用端口而不是直接在 SPI 加方法：`PlatformRuntime` 的签名在 §16.2 冻结，
     * 而目录选择是 ActivityResult 行为，属于 androidMain 的装配，不该渗进 commonMain。
     */
    private val pickDirectory: suspend () -> String? = { null },
    /**
     * 已在用的自定义目录名字（v1.36 判重用）。
     *
     * 单独一个端口而不是在 UI 里现读数据库：ScanController 不认识 SQLDelight，
     * 单测也就能用一串字符串驱动"重名"这条判断。默认空 = 判重不生效（老装配处不崩）。
     */
    private val customNames: suspend () -> List<String> = { emptyList() },
    /**
     * 可启动的已安装应用（v1.66），给名称框提供候选。
     *
     * null = 这个构建不提供（按钮不出现）。**过滤系统应用由实现方做**：
     * commonMain 不认识 `ApplicationInfo.FLAG_SYSTEM`，也不该认识——
     * 平台判断留在 androidMain，这里只管"给我一批能选的名字"。
     */
    private val installedApps: (suspend () -> List<InstalledApp>)? = null,
) {

    private val _state = MutableStateFlow(ScanUiState())
    val state: StateFlow<ScanUiState> = _state.asStateFlow()

    suspend fun start() {
        // 扫描会重写整个状态，但**弹窗是用户在扫描期间打开的**（主页「改」进来就是这样）：
        // 不把它带过去，扫描一回来弹窗就被抹掉，用户只会看到"点了没反应"
        _state.value = ScanUiState(loading = true, custom = _state.value.custom)
        val report = runCatching { scanner() }.getOrElse {
            _state.value = ScanUiState(
                loading = false,
                error = it.message ?: "扫描失败",
                custom = _state.value.custom,
            )
            return
        }
        // 默认全选可用根：用户的预期是"扫到的就是要用的"，取消比逐个勾选成本低（v1.60 起按组单选）
        val selectable = defaultSelection(report)
        _state.value = ScanUiState(
            loading = false,
            report = report,
            scanned = true,
            selected = selectable,
            custom = _state.value.custom,
        )

        // §4.6 简化路径：单模拟器单路径且可信 → 直接确认，但必须告诉用户"已替你确认"
        val auto = report.autoConfirm
        if (auto != null) {
            val r = runCatching { confirmer(listOf(auto)) }.getOrNull()
            if (r != null && r.saved > 0) {
                _state.value = _state.value.copy(
                    autoConfirmed = r.saved,
                    message = "已自动确认 1 个目录（只找到一个可信路径），可取消后重新选择",
                )
            }
        }
    }

    /**
     * 只为「手动指定目录」进这一页时用（v1.65）：不扫描，页面停在"还没扫描"。
     *
     * 原来不分入口，进来就 `start()`：用户在主页点「添加自定义」，弹窗背后照样跑一遍全量扫描，
     * 扫完还把各家候选铺在弹窗后面。用户要的是"指定一个目录"，这遍扫描从头到尾没人要过——
     * 而它是全盘列目录，SD 卡上不便宜，且会让人以为"点一下添加，它自己乱扫"。
     *
     * 只把 loading 放下，不碰 report/custom：与 [openCustom] 谁先跑都无所谓。
     */
    fun skipInitialScan() {
        val current = _state.value
        // 已经在扫（或已经扫完）就别改：这个函数只负责"启动时那次不扫"
        if (!current.loading) return
        _state.value = current.copy(loading = false)
    }

    fun toggle(binding: RootBinding) {
        val key = keyOf(binding)
        val current = _state.value
        // 不可用根不允许选中（UI 上也不给点，这里是第二道闸）
        val usable = current.report?.emulators
            ?.flatMap { it.usableRoots }
            ?.any { keyOf(it.binding) == key } == true
        if (!usable) return
        val next = if (key in current.selected) {
            current.selected - key
        } else {
            // 同一 (emulatorId, rootKey) 只能有一条 ACTIVE：勾新的必须同时取消同组的旧候选。
            // 否则两个都打勾、落库时后一个把前一个标 SUPERSEDED，用户以为两个都在同步（v1.60）
            val siblings = siblingKeys(current.report, binding)
            (current.selected - siblings) + key
        }
        _state.value = current.copy(selected = next, message = null)
    }

    fun toggleAll(emulatorId: String, select: Boolean) {
        val current = _state.value
        val report = current.report ?: return
        val roots = report.emulators
            .firstOrNull { it.adapterId == emulatorId }
            ?.usableRoots
            ?: return
        val next = if (select) {
            // 全选也要守住"一组一条"：同 rootKey 的候选仍只留一条（见 [defaultSelection]）
            current.selected + roots
                .groupBy { groupKeyOf(it.binding) }
                .values
                .map { pickRepresentative(it) }
                .map { keyOf(it.binding) }
        } else {
            current.selected - roots.map { keyOf(it.binding) }.toSet()
        }
        _state.value = current.copy(selected = next, message = null)
    }

    /**
     * 页级「全不选」（v0.54 / 0.3.32）：一个都不启用。
     *
     * 原来只有每张卡片自己的「全不选」，且只在该模拟器有多个候选时才出现——
     * 多模拟器手机上想"一个先不绑"要逐卡点，这次给它一个页级出口。
     */
    fun clearSelection() {
        val current = _state.value
        if (current.selected.isEmpty()) return
        _state.value = current.copy(selected = emptySet(), message = null)
    }

    /**
     * 页级「全选可用」（v0.54 / 0.3.32）：选中每组代表（与默认勾选同一批，不是字面上所有根）。
     *
     * 共用 [defaultSelection]：同组仍只留一条代表——否则点一次全选就把同一逻辑位置的两条
     * 都勾上，落库后一条把另一条标 SUPERSEDED，界面却以为都在同步（v1.60 踩过）。
     */
    fun selectAllRepresentatives() {
        val current = _state.value
        val report = current.report ?: return
        _state.value = current.copy(selected = defaultSelection(report), message = null)
    }

    /** 返回是否保存成功；失败原因写进 [ScanUiState.message]，UI 直接显示。 */
    suspend fun save(): Boolean {
        val current = _state.value
        val report = current.report ?: return false
        val chosen = report.emulators
            .flatMap { it.usableRoots }
            .filter { keyOf(it.binding) in current.selected }
            .map { it.binding }

        if (chosen.isEmpty()) {
            _state.value = current.copy(message = "请至少选择一个可用的存档目录")
            return false
        }

        _state.value = current.copy(saving = true, message = null)
        val result = runCatching { confirmer(chosen) }.getOrElse {
            _state.value = _state.value.copy(saving = false, message = it.message ?: "保存失败")
            return false
        }
        _state.value = _state.value.copy(
            saving = false,
            saved = result.saved > 0,
            message = confirmMessage(result),
        )
        return result.saved > 0
    }

    /**
     * 保存结果的文案。
     *
     * 被拒的条目必须点名：只说"已启用 1 个目录"会让用户以为自己勾的两个都好了，
     * 少的那条从此静默不同步。所以有拒绝时把第一条原因原样带出来（它已经是人话）。
     */
    private fun confirmMessage(r: ConfirmOutcome): String {
        val first = r.refused.firstOrNull()?.reason
        return when {
            r.saved > 0 && r.refused.isEmpty() -> "已启用 ${r.saved} 个目录"
            r.saved > 0 -> "已启用 ${r.saved} 个目录；另有 ${r.refused.size} 个没保存：$first"
            first != null -> first
            else -> "没有目录被保存（探针均未通过）"
        }
    }

    /** 供 UI 显示"已启用"：本次扫描里已经 ACTIVE 的根。 */
    fun isAlreadyActive(c: RootCandidate): Boolean = c.alreadyActive

    // ── 同一 rootKey 的候选互斥（v1.60）────────────────────────────────────────

    /**
     * 一组候选的身份 = `模拟器 + rootKey`。
     *
     * 为什么不是路径：`root_binding` 的主键是 `(emulatorId, rootKey, path)`，但**同一组只允许一条 ACTIVE**
     * （见表上的部分索引），因为一个 rootKey 代表"这个模拟器唯一的那个位置"。
     * PPSSPP 的 `memstick` 就是一个例子：`ppsspp/PSP` 与 `/PSP` 是同一个逻辑位置的两种可能。
     */
    private fun groupKeyOf(b: RootBinding) = "${b.emulatorId}|${b.rootKey}"

    private fun siblingKeys(report: ScanReport?, b: RootBinding): Set<String> =
        report?.emulators
            ?.flatMap { it.usableRoots }
            ?.filter { groupKeyOf(it.binding) == groupKeyOf(b) && it.binding.path != b.path }
            ?.map { keyOf(it.binding) }
            ?.toSet()
            .orEmpty()

    /**
     * 一组里默认选哪一条：**先看谁真有存档**，其次才看上次选了谁。
     *
     * 顺序不能反。真机上就踩过：上一次错误确认把空目录 `/PSP` 写成了 ACTIVE，
     * 再扫描时"优先已启用"会把这个错误一直延续下去——用户看着扫描页勾了个空目录，
     * 主页随即显示"0 个存档"，而他 14 个存档的目录就在上一行。
     *
     * 只有"已启用 **且** 里面有存档"才算用户的真实选择；都没存档时才退回已启用的
     * （刚装好模拟器、还没玩过的正常状态）。
     */
    private fun pickRepresentative(group: List<RootCandidate>): RootCandidate =
        group.firstOrNull { it.alreadyActive && it.evidence.saveCount > 0 }
            ?: group.maxByOrNull { it.evidence.saveCount }?.takeIf { it.evidence.saveCount > 0 }
            ?: group.firstOrNull { it.alreadyActive }
            ?: group.first()

    private fun defaultSelection(report: ScanReport): Set<String> =
        report.emulators
            .flatMap { it.usableRoots }
            .groupBy { groupKeyOf(it.binding) }
            .values
            .map { pickRepresentative(it) }
            .map { keyOf(it.binding) }
            .toSet()

    // ── 手动指定目录（v1.24）───────────────────────────────────────────────────

    /**
     * 打开弹窗。类型列表为空的构建（老的装配处 / 单测）也要能打开，
     * 但要说清"这个版本不支持"，而不是弹出一个什么都不能选的空框。
     *
     * [prefillAdapterId] / [prefillPath] 用于主页行内「改」：预选那个模拟器、预填当前路径，
     * 用户只需改错的那几个字符。**预填也要重新跑探针**——旧结论对一条新路径不成立。
     */
    suspend fun openCustom(
        prefillAdapterId: String? = null,
        prefillPath: String? = null,
        /** 预填名字：排障/截图入口用（`-e screen addCustom:GBA`），正常路径不传。 */
        prefillName: String? = null,
    ) {
        val types = runCatching { customTypes() }.getOrDefault(emptyList())
        // v1.35：表单只剩「名字 + 目录」。不再让用户先答"这是哪个模拟器"——
        // 自定义目录一律按"整个目录一份存档"处理，类型固定是 custom。
        // 想让 PPSSPP 用非标准路径，走行内「修改存档目录」（那里类型是锁定的，本来就该锁）。
        val picked = types.firstOrNull { it.adapterId == WholeDirAdapter.ID } ?: types.firstOrNull()
        _state.value = _state.value.copy(
            custom = CustomRootUiState(
                open = true,
                types = types,
                typeId = picked?.adapterId,
                path = prefillPath?.takeIf { it.isNotBlank() } ?: "",
                name = prefillName.orEmpty(),
                allowRename = picked?.adapterId == WholeDirAdapter.ID,
                refused = if (types.isEmpty()) "这个版本还不支持手动指定目录" else null,
                // 判重快照：新增时没有任何一条属于自己，全部算"已用过"
                takenNames = runCatching { customNames() }.getOrDefault(emptyList()),
                // 只有"整目录"这一支会用到名字，其它类型不给按钮（名字框都不显示）
                appPickerAvailable = installedApps != null,
            ),
        )
    }

    fun dismissCustom() {
        _state.value = _state.value.copy(custom = CustomRootUiState())
    }

    /**
     * 修改某个模拟器的存档目录（首页行内「修改存档目录」专用）。
     *
     * 与 [openCustom] 的区别：
     * - **锁定类型**（[CustomRootUiState.lockType] = true）：这个模拟器的存档识别规则是确定的，
     *   让用户重选既多余又容易选错（选错类型 = 存档识别规则错 = "0 个存档"却一切正常）。
     * - 不需要先扫描：直接带着目标 emulatorId + 当前路径就开，页面上只出现这一个模拟器。
     */
    suspend fun openEditRoot(adapterId: String, currentPath: String, currentName: String? = null) {
        openLockedType(adapterId, currentPath, currentName, missingType = "这个模拟器不支持修改目录")
    }

    /**
     * 扫描页卡片上的「手动指定目录」（v1.65）。
     *
     * 场景：应用清单里有这个模拟器（`EmulatorScan` 来了），但一个存档目录都没探到。
     * 界面原来只写一句"回主页用「添加自定义」"，而 v1.35 起那个弹窗的类型固定是"整个目录"——
     * 对 melonDS 这种"ROM + 存档混放、靠配对识别"的模拟器，选成"整个目录"就是**用错规则**：
     * 能绑上、能上传，但它在云端是一整包文件，恢复也按整目录覆盖，不是"每个游戏一份存档"。
     *
     * 所以这里锁定成**这个模拟器自己的类型**（与首页「修改存档目录」同一套），
     * 用户在这一步说的是"melonDS 的存档在哪儿"，不是"这是个目录"。
     *
     * 不带旧路径：这个根还不存在，没有可预填的东西。
     */
    suspend fun openSpecifyRoot(adapterId: String) {
        openLockedType(adapterId, "", null, missingType = "这个模拟器不支持手动指定目录")
    }

    /**
     * 锁定类型地打开表单（[openEditRoot] / [openSpecifyRoot] 共用）。
     *
     * `missingType` 由调用方给：两个入口说"找不到类型"时的措辞不一样，共用一句会让
     * "修改"页说"不支持修改"、而用户在扫描页点的是"指定"。
     */
    private suspend fun openLockedType(
        adapterId: String,
        path: String,
        name: String?,
        missingType: String,
    ) {
        val types = runCatching { customTypes() }.getOrDefault(emptyList())
        val custom = WholeDirAdapter.isCustomEmulatorId(adapterId)
        // 自定义目录的 emulatorId 是 `custom:<名字>`，类型列表里只有模板项；按类型 id 找不到，
        // 所以这里按"是不是自定义"来决定用哪一项
        val picked = if (custom) {
            types.firstOrNull { it.adapterId == WholeDirAdapter.ID }
        } else {
            types.firstOrNull { it.adapterId == adapterId }
        }
        // 判重快照里必须剔掉**自己**：这个名字当然已经在用，不剔除会一进页面就报"已经用过"
        val taken = runCatching { customNames() }.getOrDefault(emptyList())
            .filterNot { name != null && WholeDirAdapter.sameName(it, name) }
        _state.value = _state.value.copy(
            custom = CustomRootUiState(
                open = true,
                types = types,
                typeId = picked?.adapterId,
                path = path,
                name = name.orEmpty(),
                allowRename = custom,
                lockType = true,
                refused = if (picked == null) missingType else null,
                takenNames = taken,
                // 改目录场景名字是只读的（改名=换身份），按钮在这里一律不给：
                // 能不能选名字由这一处决定，UI 不用再叠一层 lockType 判断（两处判断迟早会对不上）
                appPickerAvailable = false,
            ),
        )
    }

    fun selectCustomType(adapterId: String) {
        val c = _state.value.custom
        if (c.typeId == adapterId) return
        val next = c.types.firstOrNull { it.adapterId == adapterId } ?: return
        val previousHint = c.type?.pathHint
        _state.value = _state.value.copy(
            custom = c.copy(
                typeId = adapterId,
                // 用户没改过路径（还是上一个类型的示例）才替换，改过就保留他打的字
                path = if (c.path.isBlank() || c.path == previousHint) next.pathHint else c.path,
                // 换了类型，之前的探针结论就不再适用——不能让它继续亮着绿灯
                checked = null,
                refused = null,
            ),
        )
    }

    fun setCustomName(name: String) {
        val c = _state.value.custom
        // 名字变了 = **身份变了**（云端 `gameId` 就是它），旧探针结论里带着旧 emulatorId，
        // 继续亮着绿灯会让 confirm 落下一个"标签是新名字、身份是旧名字"的绑定。
        // 只有首尾空白不同不算改名（判重口径也只认 trim 后的字面）。
        val renamed = !WholeDirAdapter.sameName(c.name, name)
        _state.value = _state.value.copy(
            custom = c.copy(
                name = name,
                checked = if (renamed) null else c.checked,
                refused = null,
            ),
        )
    }

    fun setCustomPath(path: String) {
        val c = _state.value.custom
        _state.value = _state.value.copy(
            custom = c.copy(path = path, checked = null, refused = null, pickerNote = null),
        )
    }

    // ── 从应用列表选名称（v1.66）───────────────────────────────────────────────

    /**
     * 打开应用候选列表。
     *
     * 读列表失败**不当成"没有应用"**：那会让用户以为手机上一个应用都没装，
     * 而真实原因可能是系统在某种省电模式下拒绝查询。原因原样显示。
     */
    suspend fun openAppPicker() {
        val port = installedApps ?: return
        val c = _state.value.custom
        if (!c.appPickerAvailable) return
        _state.value = _state.value.copy(
            custom = c.copy(appPicker = AppPickerState(open = true, loading = true)),
        )
        val listed = runCatching { port() }
        val cur = _state.value.custom
        // 加载期间用户可能已经关掉弹窗：这时不要把它重新打开（会被当成"点一下又弹出来"）
        if (!cur.appPicker.open) return
        _state.value = _state.value.copy(
            custom = cur.copy(
                appPicker = listed.fold(
                    onSuccess = {
                        AppPickerState(
                            open = true,
                            loading = false,
                            // 按名字排一次：系统给的顺序是安装顺序，对找某个应用毫无帮助
                            items = it.sortedBy { a -> a.label.lowercase() },
                        )
                    },
                    onFailure = {
                        AppPickerState(
                            open = true,
                            loading = false,
                            error = it.message ?: "读取应用列表失败",
                        )
                    },
                ),
            ),
        )
    }

    fun closeAppPicker() {
        val c = _state.value.custom
        if (!c.appPicker.open) return
        _state.value = _state.value.copy(custom = c.copy(appPicker = AppPickerState()))
    }

    fun setAppQuery(query: String) {
        val c = _state.value.custom
        _state.value = _state.value.copy(custom = c.copy(appPicker = c.appPicker.copy(query = query)))
    }

    /**
     * 选中一个应用：把它的名字填进名称框，然后关掉列表。
     *
     * 走 [setCustomName] 而不是直接写字段——选名字等于改名（身份变了），
     * 旧的探针结论必须跟着作废，这条规矩只能有一个实现处。
     *
     * **只填名字，不猜目录**：应用包装在哪、把存档写在哪个目录，各家都不一样
     * （`Android/data/<包名>` 在 Android 11+ 根本读不到）。拿包名推一个路径填上去，
     * 十次有九次是错的，而用户会以为"它自己找到了"。
     *
     * [InstalledApp.label] 里可能带 `/` 或 `:`（如"XX/YY 模拟器"）：这两个字符会进
     * `gameId = custom:<名字>`，`/` 还会被云端当成路径分隔。这里换掉它俩，
     * 只影响"从列表选"这一条路径；手输的名字照旧按用户打的存（拦手输是另一件事）。
     */
    fun pickApp(app: InstalledApp) {
        val safe = app.label
            .replace('/', '-')
            .replace('\\', '-')
            .replace(':', '-')
            .trim()
        setCustomName(safe)
        closeAppPicker()
    }

    /**
     * 调系统目录选择器，把选中的绝对路径填进输入框。
     *
     * 选中路径后**清掉旧的探针结论**（和手填路径一样，新路径必须重新检查）；
     * 返回 null 时保留用户已填的路，只写一句说明——绝不假装选成功了。
     * 选中后不自动跑探针：SAF 返回的路径可能是 SD 卡 / 云端 provider，仍需用户点「检查」验证。
     */
    suspend fun pickCustomPath() {
        val path = runCatching { pickDirectory() }.getOrNull()
        val c = _state.value.custom
        if (path.isNullOrBlank()) {
            _state.value = _state.value.copy(
                custom = c.copy(
                    pickerNote = "没拿到目录（已取消，或这台设备没有可用的目录选择器）——请手动输入完整路径",
                ),
            )
            return
        }
        _state.value = _state.value.copy(
            custom = c.copy(path = path, checked = null, refused = null, pickerNote = null),
        )
    }

    /** 跑探针。**只有跑过探针才允许确认**——手输路径不经检查直接落库，等于把猜疑当事实。 */
    suspend fun checkCustom() {
        val c = _state.value.custom
        val adapterId = c.typeId ?: return
        // 没名字（自定义目录）或没路径时按钮本来就是灰的；真被调用也不许跑——
        // 探针会给"没有身份"的目录建一条绑定，落库后就是一张没法跨设备对齐的卡片
        if (!c.canCheck) return
        _state.value = _state.value.copy(custom = c.copy(checking = true, checked = null, refused = null))
        // 改目录场景（lockType）名字本来就在用，不算重名；新增时服务端还会再拦一次
        val result = runCatching { customProber(adapterId, c.path, c.name, c.lockType) }.getOrElse {
            CustomProbeResult.Refused(it.message ?: "检查失败")
        }
        val now = _state.value.custom
        _state.value = _state.value.copy(
            custom = when (result) {
                is CustomProbeResult.Probed -> now.copy(checking = false, checked = result.candidate)
                is CustomProbeResult.Refused -> now.copy(checking = false, refused = result.reason)
            },
        )
    }

    /** 确认并落库。返回是否写入（false 时原因在 [CustomRootUiState.refused]）。 */
    suspend fun confirmCustom(): Boolean {
        val c = _state.value.custom
        // 名字随绑定一起落库：主页与恢复页的标题都读它。
        // 留空按"没起名"处理（null），界面会退回目录名——不塞一个空串进去当标题
        val label = c.name.trim().takeIf { it.isNotEmpty() }
        val binding = (c.checked?.binding ?: return false).let { base ->
            // 身份必须与标签同源：`emulatorId` 就是 `custom:<名字>`。探针时名字一致时这里是空操作，
            // 但只有一处派生身份才不会出现"card 叫 A、键是 B"的绑定（那会让两条行抢同一份存档）
            if (c.allowRename && label != null) {
                base.copy(emulatorId = WholeDirAdapter.emulatorIdOf(label), customLabel = label)
            } else {
                base
            }
        }
        if (!c.canConfirm) {
            _state.value = _state.value.copy(
                custom = c.copy(refused = "这个目录现在还不能用，先看上面的探针结论"),
            )
            return false
        }
        _state.value = _state.value.copy(custom = c.copy(saving = true, refused = null))
        val result = runCatching { confirmer(listOf(binding)) }.getOrElse {
            _state.value = _state.value.copy(
                custom = _state.value.custom.copy(saving = false, refused = it.message ?: "保存失败"),
            )
            return false
        }
        if (result.saved <= 0) {
            // 原因来自服务层（路径重叠会走到这里）：原样展示，别用一句"探针没通过"盖掉真相
            _state.value = _state.value.copy(
                custom = _state.value.custom.copy(
                    saving = false,
                    refused = result.refused.firstOrNull()?.reason ?: "没有保存：探针没通过",
                ),
            )
            return false
        }
        _state.value = _state.value.copy(
            custom = _state.value.custom.copy(saving = false),
            saved = true,
            message = "已启用自定义目录",
        )
        return true
    }

    companion object {
        fun keyOf(b: RootBinding) = "${b.emulatorId}|${b.rootKey}|${b.path}"
    }
}
