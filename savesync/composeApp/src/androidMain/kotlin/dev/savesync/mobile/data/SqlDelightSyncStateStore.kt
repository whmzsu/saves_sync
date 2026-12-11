package dev.savesync.mobile.data

import dev.savesync.mobile.db.SaveSyncDb
import dev.savesync.mobile.sync.SyncStateSnapshot
import dev.savesync.mobile.sync.SyncStateStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * `sync_state` 的 SQLDelight 落地（架构 §9.1.1）。
 *
 * **真机上才会暴露的坑**：所有 `mark*` 都是 `UPDATE`，行不存在时静默无操作——
 * 内存假实现发现不了（它 `rows[id] ?: 默认` 就直接建了）。所以每次写前必须 [ensureRow]，
 * 否则第一次同步的状态一个字段都落不下去，UI 永远显示"从未同步"。
 */
class SqlDelightSyncStateStore(private val db: SaveSyncDb) : SyncStateStore {

    private val q get() = db.syncStateQueries

    override suspend fun get(emulatorId: String): SyncStateSnapshot {
        val row = q.selectByEmulator(emulatorId).executeAsOneOrNull()
            ?: return SyncStateSnapshot(emulatorId = emulatorId)
        return SyncStateSnapshot(
            emulatorId = row.emulatorId,
            lastLocalCheckAt = row.lastLocalCheckAt,
            lastRemoteCheckAt = row.lastRemoteCheckAt,
            lastAttemptAt = row.lastAttemptAt,
            lastSuccessAt = row.lastSuccessAt,
            lastResult = row.lastResult,
            pendingCount = row.pendingCount.toInt(),
            lastErrorCode = row.lastErrorCode,
            lastErrorMessage = row.lastErrorMessage,
            consecutiveFailures = row.consecutiveFailures.toInt(),
            updatedAt = row.updatedAt,
        )
    }

    override suspend fun allEmulatorIds(): List<String> =
        q.selectAll().executeAsList().map { it.emulatorId }

    private fun ensureRow(id: String, at: Long) = q.ensureRow(id, at)

    override suspend fun markLocalCheck(emulatorId: String, at: Long) {
        ensureRow(emulatorId, at)
        q.markLocalCheck(at, at, emulatorId)
    }

    override suspend fun markRemoteCheck(at: Long) {
        ensureRow(SYNC_ALL, at)
        q.markRemoteCheck(at, at, SYNC_ALL)
    }

    override suspend fun markSuccess(emulatorId: String, at: Long, attemptAt: Long) {
        ensureRow(emulatorId, at)
        q.markSuccess(at, attemptAt, at, emulatorId)
    }

    override suspend fun markFailure(
        emulatorId: String,
        attemptAt: Long,
        code: String,
        message: String,
        at: Long,
    ) {
        ensureRow(emulatorId, at)
        q.markFailure(attemptAt, code, message, at, emulatorId)
    }

    override suspend fun markSkipped(at: Long) {
        ensureRow(SYNC_ALL, at)
        q.markSkipped(at, SYNC_ALL)
    }

    override suspend fun markClockSkew(at: Long, code: String) {
        ensureRow(SYNC_ALL, at)
        q.markClockSkew(code, at, SYNC_ALL)
    }

    override suspend fun setPending(emulatorId: String, count: Int, at: Long) {
        ensureRow(emulatorId, at)
        q.clearPending(count.toLong(), at, emulatorId)
    }

    override suspend fun forget(emulatorId: String) = withContext(Dispatchers.IO) {
        q.deleteByEmulator(emulatorId)
    }

    private companion object {
        const val SYNC_ALL = "*"
    }
}
