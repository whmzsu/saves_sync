package dev.savesync.mobile.sync

import dev.savesync.mobile.domain.RootBinding
import dev.savesync.mobile.domain.SaveVersion
import dev.savesync.mobile.domain.SlotKind
import dev.savesync.mobile.emulator.WholeDirAdapter
import dev.savesync.mobile.spi.EmulatorAdapter

/**
 * M2 真实现所需的三个存储端口（架构 §9.1.3）。
 *
 * 只定义**引擎用得到的操作**，不做通用 DAO：端口越窄，SQLDelight 实现与内存假实现
 * 越不容易出现"一边能跑一边不能"的分叉。
 */

/** `local_snapshot` 一行的领域投影（缓存表，可重建）。 */
data class LocalSnapshotRecord(
    val gameId: String,
    val slotPath: String,
    val checksum: String,
    val sizeBytes: Long,
    val modifiedAt: Long,
    val slotKind: SlotKind,
    /** 所属 root 的 canonical 路径——按 root 取快照时用。 */
    val rootPath: String,
    /** 非空 = 用户在本机删过（§5.2.1 KEEP_CLOUD 的意图记录）。 */
    val localDeletedAt: Long? = null,
    val sampledAt: Long = 0L,
)

interface LocalSnapshotStore {
    suspend fun bySlot(gameId: String, slotPath: String): LocalSnapshotRecord?
    suspend fun byRoot(rootPath: String): List<LocalSnapshotRecord>
    suspend fun all(): List<LocalSnapshotRecord>
    suspend fun upsert(record: LocalSnapshotRecord)
    suspend fun markLocalDeleted(gameId: String, slotPath: String, at: Long)
    suspend fun clearLocalDeleted(gameId: String, slotPath: String)
    suspend fun deleteSlot(gameId: String, slotPath: String)
}

/** `save_version` 缓存表：base（上次成功同步的版本）来源（§5.2）。 */
interface SaveVersionStore {
    suspend fun latest(gameId: String, slotPath: String): SaveVersion?
    suspend fun bySlot(gameId: String, slotPath: String): List<SaveVersion>
    suspend fun insert(version: SaveVersion)
    /** 云端版本删除成功后移除其 base 记录（v1.74）；只影响这一条，不动同槽位其它版本。 */
    suspend fun deleteByKey(versionKey: String)

    /**
     * 每个槽位的最新一条 PRESENT 记录（v1.19）。
     *
     * 只给**设备清单**用：远端要知道"这台设备有哪些 (gameId, slotPath)"，
     * 而 `esc(gameId)` 不可逆，只能由拥有方自己报。别拿它当"本地现状"用——
     * 本地现状要读 `local_snapshot`（版本表记录的是"最近一次成功同步的版本"）。
     */
    suspend fun latestPerSlot(): List<SaveVersion>
}

/** `root_binding` 事实表：`SyncScope` → 要扫的 root（§5.1.6 / §9.1.2）。 */
interface RootBindingStore {
    suspend fun activeAll(): List<RootBinding>
    suspend fun activeByEmulator(emulatorId: String): List<RootBinding>
}

/**
 * 绑定写入端口：**只有扫描确认流程**能调（§4.6「不是自动信任」）。
 *
 * 单独一个端口而不是塞进 [RootBindingStore]，是为了让"谁能写事实表"这件事在类型上就看得见——
 * 引擎只拿到读端口，写错了编译期就报。
 */
interface RootBindingWriter {
    /**
     * 把 [binding] 置为 ACTIVE 并写入探针结论。
     *
     * 实现必须先把同一 `(emulatorId, rootKey)` 下其他 ACTIVE 行降级为 SUPERSEDED——
     * 一个 rootKey 同时两条 ACTIVE 会让 `SyncScope` 把一个模拟器扫两遍。
     */
    suspend fun activate(binding: RootBinding)

    /** 用户明确不用这个目录（改目录后撤销）：降级而不是删除，迁移回滚还要读。 */
    suspend fun supersede(emulatorId: String, rootKey: String, path: String)

    /**
     * 用户从主页「移除这个模拟器」（v1.37）：把它名下所有 ACTIVE 行一起降级。
     *
     * 只动本机的绑定：本地存档文件不删、云端版本不删。移除之后这个 `emulatorId`
     * 不再出现在 `activeAll()` 里——主页卡片消失、名字（自定义目录）随之释放，
     * 重新添加同一个名字就能重新对上云端那批版本。
     */
    suspend fun deactivate(emulatorId: String)

    /**
     * 只把探针结论写回（v1.21 启动重验用）：**不改 `state`，不动别的行**。
     *
     * 与 [activate] 的区别是语义，不是实现细节：`activate` 的意思是"以后用它"，
     * 会顺手把同 `rootKey` 的其他行降级；`updateProbe` 的意思是"我重新检查了它"，
     * 检查结果可能是不可用——此时**行必须留在 ACTIVE**，否则用户下次打开应用
     * 既看不到这个目录、也没法知道它坏了（§9.1.2 第 3 条：开机后权限可能变了）。
     *
     * 引擎只看 `capability`（`FileLocalScanner` 首行按 `READ_WRITE` 拦），
     * 所以把 capability 降下来就能让同步跳过它，不需要删行。
     */
    suspend fun updateProbe(binding: RootBinding)
}

