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

    companion object {
        const val KEY_AUTO_SYNC = "sync.auto"
        const val KEY_PERIOD_MINUTES = "sync.periodMinutes"
        const val KEY_DISABLED_EMULATORS = "sync.disabledEmulators"

        const val DEFAULT_PERIOD_MINUTES = 10
        val ALLOWED_PERIODS = listOf(0, 5, 10, 30, 60)

        fun normalizePeriod(minutes: Int): Int =
            if (minutes in ALLOWED_PERIODS) minutes else DEFAULT_PERIOD_MINUTES
    }
}
