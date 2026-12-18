package dev.savesync.mobile.testing

import dev.savesync.mobile.domain.BindingState
import dev.savesync.mobile.domain.GameIdentity
import dev.savesync.mobile.domain.ResourceRef
import dev.savesync.mobile.domain.RootBinding
import dev.savesync.mobile.domain.RootCapability
import dev.savesync.mobile.domain.RootSource
import dev.savesync.mobile.domain.SaveKind
import dev.savesync.mobile.domain.SaveSlot
import dev.savesync.mobile.domain.SaveVersion
import dev.savesync.mobile.domain.SlotKind
import dev.savesync.mobile.domain.SyncConfig
import dev.savesync.mobile.domain.VersionState
import dev.savesync.mobile.spi.EmulatorAdapter
import dev.savesync.mobile.sync.AdapterRegistry
import dev.savesync.mobile.sync.Clock
import dev.savesync.mobile.sync.CustomRootType
import dev.savesync.mobile.sync.LocalSnapshotRecord
import dev.savesync.mobile.sync.LocalSnapshotStore
import dev.savesync.mobile.sync.RebootDetector
import dev.savesync.mobile.sync.RootBindingStore
import dev.savesync.mobile.sync.RootBindingWriter
import dev.savesync.mobile.sync.SaveVersionStore
import dev.savesync.mobile.sync.SettingsStore
import dev.savesync.mobile.sync.SyncStateSnapshot
import dev.savesync.mobile.sync.SyncStateStore

/**
 * M2 真实现的共享夹具：内存版三张缓存表 + 假适配器 + 假时钟。
 *
 * 与 `SyncCoordinatorTest` 里那些假端口的差别：这里的 store **模拟真表的约束**
 * （`upsert` 不覆盖 `localDeletedAt`、`save_version` 按 `uploadedAt` 倒序取最新），
 * 否则单测全绿、真机全错——上一轮 `mark*` 静默无操作就是这么漏过去的。
 */

class FakeClock(var now: Long = 1_700_000_000_000L) : Clock {
    override fun nowMillis(): Long = now
    override fun uptimeMillis(): Long = now
}

class FakeReboot(var rebooted: Boolean = false) : RebootDetector {
    override fun wasReboot(currentUptime: Long): Boolean = rebooted
    override fun markCheck(uptime: Long) = Unit
}

class MemorySnapshotStore : LocalSnapshotStore {
    val rows = linkedMapOf<String, LocalSnapshotRecord>()
    private fun k(gameId: String, slotPath: String) = "$gameId\n$slotPath"

    override suspend fun bySlot(gameId: String, slotPath: String): LocalSnapshotRecord? = rows[k(gameId, slotPath)]

    override suspend fun byRoot(rootPath: String): List<LocalSnapshotRecord> =
        rows.values.filter { it.rootPath == rootPath }

    override suspend fun all(): List<LocalSnapshotRecord> = rows.values.toList()

    override suspend fun upsert(record: LocalSnapshotRecord) {
        val old = rows[k(record.gameId, record.slotPath)]
        // 真表的 ON CONFLICT 不覆盖 localDeletedAt —— 假实现必须一致
        rows[k(record.gameId, record.slotPath)] = record.copy(localDeletedAt = old?.localDeletedAt)
    }

    override suspend fun markLocalDeleted(gameId: String, slotPath: String, at: Long) {
        rows[k(gameId, slotPath)]?.let { rows[k(gameId, slotPath)] = it.copy(localDeletedAt = at) }
    }

    override suspend fun clearLocalDeleted(gameId: String, slotPath: String) {
        rows[k(gameId, slotPath)]?.let { rows[k(gameId, slotPath)] = it.copy(localDeletedAt = null) }
    }

    override suspend fun deleteSlot(gameId: String, slotPath: String) {
        rows.remove(k(gameId, slotPath))
    }
}

class MemoryVersionStore : SaveVersionStore {
    val rows = mutableListOf<SaveVersion>()

    override suspend fun latest(gameId: String, slotPath: String): SaveVersion? =
        rows.filter { it.gameId == gameId && it.slotPath == slotPath }.maxByOrNull { it.uploadedAt }

