package dev.savesync.mobile.domain

/**
 * 自动同步的**意愿**配置（架构 §5.1.6 / §9.1）。运行时由 `app_setting` 装配，只读注入。
 *
 * 它和 `sync_state`（事实）严格分开：把开关塞进状态表，会让"清空同步状态"顺手重置用户设置
 * （§16.2 第 13 条）。
 */
data class SyncConfig(
    /** 周期分钟数，`0` = 关；设置项只有 关/5/10/30/60，默认 10（§5.1.1）。 */
    val periodMinutes: Int = 10,
    /** 总闸。关 = `AUTO_OFF`：只关自动传输，不关手动、不关本地巡检。 */
    val autoSyncEnabled: Boolean = true,
    /** 单个模拟器关自动同步（故障隔离，不是节流）；手动 `[同步]` 仍可强制跑。 */
    val disabledEmulatorIds: Set<String> = emptySet(),
    val deviceId: String = "device",
) {
    companion object {
        /**
         * 云端对账兜底间隔——**写死不可配**（§5.1.3）。
         * 本机一直没变、但另一台设备传了新档时，"有变化"这个条件永远发现不了，
         * 只能靠定时对账。开放配置只会让人调大调小把同步调坏。
         */
        const val REMOTE_RECONCILE_MS: Long = 30L * 60 * 1000L
    }
}
