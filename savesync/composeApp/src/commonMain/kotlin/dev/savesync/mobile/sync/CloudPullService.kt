package dev.savesync.mobile.sync

import dev.savesync.mobile.domain.DeviceProfile
import dev.savesync.mobile.domain.GameIdentity
import dev.savesync.mobile.domain.GameIds
import dev.savesync.mobile.domain.PlatformTag
import dev.savesync.mobile.emulator.WholeDirAdapter
import dev.savesync.mobile.emulator.isCustomRoot
import dev.savesync.mobile.domain.RemoteSlot
import dev.savesync.mobile.domain.ResourceRef
import dev.savesync.mobile.domain.RootBinding
import dev.savesync.mobile.domain.RootCapability
import dev.savesync.mobile.domain.SaveKind
import dev.savesync.mobile.domain.SaveSlot
import dev.savesync.mobile.domain.SaveVariant
import dev.savesync.mobile.domain.SaveVersion
import dev.savesync.mobile.domain.SlotKind
import dev.savesync.mobile.domain.VersionState
import dev.savesync.mobile.fs.EntryKind
import dev.savesync.mobile.fs.FileOps
import dev.savesync.mobile.fs.SaveBackup
import dev.savesync.mobile.fs.SlotHasher
import dev.savesync.mobile.fs.TempWorkspace
import dev.savesync.mobile.net.CorruptRemoteVersionException
import dev.savesync.mobile.spi.EmulatorAdapter
import dev.savesync.mobile.spi.SaveVariantResolver
import dev.savesync.mobile.spi.RemoteSlotRef
import dev.savesync.mobile.spi.StorageBackend

/** 本地对某个远端槽位的现状。UI 用它决定默认勾不勾。 */
enum class LocalPresence {
    /** 本地没有 → 默认勾选 */
    MISSING,

    /** 本地有且与云端一致 → 禁选（没有意义） */
    SAME,

    /** 本地有但不一致 → 默认不勾（勾了会覆盖，覆盖前会留一份备份） */
    DIFFERENT,

    /** 本地存在但读不出来（权限/损坏）→ 默认不勾 */
    UNREADABLE,
}

data class PullItem(
    val ref: RemoteSlotRef,
    /** `null` = 找不到能写回这个 gameId 的适配器。 */
    val emulatorId: String?,
    val emulatorName: String,
    val displayName: String,
    /**
     * 显示名被离线库换过时的原 ID / 原文件名（v1.82）；null = 不显示副标题。
     * 只给 UI 看，不参与 key / gameId / 任何判据——名字改了，身份没改。
     */
    val nameOriginal: String? = null,
    /** 最新一版：用于本地状态比较与默认显示。 */
    val remote: RemoteSlot?,
    /**
     * 该槽位的全部云端版本，按时间倒序（`list()` 已排好）。
     *
     * 换机时同一槽位可能有多台设备传上来的并列版本（KEEP_BOTH 冲突组）。
     * 默认给 `listOfNotNull(remote)`——单版本的常见情况不用调用方重复填。
     */
    val versions: List<RemoteSlot> = listOfNotNull(remote),
    /** 存档根目录（写回目标的前半段）。 */
    val rootPath: String,
    /** 写回目标（`rootPath` + `slotPath`）。 */
    val localPath: String,
    val local: LocalPresence,
    /** 不可恢复的原因（原样展示，不翻译成"出错了"）。 */
    val problem: String? = null,
    /**
     * 本机在**这个槽位**上的标识（v1.45）：架构 + 系统 + 该槽位依赖的核心/模拟器版本。
     *
     * null = 本机也说不清（拿不到 ABI、或这个槽位不依赖版本）。null 时不做任何过滤，
     * 界面照旧显示全部版本——"不知道"不能当成"都一样"，也不能当成"都不行"。
     */
    val localPlatform: PlatformTag? = null,
    /** 云端版本里是否出现了平台段。false = 老客户端传的 / 电池存档，界面不分组。 */
    val tagged: Boolean = false,
    /**
     * 电池存档 / 即时存档（v1.47）。恢复页按它把同一个模拟器拆成两张卡：
     * 即时存档是内存快照，"能不能用不保证"这条提醒必须独立成块，不能被电池存档淹没。
     */
    val saveKind: SaveKind = SaveKind.BATTERY,
    /**
     * 写回目标是自定义根（v1.73）。备份落点按它决定，与同步链 `backupLocal()` 同源。
     * 不能拿适配器 ID 常量代替：适配器 ID 是 `custom`，
     * 而 `binding.emulatorId` 是 `custom:<名字>`，两套字符串判据不能互推。
     */
    val isCustomRoot: Boolean = false,
) {
    val key: String get() = ref.key

    /**
     * 默认可见的版本：与本机**同架构 + 同系统**的那些（v1.45）。
     *
     * 刻意**不**按模拟器版本过滤——用户要的是"版本不同也能下拉看到、能选"，
     * 只是默认不给不懂的那几个。云端没有任何平台段时（老数据/电池存档）、
     * 或本机自己说不清架构/系统时，返回全部：**"不知道"不能当成"都不行"**，
     * 那会把整页版本凭空藏掉。
     */
    val samePlatformVersions: List<RemoteSlot>
        get() = if (!tagged || localPlatform == null) versions
        else versions.filter { it.platform?.samePlatformAs(localPlatform) == true }

    /** 需要展开才能看到的：架构或系统与本机不同，或压根没记录（老客户端上传的 state）。 */
    val otherPlatformVersions: List<RemoteSlot>
        get() = if (!tagged || localPlatform == null) emptyList() else versions - samePlatformVersions.toSet()

    /**
     * 默认恢复的版本：先找**完全同构**的（架构 + 系统 + 核心/模拟器版本都一致），
     * 再退到同架构同系统的最新一版，最后才是最新一版。
     *
     * 三级退让的理由：同架构同系统但核心版本不同，读出的概率明显低于完全同构；
     * 而"只因为都不同就默认不勾"会让换机场景变成"整页都要手动挑"。
     */
    val defaultVersionKey: String?
        get() = versions.firstOrNull { it.platform?.sameVariantAs(localPlatform) == true }?.versionKey
            ?: versions.firstOrNull { it.platform?.samePlatformAs(localPlatform) == true }?.versionKey
            ?: versions.firstOrNull()?.versionKey

    /**
     * 可选 = 有明确去处，且"本地已经一样"时**确实没有别的选择**。
     *
     * v1.68 补了后半句：云端挂着两份不同内容时，本机与其中一份一致（[LocalPresence.SAME]）
     * 并不等于没事可做——另一份还在云端，用户可能就是要换回那一份。
     * 从前一律把 SAME 判成不可选，界面上连版本列表都展开不了，等于把出口焊死了。
     * 仍然不进默认勾选（[defaultSelectable] 要求本地缺失），所以不会替用户做决定。
     */
    val selectable: Boolean
        get() = problem == null &&
            (local != LocalPresence.SAME || hasParallelVersions) &&
            defaultVersionKey != null

    /**
     * 云端这个槽位里**内容不同**的版本数（v1.68）。
     *
     * 为什么单独算：两台设备各改一次会走 KEEP_BOTH，云端从此挂着两份不同的内容，
     * 而两边本地各自看着"已同步"——永远不收敛，界面上却一点痕迹都没有。
     * 这里只数不同 checksum，同一份内容传了两遍（重复上传/重试）不算冲突。
     */
    val distinctContentCount: Int
        get() = versions.map { SlotHasher.short(it.checksum) }.distinct().size

    /** 云端存着两份以上不同内容 = 需要人来挑一份（页面据此默认展开版本列表）。 */
    val hasParallelVersions: Boolean get() = distinctContentCount > 1

    /**
     * 默认可勾（v1.61）：在 [selectable] 之上再要求"默认那一版同架构同系统"。
     *
     * 设计里"默认勾选"的判据是同构（见 `Compatibility.sameVariantAs` 注释），但 [defaultVersionKey]
     * 三级退让的最后一级会兜到最新一版——于是异平台的档只要"本地没有"就被默认勾上，
     * 真机上把 AVD（x64）的档默认勾进 arm64 手机的目录就是这个坑。这里补上平台判据：
     * 默认勾的那一版必须 `samePlatformAs` 才放行，异平台档仍可手动勾（[selectable] 不变）。
     *
     * 两种豁免沿用 [samePlatformVersions] 的"不知道不能当成都不行"：
     * - 电池存档 / 老客户端版本（`!tagged`）：没有平台段可比，照旧默认勾；
     * - 本机说不清（`localPlatform == null`）：不替用户做判断。
     */
    val defaultSelectable: Boolean
        get() {
            if (!selectable || local != LocalPresence.MISSING) return false
            if (!tagged || localPlatform == null) return true
            val defaultVersion = versions.firstOrNull { it.versionKey == defaultVersionKey } ?: return false
            return defaultVersion.platform?.samePlatformAs(localPlatform) == true
        }
}

