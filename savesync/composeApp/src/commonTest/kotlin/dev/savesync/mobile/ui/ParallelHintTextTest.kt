package dev.savesync.mobile.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * 主页「N 个存档在云端有两份不同内容」那一行（v1.76）。
 *
 * 这一行的风险全在"什么时候**不**出现"：多显示一次是噪音加假话，
 * 少显示一次就是功能不存在（用户永远不知道要去恢复页挑一版）。
 */
class ParallelHintTextTest {

    @Test
    fun `没连云盘不显示`() {
        assertNull(ParallelHintText.of(configured = false, conflictSlots = 3, lastResult = "OK", stale = false))
    }

    @Test
    fun `从未量过不显示 更不许写成 0 处冲突`() {
        assertNull(ParallelHintText.of(configured = true, conflictSlots = -1, lastResult = "OK", stale = false))
    }

    @Test
    fun `量到 0 处不占位`() {
        assertNull(ParallelHintText.of(configured = true, conflictSlots = 0, lastResult = "OK", stale = false))
    }

    @Test
    fun `有冲突时明说几处`() {
        assertEquals(
            "3 个存档在云端有两份不同内容",
            ParallelHintText.of(configured = true, conflictSlots = 3, lastResult = "OK", stale = false),
        )
    }

    @Test
    fun `同步发生在测量之后就标成上次同步时数的`() {
        assertEquals(
            "2 个存档在云端有两份不同内容（上次同步时数的）",
            ParallelHintText.of(configured = true, conflictSlots = 2, lastResult = "PARTIAL", stale = true),
        )
    }

    @Test
    fun `上一轮同步失败时不显示`() {
        // 连不上/写不进的时候，摆一个"点进去也没用"的提示只会让人白点一次
        assertNull(ParallelHintText.of(configured = true, conflictSlots = 2, lastResult = "FAILED", stale = false))
    }
}
