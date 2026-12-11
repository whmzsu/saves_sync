package dev.savesync.mobile.ui

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * 主页第一行的口径（UI §4.2）。
 *
 * 这条能出错的地方只有一个：**把旧测量当成现状说出来**。所以每个用例都围绕
 * "同步发生在测量之前还是之后"展开。
 */
class CloudLineTextTest {

    @Test
    fun `没连云盘时不谈数`() {
        assertEquals(
            "尚未连接云盘",
            CloudLineText.of(configured = false, remoteCount = 0, measuredAt = 0L, lastFullSuccessAt = null),
        )
    }

    @Test
    fun `没数过就只说已连接`() {
        assertEquals(
            "已连接",
            CloudLineText.of(configured = true, remoteCount = -1, measuredAt = 100L, lastFullSuccessAt = null),
        )
    }

    @Test
    fun `测完还没同步过 就是现在时`() {
        assertEquals(
            "已连接 · 云端 3 份存档版本",
            CloudLineText.of(configured = true, remoteCount = 3, measuredAt = 100L, lastFullSuccessAt = 90L),
        )
    }

    @Test
    fun `同步晚于测量 那个数就必须说成过去时`() {
        // 这就是真机上的那一幕：15:37 测到云端 0 个，之后传了 4 个——
        // 还写"云端 0 个存档"会和下行的"已同步"打架
        assertEquals(
            "已连接 · 上次测到云端 0 份存档版本",
            CloudLineText.of(configured = true, remoteCount = 0, measuredAt = 100L, lastFullSuccessAt = 200L),
        )
    }

    @Test
    fun `测量时刻未知且同步过 按过期处理`() {
        assertEquals(
            "已连接 · 上次测到云端 5 份存档版本",
            CloudLineText.of(configured = true, remoteCount = 5, measuredAt = 0L, lastFullSuccessAt = 1L),
        )
    }
}