/**
 * 「手动指定目录」时可选的类型（v1.24；v1.35 增加"整个目录"一种）。
 *
 * v1.24 的取舍：让用户选一个**已知模拟器类型**、只换路径，槽位枚举仍由 `adapter.identify()`
 * 决定（PPSSPP 的 `SAVEDATA/<GAMEID>/`、RetroArch 的 `saves/` 下那些 .srm），
 * 上传/下载/删除/恢复全部走同一条已验证的路径。
 *
 * v1.35 追加 `custom`：不再要求用户先答"这是哪个模拟器"，**整个目录当一份存档**。
 * 当初担心的成本（gameId 语义、云端清单键、墓碑判定）靠"路径 hash 当 gameId、
 * 单个整目录槽位"绕开了——键结构没变，只是粒度粗了一档，代价是目录内不能单独恢复某个游戏。
 */
data class CustomRootType(
    val adapterId: String,
    /** 用户看到的类型名（"PPSSPP"），不是 `ppsspp`。 */
    val label: String,
    /** 沿用适配器的 key，才能让"改目录"走 `supersedeOthers` 那条既有语义。 */
    val rootKey: String,
    /** 输入框预填的示例路径。 */
    val pathHint: String,
    /**
     * 可选（v1.89）：这个类型的"该填哪个目录"说明，弹窗里显示在输入框上方。
     *
     * melonDS 是第一个需要的：一个类型下有两种目录形态（ROM 旁 / 独立存档目录），
     * 用户在选目录前就得知道按自己的 melonDS 设置该填哪一个；只靠类型名里的
     * 「ROM 旁 / 独立存档目录」和占位符说不清。通用 UI 只负责渲染，不认 adapterId。
     */
    val explain: String? = null,
)

/**
 * 适配器注册表：`RootBinding.emulatorId` → 具体适配器。
 *
 * 引擎只认这个端口，不认识 `PpssppAdapter` / `RetroArchAdapter`——加新模拟器只需注册，
 * 不改引擎（§16.2 第 10 条）。
 */
interface AdapterRegistry {
    fun byEmulatorId(id: String): EmulatorAdapter?
    fun all(): List<EmulatorAdapter>

    /**
     * 该模拟器是否支持"手动指定目录"，以及它的 rootKey / 示例路径。
     *
     * 只有具体装配处（`SyncEngineFactory`）知道 `RootSpec.key` 这类细节，
     * 所以做成带默认实现的可选能力：老实现不写也不会崩，只是不支持自定义目录。
     */
    fun customRootType(adapterId: String): CustomRootType? = null

    fun customRootTypes(): List<CustomRootType> = all().mapNotNull { customRootType(it.id) }

    /**
     * 对某个 gameId 找能写回它的适配器（按 platform 前缀认领，认不出返回 null）。
     *
     * **必须是穷举表 + 默认 null，不能有"兜底给第一个适配器"**（v1.59）：
     * 从前 `else -> adapter.id != "custom"` 会让任何没登记的平台落到 PPSSPP。
     * 加 NDS 时这个坑当场就踩了——云端 `nds:NewSuperMarioBros` 在恢复页被列进
     * 「PPSSPP · 游戏存档」，本地路径还按 PPSSPP 的根拼，所以明明有档却标「云端有 · 本地没有」。
     * 认不出时返回 null，界面会说"没有能写回这个游戏的模拟器"——宁可不动，也不能写错地方。
     */
    fun byGameId(gameId: String): EmulatorAdapter? {
        val platform = gameId.substringBefore(':', "")
        val ownerId = when (platform) {
            // v1.35：自定义目录的 gameId 是 `custom:<名字>`（不是路径 hash）
            "custom" -> WholeDirAdapter.ID
            "psp" -> "ppsspp"
            "retroarch" -> "retroarch"
            "nds" -> "drastic"
            // v1.60：melonDS 独立前缀。共用 nds: 会让 melonDS 的 .sav 被交给
            // DraStic 适配器写回（扩展名/路径都不对），这正是 v1.59 那类认错主人
            "melonds" -> "melonds"
            // v1.78：3DS 的槽位是**目录**，交给任何单文件适配器写回都是坏档
            "3ds" -> "3ds"
            // v1.79：PS2 的槽位同样是**目录**（memcards / sstates），
            // 交给单文件适配器写回就是往目录名上写文件
            "ps2" -> "ps2"
            // v1.80：PS1（DuckStation）的槽位是单文件（memcards/*.mcd、savestates/*.sav）
            "ps1" -> "duckstation"
            // v1.81：PS Vita（Vita3K）的槽位是**目录**（savedata/<TITLE_ID>），
            // 交给单文件适配器写回就是往目录名上写文件
            "vita" -> "vita3k"
            else -> return null
        }
        return all().firstOrNull { it.id == ownerId }
    }
}