    override suspend fun bySlot(gameId: String, slotPath: String): List<SaveVersion> =
        rows.filter { it.gameId == gameId && it.slotPath == slotPath }.sortedByDescending { it.uploadedAt }

    override suspend fun insert(version: SaveVersion) {
        if (rows.none { it.versionKey == version.versionKey }) rows += version
    }

    override suspend fun deleteByKey(versionKey: String) {
        rows.removeAll { it.versionKey == versionKey }
    }

    override suspend fun latestPerSlot(): List<SaveVersion> =
        rows.filter { it.state == VersionState.PRESENT }
            .groupBy { it.gameId to it.slotPath }
            .mapNotNull { (_, list) -> list.maxByOrNull { it.uploadedAt } }
            .sortedWith(compareBy({ it.gameId }, { it.slotPath }))
}

/** 简单状态存储：M2 的单测不重点验它（M1 已验），给个可用实现让协调器能跑。 */
class MemoryStateStore : SyncStateStore {
    val rows = mutableMapOf<String, SyncStateSnapshot>()
    override suspend fun get(emulatorId: String) = rows[emulatorId] ?: SyncStateSnapshot(emulatorId = emulatorId)
    override suspend fun allEmulatorIds() = rows.keys.toList()
    override suspend fun markLocalCheck(emulatorId: String, at: Long) {
        rows[emulatorId] = get(emulatorId).copy(lastLocalCheckAt = at)
    }
    override suspend fun markRemoteCheck(at: Long) {
        rows["*"] = get("*").copy(lastRemoteCheckAt = at)
    }
    override suspend fun markSuccess(emulatorId: String, at: Long, attemptAt: Long) {
        // updatedAt 跟着写：真实现（SQL）每次变更都会写它，节奏带靠它判断"这次失败是否已被后来的成功推翻"
        rows[emulatorId] = get(emulatorId).copy(
            lastSuccessAt = at, lastAttemptAt = attemptAt, lastResult = "OK", updatedAt = at,
        )
    }
    override suspend fun markFailure(emulatorId: String, attemptAt: Long, code: String, message: String, at: Long) {
        rows[emulatorId] = get(emulatorId).copy(
            lastAttemptAt = attemptAt, lastResult = "FAILED", lastErrorCode = code,
            lastErrorMessage = message, updatedAt = at,
        )
    }
    override suspend fun markSkipped(at: Long) {
        rows["*"] = get("*").copy(lastResult = "SKIPPED")
    }
    override suspend fun markClockSkew(at: Long, code: String) {
        rows["*"] = get("*").copy(lastErrorCode = code)
    }
    override suspend fun setPending(emulatorId: String, count: Int, at: Long) {
        rows[emulatorId] = get(emulatorId).copy(pendingCount = count)
    }
}

/**
 * 假适配器：直接吐 `slots`，`identify` 按 binding 是否为可写根过滤（与真适配器一致）。
 * `writeBack` 把源内容落进槽位路径，用来验证下载链路。
 *
 * 传入 [fs]（如 `MemoryFs`）时用它与生产侧一致的 `FileOps` 拷贝；否则退回 `java.io`。
 */
