package dev.savesync.mobile.ui

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 结果页取值契约（UI §4.4）。
 *
 * 这组断言守的是一条界面纪律：**"已是最新"只能用在真的检查过、且确实没有差异的时候**。
 * 它错了不会崩，只会让用户以为存档已经在云上，换机时才发现是空的。
 */
class SyncOutcomeTest {

    @Test
    fun `真无差异时才是已是最新`() {
        val o = SyncOutcome(scannedRoots = 2)
        assertTrue(o.isClean)
        assertFalse(o.nothingChecked)
        assertFalse(o.noRoots)
    }

    @Test
    fun `所有目录都打不开时不是已是最新`() {
        val o = SyncOutcome(
            scannedRoots = 2,
            uncheckedRoots = 2,
            uncheckedReason = "目录不存在或无法访问",
        )
        assertTrue(o.nothingChecked)
        assertFalse(o.isClean)
    }

    @Test
    fun `一个目录都没确认时不是已是最新`() {
        val o = SyncOutcome(scannedRoots = 0)
        assertTrue(o.noRoots)
        assertFalse(o.isClean)
    }

    @Test
    fun `部分目录打不开但其余无差异时仍是最新且带跳过数`() {
        val o = SyncOutcome(scannedRoots = 2, uncheckedRoots = 1)
        assertTrue(o.isClean, "可读的那个目录确实检查过且没有差异")
        assertFalse(o.nothingChecked, "不能把整次同步说成没跑")
        assertTrue(o.uncheckedRoots > 0, "UI 据此追加'另有 1 个目录打不开'")
    }

    @Test
    fun `上传下载都为零但有既存差异时不算干净`() {
        // 两边都改过 → 保留两份：既没上传也没下载，但绝不能显示'没有需要同步的存档'
        val o = SyncOutcome(scannedRoots = 1, keptBoth = 1)
        assertFalse(o.isClean)
    }

    @Test
    fun `没跑的时候不是已是最新`() {
        val o = SyncOutcome(ran = false, note = "请先连接云盘")
        assertFalse(o.isClean)
        assertFalse(o.noRoots, "ran=false 属于'还不能同步'，与'没有目录'不是一回事")
    }

    @Test
    fun `出错且没扫到任何根时 不能被当成没有目录`() {
        // 协调器抛异常：ran=true、failed=1、scannedRoots=0。若判成 noRoots，
        // 结果页会显示"还没有可同步的目录"，把真实错误盖掉。
        val o = SyncOutcome(ran = true, failed = 1, errorMessage = "boom", scannedRoots = 0)
        assertFalse(o.noRoots)
        assertFalse(o.nothingChecked)
        assertFalse(o.isClean)
    }

    @Test
    fun `被保护性拦下且没有根时 也不显示成没有目录`() {
        val o = SyncOutcome(scannedRoots = 0, blocked = 1, blockedReason = "目录选得太宽")
        assertFalse(o.noRoots, "两条提示不能抢同一个位置")
    }

    @Test
    fun `跟随删除的槽位不能被说成本机已是最新`() {
        // v1.77：云端这些存档**确实没有了**，只是本机这份没改过才没传回去。
        // 一个字节都没传（changed=0），但"已是最新"会让用户以为备份还在云上
        val o = SyncOutcome(scannedRoots = 1, converged = 2)
        assertFalse(o.isClean, "没传 ≠ 没有差异")
        assertTrue(o.changed == 0, "也不能把跳过算成传输量")
    }
}
