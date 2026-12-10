package dev.savesync.mobile.sync

import dev.savesync.mobile.domain.SyncConfig
import dev.savesync.mobile.domain.TriggerSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 触发判定的契约测试（架构 §5.1 / §16.4）。
 *
 * 文档点名 M1 必须咬住三个用例：无变化不联网、被杀重启后补账、周期从检查结束起算。
 * 这里额外覆盖总闸、T3 双条件与 CLOCK_SKEW——它们都是"不测就静默错"的那一类。
 */
class SyncTriggerTest {

    private val t = SyncTrigger()
    private val now = 1_700_000_000_000L

    private fun input(
        source: TriggerSource,
        state: SyncStateSnapshot = SyncStateSnapshot(),
        config: SyncConfig = SyncConfig(),
        rebooted: Boolean = false,
        sessionEndReady: Boolean = false,
        at: Long = now,
    ) = SyncTrigger.Input(source, at, state, config, rebooted, sessionEndReady)

    // ── 用例 1：无变化不联网（§5.1.3）─────────────────────────────────────────

    @Test
    fun `本地无变化且未到30分钟 不联网对账`() {
        assertFalse(t.needRemoteReconcile(false, now, lastRemoteCheckAt = now - 10 * 60_000L))
        assertFalse(t.needRemoteReconcile(false, now, lastRemoteCheckAt = now - 29 * 60_000L))
    }

    @Test
    fun `本地有变化 立刻要对账`() {
        assertTrue(t.needRemoteReconcile(true, now, lastRemoteCheckAt = now - 1000L))
    }

    @Test
    fun `无变化但超过30分钟 兜底对账`() {
        assertTrue(t.needRemoteReconcile(false, now, lastRemoteCheckAt = now - 31 * 60_000L))
        // 从没对账过也必须对一次（新设备）
        assertTrue(t.needRemoteReconcile(false, now, lastRemoteCheckAt = null))
    }

    @Test
    fun `对账兜底间隔写死为30分钟 配置改不动`() {
        val config = SyncConfig(periodMinutes = 5)
        assertFalse(t.needRemoteReconcile(false, now, now - 29 * 60_000L, config))
        assertTrue(t.needRemoteReconcile(false, now, now - 30 * 60_000L, config))
    }

    // ── 用例 2：被杀重启后补账（§9.1.2）───────────────────────────────────────

    @Test
    fun `冷启动且从未检查过 必跑补账`() {
        val d = t.shouldCheck(input(TriggerSource.T1_STARTUP, state = SyncStateSnapshot()))
        assertEquals(SyncTrigger.Outcome.RUN, d.outcome)
        assertEquals("startup-catchup", d.reason)
    }

    @Test
    fun `冷启动且uptime归零 必跑补账 无视周期`() {
        // 上次检查记录在很远的未来 wall clock 上（校时前），但 uptime 归零证明重启过
        val state = SyncStateSnapshot(lastLocalCheckAt = now + 999_999L)
        val d = t.shouldCheck(input(TriggerSource.T1_STARTUP, state = state, rebooted = true))
        assertEquals(SyncTrigger.Outcome.RUN, d.outcome)
        assertEquals("startup-catchup", d.reason)
    }

    @Test
    fun `从后台回前台超2分钟 补账`() {
        val state = SyncStateSnapshot(lastLocalCheckAt = now - 3 * 60_000L)
        val d = t.shouldCheck(input(TriggerSource.T1_STARTUP, state = state))
        assertEquals(SyncTrigger.Outcome.RUN, d.outcome)
        assertEquals("resume-catchup", d.reason)
    }

    @Test
    fun `从后台回前台不足2分钟 跳过 交给周期`() {
        val state = SyncStateSnapshot(lastLocalCheckAt = now - 30_000L)
        val d = t.shouldCheck(input(TriggerSource.T1_STARTUP, state = state))
        assertEquals(SyncTrigger.Outcome.SKIP, d.outcome)
    }

    // ── 用例 3：周期从检查结束算（§5.1.5）─────────────────────────────────────

