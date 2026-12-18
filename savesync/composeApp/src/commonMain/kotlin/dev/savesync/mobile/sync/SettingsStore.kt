package dev.savesync.mobile.sync

import dev.savesync.mobile.domain.SyncConfig

/**
 * 意愿配置（`app_setting`）的读写端口（架构 §9.1.3 / §16.2 第 13 条）。
 *
 * 与 `sync_state`（事实）严格分开：清空同步状态不许顺手重置用户设置。
 * 引擎只要 [syncConfig]，UI 用其余几个方法直接读单个开关（总闸要能立刻反映在主页上）。
 */
interface SettingsStore {

    /** 组装成引擎要的 [SyncConfig]；缺字段回落默认值。 */
    suspend fun syncConfig(deviceId: String): SyncConfig

    suspend fun autoSyncEnabled(): Boolean
    suspend fun setAutoSyncEnabled(enabled: Boolean)

    /** 只有 关(0)/5/10/30/60 合法；其他值按默认 10 处理，不抛异常（旧版本写坏的数据不该让 App 起不来）。 */
    suspend fun periodMinutes(): Int
    suspend fun setPeriodMinutes(minutes: Int)

    /** 单个模拟器的自动同步开关（默认开）。 */
    suspend fun disabledEmulatorIds(): Set<String>
    suspend fun setEmulatorEnabled(emulatorId: String, enabled: Boolean)

    /**
     * 每个槽位最多保留几份覆盖前备份（v1.40）。
     *
     * 不在 `SyncConfig` 里：引擎要知道它，但它是"磁盘占用"偏好而不是同步行为，
     * 混进 `SyncConfig` 会让所有构造 `SyncConfig` 的测试都被迫带一个无关字段。
     */
    suspend fun backupKeep(): Int
    suspend fun setBackupKeep(keep: Int)

    /**
     * 云端每个槽位保留几个版本（v1.49）。
     *
     * 与 [backupKeep] 分开存：一个管本地磁盘，一个管云端体积，用户可能想要不同数量
     * （本地便宜、云端按容量计费时尤其明显）。
     */
    suspend fun cloudKeep(): Int
    suspend fun setCloudKeep(keep: Int)

    /**
     * 设备名（v0.3.39）：设置页里用户自定义的名字，已归一；空串 = 没自定义（回落到系统机型名）。
     *
     * 与 `device.id` 同样存在 `app_setting`，但它是**意愿**（用户想把这台机叫什么），
     * 不进 `SyncConfig`：引擎只在发布设备清单时顺带写出去，不影响调度判定。
     * 清空（[setDeviceName] 传空串 / 纯空白）即删除该键，恢复默认。
     */
    suspend fun deviceName(): String
    suspend fun setDeviceName(name: String)

    companion object {
        const val KEY_AUTO_SYNC = "sync.auto"
        const val KEY_PERIOD_MINUTES = "sync.periodMinutes"
        const val KEY_DISABLED_EMULATORS = "sync.disabledEmulators"
        const val KEY_BACKUP_KEEP = "backup.keep"
        const val KEY_CLOUD_KEEP = "cloud.keep"
        const val KEY_DEVICE_NAME = "device.name"

        const val DEFAULT_PERIOD_MINUTES = 10
        val ALLOWED_PERIODS = listOf(0, 5, 10, 30, 60)

        fun normalizePeriod(minutes: Int): Int =
            if (minutes in ALLOWED_PERIODS) minutes else DEFAULT_PERIOD_MINUTES

        const val DEFAULT_BACKUP_KEEP = 3

        /**
         * 可选的份数。**没有 0**：0 等于"覆盖前不留备份"，
         * 那正是本系统反复强调的唯一不可逆动作要防的事。
         */
        val ALLOWED_BACKUP_KEEPS = listOf(1, 2, 3, 5, 10)

        fun normalizeBackupKeep(keep: Int): Int =
            if (keep in ALLOWED_BACKUP_KEEPS) keep else DEFAULT_BACKUP_KEEP

        /** 云端保留版本数（v1.49）。默认 30：电池存档够用，9.5 MB 的即时存档约 300 MB/槽位。 */
        const val DEFAULT_CLOUD_KEEP = VersionRetention.DEFAULT_KEEP

        /**
         * 可选的云端份数。**下限 5**：1 或 2 会把"再往前一版"直接删掉，
         * 而覆盖写坏存档时最想要的就是那一版。
         */
        val ALLOWED_CLOUD_KEEPS = listOf(5, 10, 30, 100)

        fun normalizeCloudKeep(keep: Int): Int =
            if (keep in ALLOWED_CLOUD_KEEPS) keep else DEFAULT_CLOUD_KEEP

        /** 设备名归一化（v0.3.39）：与上传/展示共用 [dev.savesync.mobile.domain.DeviceName.normalize]。 */
        fun normalizeDeviceName(raw: String): String =
            dev.savesync.mobile.domain.DeviceName.normalize(raw)
    }
}
