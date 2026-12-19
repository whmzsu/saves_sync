package dev.savesync.mobile.sync

import dev.savesync.mobile.domain.BindingState
import dev.savesync.mobile.domain.RootBinding
import dev.savesync.mobile.domain.RootCapability
import dev.savesync.mobile.domain.RootSource
import dev.savesync.mobile.domain.SaveSlot
import dev.savesync.mobile.emulator.MelonDsAdapter
import dev.savesync.mobile.emulator.WholeDirAdapter
import dev.savesync.mobile.fs.EntryKind
import dev.savesync.mobile.fs.FileOps
import dev.savesync.mobile.spi.RootPath

/** 一个候选根的"证据"：让用户能判断"0 个存档"到底是没玩过还是探错了目录（UI §4.2）。 */
data class RootEvidence(
    /** 根目录下一级条目数（PPSSPP 的 `7 个文件夹`）。 */
    val entryCount: Int = 0,
    /** `identify` 数出来的存档单元数。 */
    val saveCount: Int = 0,
    /** 这些存档里最新的 mtime；`null` = 一个都没有。 */
    val latestModifiedAt: Long? = null,
)

/** 候选根：适配器给的路径 + 探针结论 + 证据。 */
data class RootCandidate(
    /** 探针后的绑定（`path` 已 canonical，`capability` 为真实值）。 */
    val binding: RootBinding,
    val evidence: RootEvidence,
    /** 探针失败原因（用户可见，原样展示，UI §6.4.2）。 */
    val validationMessage: String? = null,
    /** 通过了但有隐患（如探针删不掉），不阻止保存。 */
    val warning: String? = null,
    /** 当前已经就是 ACTIVE 绑定——UI 显示"已启用"，避免用户以为还要再点一次。 */
    val alreadyActive: Boolean = false,
    /**
     * 一级条目数异常多（> [BROAD_ENTRY_LIMIT]）——几乎不可能是存档目录。
     *
     * 与 [warning] 的区别：warning 只是提示，broad 会**禁止自动确认**。
     * 真正的存档根下面是 `SAVEDATA/`、`saves/` 或若干 core 目录，撑死几十个。
     */
    val broad: Boolean = false,
    /**
     * 路径与已确认的目录重叠（v1.37）：同一目录、或一父一子。
     *
     * 非空就是给用户看的拒绝理由（谁占了、会出什么事），它**禁止选中**——
     * 重叠的两条绑定会让同一批文件被传两遍、恢复时互相覆盖，而界面上两条都写着"已同步"。
     * 与 [warning] 的区别：warning 可以带着它保存，conflict 不行。
     */
    val conflict: String? = null,
    /**
     * 适配器自己给的"为什么这个目录像存档目录 / 前提是什么"（v1.63）。
     *
     * 不能并进 [RootBinding.note]：那条字段的取值优先级是 `探针 message ?: 探针 warning ?: 适配器说明`，
     * 一旦探针给了 warning（真机 K80 上 melonDS 就常年是"无法确认能否写入"），适配器的说明就被顶掉，
     * 而"请确认 Save next to ROM file 是打开的"这类前提恰恰要在**能力未知**时告诉用户。
     */
    val caveat: String? = null,
    /**
     * 可选（v1.89）：这次**手动指定/检查目录**会按哪种口径识别（原文给用户看）；null = 不区分。
     *
     * 只在 `probeCustomRoot` 里求值（取自 `adapter.rootNotice`，与确认后主页卡片同一句话）：
     * 检查结果只说"认出 N 个存档"不够——melonDS 的两种模式认出来的东西不同，
     * 用户得当场看见自己选的目录被当成了哪一种，认 0 个时也才解释得清。
     */
    val modeNotice: String? = null,
) {
    val usable: Boolean get() = binding.capability == RootCapability.READ_WRITE

    /** 可以勾选 / 可以落库：探针通过、且路径不与别人重叠。 */
    val selectable: Boolean get() = usable && conflict == null
}

