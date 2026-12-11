package dev.savesync.mobile.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RelativeTimeTest {

    private val now = 1_700_000_000_000L
    private val min = 60_000L
    private val hour = 3_600_000L
    private val day = 86_400_000L

    @Test
    fun `从未同步`() {
        assertEquals("从未", RelativeTime.ago(now, null))
        assertEquals("从未", RelativeTime.ago(now, 0L))
    }

    @Test
    fun `分钟与小时`() {
        assertEquals("刚刚", RelativeTime.ago(now, now - 30_000L))
        assertEquals("12 分钟前", RelativeTime.ago(now, now - 12 * min))
        assertEquals("3 小时前", RelativeTime.ago(now, now - 3 * hour))
    }

    @Test
    fun `昨天与多天`() {
        assertEquals("昨天", RelativeTime.ago(now, now - 30 * hour))
        assertEquals("3 天前", RelativeTime.ago(now, now - 3 * day))
        assertEquals("2 个月前", RelativeTime.ago(now, now - 61 * day))
    }

    @Test
    fun `时钟回拨不显示负数`() {
        assertEquals("刚刚", RelativeTime.ago(now, now + 5 * min))
    }

    @Test
    fun `倒计时`() {
        assertEquals("3 分 20 秒后", RelativeTime.countdown(now, now + 200_000L))
        assertEquals("8 小时后", RelativeTime.countdown(now, now + 8 * hour))
        assertEquals("已到期", RelativeTime.countdown(now, now - 1))
    }

    @Test
    fun `证据行今天与昨天`() {
        val fmt: (Long) -> String = { "11:54" }
        assertEquals("暂无存档", RelativeTime.evidence(now, null, fmt))
        assertEquals("今天 11:54", RelativeTime.evidence(now, now - 2 * hour, fmt))
        assertEquals("昨天 11:54", RelativeTime.evidence(now, now - 30 * hour, fmt))
    }

    /**
     * 真机回归（红米 / PPSSPP）：昨晚 22:17 的存档，第二天 13:22 被写成"今天 22:17"——
     * 一个还没到的时刻。根因是用"相隔不到 24 小时"代替"同一个日历日"。
     */
    @Test
    fun `隔夜不到二十四小时也不能叫今天`() {
        val nowCst = 1_796_966_520_000L // 2026-12-11 13:22 CST
        val lastNight = 1_796_912_220_000L // 2026-12-10 22:17 CST（15 小时前，但是昨天）
        val cstDay: (Long) -> Long = { (it + 8 * hour) / day }

        val text = RelativeTime.evidence(nowCst, lastNight, { "22:17" }, cstDay)
        assertEquals("昨天 22:17", text, "15 小时前也是昨天：不能按 24 小时判")
        assertTrue(!text.contains("今天"))
    }

    @Test
    fun `跨零点刚过也按日历日算`() {
        // 00:30 看 23:50 的记录：只隔 40 分钟，但已经是昨天
        val midnight = 1_796_920_200_000L // 2026-12-11 00:30 CST
        val lastNight = 1_796_917_800_000L // 2026-12-10 23:50 CST
        val cstDay: (Long) -> Long = { (it + 8 * hour) / day }
        assertEquals("昨天 23:50", RelativeTime.evidence(midnight, lastNight, { "23:50" }, cstDay))
    }

    @Test
    fun `未来的时间不贴今天`() {
        // 另一台机时钟偏了 / mtime 被改到未来：给绝对时间，别写成"今天 22:17"
        val fmt: (Long) -> String = { "12/11 22:17" }
        val future = now + 9 * hour
        assertEquals("12/11 22:17", RelativeTime.evidence(now, future, fmt))
    }

    @Test
    fun `节奏带六态`() {
        val base = RhythmText.Input(now = now, autoSyncEnabled = true, periodMinutes = 10)

        // 1 从未
        assertTrue(RhythmText.of(base).startsWith("尚未同步"))

        // 2 正常（全量）
        val normal = RhythmText.of(
            base.copy(lastFullSuccessAt = now - 12 * min, lastLocalCheckAt = now - 2 * min)
        )
        assertTrue(normal.startsWith("上次同步 12 分钟前"))
        assertTrue(normal.contains("每 10 分钟检查"))
        assertTrue(normal.contains("下次"))

        // 3 单模拟器：必须写清"上次全量"
        val single = RhythmText.of(
            base.copy(lastFullSuccessAt = now - 3 * hour, lastSingleName = "PPSSPP", lastSingleAt = now - min)
        )
        assertTrue(single.startsWith("PPSSPP 已同步"))
        assertTrue(single.contains("上次全量 3 小时前"))

        // 4 总闸关闭
        val off = RhythmText.of(base.copy(autoSyncEnabled = false, lastFullSuccessAt = now - 12 * min))
        assertTrue(off.endsWith("自动同步已关闭"))

        // 5 陈旧
        val stale = RhythmText.of(base.copy(lastFullSuccessAt = now - 26 * hour))
        assertTrue(stale.startsWith("⚠"))
        assertTrue(stale.contains("可能不是最新的"))

        // 6 连不上
        val offline = RhythmText.of(
            base.copy(
                lastFullSuccessAt = now - 3 * hour,
                lastResult = "FAILED",
                errorMessage = "GET /save-sync → HTTP 503",
            )
        )
        assertTrue(offline.startsWith("⚠"))
        assertTrue(offline.contains("云盘连不上"))
    }

    @Test
    fun `失败之后又有成功同步 就不再说云盘连不上`() {
        // v1.53 真机撞到：400MB 上传超时失败过一次，之后单模拟器同步成功，
        // 横幅却还写着"上次同步 刚刚 · 云盘连不上"——把"刚刚成功"和"连不上"拼在一句里
        val s = RhythmText.of(
            RhythmText.Input(
                now = now, autoSyncEnabled = true, periodMinutes = 10,
                lastFullSuccessAt = now - 3 * hour,
                lastSingleName = "PPSSPP", lastSingleAt = now - min,
                lastResult = "FAILED",
                errorMessage = "Request timeout has expired [request_timeout=10000 ms]",
                lastFailedAt = now - 40 * min,
            )
        )
        assertTrue(!s.contains("云盘连不上"), s)
        assertTrue(s.contains("PPSSPP 已同步"), s)
    }

    @Test
    fun `失败比最近一次成功更新时仍然报连不上`() {
        val s = RhythmText.of(
            RhythmText.Input(
                now = now, autoSyncEnabled = true, periodMinutes = 10,
                lastFullSuccessAt = now - 3 * hour,
                lastResult = "FAILED",
                errorMessage = "GET /save-sync → HTTP 503",
                lastFailedAt = now - 2 * min,
            )
        )
        assertTrue(s.contains("云盘连不上"), s)
    }

    @Test
    fun `只跑过单模拟器且从没全量`() {
        val s = RhythmText.of(
            RhythmText.Input(
                now = now, autoSyncEnabled = true, periodMinutes = 10,
                lastFullSuccessAt = null, lastSingleName = "PPSSPP", lastSingleAt = now - min,
            )
        )
        assertEquals("PPSSPP 已同步 · 还没跑过全量", s)
    }

    @Test
    fun `非网络错误不甩锅给网络`() {
        val s = RhythmText.of(
            RhythmText.Input(
                now = now, autoSyncEnabled = true, periodMinutes = 10,
                lastFullSuccessAt = now - 5 * min, lastResult = "FAILED",
                errorMessage = "写回失败：权限不足",
            )
        )
        assertTrue(!s.contains("云盘连不上"))
        assertTrue(s.contains("每 10 分钟检查"))
    }

    @Test
    fun `周期为零显示自动检查已关闭`() {
        val s = RhythmText.of(
            RhythmText.Input(
                now = now, autoSyncEnabled = true, periodMinutes = 0,
                lastFullSuccessAt = now - 5 * min,
            )
        )
        assertTrue(s.endsWith("自动检查已关闭"))
    }
}
