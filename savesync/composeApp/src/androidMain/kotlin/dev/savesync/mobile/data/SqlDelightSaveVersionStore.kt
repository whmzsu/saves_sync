package dev.savesync.mobile.data

import dev.savesync.mobile.db.SaveSyncDb
import dev.savesync.mobile.db.Save_version
import dev.savesync.mobile.domain.SaveVersion
import dev.savesync.mobile.domain.SlotKind
import dev.savesync.mobile.domain.VersionState
import dev.savesync.mobile.sync.SaveVersionStore

/**
 * `save_version` 缓存表（架构 §9.1.3）。**可重建**，但它是 base（上次成功同步版本）的来源，
 * 所以"清空存档索引"会把它一起清掉——这是设计意图：清完当作"从未同步"，重扫重建。
 *
 * `insert` 用 `ON CONFLICT(versionKey) DO NOTHING`：同一 versionKey 重复登记无害，
 * 但绝不能因为重复插入而把已有的 `conflictGroup` 覆盖成 null（那会让冲突组凭空散架）。
 */
class SqlDelightSaveVersionStore(private val db: SaveSyncDb) : SaveVersionStore {

    private val q get() = db.saveVersionQueries

    override suspend fun latest(gameId: String, slotPath: String): SaveVersion? =
        q.selectLatest(gameId, slotPath).executeAsOneOrNull()?.toDomain()

    override suspend fun bySlot(gameId: String, slotPath: String): List<SaveVersion> =
        q.selectBySlot(gameId, slotPath).executeAsList().map { it.toDomain() }

    /** 同秒同槽位的两条记录会都返回（`MAX` 并列）——调用方按 `(gameId, slotPath)` 去重。 */
    override suspend fun latestPerSlot(): List<SaveVersion> =
        q.selectLatestPerSlot().executeAsList().map { it.toDomain() }

    override suspend fun insert(version: SaveVersion) {
        q.insert(
            versionKey = version.versionKey,
            gameId = version.gameId,
            slotPath = version.slotPath,
            checksum = version.checksum,
            uploadedAt = version.uploadedAt,
            deviceId = version.deviceId,
            conflictGroup = version.conflictGroup,
            state = version.state.name,
            deletedAt = version.deletedAt,
            slotKind = version.slotKind.name,
        )
    }

    override suspend fun deleteByKey(versionKey: String) {
        q.deleteByKey(versionKey)
    }

    private fun Save_version.toDomain() = SaveVersion(
        versionKey = versionKey,
        gameId = gameId,
        slotPath = slotPath,
        checksum = checksum,
        uploadedAt = uploadedAt,
        deviceId = deviceId,
        conflictGroup = conflictGroup,
        state = runCatching { VersionState.valueOf(state) }.getOrDefault(VersionState.PRESENT),
        deletedAt = deletedAt,
        slotKind = runCatching { SlotKind.valueOf(slotKind) }.getOrDefault(SlotKind.FILE),
    )
}
