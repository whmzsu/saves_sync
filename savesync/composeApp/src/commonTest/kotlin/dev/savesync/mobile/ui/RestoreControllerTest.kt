package dev.savesync.mobile.ui

import dev.savesync.mobile.domain.RemoteSlot
import dev.savesync.mobile.domain.SlotKind
import dev.savesync.mobile.spi.RemoteSlotRef
import dev.savesync.mobile.sync.LocalPresence
import dev.savesync.mobile.sync.PullItem
import dev.savesync.mobile.sync.PullOutcome
import dev.savesync.mobile.sync.PullPlan
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class RestoreControllerTest {

    private fun item(
        gameId: String,
        name: String = "游戏",
        emulator: String = "PPSSPP",
        local: LocalPresence = LocalPresence.MISSING,
        problem: String? = null,
    ) = PullItem(
        ref = RemoteSlotRef(gameId, "SAVEDATA/${gameId.substringAfter(':')}", SlotKind.DIRECTORY),
        emulatorId = if (problem == null) "ppsspp" else null,
        emulatorName = emulator,
        displayName = name,
        remote = if (problem == null) RemoteSlot("v1-x-abcd1234", "abcd1234", 1_000L, "other", 100L) else null,
        rootPath = "/root",
        localPath = "/root/SAVEDATA/x",
        local = local,
        problem = problem,
    )

    private fun plan(vararg items: PullItem) = PullPlan(items.toList(), scannedAt = 1_000L)

    @Test
    fun `加载后默认只选本地缺失的`() = runTest {
        val p = plan(
            item("psp:A", local = LocalPresence.MISSING),
            item("psp:B", local = LocalPresence.DIFFERENT),
            item("psp:C", local = LocalPresence.SAME),
        )
        val c = RestoreController(planner = { Result.success(p) }, puller = { _, _ -> PullOutcome() })

        c.start()

        assertEquals(setOf(item("psp:A").key), c.state.value.selected)
        assertEquals(1, c.state.value.selectedCount)
        assertTrue(c.state.value.canRestore)
    }

    @Test
    fun `不可选中的项点了也没反应`() = runTest {
        val p = plan(
            item("psp:A", local = LocalPresence.MISSING),
            item("psp:B", local = LocalPresence.SAME),
        )
        val c = RestoreController({ Result.success(p) }, { _, _ -> PullOutcome() })
        c.start()

        c.toggle(item("psp:B").key)

        assertEquals(setOf(item("psp:A").key), c.state.value.selected)
    }

    @Test
    fun `勾选与取消往返`() = runTest {
        val p = plan(item("psp:A", local = LocalPresence.DIFFERENT))
        val c = RestoreController({ Result.success(p) }, { _, _ -> PullOutcome() })
        c.start()
        assertEquals(0, c.state.value.selectedCount)

        c.toggle(item("psp:A").key)
        assertEquals(1, c.state.value.selectedCount)
        c.toggle(item("psp:A").key)
        assertEquals(0, c.state.value.selectedCount)
    }

    @Test
    fun `整组全选只覆盖可选择项`() = runTest {
        val p = plan(
            item("psp:A", local = LocalPresence.MISSING),
            item("psp:B", local = LocalPresence.DIFFERENT),
            item("psp:C", local = LocalPresence.SAME),
        )
        val c = RestoreController({ Result.success(p) }, { _, _ -> PullOutcome() })
        c.start()

        c.toggleGroup("PPSSPP", true)
        assertEquals(2, c.state.value.selectedCount, "已一致的不该被整组勾上")

        c.toggleGroup("PPSSPP", false)
        assertEquals(0, c.state.value.selectedCount)
    }

    @Test
    fun `一个都没勾时不发请求并提示`() = runTest {
        var calls = 0
        val p = plan(item("psp:A", local = LocalPresence.SAME))
        val c = RestoreController({ Result.success(p) }, { _, _ -> calls++; PullOutcome() })
        c.start()

        val ok = c.restore()

        assertFalse(ok)
        assertEquals(0, calls)
        assertNotNull(c.state.value.message)
        assertTrue(c.state.value.message!!.contains("至少"))
    }

    @Test
    fun `恢复成功后清空选择并给汇总`() = runTest {
        val p = plan(item("psp:A"))
        var received: Set<String>? = null
        var calls = 0
        val c = RestoreController(
            // 第二次是恢复后的重扫：东西已经回来了，列表应为空
            { calls++; Result.success(if (calls == 1) p else PullPlan(emptyList(), 1_000L)) },
            { _, sel -> received = sel; PullOutcome(downloaded = 1, manifestPublished = true) },
        )
        c.start()

        val ok = c.restore()

        assertTrue(ok)
        assertEquals(setOf(item("psp:A").key), received)
        assertEquals(0, c.state.value.selectedCount)
        val outcome = assertNotNull(c.state.value.outcome)
        assertEquals(1, outcome.downloaded)
        assertTrue(c.state.value.finished)
        assertTrue(c.state.value.message!!.contains("已恢复 1 个"))
    }

    @Test
    fun `恢复成功后重扫列表 已恢复项变已一致`() = runTest {
        val missing = item("psp:A")
        val same = missing.copy(local = LocalPresence.SAME)
        var planCalls = 0
        val c = RestoreController(
            planner = { planCalls++; Result.success(if (planCalls == 1) plan(missing) else plan(same)) },
            puller = { _, _ -> PullOutcome(downloaded = 1) },
        )
        c.start()
        assertEquals(LocalPresence.MISSING, c.state.value.plan!!.items.single().local)

        c.restore()

        assertEquals(2, planCalls, "恢复完必须重扫一次列表")
        assertEquals(LocalPresence.SAME, c.state.value.plan!!.items.single().local)
        assertEquals(0, c.state.value.selectedCount)
        assertNotNull(c.state.value.outcome, "结果汇总要留着，别被重扫冲掉")
    }

    @Test
    fun `重扫失败时保留旧列表`() = runTest {
        var planCalls = 0
        val c = RestoreController(
            planner = {
                planCalls++
                if (planCalls == 1) Result.success(plan(item("psp:A"))) else Result.failure(IllegalStateException("断网"))
            },
            puller = { _, _ -> PullOutcome(downloaded = 1) },
        )
        c.start()

        c.restore()

        assertEquals(1, c.state.value.plan!!.items.size, "重扫失败不该把列表清空")
    }

    @Test
    fun `部分失败时 clean 为 false 且提示带失败数`() = runTest {
        val p = plan(item("psp:A"), item("psp:B"))
        val c = RestoreController(
            { Result.success(p) },
            { _, _ -> PullOutcome(downloaded = 1, failed = 1, errors = listOf("B：写回失败")) },
        )
        c.start()

        val ok = c.restore()

        assertFalse(ok)
        assertEquals(1, c.state.value.outcome?.failed)
        assertFalse(c.state.value.outcome!!.clean)
        assertTrue(c.state.value.message!!.contains("1 个失败"))
    }

    @Test
    fun `puller 抛异常时回到可重试状态`() = runTest {
        val p = plan(item("psp:A"))
        val c = RestoreController({ Result.success(p) }, { _, _ -> throw IllegalStateException("网络断了") })
        c.start()

        val ok = c.restore()

        assertFalse(ok)
        assertFalse(c.state.value.pulling)
        assertEquals("网络断了", c.state.value.message)
        assertTrue(c.state.value.canRestore, "失败后还能再点一次")
    }

    @Test
    fun `云端为空时给明确提示`() = runTest {
        val c = RestoreController({ Result.success(PullPlan(emptyList(), 1_000L)) }, { _, _ -> PullOutcome() })

        c.start()

        assertEquals("云端还没有可恢复的存档", c.state.value.message)
        assertFalse(c.state.value.canRestore)
    }

    @Test
    fun `plan 失败时进 error 且不显示列表`() = runTest {
        val c = RestoreController({ Result.failure(IllegalStateException("连接超时")) }, { _, _ -> PullOutcome() })

        c.start()

        assertEquals("连接超时", c.state.value.error)
        assertFalse(c.state.value.loading)
        assertEquals(null, c.state.value.plan)
    }

    @Test
    fun `云端槽位异常时走 error 位 原样展示原因`() = runTest {
        // 守卫拦下时 items 是空的，若当成"正常空列表"会显示"云端还没有可恢复的存档"——
        // 那是在骗用户：云端明明有一堆，是被我们挡了
        val guarded = PullPlan(emptyList(), 1_000L, guardMessage = "云端列出了 800 个存档，已暂停恢复")
        val c = RestoreController({ Result.success(guarded) }, { _, _ -> PullOutcome() })

        c.start()

        assertEquals("云端列出了 800 个存档，已暂停恢复", c.state.value.error)
        assertEquals(null, c.state.value.message, "不能同时显示'云端还没有可恢复的存档'")
        assertTrue(c.state.value.selected.isEmpty())
        assertFalse(c.state.value.canRestore)
    }
}