data class PullPlan(
    val items: List<PullItem>,
    val scannedAt: Long,
    /**
     * 非空 = 整体被拦下，[items] 为空。
     *
     * 与逐条的 `problem` 不同：那是"这一项不能恢复"，这是"这次不恢复任何东西"。
     * 混在一起会让用户以为"只有几条坏了"，其实是云端布局本身不对。
     */
    val guardMessage: String? = null,
    /**
     * 设备目录名（8 位短 ID）→ 设备名（v0.3.39）。由 [enumerateSlots] 顺手读出，不额外请求；
     * 为空表 / 查不到某台设备时，版本行退回「来自另一台设备（短ID）」旧文案。
     */
    val deviceNames: Map<String, String> = emptyMap(),
) {

    /**
     * 进页默认勾选：**空集**（v0.54 / 0.3.32）。
     *
     * 从前这里默认勾"本地没有"的全部项。rule 本身没写错，但换了场景：手机上装了几家模拟器、
     * 云盘又有别的设备的历史时，"本地没有"不再等于"用户想要"——razr 真机上 82 条里
     * 默认勾了 21 条、跨 5 家模拟器，一键「恢复 21 个」会往没打算用的模拟器目录写文件。
     * 现在恢复写盘必须由人主动勾；想一次取回"本机没有的"用页级「全选本机没有的（S）」，
     * 它选的就是 [suggestedSelection]（判据与原来完全一致，只是不再替用户预勾）。
     */
    val defaultSelection: Set<String> = emptySet()

    /**
     * 「本机没有的」集合（v0.54 / 0.3.32）：只给恢复页的一键按钮「全选本机没有的（S）」用。
     *
     * 判据没动：可勾（[PullItem.selectable]）+ 本地 MISSING + 默认那一版同架构同系统
     * （[PullItem.defaultSelectable]，异平台档靠它挡住）。换机标准场景仍是"点一下全取回"，
     * 只是那一下从自动变成用户按的。
     */
    val suggestedSelection: Set<String> =
        items.filter { it.defaultSelectable }
            .mapNotNull { it.defaultVersionKey }
            .toSet()

    val sameCount: Int = items.count { it.local == LocalPresence.SAME }
    val blockedCount: Int = items.count { it.problem != null }
    val missingCount: Int = items.count { it.local == LocalPresence.MISSING && it.problem == null }
    val differentCount: Int = items.count { it.local == LocalPresence.DIFFERENT }
}

