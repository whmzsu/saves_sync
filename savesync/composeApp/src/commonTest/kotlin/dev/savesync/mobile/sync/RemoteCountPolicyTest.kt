package dev.savesync.mobile.sync

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 「什么时候值得重数一遍云端」（v1.56）。
 *
 * 这条规则决定同步成功后要不要再做一次整树 PROPFIND（十几个游戏就是三十几个请求）。
 * 定得太松，每轮同步都在慢速云盘上多花几秒；定得太紧，主页那个数又变回旧账。
 */
class RemoteCountPolicyTest {

    private val now = 1_700_000_000_000L

    @Test
    fun `云端动过就必须重数 不管上次什么时候测的`() {
        assertTrue(RemoteCountPolicy.shouldRefresh(cloudMoved = true, measuredAt = now, now = now))
    }

    @Test
    fun `从没量过就该量一次`() {
        assertTrue(RemoteCountPolicy.shouldRefresh(cloudMoved = false, measuredAt = 0L, now = now))
        assertTrue(RemoteCountPolicy.shouldRefresh(cloudMoved = false, measuredAt = -1L, now = now))
    }

    @Test
    fun `不到 6 小时不重数`() {
        val justNow = now - 5 * 60 * 60_000L - 59 * 60_000L
        assertFalse(RemoteCountPolicy.shouldRefresh(cloudMoved = false, measuredAt = justNow, now = now))
    }

    @Test
    fun `满 6 小时到期`() {
        assertTrue(
            RemoteCountPolicy.shouldRefresh(
                cloudMoved = false,
                measuredAt = now - RemoteCountPolicy.STALE_MS,
                now = now,
            )
        )
    }

    @Test
    fun `时钟回拨也按到期处理 不能一直不动`() {
        // 用户校时 / NTP 跳变：测量时刻跑到未来。按"没到期"处理会让这个数永远不再更新
        assertTrue(RemoteCountPolicy.shouldRefresh(cloudMoved = false, measuredAt = now + 60_000L, now = now))
    }
}
