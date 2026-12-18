package dev.savesync.mobile.data

import dev.savesync.mobile.db.AppSettingQueries
import dev.savesync.mobile.domain.SyncConfig
import dev.savesync.mobile.sync.SettingsStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 意愿配置的 SQLDelight 实现（`app_setting`）。
 *
 * 布尔用 `"1"/"0"` 存而不是 `"true"/"false"`：与 `CloudConfigCodec` 一致，
 * 且以后换存储（DataStore/SharedPreferences）不需要迁移解析逻辑。
 */
class SqlDelightSettingsStore(
    private val queries: AppSettingQueries,
) : SettingsStore {

    override suspend fun syncConfig(deviceId: String): SyncConfig = withContext(Dispatchers.IO) {
        val map = queries.selectAll().executeAsList().associate { it.key to it.value_ }
        SyncConfig(
            periodMinutes = SettingsStore.normalizePeriod(
                map[SettingsStore.KEY_PERIOD_MINUTES]?.toIntOrNull() ?: SettingsStore.DEFAULT_PERIOD_MINUTES
            ),
            autoSyncEnabled = map[SettingsStore.KEY_AUTO_SYNC]?.let { it == "1" } ?: true,
            disabledEmulatorIds = parseIds(map[SettingsStore.KEY_DISABLED_EMULATORS]),
            deviceId = deviceId,
        )
    }

    override suspend fun autoSyncEnabled(): Boolean = withContext(Dispatchers.IO) {
        queries.select(SettingsStore.KEY_AUTO_SYNC).executeAsOneOrNull()?.let { it == "1" } ?: true
    }

    override suspend fun setAutoSyncEnabled(enabled: Boolean) = withContext(Dispatchers.IO) {
        queries.put(SettingsStore.KEY_AUTO_SYNC, if (enabled) "1" else "0")
    }

    override suspend fun periodMinutes(): Int = withContext(Dispatchers.IO) {
        SettingsStore.normalizePeriod(
            queries.select(SettingsStore.KEY_PERIOD_MINUTES).executeAsOneOrNull()?.toIntOrNull()
                ?: SettingsStore.DEFAULT_PERIOD_MINUTES
        )
    }

    override suspend fun setPeriodMinutes(minutes: Int) = withContext(Dispatchers.IO) {
        queries.put(SettingsStore.KEY_PERIOD_MINUTES, SettingsStore.normalizePeriod(minutes).toString())
    }

    override suspend fun disabledEmulatorIds(): Set<String> = withContext(Dispatchers.IO) {
        parseIds(queries.select(SettingsStore.KEY_DISABLED_EMULATORS).executeAsOneOrNull())
    }

    override suspend fun setEmulatorEnabled(emulatorId: String, enabled: Boolean) = withContext(Dispatchers.IO) {
        val current = parseIds(queries.select(SettingsStore.KEY_DISABLED_EMULATORS).executeAsOneOrNull()).toMutableSet()
        val changed = if (enabled) current.remove(emulatorId) else current.add(emulatorId)
        if (changed) {
            queries.put(
                SettingsStore.KEY_DISABLED_EMULATORS,
                current.sorted().joinToString(","),
            )
        }
    }

    private fun parseIds(raw: String?): Set<String> =
        raw?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }?.toSet() ?: emptySet()

    override suspend fun backupKeep(): Int = withContext(Dispatchers.IO) {
        SettingsStore.normalizeBackupKeep(
            queries.select(SettingsStore.KEY_BACKUP_KEEP).executeAsOneOrNull()?.toIntOrNull()
                ?: SettingsStore.DEFAULT_BACKUP_KEEP
        )
    }

    override suspend fun setBackupKeep(keep: Int) = withContext(Dispatchers.IO) {
        queries.put(SettingsStore.KEY_BACKUP_KEEP, SettingsStore.normalizeBackupKeep(keep).toString())
    }

    override suspend fun cloudKeep(): Int = withContext(Dispatchers.IO) {
        SettingsStore.normalizeCloudKeep(
            queries.select(SettingsStore.KEY_CLOUD_KEEP).executeAsOneOrNull()?.toIntOrNull()
                ?: SettingsStore.DEFAULT_CLOUD_KEEP
        )
    }

    override suspend fun setCloudKeep(keep: Int) = withContext(Dispatchers.IO) {
        queries.put(SettingsStore.KEY_CLOUD_KEEP, SettingsStore.normalizeCloudKeep(keep).toString())
    }

    override suspend fun deviceName(): String = withContext(Dispatchers.IO) {
        SettingsStore.normalizeDeviceName(
            queries.select(SettingsStore.KEY_DEVICE_NAME).executeAsOneOrNull().orEmpty()
        )
    }

    override suspend fun setDeviceName(name: String) = withContext(Dispatchers.IO) {
        val clean = SettingsStore.normalizeDeviceName(name)
        // 空 = 恢复系统机型名：删键而不是存空串，存储里只留「用户真的自定义过」的名字
        if (clean.isEmpty()) queries.delete(SettingsStore.KEY_DEVICE_NAME)
        else queries.put(SettingsStore.KEY_DEVICE_NAME, clean)
    }
}
