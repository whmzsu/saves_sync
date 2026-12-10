package dev.savesync.mobile.sync

/**
 * 两个时钟，用途不可互换（架构 §9.1.1 / §9.1.2）：
 * - [nowMillis] 是 wall clock，跨重启，用于周期与陈旧判定；**可能被用户改表/NTP 跳变**。
 * - [uptimeMillis] 是 `elapsedRealtime`，重启归零，**判重启只认它**。
 */
interface Clock {
    fun nowMillis(): Long
    fun uptimeMillis(): Long
}

/** 重启探测器：只比较 uptime，不碰 wall clock（§9.1.2）。 */
interface RebootDetector {
    /** 当前 uptime 小于上次记录的 uptime → 判定发生过重启。 */
    fun wasReboot(currentUptime: Long): Boolean

    /** 每次巡检结束后记一次 uptime。 */
    fun markCheck(uptime: Long)
}
