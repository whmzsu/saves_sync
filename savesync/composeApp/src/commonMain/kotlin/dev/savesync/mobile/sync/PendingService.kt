package dev.savesync.mobile.sync

import dev.savesync.mobile.domain.RootBinding
import dev.savesync.mobile.domain.RootCapability
import dev.savesync.mobile.domain.SlotKind
import dev.savesync.mobile.fs.EntryKind
import dev.savesync.mobile.fs.FileOps

/**
 * 「待确认删除」的一项：本机**快照里还记着**、这次却**认不出来**的槽位（v1.67）。
 *
 * 这个状态本来就没有正确答案，只有两种处境，界面必须分开给动作：
 * - 云端也没版本（[cloudVersions] == 0）→ 只剩一条本地记录在空转，**清理记录**即可收工；
 * - 云端有版本 → 要么**从云端恢复**，要么承认本机这份确实不要了（后者这一版不做）。
 *
 * 为什么单独建一个服务，而不是复用对账结果：对账那边有批量消失熔断
 * （`MAX_DISAPPEAR_RATIO` = 30%），消失比例一高就只累加 `pendingDelete`、**根本不逐条走**
 * ——K80 上 melonDS 快照 5 条本地 3 条（40%）就是这个原因，那两条永远不会被单独处理。
 * 界面要列"是哪两个"，只能自己从 `local_snapshot` 读。
 */
data class PendingEntry(
    val emulatorId: String,
    /** 卡片标题（内置模拟器走名字表，自定义目录走用户起的名字）。 */
    val emulatorName: String,
    /** 槽位所在的根（canonical 绝对路径）。 */
    val rootPath: String,
    val gameId: String,
    /** 相对根的槽位路径；整目录自定义根为空串。 */
    val slotPath: String,
    val slotKind: SlotKind,
    /** 上次成功同步的时刻；从未同步过为 null。 */
    val lastSyncedAt: Long?,
    /**
     * 云端还剩几个版本；**-1 = 没查到**（云盘未连接 / 密码失效 / 请求失败）。
     *
     * 不能把"不知道"写成 0：0 的语义是"云端也没有"，那正好是允许清理的前提。
     * 混淆这两个数会让界面在断网时把所有条目都标成"可以清理"。
     */
    val cloudVersions: Int,
    /**
     * 存档文件此刻还在不在盘上（v1.67 真机复验后补）。
     *
     * **判"消失"用的是适配器还认不认得**（与对账同一口径），不是"文件在不在"。
     * K80 上那两条 `生化危机 死寂.sav` / `魂斗罗4.sav` 文件其实还在，只是配对的 ROM
     * 被移走了 → 适配器认不出 → 对账判"消失"。文案必须区分这两件事，
     * 否则用户会去清一条"文件明明还在"的记录，还以为存档被删了。
     */
    val filePresent: Boolean = false,
    /**
     * 离线名称库换名后的主标题（v1.82）。非 null 时 UI 显示它、副标题显示 [displayName] 原名；
     * null = 没命中 / 库不可用，UI 维持今天那一行 [displayName]。
     *
     * **替换的是显示名，不是 [displayName] 本身**：确认框要逐条念出槽位名，
     * 那份名单必须与文件名对得上，不能因为界面换了游戏名就改写清理目标的身份。
     */
    val nameResolved: String? = null,
) {
    val key: String get() = keyOf(gameId, slotPath)

    /**
     * 只显示槽位名。
     *
     * 整目录槽位补一句"整个目录"：恢复它会覆盖整个目录，只给个名字时用户会以为
     * 只覆盖一个文件。自定义根的 `slotPath` 是占位符 `root`（`WholeDirAdapter.ROOT_SLOT`），
     * 直接显示就是一行"root"（M34 真机截图里就是这样）——这时改用目录名。
     */
    val displayName: String get() = displayNameOf(rootPath, slotPath, slotKind)

    /** 列表主标题：库命中时用名字，否则原名。确认框仍用 [displayName]，保证身份可读。 */
    val resolvedName: String get() = nameResolved ?: displayName

    /** 云端确实有版本（可以恢复）。`-1`（不知道）不算。 */
    val hasCloudCopy: Boolean get() = cloudVersions > 0

    /**
     * 可以「从云端恢复」：云端有版本**且**本地文件真的不在了。
     *
     * 文件还在时不走恢复——恢复是"把云端那份写回来"，而这时候文件本来就在，
     * 真正的问题是这个槽位当前不被认得（例如配对 ROM 被移走），下载解决不了它。
     */
    val canRestore: Boolean get() = hasCloudCopy && !filePresent

    /**
     * 可以只清记录。
     *
     * 除了"云端也没版本"这种纯记录空转，**文件还在时也算**：清掉只是让这台机器不再跟踪
     * 这个槽位，磁盘上的文件一个字节不动，云端版本也照旧可从「从云端恢复」页取回。
     * 不这么定的话，K80 上这种"文件在、认不出、云端有版本"的条目会卡死在页面上——
     * 既不能恢复（恢复解决不了"认不出"），也没法收口。
     *
     * 唯独"文件不在 + 云端版本数未知"必须拒绝：断网时清掉，可能是唯一一份云端副本的索引。
     */
    val canClearRecord: Boolean get() = when {
        canRestore -> false
        cloudVersions == -1 && !filePresent -> false
        else -> true
    }

    companion object {
        /** 与 `local_snapshot` 的主键口径一致。 */
        fun keyOf(gameId: String, slotPath: String): String = "$gameId\n$slotPath"

        /**
         * 槽位原名的**唯一判据源**：列表标题、确认框、名称库查询都调这里，不许各拼一份。
         */
        fun displayNameOf(rootPath: String, slotPath: String, kind: SlotKind): String {
            val dirName = rootPath.trimEnd('/').substringAfterLast('/')
            val leaf = slotPath.trimEnd('/').substringAfterLast('/')
                .takeIf { it.isNotBlank() && it != "root" }
                ?: dirName
            return if (kind == SlotKind.DIRECTORY) "$leaf（整个目录）" else leaf
        }
    }
}

