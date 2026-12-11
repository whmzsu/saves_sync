package dev.savesync.mobile.data

import dev.savesync.mobile.db.SaveSyncDb
import dev.savesync.mobile.domain.RootBinding
import dev.savesync.mobile.domain.RootCapability
import dev.savesync.mobile.domain.RootSource
import dev.savesync.mobile.domain.BindingState
import dev.savesync.mobile.sync.RootBindingStore
import dev.savesync.mobile.sync.RootBindingWriter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * `root_binding` 事实表的读写（架构 §9.1.2）。
 *
 * 读给引擎（只认 ACTIVE），写只给扫描确认流程（[RootBindingWriter]）。
 * 两件事放同一个类是因为它们是同一张表的两个方向，分开反而要重复注入同一个 `SaveSyncDb`。
 */
class SqlDelightRootBindingStore(
    private val db: SaveSyncDb,
    private val now: () -> Long = { System.currentTimeMillis() },
) : RootBindingStore, RootBindingWriter {

    private val q get() = db.rootBindingQueries

    override suspend fun activeAll(): List<RootBinding> =
        q.selectAllActive().executeAsList().map { it.toDomain() }

    override suspend fun activeByEmulator(emulatorId: String): List<RootBinding> =
        q.selectActiveByEmulator(emulatorId).executeAsList().map { it.toDomain() }

    override suspend fun activate(binding: RootBinding) = withContext(Dispatchers.IO) {
        // 同一 rootKey 只留一条 ACTIVE：两条会让 SyncScope 把同一个目录扫两遍
        q.transaction {
            q.supersedeOthers(binding.emulatorId, binding.rootKey, binding.path)
            // 两步：`createdAt` 是"第一次被确认"的时间，整行重写会刷新它；
            // 而 `ON CONFLICT DO UPDATE` 要 SQLite 3.24+，Android 10 及以下只有 3.22
            q.ensureRow(
                emulatorId = binding.emulatorId,
                rootKey = binding.rootKey,
                path = binding.path,
                displayPath = binding.displayPath,
                state = binding.state.name,
                source = binding.source.name,
                capability = binding.capability.name,
                validatedAt = binding.validatedAt,
                validatedUptime = binding.validatedUptime,
                note = binding.note,
                customLabel = binding.customLabel,
                createdAt = now(),
            )
            q.refresh(
                displayPath = binding.displayPath,
                source = binding.source.name,
                capability = binding.capability.name,
                validatedAt = binding.validatedAt,
                validatedUptime = binding.validatedUptime,
                note = binding.note,
                customLabel = binding.customLabel,
                emulatorId = binding.emulatorId,
                rootKey = binding.rootKey,
                path = binding.path,
            )
        }
    }

    override suspend fun supersede(emulatorId: String, rootKey: String, path: String) =
        withContext(Dispatchers.IO) {
            q.supersedeOne(emulatorId, rootKey, path)
        }

    override suspend fun deactivate(emulatorId: String) = withContext(Dispatchers.IO) {
        q.supersedeByEmulator(emulatorId)
    }

    override suspend fun updateProbe(binding: RootBinding) = withContext(Dispatchers.IO) {
        // upsertVerified 只更新探针四列，不碰 state / displayPath / source
        q.upsertVerified(
            capability = binding.capability.name,
            validatedAt = binding.validatedAt,
            validatedUptime = binding.validatedUptime,
            note = binding.note,
            emulatorId = binding.emulatorId,
            rootKey = binding.rootKey,
            path = binding.path,
        )
    }

    private fun dev.savesync.mobile.db.Root_binding.toDomain(): RootBinding = RootBinding(
        emulatorId = emulatorId,
        rootKey = rootKey,
        path = path,
        displayPath = displayPath,
        // 表里 state 只有 ACTIVE/SUPERSEDED，这里查的都是 ACTIVE
        state = runCatching { BindingState.valueOf(state) }.getOrDefault(BindingState.ACTIVE),
        source = runCatching { RootSource.valueOf(source) }.getOrDefault(RootSource.USER_SELECTED),
        capability = runCatching { RootCapability.valueOf(capability) }.getOrDefault(RootCapability.UNKNOWN),
        validatedAt = validatedAt,
        validatedUptime = validatedUptime,
        note = note,
        customLabel = customLabel,
    )
}
