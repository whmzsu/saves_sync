package dev.savesync.mobile.domain

/**
 * 五个触发源（架构 §5.1.1）。
 *
 * 优先级 `T4a > T4b > T1 > T3 > T2`（数值越大越高）。同一时刻只允许一个同步在跑：
 * 三条抢占规则由 `SyncArbiter` 实现，不在这里。
 *
 * [isManual] 决定总闸 `AUTO_OFF` 是否生效——**手动同步永不受总闸影响**（§5.1.6）。
 */
enum class TriggerSource(val priority: Int, val isManual: Boolean) {
    T4A_MANUAL_ALL(40, true),
    T4B_MANUAL_SINGLE(30, true),
    T1_STARTUP(20, false),
    T3_SESSION_END(10, false),
    T2_PERIODIC(0, false),
}
