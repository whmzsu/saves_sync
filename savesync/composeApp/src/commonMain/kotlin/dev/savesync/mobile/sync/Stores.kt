package dev.savesync.mobile.sync

import dev.savesync.mobile.domain.RootBinding
import dev.savesync.mobile.domain.SaveVersion
import dev.savesync.mobile.domain.SlotKind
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
 * 适配器注册表：`RootBinding.emulatorId` → 具体适配器。
 *
 * 引擎只认这个端口，不认识 `PpssppAdapter` / `RetroArchAdapter`——加新模拟器只需注册，
 * 不改引擎（§16.2 第 10 条）。
 */
interface AdapterRegistry {
    fun byEmulatorId(id: String): EmulatorAdapter?
    fun all(): List<EmulatorAdapter>

    /** 对某个 gameId 找能写回它的适配器（按 platform 前缀猜，找不到返回 null）。 */
    fun byGameId(gameId: String): EmulatorAdapter? {
        val platform = gameId.substringBefore(':', "")
        return all().firstOrNull { adapter ->
            when (platform) {
                "psp" -> adapter.id == "ppsspp"
                "retroarch" -> adapter.id == "retroarch"
                else -> true
            }
        }
    }
}