class FakeAdapter(
    override val id: String,
    override val packageNames: List<String> = listOf("fake.$id"),
    var slots: List<SaveSlot> = emptyList(),
    private val fs: dev.savesync.mobile.fs.FileOps? = null,
) : EmulatorAdapter {

    var writeBackFailure: String? = null
    val written = mutableListOf<String>()

    /** 根级说明（v1.71）：模拟"有档没采集"这类扫描器要说的话。 */
    var notice: String? = null

    override suspend fun rootNotice(binding: RootBinding): String? = notice

    override suspend fun discover() = emptyList<dev.savesync.mobile.spi.EmulatorInstance>()
    override suspend fun locate(instance: dev.savesync.mobile.spi.EmulatorInstance) = emptyList<RootBinding>()

    override suspend fun identify(binding: RootBinding): List<SaveSlot> {
        if (binding.capability != RootCapability.READ_WRITE) return emptyList()
        return slots.filter { it.game.sourceEmulator == id }
    }

    override suspend fun writeBack(slot: SaveSlot, source: ResourceRef): Result<Unit> {
        writeBackFailure?.let { return Result.failure(IllegalStateException(it)) }
        val from = (source as? ResourceRef.FsPath)?.path ?: return Result.failure(IllegalArgumentException("bad source"))
        val to = (slot.localRef as? ResourceRef.FsPath)?.path ?: return Result.failure(IllegalArgumentException("bad slot"))
        val ok = if (fs != null) copyWithFs(slot, from, to) else copyWithJavaIo(slot, from, to)
        if (!ok) return Result.failure(IllegalStateException("写回失败：$to"))
        written += to
        return Result.success(Unit)
    }

    private fun copyWithFs(slot: SaveSlot, from: String, to: String): Boolean = when (slot.kind) {
        SlotKind.FILE -> {
            val bytes = fs!!.readBytes(from) ?: return false
            to.substringBeforeLast('/', "").takeIf { it.isNotEmpty() }?.let { fs.mkdirs(it) }
            fs.writeBytes(to, bytes)
        }
        SlotKind.DIRECTORY -> {
            val files = dev.savesync.mobile.fs.SlotHasher.collect(fs!!, from) ?: return false
            fs.mkdirs(to)
            var ok = true
            for ((rel, bytes) in files) {
                val dest = "$to/$rel"
                dsEnsure(fs, dest.substringBeforeLast('/', ""))
                if (!fs.writeBytes(dest, bytes)) ok = false
            }
            ok
        }
    }

    private fun dsEnsure(fs: dev.savesync.mobile.fs.FileOps, dir: String) {
        fs.mkdirs(dir)
    }

    private fun copyWithJavaIo(slot: SaveSlot, from: String, to: String): Boolean = when (slot.kind) {
        SlotKind.FILE -> try {
            val src = java.io.File(from)
            val dst = java.io.File(to)
            dst.parentFile?.mkdirs()
            dst.writeBytes(src.readBytes())
            true
        } catch (_: Throwable) {
            false
        }
        SlotKind.DIRECTORY -> try {
            val src = java.io.File(from)
            val dst = java.io.File(to)
            dst.mkdirs()
            src.walkTopDown().filter { it.isFile }.forEach { f ->
                val rel = f.relativeTo(src).path
                val target = java.io.File(dst, rel)
                target.parentFile?.mkdirs()
                target.writeBytes(f.readBytes())
            }
            true
        } catch (_: Throwable) {
            false
        }
    }
}

class FakeRegistry(
    private val adapters: List<EmulatorAdapter>,
    /** 支持"手动指定目录"的类型（v1.24）；空 = 只有扫描这一条路。 */
    private val customTypes: List<CustomRootType> = emptyList(),
) : AdapterRegistry {
    override fun byEmulatorId(id: String): EmulatorAdapter? = adapters.firstOrNull { it.id == id }
    override fun all(): List<EmulatorAdapter> = adapters
    override fun customRootType(adapterId: String): CustomRootType? =
        customTypes.firstOrNull { it.adapterId == adapterId }
}

/**
 * 内存版 `root_binding`：模拟真表"同一 `(emulatorId, rootKey)` 只允许一条 ACTIVE"。
 *
 * 这条约束如果假实现不模拟，单测会全绿而真机上同一个目录被扫两遍。
 */
class MemoryBindingStore : RootBindingStore, RootBindingWriter {
    val rows = linkedMapOf<String, RootBinding>()

    private fun k(b: RootBinding) = "${b.emulatorId}|${b.rootKey}|${b.path}"

    override suspend fun activeAll(): List<RootBinding> =
        rows.values.filter { it.state == BindingState.ACTIVE }

    override suspend fun activeByEmulator(emulatorId: String): List<RootBinding> =
        activeAll().filter { it.emulatorId == emulatorId }

    override suspend fun activate(binding: RootBinding) {
        rows.keys.filter { key ->
            val b = rows.getValue(key)
            b.emulatorId == binding.emulatorId && b.rootKey == binding.rootKey && b.path != binding.path
        }.forEach { rows[it] = rows.getValue(it).copy(state = BindingState.SUPERSEDED) }
        rows[k(binding)] = binding.copy(state = BindingState.ACTIVE)
    }