data class PullOutcome(
    val downloaded: Int = 0,
    val failed: Int = 0,
    /** 逐条失败原因，最多保留若干条（不合并成一句"部分失败"）。 */
    val errors: List<String> = emptyList(),
    val manifestPublished: Boolean = false,
    /** 用户在阶段边界请求了停止（v0.3.49）：不是失败，也不代表"全部恢复完"。 */
    val cancelled: Boolean = false,
    /** 本次实际进入队列的份数（v0.3.49）：与 `PullProgress.total` 同源，供停止文案算剩余。 */
    val total: Int = 0,
) {
    val clean: Boolean get() = failed == 0 && !cancelled
}

/**
 * 换机下拉（架构 §5.1.4「新设备首次接入」）。
 *
 * 与 [DavRemoteReconciler] 的分工：对账是**本地驱动**——先知道本地有哪些槽位，再去问云端；
 * 换机是**云端驱动**——本地什么都没有，得先知道云端有哪些槽位。后者需要远端枚举，
 * 而 `esc(gameId)` 不可逆，只能读设备清单（[dev.savesync.mobile.spi.RemoteEnumerator]）。
 *
 * 三条安全规则：
 * 1. **默认只勾本地缺失的**。已存在的槽位一律默认不勾——覆盖别人的档必须是人主动勾。
 * 2. **路径不许逃出根目录**。清单是远端文件，可能被改坏或被伪造；`..` / 绝对路径直接判不可用。
 * 3. **写回后逐文件核对再记 base**（v1.54）。判据是"云端那版的文件都在、都对上"，不是"整个本地目录
 *    与云端一致"——写回是 merge 语义，本地多出来的文件不算失败。base 记云端那一版的 checksum
 *    而不是本地聚合值，否则下一轮会判成"云端变了"，同一个版本反复下载。
 */