/**
 * 一次确认落库的结果（v1.37）。
 *
 * 以前只返回条数，被拒的条目**一声不响地消失**：用户勾了两个目录、按了确认、
 * 界面说"已启用 2 个"（其实只写了 1 个），少的那条再也不会同步。所以拒绝必须连原因一起回。
 */
data class ConfirmOutcome(
    val saved: Int = 0,
    /** 没写进去的条目与原因（探针未通过 / 路径重叠），UI 原样展示第一条。 */
    val refused: List<RefusedBinding> = emptyList(),
)

data class RefusedBinding(val binding: RootBinding, val reason: String)

/** 一个模拟器实例的扫描结果。 */
data class EmulatorScan(
    val adapterId: String,
    val displayName: String,
    val packageName: String?,
    val versionName: String?,
    val roots: List<RootCandidate>,
    /**
     * 适配器 `locate` 会去探查的位置（v1.52）。
     *
     * 只在一个候选都没有时给界面用：把"没有找到存档目录"换成"我找过这些位置"，
     * 用户才能分辨"还没存过档"与"存到别处去了"。**只是位置，绝不据此建目录。**
     */
    val candidatePaths: List<String> = emptyList(),
    /**
     * 可选（v1.89）：一个候选都没有时，适配器要不要换一句"怎么找目录"的说明
     * （`adapter.noRootsHint`）。null = 沿用通用文案（"启动玩一下，目录由它自己建出来"）。
     */
    val noRootsHint: String? = null,
    /** `discover` / `locate` 抛异常时的原因；此时 [roots] 通常为空。 */
    val error: String? = null,
) {
    /**
     * 现在就能确认的根：探针通过且不与别人的目录重叠。
     *
     * 名字沿用 `usableRoots`（调用方多），但语义是"可落库"——冲突的根也 `usable`，
     * 只是不该被写进去，所以这里一并剔掉。
     */
    val usableRoots: List<RootCandidate> get() = roots.filter { it.selectable }
}

/** 一次完整扫描。纯数据，可序列化给 UI 层持有。 */
data class ScanReport(
    val emulators: List<EmulatorScan>,
    val scannedAt: Long,
) {
    val rootCount: Int get() = emulators.sumOf { it.roots.size }
    val usableCount: Int get() = emulators.sumOf { it.usableRoots.size }
    val hasAnyUsable: Boolean get() = usableCount > 0

    /**
     * UI §4.6 的"简化路径"：只有**全机 1 个模拟器 1 个可用根、且不是空目录**才自动确认。
     *
     * 多命中一律要用户确认——探测错目录的后果是"同步 0 条而界面一切正常"，
     * 用户会以为存档丢了。宁可多一次点击。
     */
    val autoConfirm: RootBinding?
        get() {
            if (emulators.size != 1) return null
            val e = emulators.single()
            if (e.roots.size != 1) return null
            val c = e.roots.single()
            // selectable 而不是 usable：与已确认目录重叠的根探针也能通过，但绝不能替用户确认它
            if (!c.selectable || c.alreadyActive) return null
            // 目录宽得不像存档目录：一律要用户自己点，不替他决定
            if (c.broad) return null
            // 从模拟器配置里读到的路径最可信：即使当前 0 存档也可以直接确认
            if (c.binding.source == RootSource.DETECTED) return c.binding
            return c.binding.takeIf { c.evidence.saveCount > 0 }
        }
}

/** 一个降级的根：以前确认过，现在探针不通过。 */
data class BrokenRoot(
    val emulatorId: String,
    /** 用户看到的路径原文（不缩写）。 */
    val path: String,
    val reason: String,
)

/** 一次启动重验的结论。 */
data class RevalidateReport(
    val checked: Int = 0,
    val degraded: List<BrokenRoot> = emptyList(),
    val checkedAt: Long = 0L,
) {
    val allGood: Boolean get() = degraded.isEmpty()
}

/**
 * 手动指定目录的结论（v1.24）。
 *
 * 分成"探针跑完了"和"连探针都没跑"两种，是因为 UI 要说的话完全不同：
 * 前者要展示能力/条目数/存档数（用户据此判断有没有选错目录），
 * 后者只是一句"路径本身不成立"，不该伪装成一次探针结果。
 */