    override suspend fun supersede(emulatorId: String, rootKey: String, path: String) {
        val key = "$emulatorId|$rootKey|$path"
        rows[key]?.let { rows[key] = it.copy(state = BindingState.SUPERSEDED) }
    }

    override suspend fun deactivate(emulatorId: String) {
        rows.keys.filter { rows.getValue(it).emulatorId == emulatorId }
            .forEach { rows[it] = rows.getValue(it).copy(state = BindingState.SUPERSEDED) }
    }

    override suspend fun updateProbe(binding: RootBinding) {
        val key = k(binding)
        val old = rows[key] ?: return
        rows[key] = old.copy(
            path = binding.path,
            capability = binding.capability,
            validatedAt = binding.validatedAt,
            validatedUptime = binding.validatedUptime,
            note = binding.note,
        )
    }

    fun stateOf(path: String): BindingState? = rows.values.firstOrNull { it.path == path }?.state
}

class MemorySettingsStore(
    var auto: Boolean = true,
    var period: Int = SettingsStore.DEFAULT_PERIOD_MINUTES,
    var disabled: Set<String> = emptySet(),
    var keep: Int = SettingsStore.DEFAULT_BACKUP_KEEP,
    var cloudKeep: Int = SettingsStore.DEFAULT_CLOUD_KEEP,
    var deviceName: String = "",
) : SettingsStore {
    override suspend fun syncConfig(deviceId: String) = SyncConfig(
        periodMinutes = period,
        autoSyncEnabled = auto,
        disabledEmulatorIds = disabled,
        deviceId = deviceId,
    )

    override suspend fun autoSyncEnabled() = auto
    override suspend fun setAutoSyncEnabled(enabled: Boolean) { auto = enabled }
    override suspend fun periodMinutes() = period
    override suspend fun setPeriodMinutes(minutes: Int) { period = SettingsStore.normalizePeriod(minutes) }
    override suspend fun disabledEmulatorIds() = disabled
    override suspend fun setEmulatorEnabled(emulatorId: String, enabled: Boolean) {
        disabled = if (enabled) disabled - emulatorId else disabled + emulatorId
    }

    override suspend fun backupKeep() = keep
    override suspend fun setBackupKeep(keep: Int) { this.keep = SettingsStore.normalizeBackupKeep(keep) }

    override suspend fun cloudKeep() = cloudKeep
    override suspend fun setCloudKeep(keep: Int) { this.cloudKeep = SettingsStore.normalizeCloudKeep(keep) }

    override suspend fun deviceName() = deviceName
    override suspend fun setDeviceName(name: String) {
        deviceName = SettingsStore.normalizeDeviceName(name)
    }
}

fun binding(
    emulatorId: String,
    rootKey: String = "memstick",
    path: String = "/sdcard/Documents/PSP",
    capability: RootCapability = RootCapability.READ_WRITE,
) = RootBinding(
    emulatorId = emulatorId,
    rootKey = rootKey,
    path = path,
    displayPath = path,
    source = RootSource.USER_SELECTED,
    capability = capability,
)

fun fileSlot(
    emulatorId: String,
    gameId: String,
    relativePath: String,
    absPath: String,
    size: Long,
    mtime: Long,
    kind: SlotKind = SlotKind.FILE,
    platform: String = "psp",
    saveKind: SaveKind = SaveKind.BATTERY,
) = SaveSlot(
    game = GameIdentity(platform = platform, gameId = gameId, displayName = gameId, sourceEmulator = emulatorId),
    kind = kind,
    relativePath = relativePath,
    checksum = "",
    sizeBytes = size,
    modifiedAt = mtime,
    localRef = ResourceRef.FsPath(absPath),
    saveKind = saveKind,
)

fun version(
    versionKey: String,
    gameId: String,
    slotPath: String,
    checksum: String,
    uploadedAt: Long,
    state: VersionState = VersionState.PRESENT,
    slotKind: SlotKind = SlotKind.FILE,
) = SaveVersion(
    versionKey = versionKey,
    gameId = gameId,
    slotPath = slotPath,
    checksum = checksum,
    uploadedAt = uploadedAt,
    deviceId = "dev1",
    state = state,
    slotKind = slotKind,
)

