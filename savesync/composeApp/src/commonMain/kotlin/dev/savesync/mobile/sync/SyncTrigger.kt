package dev.savesync.mobile.sync

import dev.savesync.mobile.domain.SyncConfig
import dev.savesync.mobile.domain.TriggerSource

/**
 * 触发决策器（架构 §5.1 / §16.4）——**纯 Kotlin 组件**，`tick()` 由平台层驱动。
 *
 * 它只回答三件事，不做任何同步动作：
 * 1. [shouldCheck] — 这个源此刻该不该跑？（周期/重启/总闸/双条件）
 * 2. [needRemoteReconcile] — 本地巡检无变化时，这一轮要不要联网？（30 分钟兜底）
 * 3. [transferAllowed] — `AUTO_OFF` / per-emulator 禁用下这个源能不能传输？
 *
 * 之所以是纯函数（状态全部由调用方注入），是因为 UI 的节奏带完全依赖它的输出，
 * 而 M1 就要用假时钟把三个用例咬死——不能有"跑起来才知道"的分支。
 */
class SyncTrigger {

    /** 一次 ShouldCheck 判定所需的全部输入；时钟/状态都由调用方给，类本身无状态。 */
    data class Input(
        val source: TriggerSource,
        val now: Long,
        val state: SyncStateSnapshot,
        val config: SyncConfig,
        /** 冷启动或 uptime 归零 → T1 补账依据（§9.1.2）。 */
        val rebooted: Boolean = false,
        /** T3 双条件的"存档 checksum 连续 5–8 秒稳定"是否已满足（§5.1.2）。 */
        val sessionEndReady: Boolean = false,
    )

    enum class Outcome { RUN, SKIP, DEFER, DISABLED }

    data class Decision(
        val outcome: Outcome,
        val reason: String,
        /** CLOCK_SKEW：`now - lastLocalCheckAt` 为负。调用方要落码（§9.1.1）。 */
        val clockSkew: Boolean = false,
    ) {
        val shouldRun: Boolean get() = outcome == Outcome.RUN
    }

    /**
     * 该不该跑这一轮。判定顺序有语义：
     * - 手动源永不被总闸/周期挡住（§5.1.6）
     * - 周期 `0` = 关；`elapsed` 为负一律视为到期（用户校时/NTP 跳变，§9.1.1）
     * - 周期计时起点是**上次检查结束**（由 `lastLocalCheckAt` 承载），不是开始
     */
    fun shouldCheck(input: Input): Decision {
        val (source, now, state, config) = input
        return when (source) {
            TriggerSource.T4A_MANUAL_ALL,
            TriggerSource.T4B_MANUAL_SINGLE ->
                Decision(Outcome.RUN, "manual")

            TriggerSource.T1_STARTUP ->
                if (input.rebooted || state.lastLocalCheckAt == null) {
                    Decision(Outcome.RUN, "startup-catchup")
                } else {
                    // 从后台回前台且距上次同步 > 2 分钟才补；否则交给 T2 周期
                    val elapsed = now - state.lastLocalCheckAt
                    if (elapsed >= RESUME_CATCHUP_MS) {
                        Decision(Outcome.RUN, "resume-catchup")
                    } else {
                        Decision(Outcome.SKIP, "resume-too-soon")
                    }
                }

            TriggerSource.T3_SESSION_END ->
                if (input.sessionEndReady) Decision(Outcome.RUN, "session-end")
                else Decision(Outcome.DEFER, "session-end-writing")

            TriggerSource.T2_PERIODIC -> periodicDecision(now, state.lastLocalCheckAt, config.periodMinutes)
        }
    }

    private fun periodicDecision(now: Long, lastLocalCheckAt: Long?, periodMinutes: Int): Decision {
        if (periodMinutes <= 0) return Decision(Outcome.DISABLED, "period-off")
        if (lastLocalCheckAt == null) return Decision(Outcome.RUN, "never-checked")

        val elapsed = now - lastLocalCheckAt
        if (elapsed < 0) {
            // 不是异常：用户改系统时间/校时/NTP 跳变会让它落在未来，
            // 若不当成到期，周期就永远不到期，App 从此静默停摆（§9.1.1）
            return Decision(Outcome.RUN, "clock-skew", clockSkew = true)
        }
        if (elapsed >= periodMinutes * 60_000L) return Decision(Outcome.RUN, "period-due")
        return Decision(Outcome.SKIP, "period-not-due")
    }

    /**
     * 本地巡检无变化后，是否需要云端对账（§5.1.3）。
     *
     * 有变化 → 一定对账；无变化 → 只有距上次对账超过 30 分钟（写死）才对账。
     * 这就是"周期设成 5 分钟也不会每 5 分钟耗流量"的依据。
     */
    fun needRemoteReconcile(
        localChanged: Boolean,
        now: Long,
        lastRemoteCheckAt: Long?,
        config: SyncConfig = SyncConfig(),
    ): Boolean {
        if (localChanged) return true
        if (lastRemoteCheckAt == null) return true
        val elapsed = now - lastRemoteCheckAt
        if (elapsed < 0) return true // CLOCK_SKEW：同一条停摆陷阱，兜底也必须视为到期
        return elapsed >= config.remoteReconcileInterval()
    }

    /**
     * 总闸与 per-emulator 禁用（§5.1.6）。
     *
     * 手动源恒为 true——"关闭自动同步"绝不能等于"关闭同步功能"。
     * 自动源在 AUTO_OFF 下传输被挡，但**本地巡检仍要做**（由引擎保证，只更新
     * `lastLocalCheckAt`，不更新 `lastSuccessAt`）。
     */
    fun transferAllowed(source: TriggerSource, config: SyncConfig, emulatorId: String): Boolean {
        if (source.isManual) return true
        if (!config.autoSyncEnabled) return false
        if (emulatorId in config.disabledEmulatorIds) return false
        return true
    }

    private fun SyncConfig.remoteReconcileInterval(): Long = SyncConfig.REMOTE_RECONCILE_MS

    companion object {
        /** T1 从后台回前台的补账阈值（§5.1.1，2 分钟）。 */
        const val RESUME_CATCHUP_MS: Long = 2L * 60 * 1000L
    }
}