sealed interface CustomProbeResult {
    data class Probed(val candidate: RootCandidate, val type: CustomRootType) : CustomProbeResult
    data class Refused(val reason: String) : CustomProbeResult
}

/**
 * 扫描与确认（架构 §4.1 / §6.4，UI §4.6）。
 *
 * **扫描是一步，确认是逐项**：这里只负责探测与产出候选，不替用户做决定
 * （唯一例外是 §4.6 的"1 个模拟器 1 个路径"简化路径，见 [ScanReport.autoConfirm]）。
 *
 * 关键顺序：**先跑四步探针，再用探针后的 capability 去 `identify`**。
 * 反过来的话适配器会因 `capability == UNKNOWN` 直接返回空表，扫描结果全是"0 个存档"——
 * 界面看起来正常，其实什么都没探到（M1 适配器就是这么设计的，见 `identify` 首行判断）。
 */
class ScanService(
    private val adapters: AdapterRegistry,
    private val validator: RootValidator,
    private val store: RootBindingStore,
    private val writer: RootBindingWriter,
    private val fs: FileOps,
    private val clock: Clock,
) : RootHealthKeeper {

    suspend fun scan(): ScanReport {
        // 已确认的绑定：既用来标"已启用"，也用来判路径重叠（v1.37）——
        // 同一批两次读库会有一瞬间的不一致，这里只读一次
        val active = runCatching { store.activeAll() }.getOrDefault(emptyList())
        val activeKeys = active.map { keyOf(it) }.toSet()

        val out = ArrayList<EmulatorScan>()
        for (adapter in adapters.all()) {
            val instances = try {
                adapter.discover()
            } catch (t: Throwable) {
                out += EmulatorScan(
                    adapterId = adapter.id,
                    displayName = adapter.id,
                    packageName = null,
                    versionName = null,
                    roots = emptyList(),
                    error = t.message ?: "发现失败",
                )
                continue
            }
            for (instance in instances) {
                val located = try {
                    adapter.locate(instance)
                } catch (_: Throwable) {
                    emptyList()
                }
                val candidates = dedupeSameDir(located).map { probe(adapter, it, activeKeys, active) }
                out += EmulatorScan(
                    adapterId = adapter.id,
                    displayName = instance.displayName,
                    packageName = instance.packageName,
                    versionName = instance.versionName,
                    roots = candidates,
                    // 只有"一个都没找到"才需要这份清单：探到根的时候界面会逐条展示路径与证据，
                    // 再多列一串"我也找过这些"只是噪音。求值也限定在这个条件下（会读 cfg 文件）。
                    candidatePaths = if (candidates.isEmpty()) {
                        try {
                            adapter.candidatePaths(instance).distinct()
                        } catch (_: Throwable) {
                            emptyList()
                        }
                    } else {
                        emptyList()
                    },
                    noRootsHint = if (candidates.isEmpty()) {
                        try {
                            adapter.noRootsHint(instance)
                        } catch (_: Throwable) {
                            null
                        }
                    } else {
                        null
                    },
                )
            }
        }
        return ScanReport(out, clock.nowMillis())
    }

    /**
     * 同一个目录可能以多种大小写被列出来（v1.64，真机 K80 实测）。
     *
     * melonDS 适配器的 hint 里同时有 `Roms/` `ROMs/` `roms/` 三种写法，而部分机型的
     * 模拟存储（FUSE/sdcardfs）**不区分大小写**：三条 hint 全命中，扫描页就出现三张
     * 「46 个条目 · 3 个存档」一模一样的卡片（`ls -id` 三个路径同一个 inode）。用户会迷惑，
     * 而「全选」一步就能把同一目录绑成三个根——存档数 ×3、同一文件传三次、恢复写三遍。
     *
     * 判据不能只看路径：真机可能真的是两个只差大小写的目录（大小写敏感的文件系统）。
     * 所以只在**两边列出来的条目名完全一致**时才认定是同一目录——同一目录必然一致，
     * 两个不同的目录凑巧同名同量几乎不可能。合并后保留先出现的那条（适配器 hint 的顺序里
     * 排在前面的就是它自己优先的写法）。
     */
    private fun dedupeSameDir(bindings: List<RootBinding>): List<RootBinding> {
        if (bindings.size <= 1) return bindings
        val kept = ArrayList<RootBinding>(bindings.size)
        val byLower = HashMap<String, RootBinding>()
        for (b in bindings) {
            val key = b.path.lowercase()
            val prev = byLower[key]
            if (prev == null) {
                byLower[key] = b
                kept += b
                continue
            }
            if (prev.path == b.path) continue            // 完全重复（原来的 distinctBy 行为）
            if (sameListing(prev.path, b.path)) continue // 同一目录的两个大小写别名
            kept += b                                    // 真是两个目录：都留下
        }
        return kept
    }

    private fun sameListing(a: String, b: String): Boolean {
        val la = fs.list(a) ?: return false
        val lb = fs.list(b) ?: return false
        if (la.size != lb.size) return false
        return la.map { it.name }.toSet() == lb.map { it.name }.toSet()
    }

    /**
     * 手动指定某个模拟器的存档目录（UI §4.6「添加自定义模拟器」，v1.24）。
     *
     * 手机上没有 PPSSPP/RetroArch 时，`discover()` 按包名直接返回空，扫描页就没有任何根可确认。
     * 这条路让用户只给路径、不装模拟器也能把目录接进来——槽位规则仍由适配器决定，
     * 所以同步/对账/换机恢复不需要为它写第二套。
     *
     * 两条硬性判据：
     * 1. **不存在就拒绝，绝不 `mkdirs`**。`RootValidator` 第 1 步在"父目录存在、自己没有"时会
     *    替用户建目录；手输路径最容易打错，替用户建一个错目录，下一轮巡检会把它当成
     *    "存档全没了"（M0 那个毁档形态）。创建目录是文件管理器的活，不是我们的。
     * 2. 路径必须先过 `fs.kind` 再进探针，理由同上：不能给探针任何造目录的机会。
     * 3. 自定义目录（`custom`）**新增时名字不许重**（v1.36）：名字是身份，重名会让旧的那条被
     *    `activate()` 静默取代。改已有那条的目录（[allowDuplicateName] = true）当然要放行——
     *    它与被取代的那条是同一个身份，放行才叫"改"，拦住就叫"永远改不了"。
     * 4. **路径不许与已确认的目录重叠**（v1.37）：同一目录或一父一子都拒绝。这条对内置模拟器
     *    的"手动指定目录"同样生效——重叠的后果与是谁加的无关。
     */
    suspend fun probeCustomRoot(
        adapterId: String,
        rawPath: String,
        name: String = "",
        /** 本次是"改已有这条的目录"（名字本来就在用），不是新增。 */
        allowDuplicateName: Boolean = false,
    ): CustomProbeResult {
        val type = adapters.customRootType(adapterId)
            ?: return CustomProbeResult.Refused("这个模拟器还不支持手动指定目录")
        val adapter = adapters.byEmulatorId(adapterId)
            ?: return CustomProbeResult.Refused("没有找到对应的模拟器适配器")

        val typed = rawPath.trim()
        if (typed.isEmpty()) return CustomProbeResult.Refused("路径不能为空")
        if (!typed.startsWith("/")) {
            return CustomProbeResult.Refused("要填绝对路径（以 / 开头），例如 ${type.pathHint}")
        }
        val canonicalTyped = fs.canonical(typed)
        // 适配器可下钻（v1.78）：有些模拟器的"用户能选的目录"与"引擎需要的根"不是同一层
        // （3DS 的 user folder 下面还有 sdmc/Nintendo 3DS/<id0>/<id1>）。归一必须发生在
        // **落库之前**——事后再改写目标，写后核对盯着老路径，必然报"写回后内容不符"。
        val path = when (val r = adapter.normalizeRootPath(canonicalTyped)) {
            is RootPath.Refused -> return CustomProbeResult.Refused(r.reason)
            is RootPath.Resolved -> fs.canonical(r.path)
            RootPath.Unchanged -> canonicalTyped
        }
        when (fs.kind(path)) {
            EntryKind.DIRECTORY -> Unit
            EntryKind.FILE -> return CustomProbeResult.Refused("$path 是一个文件，不是目录")
            EntryKind.MISSING -> return CustomProbeResult.Refused(
                "$path 不存在。请先在文件管理器里建好这个目录，再回来添加",
            )
            EntryKind.UNREADABLE -> return CustomProbeResult.Refused("$path 存在但读不到（权限被收回）")
        }

        val active = runCatching { store.activeAll() }.getOrDefault(emptyList())
        // 自定义目录（v1.35）：身份是**用户起的名字**，不是路径——换机后目录多半换了落点，
        // 按路径当键会让云端旧版本对新机器完全失联。名字空则拒绝：没名字就没法跨设备对齐
        val custom = adapterId == WholeDirAdapter.ID
        val label = name.trim()
        if (custom && label.isEmpty()) {
            return CustomProbeResult.Refused("先给它起个名字——换机时靠这个名字对上同一份存档")
        }
        val customId = if (custom) WholeDirAdapter.emulatorIdOf(label) else adapterId
        if (custom && !allowDuplicateName) {
            // **新增时不允许同名**（v1.36）。名字就是身份，重名不是"看着重"：
            // 落库时 `activate()` 会把同 emulatorId 的旧行 SUPERSEDED，用户只会看到
            // 原来那张卡片**悄悄消失**、新卡片指向另一个目录，而云端旧版本还挂在同一个 gameId 下。
            //
            // 判据只看名字，不比路径：同名 + 新路径正是"用户想再挂一个同名目录"，
            // 而那在语义上就是"把这一份存档换到别处去"——想保留原来的就别改名字。
            val clash = active.firstOrNull { b ->
                WholeDirAdapter.isCustomEmulatorId(b.emulatorId) &&
                    WholeDirAdapter.sameName(WholeDirAdapter.nameOf(b), label)
            }
            if (clash != null) {
                return CustomProbeResult.Refused(
                    "这个名字已经用过（${WholeDirAdapter.nameOf(clash)} 现在指向 " +
                        "${clash.displayPath.ifBlank { clash.path }}）。换一个名字——" +
                        "同名会被当成同一份存档。",
                )
            }
        }
        val candidate = RootBinding(
            emulatorId = customId,
            // 内置模拟器沿用适配器的 rootKey：confirm 时 supersedeOthers 会把这个 rootKey 的旧行挤掉，
            // 于是"手动指定的目录"就是"这个模拟器现在用的目录"，不会并存两个 ACTIVE 根。
            // 自定义目录固定一个 rootKey：一个名字只能绑一个目录
            rootKey = if (custom) WholeDirAdapter.ROOT_KEY else type.rootKey,
            path = path,
            // UI 唯一锚点：用户看到的是他自己输入的原文，不是 canonical 后的 emulated/0
            displayPath = typed,
            source = RootSource.USER_SELECTED,
            customLabel = if (custom) label else null,
            // 下钻过就说清"实际同步的是哪一层"：否则卡片显示的是 user folder，
            // 而云端槽位路径是相对更深一层的 title/…，用户对不上号
            note = if (path != canonicalTyped) "已定位到 $path" else null,
        )
        // 路径判重在探针**之前**：重叠是路径本身的事实，不必先往用户存储里写一个探针文件；
        // 而且这一步失败时，界面不该显示"探针通过"。
        // 自己不与自己比：同 (emulatorId, rootKey) 的旧行正是这次要取代的那条。
        PathOverlap.find(candidate, active)?.let {
            return CustomProbeResult.Refused(PathOverlap.describe(it))
        }
        val probed = probe(adapter, candidate, active.map { keyOf(it) }.toSet(), active)
        // 检查结果里写明按哪种口径识别（v1.89）：与确认后主页卡片的 rootNotice 同一句话，
        // 只对探针通过的目录求值（失败时没什么可识别的）。
        val modeNotice = if (probed.binding.capability == RootCapability.READ_WRITE) {
            try {
                adapter.rootNotice(probed.binding)
            } catch (_: Throwable) {
                null
            }
        } else {
            null
        }
        return CustomProbeResult.Probed(probed.copy(modeNotice = modeNotice), type)
    }

    /**
     * 保存用户确认的根。**不可用的根直接丢弃**（探针失败还存进去 = 以后每次都同步失败）。
     *
     * v1.37 起逐条判路径重叠：命中的不写、连原因一起回（[ConfirmOutcome.refused]）。
     * 判据要**逐条累加**——同一批里选了 `/A` 和 `/A/B`，只跟库里已有的比是发现不了的，
     * 两条会双双落库，正好造成重叠。
     */
    suspend fun confirm(bindings: List<RootBinding>): ConfirmOutcome {
        // "已经占着"的集合：库里 ACTIVE 的行 + 本次已接受的，后面的条目要跟这两者都比
        val accepted = ArrayList<RootBinding>().apply {
            addAll(runCatching { store.activeAll() }.getOrDefault(emptyList()))
        }
        val refused = ArrayList<RefusedBinding>()
        var saved = 0
        for (b in bindings) {
            if (b.capability != RootCapability.READ_WRITE) {
                refused += RefusedBinding(b, b.note ?: "这个目录现在写不进去，先看探针结论")
                continue
            }
            val clash = PathOverlap.find(b, accepted)
            if (clash != null) {
                refused += RefusedBinding(b, PathOverlap.describe(clash))
                continue
            }
            writer.activate(b.copy(state = BindingState.ACTIVE))
            // 写进去之后它就是"占着这个目录"的那条；同 emulatorId+rootKey 的旧行已被 activate 降级
            accepted.removeAll { it.emulatorId == b.emulatorId && it.rootKey == b.rootKey }
            accepted += b.copy(state = BindingState.ACTIVE)
            saved++
        }
        return ConfirmOutcome(saved = saved, refused = refused)
    }

    /**
     * 重探一个已有绑定（§9.1.2 第 3 条：开机后权限/SD 卡/用户在系统设置里撤销授权都可能变）。
     *
     * **v1.21 改**：以前不可用时只返回新状态、不写库，于是库里一直是 `READ_WRITE`，
     * 下次同步照旧去扫那个已经坏掉的目录——**探针跑了等于没跑**。
     * 现在不可用也写回（`updateProbe` 只改探针四列，行仍是 ACTIVE、不删），
     * 引擎按 `capability` 拦（`FileLocalScanner` 首行），同步就真的会跳过它。
     * 目录恢复可用后，下一次重验会把它拉回 `READ_WRITE`——自愈，不需要用户重扫。
     */
    suspend fun revalidate(binding: RootBinding): RootBinding {
        val wasUsable = binding.capability == RootCapability.READ_WRITE
        val v = validator.validate(binding.path, binding.emulatorId)
        val probe = binding.copy(
            // 不可用时保留原 path 定位：canonical 解析失败时 v.canonicalPath 未必等于库里那行
            path = if (v.usable) v.canonicalPath else binding.path,
            capability = v.capability,
            validatedAt = if (v.usable) clock.nowMillis() else null,
            validatedUptime = if (v.usable) clock.uptimeMillis() else null,
            // v1.23：原本就健康的根，note 是适配器给的长期提示（"没有骨架，请确认"），要留着；
            // 原本降级的根，note 就是失败原因本身——探针通过了它就不成立，必须清掉，
            // 否则主页会一边显示"已同步"一边挂着"目录不存在或无法访问"。
            note = v.message ?: v.warning ?: binding.note.takeIf { wasUsable },
        )
        if (v.usable) writer.activate(probe) else writer.updateProbe(probe)
        return probe
    }

    /**
     * 启动时把所有 `ACTIVE` 绑定重探一遍，返回降级清单。
     *
     * 为什么必须做：护栏只在"用户确认"与"从没同步过的新根"上生效。一条早先确认过的
     * `/sdcard` 绑定会永远被当成可写根——启动时没人重验它，它就一直是合法配置。
     * 这里把这类历史绑定也拉回同一条判据下。
     *
     * 单条失败不影响其余：某个根抛异常只记成"这条没验成"，不中断整轮。
     */
    suspend fun revalidateAll(): RevalidateReport {
        val active = runCatching { store.activeAll() }.getOrDefault(emptyList())
        val degraded = ArrayList<BrokenRoot>()
        var checked = 0
        for (b in active) {
            // 单条失败不中断整轮：某个根抛异常只说明"这条没验成"，其余照验
            val after = try {
                revalidate(b)
            } catch (_: Throwable) {
                continue
            }
            checked++
            if (after.capability != RootCapability.READ_WRITE) {
                degraded += BrokenRoot(
                    emulatorId = after.emulatorId,
                    path = after.displayPath.ifBlank { after.path },
                    reason = after.note ?: "目录当前不可用",
                )
            }
        }
        return RevalidateReport(checked = checked, degraded = degraded, checkedAt = clock.nowMillis())
    }

    // ── RootHealthKeeper（v1.23 巡检顺带修目录健康）─────────────────────────────

    /**
     * 巡检发现目录打不开 → 就地降级。
     *
     * **不写探针文件**：调用方给出的依据是 `fs.kind()`（纯 stat），已经足够判定不可达；
     * 再写探针既无意义（写不进去）又会在每次巡检时动用户存储。
     * `capability` 一降，`FileLocalScanner` 首行就会放过它，同步真的会跳过；
     * 主页 `brokenRows` 也立刻能看到——不用等下次重启。
     */
    override suspend fun markUnreachable(binding: RootBinding, reason: String) {
        // 已经是不可写/不可用的行不用再写：每轮巡检都调，避免同一事实反复落库
        if (binding.capability != RootCapability.READ_WRITE) return
        writer.updateProbe(
            binding.copy(
                capability = RootCapability.INVALID,
                // 明确清掉"上次验证通过"的时间：它现在不可用，留着会让 UI 误判新鲜度
                validatedAt = null,
                validatedUptime = null,
                note = reason,
            ),
        )
    }

    /**
     * 已降级的根：目录回来了就重跑完整探针。
     *
     * 两道前置判断，都是必需的：
     * - `capability == READ_WRITE/READ_ONLY` 直接返回 null：这两种说明**上一轮探针刚跑过**，
     *   结论没变就不可能变，每轮再探一次只是白写文件（周期检查接上后是每 10 分钟一次）。
     *   权限真的变了会由启动重验或用户重扫覆盖。
     * - `fs.kind != DIRECTORY` 直接返回 null：**安全底线**。`RootValidator` 第 1 步对
     *   "父目录存在、自己没有"的路径会 `mkdirs` 替用户创建；恢复探针绝不能顺手造出
     *   用户删掉的目录——那会让下一轮巡检把空目录当成"存档全没了"。
     */
    override suspend fun tryRecover(binding: RootBinding): RootBinding? {
        if (binding.capability != RootCapability.INVALID &&
            binding.capability != RootCapability.UNKNOWN
        ) {
            return null
        }
        if (fs.kind(binding.path) != EntryKind.DIRECTORY) return null
        val after = revalidate(binding)
        return after.takeIf { it.capability == RootCapability.READ_WRITE }
    }

    // ── 内部 ────────────────────────────────────────────────────────────────────

    private suspend fun probe(
        adapter: dev.savesync.mobile.spi.EmulatorAdapter,
        candidate: RootBinding,
        activeKeys: Set<String>,
        /** 已确认的绑定：判路径重叠用（v1.37）。 */
        active: List<RootBinding> = emptyList(),
    ): RootCandidate {
        val v = validator.validate(candidate.path, candidate.emulatorId)
        val binding = candidate.withValidation(
            canonicalPath = v.canonicalPath,
            capability = v.capability,
            validatedAt = if (v.usable) clock.nowMillis() else null,
            validatedUptime = if (v.usable) clock.uptimeMillis() else null,
            note = v.message ?: v.warning ?: candidate.note,
        )
        val slots: List<SaveSlot> = if (v.usable) {
            runCatching { adapter.identify(binding) }.getOrDefault(emptyList())
        } else {
            emptyList()
        }
        val evidence = evidenceOf(binding.path, slots)
        // 自定义目录是「整个目录一份存档」，不再做任何体量/数量拦截（0.3.41）：
        // 文件数、一级条目数、总字节都不设上限——例如 NDS 直接绑 ROM 目录，体积很容易超几百 MB。
        // 内置模拟器扫描根仍保留「一级条目 > BROAD_ENTRY_LIMIT 只挡自动确认」的宽目录提示。
        // 例外（0.3.43）：melonDS 的根就是用户的 ROM 目录（ROM 与同名 .sav/.mlN 平铺），
        // 600+ 个游戏时一级条目轻松过千，属于正常形态，不能按「宽得不像存档目录」拦确认。
        val broad = adapter.id !in BROAD_ENTRY_LIMIT_EXEMPT && evidence.entryCount > BROAD_ENTRY_LIMIT
        val broadNote = if (broad) {
            "这个目录有 ${evidence.entryCount} 个一级条目，不像某个模拟器的存档目录；" +
                "请确认路径是否选到了存储根或公共目录"
        } else null
        return RootCandidate(
            binding = binding,
            evidence = evidence,
            validationMessage = v.message,
            warning = listOfNotNull(v.warning, broadNote).joinToString("；").ifEmpty { null },
            // 适配器原话单独留一份：上面的 binding.note 会被探针 message/warning 顶掉（见 caveat 注释）
            caveat = candidate.note,
            alreadyActive = keyOf(binding) in activeKeys,
            broad = broad,
            // 与已确认目录重叠：能探通、但一律不许选（v1.37）
            conflict = PathOverlap.find(binding, active)?.let { PathOverlap.describe(it) },
        )
    }

    private fun evidenceOf(path: String, slots: List<SaveSlot>): RootEvidence = RootEvidence(
        entryCount = fs.list(path)?.size ?: 0,
        saveCount = slots.size,
        latestModifiedAt = slots.maxOfOrNull { it.modifiedAt }?.takeIf { it > 0 },
    )

    private fun keyOf(b: RootBinding) = "${b.emulatorId}|${b.rootKey}|${b.path}"
}