/** 一次待确认列表的完整快照。 */
data class PendingReport(
    val entries: List<PendingEntry> = emptyList(),
    /**
     * 打不开的根（SD 卡没插 / 目录被改名 / 探针判定不可写）。
     *
     * 这些根下的条目**不进 [entries]**：根读不到和"档被删了"在数据上长得一模一样，
     * 列出来再让人点「清理记录」，等于把一次拔卡变成一次不可逆的误操作。
     */
    val missingRoots: List<String> = emptyList(),
    /**
     * **整个根下的存档全都不见了**的目录（v1.67）。
     *
     * 最典型的成因不是"删档"，而是设置/目录变了：melonDS 关掉 "Save next to ROM file"
     * 之后，适配器在 ROM 目录里一个 `.sav` 也配不上，于是整批"消失"。这时候按条清理
     * 等于把同步历史一次抹掉，所以界面要单独拦一道。
     */
    val allGoneRoots: List<String> = emptyList(),
    /** 云盘是否可用；false 时所有 [PendingEntry.cloudVersions] 都是 -1。 */
    val cloudAvailable: Boolean = true,
) {
    /** 可以只清记录的条目（云端无版本，或文件还在、只放弃跟踪）。 */
    val clearableRecords: List<PendingEntry> get() = entries.filter { it.canClearRecord }

    val hasAnything: Boolean get() = entries.isNotEmpty() || missingRoots.isNotEmpty()
}

/** 云端版本数查询（窄端口：这个页面只要个数，不要版本详情）。 */
fun interface CloudVersionCounter {
    suspend fun count(gameId: String, slotPath: String): Result<Int>
}

/**
 * 「待确认删除」的读取与清理（v1.67）。
 *
 * 数据源全是事实表，**不用对账结果**：`local_snapshot`（记过哪些槽位）+ 适配器现状
 * （[currentKeys]，与对账同一口径）+ 云端版本数。三者一致才能说"这个槽位只剩记录"。
 *
 * 清理动作只有一件事：删掉 `local_snapshot` 里那一行，并把这个模拟器的 `pendingCount`
 * 按剩余条目重算。**不删任何文件**——云端文件一个字节也不动。
 */
