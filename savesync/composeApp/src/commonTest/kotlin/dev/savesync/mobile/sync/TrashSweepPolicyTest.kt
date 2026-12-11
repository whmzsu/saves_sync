package dev.savesync.mobile.sync

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 回收站清扫的节奏（v1.57）。
 *
 * 扫一次要按 `_trash` 的层级发若干 PROPFIND，不能每轮同步都做；但也不能"扫过一次就再也不扫"——
 * 那等于换了个地方继续堆垃圾。这里钉住的就三件事：从没扫过要扫、一天内不重复扫、
 * 时钟回拨不能把清扫冻住。
 */
class TrashSweepPolicyTest {

    private val day = 24L * 60 * 60 * 1000

    @Test
    fun `从没扫过就扫`() {
        assertTrue(TrashSweepPolicy.shouldSweep(lastSweptAt = 0L, now = 1_797_000_000_000L))
    }

    @Test
    fun `一天之内不重复扫`() {
        val now = 1_797_000_000_000L
        assertFalse(TrashSweepPolicy.shouldSweep(now - 60_000L, now), "一分钟前刚扫过")
        assertFalse(TrashSweepPolicy.shouldSweep(now - day / 2, now), "半天前扫过")
    }

    @Test
    fun `满一天再扫`() {
        val now = 1_797_000_000_000L
        assertTrue(TrashSweepPolicy.shouldSweep(now - day, now), "刚好满 24 小时")
        assertTrue(TrashSweepPolicy.shouldSweep(now - day * 3, now))
    }

    @Test
    fun `时钟回拨按到期处理`() {
        // 与周期检查同一个坑：lastSweptAt 比 now 还晚时 age 为负，
        // 若按"没到期"处理，清扫会被一个错误时间戳永久冻住
        assertTrue(TrashSweepPolicy.shouldSweep(lastSweptAt = 1_797_000_000_000L, now = 1_797_000_000_000L - day))
    }

    @Test
    fun `时钟没接就不扫`() {
        assertFalse(TrashSweepPolicy.shouldSweep(lastSweptAt = 0L, now = 0L))
        assertFalse(TrashSweepPolicy.shouldSweep(lastSweptAt = 1L, now = 0L))
    }
}