/**
 * 一级条目数上限。
 *
 * 真实存档根：PPSSPP 只有 `SAVEDATA/` + `SYSTEM/` 等几个；RetroArch 是 `saves/` 或
 * 若干 core 目录。200 已经是极其宽松的上界——超了基本就是选到了存储根/公共目录。
 */
internal const val BROAD_ENTRY_LIMIT = 200

/**
 * 「一级条目数」判据不成立的适配器（0.3.41 / 0.3.43）。
 *
 * - `custom`（整目录）：整个目录一份存档，用户绑的就是任意内容目录，条目数没有判别力。
 * - `melonds`：根是用户的 ROM 目录，ROM 与存档平铺在一起，游戏多时条目数必然过百。
 */
private val BROAD_ENTRY_LIMIT_EXEMPT = setOf(WholeDirAdapter.ID, MelonDsAdapter.ID)

/**
 * 0.3.41：自定义目录（整目录一份存档）的体量熔断已整体取消
 * （文件数、一级条目数、总字节均不再限制，NDS 绑 ROM 目录等大目录可直接确认）。
 */


/** 探针结论应用到绑定上的唯一写法，避免 probe/revalidate 两处字段漏改。 */
private fun RootBinding.withValidation(
    canonicalPath: String,
    capability: RootCapability,
    validatedAt: Long?,
    validatedUptime: Long?,
    note: String?,
) = copy(
    path = canonicalPath,
    capability = capability,
    validatedAt = validatedAt,
    validatedUptime = validatedUptime,
    note = note,
)