class PendingService(
    private val bindings: RootBindingStore,
    private val snapshots: LocalSnapshotStore,
    private val versions: SaveVersionStore,
    private val stateStore: SyncStateStore,
    private val fs: FileOps,
    /**
     * 这个根现在**认得出**的槽位键（[PendingEntry.keyOf]）。
     *
     * 必须由适配器算（`identify`），不能拿"文件在不在"代替：两者在"ROM 被移走、
     * `.sav` 还躺着"这种情况下结论相反，而主页上那个数字是按适配器口径算的——
     * 两套口径会得到"主页说 2 个、点进去说 0 个"（真机第一版就是这样）。
     */
    private val currentKeys: suspend (RootBinding) -> Set<String>,
    /** null = 云盘没连（版本数一律 -1，界面不给清理入口）。 */
    private val cloud: CloudVersionCounter? = null,
    private val nameOf: (String) -> String = EmulatorNames::of,
    /** 离线游戏名库（v1.82）；默认空表 = 行为与接入前逐字一致，单测不必构造。 */
    private val gameNames: dev.savesync.mobile.domain.GameNames =
        dev.savesync.mobile.domain.GameNames.EMPTY,
) {

    /**
     * @param emulatorId 只看这一个模拟器；null = 全部。
     */
    suspend fun load(emulatorId: String? = null): PendingReport {
        val active = runCatching { bindings.activeAll() }.getOrDefault(emptyList())
            .filter { emulatorId == null || it.emulatorId == emulatorId }

        val entries = mutableListOf<PendingEntry>()
        val missingRoots = mutableListOf<String>()
        val allGoneRoots = mutableListOf<String>()
        for (b in active) {
            if (!rootReachable(b)) {
                missingRoots += b.path
                continue
            }
            val rows = snapshots.byRoot(b.path)
            if (rows.isEmpty()) continue
            val present = try {
                currentKeys(b)
            } catch (t: Throwable) {
                // 认不出来（适配器抛错）和"根读不到"同义：无从判断，别让人清
                missingRoots += b.path
                continue
            }
            val gone = rows.filter { PendingEntry.keyOf(it.gameId, it.slotPath) !in present }
            if (gone.isEmpty()) continue
            // "整批消失"要拦，但单槽位根不能算整批（v1.68）：只有一份存档的目录，
            // 用户删掉它就是 1/1 → 以前会被当成"设置变了"，横幅说"一个都没认出来"，
            // 和下面列出的"本地已删除"自相矛盾（M34 真机实测）。
            if (gone.size == rows.size && rows.size > 1) allGoneRoots += b.path
            for (row in gone) {
                entries += PendingEntry(
                    emulatorId = b.emulatorId,
                    emulatorName = labelOf(b),
                    rootPath = b.path,
                    gameId = row.gameId,
                    slotPath = row.slotPath,
                    slotKind = row.slotKind,
                    lastSyncedAt = versions.latest(row.gameId, row.slotPath)?.uploadedAt,
                    cloudVersions = cloud?.count(row.gameId, row.slotPath)?.getOrNull() ?: -1,
                    filePresent = fs.kind(localPathOf(b, row.slotPath)) != EntryKind.MISSING,
                    // v1.82：只换列表显示，不改 displayName（确认框/清理键仍按槽位原名）。
                    nameResolved = runCatching {
                        val raw = PendingEntry.displayNameOf(b.path, row.slotPath, row.slotKind)
                        val named = gameNames.of(row.gameId, raw)
                        named.original?.let { named.title }
                    }.getOrNull(),
                )
            }
        }
        return PendingReport(
            entries = entries.sortedWith(compareBy({ it.emulatorName }, { it.displayName })),
            missingRoots = missingRoots,
            allGoneRoots = allGoneRoots,
            cloudAvailable = cloud != null,
        )
    }

    /**
     * 清掉一条记录（**只删本机的这一行**）。
     *
     * 调用方负责在云端有版本时不给这个入口（[PendingEntry.canClearRecord]）。
     */
    suspend fun clear(entry: PendingEntry, now: Long) {
        clearAll(listOf(entry), now)
    }

    /** 批量清理（同一模拟器的多条一次收口，避免每条都重算一遍）。 */
    suspend fun clearAll(entries: List<PendingEntry>, now: Long) {
        if (entries.isEmpty()) return
        for (e in entries) snapshots.deleteSlot(e.gameId, e.slotPath)
        // 事实表跟着改：不写回 `pendingCount`，主页那行会一直显示旧数字到下一轮同步
        for (id in entries.map { it.emulatorId }.distinct()) {
            stateStore.setPending(id, countOf(id), now)
        }
    }

    /** 这个模拟器还剩几条待确认（只数本地，不查云端——清理后重算用，不该再走网络）。 */
    suspend fun countOf(emulatorId: String): Int {
        val active = runCatching { bindings.activeByEmulator(emulatorId) }.getOrDefault(emptyList())
        var n = 0
        for (b in active) {
            if (!rootReachable(b)) continue
            val present = runCatching { currentKeys(b) }.getOrNull() ?: continue
            n += snapshots.byRoot(b.path).count {
                PendingEntry.keyOf(it.gameId, it.slotPath) !in present
            }
        }
        return n
    }

    /**
     * 根能不能读：要求"探针判定可写"且目录真的在。
     *
     * 只看 `fs.kind` 不够——绑定可能还写着 READ_WRITE，而卡已经被拔掉；
     * 只看 capability 也不够——降级发生在启动重验，运行期照样会遇到。
     */
    private fun rootReachable(b: RootBinding): Boolean =
        b.capability == RootCapability.READ_WRITE && fs.kind(b.path) == EntryKind.DIRECTORY

    private fun localPathOf(b: RootBinding, slotPath: String): String =
        if (slotPath.isEmpty()) b.path else b.path.trimEnd('/') + "/" + slotPath

    private fun labelOf(b: RootBinding): String =
        b.customLabel?.takeIf { it.isNotBlank() } ?: nameOf(b.emulatorId)
}