/**
 * 内存版存储后端：模拟 WebDAV 的"远端目录 = 多版本文件"。
 *
 * `upload` 只返回完整 checksum（与真实 SPI 一致，**不返回 versionKey**）——
 * 这正是要验证"上传后回查 versionKey 记 base"这条链路的关键。
 */
class FakeDavBackend(
    private val fs: MemoryFs,
    private val deviceId: String = "dev1",
    private val backendCapabilities: dev.savesync.mobile.spi.BackendCapabilities =
        dev.savesync.mobile.spi.BackendCapabilities(atomicWrite = true),
) : dev.savesync.mobile.spi.StorageBackend, dev.savesync.mobile.spi.ArchivedVersionReader {

    /** (gameId, slotPath) → 版本列表（按 uploadedAt 倒序返回）。 */
    val remote = linkedMapOf<String, MutableList<Stored>>()
    var listError: String? = null
    var uploadError: String? = null
    var downloadError: String? = null
    var archiveError: String? = null

    /**
     * 被标成"内容与文件名不符"的版本（v1.50）。真实后端下载后重算 hash 才会发现，
     * 这里直接按 versionKey 打标——测的是上层怎么处理这个事实，不是 hash 本身。
     */
    val corrupt = mutableSetOf<String>()
    private var seq = 0

    data class Stored(
        val versionKey: String,
        val checksumFull: String,
        val uploadedAt: Long,
        val deviceId: String,
        val bytes: ByteArray,
        val isDir: Boolean = false,
        val members: Map<String, ByteArray> = emptyMap(),
    )

    override val capabilities get() = backendCapabilities

    private fun k(gameId: String, slotPath: String) = "$gameId\n$slotPath"

    /** 直接往"云端"塞一个版本（模拟另一台设备上传）。 */
    fun seed(gameId: String, slotPath: String, bytes: ByteArray, uploadedAt: Long, device: String = "other") {
        val ck = dev.savesync.mobile.util.sha256Hex(bytes)
        val key = "v${uploadedAt}-${device}-${ck.take(8)}"
        remote.getOrPut(k(gameId, slotPath)) { mutableListOf() }
            .add(Stored(key, ck, uploadedAt, device, bytes))
    }

    /** 塞一个**目录型**版本（PPSSPP 的 `SAVEDATA/<id>/`）：checksum 必须是目录聚合值。 */
    fun seedDirectory(
        gameId: String,
        slotPath: String,
        files: Map<String, ByteArray>,
        uploadedAt: Long,
        device: String = "other",
    ) {
        val full = dev.savesync.mobile.fs.SlotHasher.aggregate(files.toList())
        val key = "v${uploadedAt}-$device-${full.take(8)}"
        remote.getOrPut(k(gameId, slotPath)) { mutableListOf() }
            .add(Stored(key, full, uploadedAt, device, ByteArray(0), isDir = true, members = files))
    }

    override suspend fun list(gameId: String, slotPath: String): Result<List<dev.savesync.mobile.domain.RemoteSlot>> {
        listError?.let { return Result.failure(IllegalStateException(it)) }
        val items = remote[k(gameId, slotPath)].orEmpty().sortedByDescending { it.uploadedAt }
        return Result.success(
            items.map {
                dev.savesync.mobile.domain.RemoteSlot(
                    versionKey = it.versionKey,
                    checksum = it.checksumFull.take(8),
                    modifiedAt = it.uploadedAt,
                    deviceId = it.deviceId,
                    sizeBytes = it.bytes.size.toLong(),
                    members = it.members.keys.toList(),
                )
            }
        )
    }

    override suspend fun upload(
        slot: dev.savesync.mobile.domain.SaveSlot,
        data: dev.savesync.mobile.domain.ResourceRef,
    ): Result<String> {
        uploadError?.let { return Result.failure(IllegalStateException(it)) }
        val path = (data as dev.savesync.mobile.domain.ResourceRef.FsPath).path
        val full: String
        val bytes: ByteArray
        val members: Map<String, ByteArray>
        if (slot.kind == SlotKind.DIRECTORY) {
            val files = dev.savesync.mobile.fs.SlotHasher.collect(fs, path) ?: emptyList()
            full = dev.savesync.mobile.fs.SlotHasher.aggregate(files)
            bytes = ByteArray(0)
            members = files.toMap()
        } else {
            bytes = fs.readBytes(path) ?: return Result.failure(IllegalStateException("本地读不到 $path"))
            full = dev.savesync.mobile.util.sha256Hex(bytes)
            members = emptyMap()
        }
        val key = "v${1_700_000_000_000L + seq}-$deviceId-${full.take(8)}"
        seq++
        remote.getOrPut(k(slot.game.gameId, slot.relativePath)) { mutableListOf() }
            .add(Stored(key, full, 1_700_000_000_000L + seq, deviceId, bytes, slot.kind == SlotKind.DIRECTORY, members))
        return Result.success(full)
    }

    override suspend fun download(
        remote: dev.savesync.mobile.domain.RemoteSlot,
        target: dev.savesync.mobile.domain.ResourceRef,
    ): Result<dev.savesync.mobile.domain.ResourceRef> {
        downloadError?.let { return Result.failure(IllegalStateException(it)) }
        if (remote.versionKey in corrupt) {
            return Result.failure(
                dev.savesync.mobile.net.CorruptRemoteVersionException(remote.versionKey, remote.checksum, "deadbeef")
            )
        }
        val stored = this.remote.values.flatten().firstOrNull { it.versionKey == remote.versionKey }
            ?: return Result.failure(IllegalStateException("找不到版本 ${remote.versionKey}"))
        val to = (target as dev.savesync.mobile.domain.ResourceRef.FsPath).path
        if (stored.isDir) {
            fs.mkdirs(to)
            for ((rel, b) in stored.members) {
                fs.mkdir(to.substringBeforeLast('/', ""))
                fs.write("$to/$rel", b)
            }
        } else {
            fs.write(to, stored.bytes)
        }
        return Result.success(target)
    }

    /** v1.74：记录被归档掉的 versionKey，供删除单测断言。 */
    val archivedKeys = mutableListOf<String>()

    /**
     * 回收站内容（v1.77）：(gameId, slotPath) → 归档过的版本。
     *
     * `archive()` 会往里写，[seedArchive] 可以直接塞（模拟"另一台设备很久以前删的"）。
     */
    val trash = linkedMapOf<String, MutableList<dev.savesync.mobile.spi.ArchivedVersion>>()

    /** 读回收站失败（墓碑收敛必须退回"看不见墓碑"，不能挡住同步）。 */
    var archiveListError: String? = null

    /** 被问过几次回收站——用来证明"从没同步过的槽位连问都不问"（v1.77）。 */
    var archiveQueries = 0

    /** 直接塞一条归档记录（不经过 archive，模拟别的设备删的）。 */
    fun seedArchive(gameId: String, slotPath: String, bytes: ByteArray, archivedAt: Long) {
        val ck = dev.savesync.mobile.util.sha256Hex(bytes)
        trash.getOrPut(k(gameId, slotPath)) { mutableListOf() }
            .add(dev.savesync.mobile.spi.ArchivedVersion(ck.take(8), archivedAt))
    }

    override suspend fun archive(remote: dev.savesync.mobile.domain.RemoteSlot): Result<Unit> {
        archiveError?.let { return Result.failure(IllegalStateException(it)) }
        // 先记住它属于哪个槽位（删掉之后就查不到了），再归档
        val owner = this.remote.entries.firstOrNull { e -> e.value.any { it.versionKey == remote.versionKey } }
        for (versionsInSlot in this.remote.values) {
            versionsInSlot.removeAll { it.versionKey == remote.versionKey }
        }
        if (owner != null) {
            trash.getOrPut(owner.key) { mutableListOf() }
                .add(dev.savesync.mobile.spi.ArchivedVersion(remote.checksum, remote.modifiedAt))
        }
        archivedKeys += remote.versionKey
        return Result.success(Unit)
    }

    override suspend fun archivedVersions(
        gameId: String,
        slotPath: String,
    ): Result<List<dev.savesync.mobile.spi.ArchivedVersion>> {
        archiveQueries++
        archiveListError?.let { return Result.failure(IllegalStateException(it)) }
        return Result.success(trash[k(gameId, slotPath)].orEmpty().toList())
    }
}
