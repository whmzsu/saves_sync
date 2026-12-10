package dev.savesync.mobile.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * T2 排期（v1.23）。
 *
 * 这个类存在的唯一原因：周期检查以前**根本没接定时器**，节奏带却在承诺"下次 X 后"。
 * 所以测试要咬住两件事——算出来的时刻真的会到期；算出 `null` 时调用方必须停，
 * 而不是拿 0 去把 CPU 空转。
 */
class PeriodicScheduleTest {

    private val now = 1_700_000_000_000L

    @Test
    fun `周期关掉时返回空 让调用方停掉循环`() {
        assertNull(PeriodicSchedule.delayUntilNextCheck(now, now - 60_000L, periodMinutes = 0))
        assertNull(PeriodicSchedule.delayUntilNextCheck(now, null, periodMinutes = -5), "负数同样当关，不能当成立刻跑")
    }

    @Test
    fun `从没检查过 立刻查一次`() {
        // 冷启动第一次：不该让用户干等 10 分钟才第一次巡检
        assertEquals(0L, PeriodicSchedule.delayUntilNextCheck(now, lastLocalCheckAt = null, periodMinutes = 10))
    }

    @Test
    fun `从上一次检查结束起算`() {
        val last = now - 4 * 60_000L
        assertEquals(
            6 * 60_000L + PeriodicSchedule.GRACE_MS,
            PeriodicSchedule.delayUntilNextCheck(now, last, periodMinutes = 10),
            "已经过了 4 分钟，还该等 6 分钟——不从'现在'重新数",
        )
    }

    @Test
    fun `醒来的时刻必须晚于判定阈值 否则永远轮不到`() {
        // 真机现场：19:03:50 跑完落库，19:13:50 排期叫醒——但判据是 elapsed >= 10 分钟，
        // 少了落库那 1 秒 → period-not-due → 静默跳过 → 下一轮又早 1 秒 → 永远不跑
        val lastCheckFinishedAt = now - 4 * 60_000L
        val wait = PeriodicSchedule.delayUntilNextCheck(now, lastCheckFinishedAt, periodMinutes = 10)!!
        val wakeAt = now + wait
        assertTrue(
            wakeAt - lastCheckFinishedAt >= 10 * 60_000L,
            "叫醒时刻必须真的过了判定阈值（含落库延迟），否则每轮都被判'还没到'",
        )
        assertTrue(wakeAt > lastCheckFinishedAt + 10 * 60_000L, "要晚，不能刚好卡在阈值上")
    }

    @Test
    fun `已经到期 也至少歇一会儿`() {
        // period=10，但上次检查在 11 分钟前：立刻跑，但仍要有个下限防止忙循环
        assertEquals(
            PeriodicSchedule.MIN_DELAY_MS,
            PeriodicSchedule.delayUntilNextCheck(now, now - 11 * 60_000L, periodMinutes = 10),
        )
    }

    @Test
    fun `时钟回拨时不等到天荒地老`() {
        // 用户改了系统时间 / NTP 跳变，上次检查时间落在"未来"
        assertEquals(
            0L,
            PeriodicSchedule.delayUntilNextCheck(now, lastLocalCheckAt = now + 5 * 60_000L, periodMinutes = 10),
            "base 在未来就当成'没检查过'立刻跑；否则周期永远不到期，同步静默停摆",
        )
    }
}