    @Test
    fun `周期未到 跳过`() {
        val state = SyncStateSnapshot(lastLocalCheckAt = now - 9 * 60_000L)
        val d = t.shouldCheck(input(TriggerSource.T2_PERIODIC, state = state, config = SyncConfig(periodMinutes = 10)))
        assertEquals(SyncTrigger.Outcome.SKIP, d.outcome)
        assertEquals("period-not-due", d.reason)
    }

    @Test
    fun `周期从上次检查结束算 到期即跑`() {
        // lastLocalCheckAt 记的是"检查结束"时刻；这里恰好差 10 分钟整
        val state = SyncStateSnapshot(lastLocalCheckAt = now - 10 * 60_000L)
        val d = t.shouldCheck(input(TriggerSource.T2_PERIODIC, state = state, config = SyncConfig(periodMinutes = 10)))
        assertEquals(SyncTrigger.Outcome.RUN, d.outcome)
        assertEquals("period-due", d.reason)
    }

    @Test
    fun `周期设为关 周期源被禁用 但手动不受影响`() {
        val config = SyncConfig(periodMinutes = 0)
        val d = t.shouldCheck(input(TriggerSource.T2_PERIODIC, config = config))
        assertEquals(SyncTrigger.Outcome.DISABLED, d.outcome)
        // 手动源永远 RUN（总闸也挡不住周期关闭）
        assertEquals(
            SyncTrigger.Outcome.RUN,
            t.shouldCheck(input(TriggerSource.T4A_MANUAL_ALL, config = config)).outcome,
        )
    }

    // ── 总闸 AUTO_OFF（§5.1.6）────────────────────────────────────────────────

    @Test
    fun `AUTO_OFF挡住自动源 但放手动源`() {
        val off = SyncConfig(autoSyncEnabled = false)
        assertFalse(t.transferAllowed(TriggerSource.T1_STARTUP, off, "ppsspp"))
        assertFalse(t.transferAllowed(TriggerSource.T2_PERIODIC, off, "ppsspp"))
        assertFalse(t.transferAllowed(TriggerSource.T3_SESSION_END, off, "ppsspp"))
        assertTrue(t.transferAllowed(TriggerSource.T4A_MANUAL_ALL, off, "ppsspp"))
        assertTrue(t.transferAllowed(TriggerSource.T4B_MANUAL_SINGLE, off, "ppsspp"))
    }

    @Test
    fun `单个模拟器禁用自动同步 仅挡该模拟器 手动仍可强制`() {
        val config = SyncConfig(disabledEmulatorIds = setOf("retroarch"))
        assertTrue(t.transferAllowed(TriggerSource.T2_PERIODIC, config, "ppsspp"))
        assertFalse(t.transferAllowed(TriggerSource.T2_PERIODIC, config, "retroarch"))
        assertTrue(t.transferAllowed(TriggerSource.T4B_MANUAL_SINGLE, config, "retroarch"))
    }

    // ── T3 双条件 + CLOCK_SKEW（§5.1.2 / §9.1.1）──────────────────────────────

    @Test
    fun `会话结束但文件还在写 延后`() {
        val d = t.shouldCheck(input(TriggerSource.T3_SESSION_END, sessionEndReady = false))
        assertEquals(SyncTrigger.Outcome.DEFER, d.outcome)
    }

    @Test
    fun `会话结束且稳定 跑`() {
        val d = t.shouldCheck(input(TriggerSource.T3_SESSION_END, sessionEndReady = true))
        assertEquals(SyncTrigger.Outcome.RUN, d.outcome)
    }

    @Test
    fun `时钟跳到未来 视为到期并标记CLOCK_SKEW 防止静默停摆`() {
        val state = SyncStateSnapshot(lastLocalCheckAt = now + 5_000L)
        val d = t.shouldCheck(input(TriggerSource.T2_PERIODIC, state = state))
        assertEquals(SyncTrigger.Outcome.RUN, d.outcome)
        assertTrue(d.clockSkew)
        assertEquals("clock-skew", d.reason)
    }
}