class CloudPullService(
    private val backend: StorageBackend,
    private val enumerator: dev.savesync.mobile.spi.RemoteEnumerator,
    private val adapters: AdapterRegistry,
    private val bindings: RootBindingStore,
    private val snapshots: LocalSnapshotStore,
    private val versions: SaveVersionStore,
    private val fs: FileOps,
    private val clock: Clock,
    private val tempDir: String,
    /** 拉完发布本机清单（让下一台设备也能枚举到这些槽位）；null = 后端不支持。 */
    private val manifest: ManifestPublisher? = null,
    /**
     * 整目录自定义根的备份根（v1.38）：这类根不能把 `savesync-bak/` 写进被同步的目录
     * （会被当成存档内容一起上传），只能落应用私有目录。默认退化到 [tempDir]，
     * 生产环境必须传 filesDir 下的目录（cache 会被系统清掉）。
     */
    private val backupDir: String? = null,
    /** 每个槽位保留几份备份（v1.40）；默认 [SaveBackup.KEEP]，由设置页传真实值。 */
    private val backupKeep: Int = SaveBackup.KEEP,
    /** 本机运行环境（v1.45）：判断云端版本"是不是本机这一套"的默认依据。 */
    private val profile: DeviceProfile = DeviceProfile(),
    /**
     * 离线游戏名库（v1.82）；默认空表 = 行为与接入前逐字一致，单测不需要构造它。
     * 生产侧由 SyncEngineFactory 注入同一实例，与待确认删除页共用，保证一个判据源。
     */
    private val gameNames: dev.savesync.mobile.domain.GameNames =
        dev.savesync.mobile.domain.GameNames.EMPTY,
) {

    private val backupRoot: String = backupDir ?: tempDir

    private val workspace = TempWorkspace.Session(fs, tempDir, TEMP_PREFIX) { clock.nowMillis() }

    // ── 计划 ────────────────────────────────────────────────────────────────────

    suspend fun plan(): Result<PullPlan> = runCatching {
        // 上一次恢复如果被系统杀掉，`finally` 不会执行（v1.54）：进恢复页时先扫掉超龄残留，
        // 否则每杀一次就在私有缓存里多留一整份存档副本，用户既看不见也删不掉
        TempWorkspace.sweep(fs, tempDir, TEMP_PREFIX, clock.nowMillis())
        val refs = enumerator.enumerateSlots().getOrThrow()
        // 设备名映射是枚举时顺手读到的旁路信息：拿不到就当空表，绝不因为它让整页恢复失败
        val deviceNames = runCatching { enumerator.deviceNames() }.getOrDefault(emptyMap())
        val now = clock.nowMillis()
        // 上传侧有"暴增熔断"（DavRemoteReconciler），下载侧原来一条都没有。
        // 一次列出几百个槽位，正常用户不可能有这么多游戏；更可能是某台设备把
        // 非存档目录（存储根、`Documents`）当成存档根传了上来，或清单被改坏。
        // 这种情况下"默认只勾本地没有"也救不了：新设备上**全部**都是"本地没有"。
        if (refs.size > MAX_REMOTE_SLOTS) {
            return@runCatching PullPlan(
                items = emptyList(),
                scannedAt = now,
                guardMessage = "云端列出了 ${refs.size} 个存档，超过 ${MAX_REMOTE_SLOTS} 个的上限，已暂停恢复。" +
                    "这通常意味着某台设备把非存档目录（如存储根、Documents）当成存档目录同步了上去。" +
                    "请先在云端检查 save-sync/games/ 下有哪些目录，确认无误后再重试。",
                deviceNames = deviceNames,
            )
        }
        val bindingCache = HashMap<String, List<RootBinding>>()
        val items = refs.mapNotNull { ref ->
            val adapter = adapters.byGameId(ref.gameId)
            // 自定义目录的 emulatorId 就是 gameId（名字即身份），一个名字一个绑定；
            // 内置模拟器仍按 adapter.id 查
            val bindingOwner = if (adapter?.id == WholeDirAdapter.ID) ref.gameId else adapter?.id
            // 一个模拟器可能有两个可写根（v1.46：RetroArch 的 saves/ + states/），
            // 必须逐槽位挑，不能"取第一个"——见 pickBinding
            val roots = adapter?.let {
                bindingCache.getOrPut(bindingOwner!!) {
                    bindings.activeByEmulator(bindingOwner!!)
                        .filter { b -> b.capability == RootCapability.READ_WRITE }
                }
            }.orEmpty()
            buildItem(ref, adapter, pickBinding(adapter, roots, ref))
        }
        PullPlan(
            items = items.sortedWith(compareBy({ it.emulatorName }, { it.displayName })),
            scannedAt = now,
            deviceNames = deviceNames,
        )
    }

    /**
     * 这个云端槽位该写进哪个根（v1.46）。
     *
     * 为什么不能"取第一个可写根"：RetroArch 有 `saves/` 与 `states/` 两个根，
     * 云端槽位只记 `(gameId, slotPath)`。随便挑一个，`.state` 会被写进 `saves/`——
     * 写入成功、界面显示"已恢复"，模拟器却从 `states/` 读，用户进游戏一看还是旧档。
     *
     * 三级判据，按可信度从高到低：
     * 1. **本地已经有这个文件**：两个根都绑着时，文件在哪就是哪（同机恢复最准）
     * 2. **适配器说它属于哪个 rootKey**（`rootKeyOfSlot`）：新设备上本地空空，只能靠扩展名
     * 3. 第一个可写根：单根模拟器的老行为，也是"两个根都没匹配上"时的兜底
     */
    private fun pickBinding(
        adapter: EmulatorAdapter?,
        roots: List<RootBinding>,
        ref: RemoteSlotRef,
    ): RootBinding? {
        if (adapter == null || roots.isEmpty()) return null
        if (roots.size == 1) return roots.single()
        val safePath = if (isSafeRelativePath(ref.slotPath)) ref.slotPath else return roots.first()
        roots.firstOrNull { join(it.path, safePath).let { p -> fs.kind(p) != EntryKind.MISSING } }
            ?.let { return it }
        val key = runCatching { adapter.rootKeyOfSlot(safePath) }.getOrNull()
        return roots.firstOrNull { it.rootKey == key } ?: roots.first()
    }

    /**
     * 组装一条恢复项。
     *
     * 返回 `null` = 这个槽位在云端**确实没有版本了**（清单里的死条目），整条不再列出。
     * 只有"列版本成功且为空"才这么判：`list()` 失败是"不知道"，仍然要显示并原样报原因——
     * 把网络失败当成"云端清空了"，用户会以为自己的档被删了。
     */
    private suspend fun buildItem(
        ref: RemoteSlotRef,
        adapter: EmulatorAdapter?,
        binding: RootBinding?,
    ): PullItem? {
        // v1.82：名字先按老判据算出原名，再问名称库要不要换成看得懂的游戏名。
        // 自定义目录 / PS2 固定槽位不会走到查表分支（displayNameOfSlot 之前已返回），
        // 也不写副标题——它们的名字本身就是身份/类别，不是待翻译的 ID。
        val rawLabel = displayNameOfSlot(ref)
        val named = runCatching { gameNames.of(ref.gameId, rawLabel) }.getOrDefault(
            dev.savesync.mobile.domain.GameDisplayName(rawLabel)
        )
        val label = named.title
        val nameOriginal = named.original
        // 种类先问适配器（v1.47）：后面所有分支（含 blocked）都要带出去，
        // 否则"还没确认目录"的即时存档会掉进游戏存档卡里，分类本身就是假的
        val saveKind = adapter?.let { a ->
            runCatching { a.saveKindOfSlot(ref.slotPath) }.getOrDefault(SaveKind.BATTERY)
        } ?: SaveKind.BATTERY
        fun blocked(reason: String, local: LocalPresence = LocalPresence.MISSING) = PullItem(
            ref = ref,
            emulatorId = adapter?.id,
            emulatorName = adapter?.let { emulatorNameOf(it.id) } ?: "未知模拟器",
            displayName = label,
            nameOriginal = nameOriginal,
            remote = null,
            rootPath = binding?.path.orEmpty(),
            localPath = "",
            local = local,
            problem = reason,
            saveKind = saveKind,
        )

        if (!isSafeRelativePath(ref.slotPath)) return blocked("云端记录的路径不安全，已跳过：${ref.slotPath}")
        if (adapter == null) return blocked("没有能写回这个游戏的模拟器")
        val name = emulatorNameOf(adapter.id)
        if (binding == null) return blocked("还没有确认 $name 的存档目录")
        if (binding.capability != RootCapability.READ_WRITE) return blocked("存档目录是只读的，写不进去")

        val listing = backend.list(ref.gameId, ref.slotPath)
        val allVersions = listing.getOrElse {
            return blocked("读不到云端版本：${it.message ?: "未知原因"}")
        }
        // 清单只是索引（设备清单按设备分文件存，一台设备的死条目我们改不掉别人的）。
        // 版本全被淘汰/手工删掉的槽位只活在清单里：不列成"云端没有可用版本"继续占位——
        // 它恢复不了，留着只会让恢复页一年后堆满点不动的红字
        if (allVersions.isEmpty()) return null
        val remote = allVersions.first()

        // 整目录槽位的"本地路径"就是绑定目录本身，**不能再拼 slotPath**：
        // 拼上去会得到 `/…/GBA/GBA`（或 `/…/GBA/root`），写回时凭空多一层，等于写错地方
        val localPath = if (adapter.id == WholeDirAdapter.ID) binding.path else join(binding.path, ref.slotPath)
        val local = localStateOf(localPath, ref.slotKind, remote)
        // 恢复前的适配器闸门（v1.62）：目标旁边缺配套文件（如 melonDS 的同名 ROM）时，
        // 就算本地 MISSING 也不给默认勾、勾选前就能看见原因。写进 problem 后 selectable 自动为 false。
        // 适配器抛异常不能拖垮整页恢复列表——跟 saveKindOfSlot 一样容错。
        //
        // 两道闸门（v1.71）：[EmulatorAdapter.restoreBlocker] 看盘（缺配套文件），
        // [EmulatorAdapter.restoreBlockerOfSlot] 看路径形态（RetroArch 划掉扁平布局后，
        // 历史上按扁平上传的槽位写进去也没人读——必须在这里说清楚，不能让它默默写）
        val blocker = runCatching { adapter.restoreBlocker(localPath) }.getOrNull()
            ?: runCatching { adapter.restoreBlockerOfSlot(ref.slotPath) }.getOrNull()
        return PullItem(
            ref = ref,
            emulatorId = adapter.id,
            emulatorName = name,
            displayName = label,
            nameOriginal = nameOriginal,
            remote = remote,
            versions = allVersions,
            rootPath = binding.path,
            localPath = localPath,
            local = local,
            problem = blocker,
            localPlatform = profile.tag(variantOf(adapter, ref)),
            tagged = allVersions.any { it.platform != null },
            saveKind = saveKind,
            isCustomRoot = binding.isCustomRoot,
        )
    }

    /**
     * 本机在这个槽位上依赖的"版本段"（v1.45，v1.72 收敛）。
     *
     * 规则不再写在引擎里：引擎只做能力探测，判据由适配器自己的 [SaveVariantResolver] 提供，
     * 与它上传时产生 `SaveSlot.variant` 的规则同源。此前这里用 `when(adapter.id)` 把四家的
     * 规则重算一遍，RetroArch 的电池档就被误打成 `ra-<core>`（上传时其实不打）。
     *
     * 未实现该端口的适配器返回 null = "不知道是不是同构"，界面照实说，不冒充。
     */
    private suspend fun variantOf(adapter: EmulatorAdapter, ref: RemoteSlotRef): String? =
        (adapter as? SaveVariantResolver)?.variantFor(ref.gameId, ref.slotPath)

    private suspend fun localStateOf(localPath: String, kind: SlotKind, remote: RemoteSlot): LocalPresence =
        when (fs.kind(localPath)) {
            EntryKind.MISSING -> LocalPresence.MISSING
            EntryKind.UNREADABLE -> LocalPresence.UNREADABLE
            EntryKind.FILE -> when (kind) {
                // 云端是整目录、本地却是文件：形态不一致，不能覆盖（写回会失败或写坏）
                SlotKind.DIRECTORY -> LocalPresence.DIFFERENT
                SlotKind.FILE -> compare(SlotHasher.file(fs, localPath), remote)
            }
            EntryKind.DIRECTORY -> when (kind) {
                SlotKind.FILE -> LocalPresence.DIFFERENT
                SlotKind.DIRECTORY -> compare(SlotHasher.directory(fs, localPath), remote)
            }
        }

    private fun compare(localChecksum: String?, remote: RemoteSlot): LocalPresence = when {
        localChecksum == null -> LocalPresence.UNREADABLE
        SlotHasher.short(localChecksum) == SlotHasher.short(remote.checksum) -> LocalPresence.SAME
        else -> LocalPresence.DIFFERENT
    }

    // ── 执行 ────────────────────────────────────────────────────────────────────

    /**
     * @param selection 选中的**版本键**集合（`versionKey`），不是槽位键。
     *
     * 一个槽位只恢复一版——即使同一 slot 下用户在 UI 上勾了多版，这里也只取它列出的第一个，
     * 绝不把两版先后写进同一个本地路径（那等于让最后下载的那版静默覆盖前面那版）。
     */
    /**
     * 删除一个云端版本（v1.74）：`MOVE` 进 `_trash/`，90 天可回滚。
     *
     * 三条约束：
     * 1. **先 list 再 archive**——后端 `archive` 要 `slotOf` 上下文，而恢复页每次操作都新建
     *    service，上下文不带着；这里先 list 一次填上，同时确认目标版本确实还在（防并发下重复删）。
     * 2. **不写墓碑**（用户定）：别的设备看到的是"云端没这版" = Absent。v1.77 起同步链会读
     *    `_trash/`，回收站里那份与本机一致时**跟随删除、不再上传**；墓碑到期（90 天）被清掉后
     *    才会重新上传。界面两句说明要按这个口径写（别再写"下次同步会重新上传"）。
     * 3. 只删被点名的那条 base 记录，**不动本机文件、不动同槽位其它版本**。
     */
    suspend fun deleteVersion(ref: RemoteSlotRef, versionKey: String): Result<Unit> = runCatching {
        val present = backend.list(ref.gameId, ref.slotPath).getOrThrow()
        if (present.none { it.versionKey == versionKey }) {
            throw IllegalStateException("这一版已经不在云端了（可能刚被另一台设备删除）")
        }
        val remote = present.first { it.versionKey == versionKey }
        backend.archive(remote).getOrThrow()
        versions.deleteByKey(versionKey)
    }

    /**
     * @param onProgress 实时进度（v0.3.48）：每份开始 + 份内阶段各报一次。
     *   口径是**数量**：`total` = [chosen] 的份数（真正进入下载队列的份，含随后可能失败的），
     *   失败不改变分母、循环继续；不做字节/百分比（目录型槽位拿不到可信总字节）。
     */
    suspend fun pull(
        plan: PullPlan,
        selection: Set<String>,
        /** 阶段边界取消信号（v0.3.49）：每份**开始前**检查，当前份跑完才停。
         *  放在进度回调之前，保证既有 `pull(plan, keys) { ... }` 的尾随 lambda 仍绑在回调上。 */
        cancel: CancelSignal? = null,
        onProgress: suspend (PullProgress) -> Unit = {},
    ): PullOutcome {
        val chosen = plan.items.mapNotNull { item ->
            if (!item.selectable) return@mapNotNull null
            val version = item.versions.firstOrNull { it.versionKey in selection } ?: return@mapNotNull null
            item to version
        }
        if (chosen.isEmpty()) return PullOutcome()

        var downloaded = 0
        var stopped = false
        val errors = ArrayList<String>()
        val total = chosen.size
        for ((i, pair) in chosen.withIndex()) {
            // v0.3.49：已请求停止 → 不再发起下一份；当前份已经完整跑完（含写回与核对），
            // 不会出现半截本地档。分母 N 不变，UI 据此算「剩余 N−k 个未恢复」。
            if (cancel?.isRequested == true) {
                stopped = true
                break
            }
            val (item, version) = pair
            val index = i + 1
            // 进入队列就报第一句：适配器已不可用/取版本失败的那份也占一个序号——
            // 否则序号会凭跳格，与开头的「恢复 N 个」对不上
            onProgress(PullProgress(index, total, item.displayName, PullPhase.DOWNLOADING))
            val adapter = item.emulatorId?.let { adapters.byEmulatorId(it) }
            if (adapter == null) {
                errors += "${item.displayName}：适配器已不可用"
                continue
            }
            runCatching {
                pullOne(adapter, item, version) { phase ->
                    onProgress(PullProgress(index, total, item.displayName, phase))
                }
            }
                .onSuccess { downloaded++ }
                .onFailure { errors += "${item.displayName}：${it.message ?: "恢复失败"}" }
        }

        // 被中途停止时没有跑完整个清单，不发布清单（下一轮恢复/同步会照常发布）
        val published = if (stopped) false else (manifest?.publish() ?: false)
        return PullOutcome(downloaded, errors.size, errors.take(5), published, cancelled = stopped, total = total)
    }

    private suspend fun pullOne(
        adapter: EmulatorAdapter,
        item: PullItem,
        selectedVersion: RemoteSlot,
        onPhase: suspend (PullPhase) -> Unit = {},
    ) {
        val ref = item.ref
        // 必须重新 list：download 依赖后端内部的"槽位上下文"，且清单里的版本可能已被淘汰。
        // 按 versionKey 精确找回用户选的那一版——不能图省事取 firstOrNull()，那会悄悄下成最新版。
        val remote = backend.list(ref.gameId, ref.slotPath).getOrNull()
            ?.firstOrNull { it.versionKey == selectedVersion.versionKey }
            ?: throw IllegalStateException("选中的云端版本已消失，请重新扫描")

        val tmp = workspace.prepare(ref.slotKind)
        try {
            backend.download(remote, ResourceRef.FsPath(tmp)).getOrThrow()
            // v0.3.48：下载完成才进校验。文件型的字节校验虽在 download 内流式做完，
            // 这里仍照实报「校验中」——界面口径是下载中 → 校验中 → 写回中，不按类型玩隐藏
            onPhase(PullPhase.VERIFYING)
            // 目录型版本没有逐字节校验（文件型由 backend.download 做），必须在**覆盖本地之前**补上：
            // 恢复一次坏版本会把本地好档换成垃圾，之后只能靠 .bak 回退。
            // 返回的是这一版自带的内容清单，写回后还要拿它逐文件核对（见 verifyWrittenBack）
            val expected = verifyDownloadedTemp(ref.slotKind, tmp, remote)
            onPhase(PullPhase.WRITING)

            // 目标父目录可能还不存在（新设备上第一次恢复 `saves/snes9x/`）。
            // 不能靠适配器建：`mkdirs` 在安卓上只建最后一级，父缺了会静默失败。
            ensureParents(item.rootPath, item.localPath)

            // 覆盖前留一手（v1.38）。恢复页文案承诺"会留 .bak"，而这里此前**根本没有备份**——
            // 用户以为能退回，其实退不回。备份失败就不覆盖：这是唯一不可逆的动作
            if (fs.kind(item.localPath) != EntryKind.MISSING) {
                // v1.73：判据从 binding 带出来，与同步链 backupLocal() 同源。
                // 以前这里拿适配器 ID 常量猜"是不是自定义根"，等于引擎替备份层做判据
                val custom = item.isCustomRoot
                val root = if (custom) backupRoot else item.rootPath
                val rel = if (custom) {
                    "${SaveBackup.segment(ref.gameId)}/${WholeDirAdapter.ROOT_SLOT}"
                } else {
                    ref.slotPath
                }
                SaveBackup.of(fs, item.localPath, root, rel, clock.nowMillis(), backupKeep)
                    ?: throw IllegalStateException("覆盖前备份失败，已中止（本地存档未改动）")
            }

            val slot = SaveSlot(
                game = GameIdentity(
                    platform = ref.gameId.substringBefore(':', ""),
                    gameId = ref.gameId,
                    displayName = item.displayName,
                    sourceEmulator = adapter.id,
                ),
                kind = ref.slotKind,
                relativePath = ref.slotPath,
                checksum = "",
                sizeBytes = remote.sizeBytes,
                modifiedAt = remote.modifiedAt,
                localRef = ResourceRef.FsPath(item.localPath),
            )
            adapter.writeBack(slot, ResourceRef.FsPath(tmp)).getOrThrow()

            // 落盘后核对（v1.54）：**只核对云端版本里的那些文件**，本地多出来的不算失败。
            // 改前这里比的是"整个本地目录"的聚合值，而 `writeBack` 是 merge 语义（多余文件保留，
            // 这是设计），于是本地只要比云端版本多一个文件就必然不等 → 明明写回成功，
            // 却报"这一版可能在上传时损坏"，而**本地已经被覆盖了**。既说假话，又指错方向。
            verifyWrittenBack(ref.slotKind, tmp, item.localPath, expected, remote)

            // 快照记本地真实状态（含多余文件）：它回答的是"本地是什么"
            val full = SlotHasher.checksumOf(fs, slot)
                ?: throw IllegalStateException("写回后读不到：${item.localPath}")
            snapshots.upsert(
                LocalSnapshotRecord(
                    gameId = ref.gameId,
                    slotPath = ref.slotPath,
                    checksum = full,
                    sizeBytes = sizeOf(slot),
                    modifiedAt = slot.modifiedAt,
                    slotKind = ref.slotKind,
                    rootPath = item.rootPath,
                    sampledAt = clock.nowMillis(),
                )
            )
            // base 记**云端那一版自己的** checksum，不是本地聚合值（v1.54）。
            // 记本地值会让下一轮判成"本地没变、云端变了"→ 同一个版本反复下载；
            // 记云端值则判成"本地有额外改动"→ 上传一次就收敛，这才是真话。
            versions.insert(
                SaveVersion(
                    versionKey = remote.versionKey,
                    gameId = ref.gameId,
                    slotPath = ref.slotPath,
                    checksum = remote.checksum,
                    uploadedAt = remote.modifiedAt,
                    deviceId = remote.deviceId,
                    state = VersionState.PRESENT,
                    slotKind = ref.slotKind,
                )
            )
        } finally {
            // 无论成功、失败还是被取消都删掉这一份副本（v1.54）：它落在应用私有缓存，
            // 用户既看不见也删不掉。进程被杀时这里不会执行，由 plan() 的 sweep 兜底
            workspace.remove(tmp)
        }
    }

    // ── 工具 ────────────────────────────────────────────────────────────────────

    /**
     * 目录型版本的下载校验（v1.50）：与上传时同一个聚合公式。
     * 文件型不重算——`WebDavBackend.download` 已经 hash 过整串字节。
     *
     * 返回**这一版自带的内容清单**（文件型为空），供写回后逐文件核对复用：
     * 清单里的哈希就是刚刚校验过的那些，不需要再读一遍临时区。
     */
    private suspend fun verifyDownloadedTemp(
        kind: SlotKind,
        tmp: String,
        remote: RemoteSlot,
    ): List<SlotHasher.Leaf> {
        if (kind != SlotKind.DIRECTORY) return emptyList()
        // v1.73：与 SlotHasher.directory()（同步链用）共用同一个收集 + 非空判据入口，
        // 避免两处各写一遍 collectLeaves + isEmpty 后悄悄漂移。
        val leaves = SlotHasher.verifiedLeaves(fs, tmp)
            ?: throw IllegalStateException("下载下来的目录读不出来或是空的（云端版本可能损坏）")
        val actual = SlotHasher.aggregateHashes(leaves.map { it.rel to it.sha256 })
        if (SlotHasher.short(actual) != SlotHasher.short(remote.checksum)) {
            throw CorruptRemoteVersionException(remote.versionKey, remote.checksum, SlotHasher.short(actual))
        }
        return leaves
    }

    /**
     * 写回后逐文件核对（v1.54）。
     *
     * 判据只有一条：**云端版本里的每个文件，在本地都要按字节对上**（`rel` → 内容哈希）。
     * 本地多出来的文件不算失败——`writeBack` 是 merge 语义，那是"本地还有别的东西"，
     * 下一轮同步会把它当成本地改动传上去，这才是真话。
     *
     * 失败文案必须指对方向：临时区在写回前已经校验过，所以此刻不符只可能是**本地写入**的问题，
     * 不是"云端版本在上传时损坏"——原来那句话把用户引向云端，查半天什么也查不到。
     */
    private suspend fun verifyWrittenBack(
        kind: SlotKind,
        src: String,
        target: String,
        expected: List<SlotHasher.Leaf>,
        remote: RemoteSlot,
    ) {
        when (kind) {
            SlotKind.FILE -> {
                val want = SlotHasher.facts(fs, src)
                    ?: throw IllegalStateException("下载的临时文件读不出来：$src")
                val got = SlotHasher.facts(fs, target)
                if (got == null || got.size != want.size || got.sha256 != want.sha256) {
                    throw IllegalStateException(mismatchText(target.substringAfterLast('/'), want, got))
                }
                // 单文件没有 merge 语义：写回来的这一份必须就是版本名声称的那一份。
                // 真机上 `backend.download` 已经校验过一遍，这里是第二道——
                // 写回自身出错（转换、截断）时也能抓住，而不是留下一个"看起来恢复了"的错档
                if (!got.sha256.startsWith(remote.checksum)) {
                    throw CorruptRemoteVersionException(
                        remote.versionKey,
                        remote.checksum,
                        SlotHasher.short(got.sha256),
                    )
                }
            }

            SlotKind.DIRECTORY -> for (leaf in expected) {
                val dest = "$target/${leaf.rel}"
                val got = SlotHasher.facts(fs, dest)
                val want = SlotHasher.Facts(leaf.sha256, leaf.size)
                if (got == null || got.size != want.size || got.sha256 != want.sha256) {
                    throw IllegalStateException(mismatchText(leaf.rel, want, got))
                }
            }
        }
    }

    private fun mismatchText(rel: String, want: SlotHasher.Facts, got: SlotHasher.Facts?): String {
        val actual = got?.let { "${SlotHasher.short(it.sha256)}…（${it.size} 字节）" } ?: "读不到"
        return "写回后内容不符：$rel（应为 ${SlotHasher.short(want.sha256)}…/${want.size} 字节，实际 $actual）。" +
            "下载内容已校验通过，问题出在写入本地"
    }

    private suspend fun sizeOf(slot: SaveSlot): Long = when (slot.kind) {
        // 列父目录取 size：不必为了一个数字把内容读一遍
        SlotKind.FILE -> {
            val path = (slot.localRef as ResourceRef.FsPath).path
            fs.list(path.substringBeforeLast('/'))
                ?.firstOrNull { it.name == path.substringAfterLast('/') }?.size ?: 0L
        }
        // v1.53：只求大小就别把内容读进来。原实现走 SlotHasher.collect（含内容），
        // 恢复完一个大目录再算一次体积，等于又申请了一整份内存
        SlotKind.DIRECTORY -> SlotHasher.collectLeaves(fs, (slot.localRef as ResourceRef.FsPath).path)
            ?.sumOf { it.size } ?: 0L
    }

    private fun join(root: String, relative: String) = root.trimEnd('/') + "/" + relative.trimStart('/')

    /** 逐级建 `localPath` 的父目录（`FileOps.mkdirs` 只建最后一级）。 */
    private fun ensureParents(rootPath: String, localPath: String) {
        val base = rootPath.trimEnd('/')
        val rel = localPath.removePrefix(base).trim('/')
        if (rel.isEmpty()) return
        var cur = base
        for (seg in rel.split('/').dropLast(1)) {
            cur = "$cur/$seg"
            fs.mkdirs(cur)
        }
    }

    /**
     * 适配器 SPI 没有"显示名"（那是 `EmulatorInstance` 的字段），这里按 id 给个人类可读名。
     *
     * **委托给 [EmulatorNames] 而不是自己再排一张表**（v1.78）：从前这里与 `EmulatorNames.of`
     * 是两份独立映射，加适配器时漏登记一处，同一张卡片在主页叫 `melonDS`、在恢复页叫
     * `Melonds`——名字是用户判断"这是谁的档"的唯一依据，两个口径就等于说谎。
     */
    private fun emulatorNameOf(emulatorId: String): String = EmulatorNames.of(emulatorId)

    /**
     * 显示名只用于列表标题：存档目录名去掉扩展名，取不到就原样显示。
     *
     * **RetroArch 带核心前缀**（v1.75，`snes9x · Super Mario World`）：只给文件名的话，
     * 同一个 ROM 在 `snes9x` 与 `bsnes` 下两行字面一模一样，用户挑版本时没有任何依据；
     * 而它们本来就是两份互不相识的存档（core 是 `gameId` 键的一部分，换核心当换游戏）。
     * 扁平老数据 `coreOf == null`，保持原名——那种条目已被 `restoreBlockerOfSlot` 拦掉。
     */
    private fun displayNameOfSlot(ref: RemoteSlotRef): String {
        // 自定义目录：槽位名恒为 `root`（见 WholeDirAdapter），标题要用 gameId 里的名字，
        // 否则恢复页上一排都是 "root"
        if (ref.gameId.startsWith("${GameIds.PLATFORM_CUSTOM}:")) {
            return ref.gameId.substringAfter(':').ifBlank { "自定义目录" }
        }
        // 固定槽位名的适配器（PS2 的 `memcards` / `sstates`）：同上，末段对用户没有信息量。
        // 名字由 `EmulatorNames.slotLabel` 给（唯一判据源），引擎不自己拼
        EmulatorNames.slotLabel(ref.gameId)?.let { return it }
        val tail = ref.slotPath.substringAfterLast('/').ifEmpty { ref.gameId.substringAfterLast('/') }
        val stem = tail.substringBeforeLast('.')
        val name = stem.ifEmpty { tail }
        val core = GameIds.coreOf(ref.gameId)
        return if (core != null) "$core · $name" else name
    }

    private companion object {
        /**
         * 一次恢复的槽位上限（含不可恢复的）。
         *
         * 正常规模：一个模拟器几十个游戏，两家叠起来也就一两百。500 已经是极宽的上界，
         * 超过它基本不是"用户游戏特别多"，而是云端布局本身错了。
         */
        const val MAX_REMOTE_SLOTS = 500

        /** 临时工作区名前缀：`<tempDir>/pull-<时间戳>-<序号>`。sweep 靠它识别自己的残留。 */
        const val TEMP_PREFIX = "pull"

        /**
         * 清单是远端文件，不能假定可信：带 `..` 或绝对路径的记录会让写回落根目录之外。
         * 这不是"防御性编程"，是「远端数据可能被改坏或伪造」的直接后果。
         */
        fun isSafeRelativePath(path: String): Boolean {
            if (path.isBlank() || path.startsWith("/") || path.contains('\\')) return false
            if (path.length > 400) return false
            return path.split('/').none { it == ".." || it == "." || it.isEmpty() }
        }
    }
}
