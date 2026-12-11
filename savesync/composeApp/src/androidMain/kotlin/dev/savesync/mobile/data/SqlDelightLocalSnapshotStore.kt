package dev.savesync.mobile.data

import dev.savesync.mobile.db.SaveSyncDb
import dev.savesync.mobile.db.Local_snapshot
import dev.savesync.mobile.domain.SlotKind
import dev.savesync.mobile.sync.LocalSnapshotRecord
import dev.savesync.mobile.sync.LocalSnapshotStore

/**
 * `local_snapshot` 缓存表（架构 §9.1.3）。**可重建**：清空后重扫一遍就有。
 *
 * 关键约束：`upsert` 的 `ON CONFLICT` **不覆盖 `localDeletedAt`**（写死在 .sq 里），
 * 因为那是"用户在本机删过"的意图记录，不能被普通巡检悄悄抹掉（§5.2.1）。
 */
class SqlDelightLocalSnapshotStore(private val db: SaveSyncDb) : LocalSnapshotStore {

    private val q get() = db.localSnapshotQueries

    override suspend fun bySlot(gameId: String, slotPath: String): LocalSnapshotRecord? =
        q.selectBySlot(gameId, slotPath).executeAsOneOrNull()?.toRecord()

    override suspend fun byRoot(rootPath: String): List<LocalSnapshotRecord> =
        q.selectByRoot(rootPath).executeAsList().map { it.toRecord() }

    override suspend fun all(): List<LocalSnapshotRecord> =
        q.selectAll().executeAsList().map { it.toRecord() }

    override suspend fun upsert(record: LocalSnapshotRecord) {
        // 两步而不是一条 upsert：`localDeletedAt` 是"用户在本机删过"的意图记录，
        // 整行重写（REPLACE）会把它抹成 NULL，而 `ON CONFLICT DO UPDATE` 要 SQLite 3.24+
        // （Android 10 及以下是 3.22）。先插后改，语义与老实现一致：意图字段只由专门的更新动。
        q.transaction {
            q.ensureRow(
                gameId = record.gameId,
                slotPath = record.slotPath,
                checksum = record.checksum,
                sizeBytes = record.sizeBytes,
                modifiedAt = record.modifiedAt,
                slotKind = record.slotKind.name,
                rootPath = record.rootPath,
                localDeletedAt = record.localDeletedAt,
                sampledAt = record.sampledAt,
            )
            q.refresh(
                checksum = record.checksum,
                sizeBytes = record.sizeBytes,
                modifiedAt = record.modifiedAt,
                rootPath = record.rootPath,
                sampledAt = record.sampledAt,
                gameId = record.gameId,
                slotPath = record.slotPath,
            )
        }
    }

    override suspend fun markLocalDeleted(gameId: String, slotPath: String, at: Long) {
        q.markLocalDeleted(at, at, gameId, slotPath)
    }

    override suspend fun clearLocalDeleted(gameId: String, slotPath: String) {
        q.clearLocalDeleted(gameId, slotPath)
    }

    override suspend fun deleteSlot(gameId: String, slotPath: String) {
        q.deleteSlot(gameId, slotPath)
    }

    private fun Local_snapshot.toRecord() = LocalSnapshotRecord(
        gameId = gameId,
        slotPath = slotPath,
        checksum = checksum,
        sizeBytes = sizeBytes,
        modifiedAt = modifiedAt,
        slotKind = runCatching { SlotKind.valueOf(slotKind) }.getOrDefault(SlotKind.FILE),
        rootPath = rootPath,
        localDeletedAt = localDeletedAt,
        sampledAt = sampledAt,
    )
}
