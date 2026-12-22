package dev.savesync.mobile.ui

import dev.savesync.mobile.domain.RemoteSlot
import dev.savesync.mobile.domain.SaveKind
import dev.savesync.mobile.domain.SlotKind
import dev.savesync.mobile.spi.RemoteSlotRef
import dev.savesync.mobile.sync.LocalPresence
import dev.savesync.mobile.sync.PullItem
import dev.savesync.mobile.sync.PullOutcome
import dev.savesync.mobile.sync.PullPhase
import dev.savesync.mobile.sync.PullPlan
import dev.savesync.mobile.sync.PullProgress
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RestoreControllerTest {

    private fun item(
        gameId: String,
        name: String = "游戏",
        emulator: String = "PPSSPP",
        local: LocalPresence = LocalPresence.MISSING,
        problem: String? = null,
        nameOriginal: String? = null,
        // 版本键必须按游戏区分——真实 versionKey 含时间戳+设备+校验，全局唯一；
        // 若几个 item 共用同一个键，Set 会把它们折叠成一个，全选测试会假失败。
        versions: List<RemoteSlot> = listOf(RemoteSlot("v1-$gameId-abcd1234", "abcd1234", 1_000L, "other", 100L)),
    ) = PullItem(
        ref = RemoteSlotRef(gameId, "SAVEDATA/${gameId.substringAfter(':')}", SlotKind.DIRECTORY),
        emulatorId = if (problem == null) "ppsspp" else null,
        emulatorName = emulator,
        displayName = name,
        nameOriginal = nameOriginal,
        remote = versions.firstOrNull(),
        versions = versions,
        rootPath = "/root",
        localPath = "/root/SAVEDATA/x",
        local = local,
        problem = problem,
    )

    private fun plan(vararg items: PullItem) = PullPlan(items.toList(), scannedAt = 1_000L)

    @Test
    fun `加载后一项都不预勾 一键全选只选本地缺失的`() = runTest {
        val p = plan(
            item("psp:A", local = LocalPresence.MISSING),
            item("psp:B", local = LocalPresence.DIFFERENT),
            item("psp:C", local = LocalPresence.SAME),
        )
        val c = RestoreController(planner = { Result.success(p) }, puller = { _, _, _, _ -> PullOutcome() })

        c.start()

        // v0.54 / 0.3.32：进页不替用户预勾任何项（razr 真机曾默认勾 21 条、跨 5 家）
        assertTrue(c.state.value.selected.isEmpty(), "进页必须一项不勾")
        assertFalse(c.state.value.canRestore)
        assertEquals(1, c.state.value.suggestedCount, "本机没有的只有 psp:A 一条")

        c.selectSuggested()
        assertEquals(setOf(item("psp:A").defaultVersionKey!!), c.state.value.selected)
        assertEquals(1, c.state.value.selectedCount)
        assertTrue(c.state.value.canRestore)
    }

    @Test
    fun `页级全不选清空已选`() = runTest {
        val p = plan(item("psp:A", local = LocalPresence.DIFFERENT))
        val c = RestoreController({ Result.success(p) }, { _, _, _, _ -> PullOutcome() })
        c.start()
        c.toggle(item("psp:A").key)
        assertEquals(1, c.state.value.selectedCount)

        c.clearSelection()

        assertEquals(0, c.state.value.selectedCount)
        assertFalse(c.state.value.canRestore)
        assertEquals(1, c.state.value.plan!!.items.size, "全不选只清选择，不动列表")
    }

    @Test
    fun `只有一条可选项的组也能整组勾选与取消`() = runTest {
        val p = plan(
            item("psp:A", emulator = "Vita3K", local = LocalPresence.MISSING),
            item("psp:B", emulator = "Vita3K", local = LocalPresence.SAME),
        )
        val c = RestoreController({ Result.success(p) }, { _, _, _, _ -> PullOutcome() })
        c.start()

        c.toggleGroup("Vita3K", SaveKind.BATTERY, true)
        assertEquals(setOf(item("psp:A").defaultVersionKey!!), c.state.value.selected)

        c.toggleGroup("Vita3K", SaveKind.BATTERY, false)
        assertTrue(c.state.value.selected.isEmpty())
    }

    @Test
    fun `恢复刷新后不回勾本机没有的剩余项`() = runTest {
        // v0.54：恢复完重扫时，剩下仍"本机没有"的项不能被悄悄勾回去——否则用户误点会再写一批
        val p = plan(item("psp:A"), item("psp:B", local = LocalPresence.MISSING))
        var calls = 0
        val c = RestoreController(
            { calls++; Result.success(if (calls == 1) p else plan(item("psp:B", local = LocalPresence.MISSING))) },
            { _, _, _, _ -> PullOutcome(downloaded = 1) },
        )
        c.start()
        c.toggle(item("psp:A").key)

        c.restore()

        assertEquals(0, c.state.value.selectedCount, "刷新后选择集必须为空")
        assertEquals(1, c.state.value.suggestedCount, "B 仍在可一键全选的范围里，但不能自动勾")
    }

    @Test
    fun `云端两份不同内容时说清是并列版本并让人挑一份`() {
        // 真机场景：A 改一次、B 改一次 → 两边各走 KEEP_BOTH，云端从此挂着两份不同内容，
        // 各自本地都显示"已同步"。这一行必须自己把话说出来，否则用户只会觉得"怎么又不一样了"
        val two = listOf(
            RemoteSlot("v2-B", "bbbb2222", 2_000L, "bbbb2222", 100L),
            RemoteSlot("v1-A", "aaaa1111", 1_000L, "aaaa1111", 90L),
        )
        val i = item("psp:C", local = LocalPresence.SAME, versions = two)

        assertEquals(2, i.distinctContentCount)
        assertTrue(i.hasParallelVersions)

        val text = RestoreController.statusText(i)
        assertTrue(text.contains("2 份不同内容"), text)
        assertTrue(text.contains("本机与其中一份一致"), text)
        assertTrue(text.contains("展开挑一份"), text)
    }

    @Test
    fun `同一份内容传了两遍不算并列版本`() {
        // 重复上传 / 重试会在云端留多条记录，但内容一样——那不是"两台设备各改一次"，不该吓人
        val same = listOf(
            RemoteSlot("v2", "aaaa1111", 2_000L, "deviceB", 100L),
            RemoteSlot("v1", "aaaa1111", 1_000L, "deviceA", 90L),
        )
        val i = item("psp:D", versions = same)

        assertEquals(1, i.distinctContentCount)
        assertFalse(i.hasParallelVersions)
        assertFalse(RestoreController.statusText(i).contains("份不同内容"))
    }

    @Test
    fun `本地已与其中一份一致 但云端还有另一份 仍要让人能选`() {
        // 从前 SAME 一律判成"不可选"，于是版本列表连展开都展开不了——
        // 并列版本明明有另一份可换，出口却被焊死。仍不进默认勾选：覆盖要用户自己点
        val two = listOf(
            RemoteSlot("v2-B", "bbbb2222", 2_000L, "bbbb2222", 100L),
            RemoteSlot("v1-A", "aaaa1111", 1_000L, "aaaa1111", 90L),
        )
        val i = item("psp:E", local = LocalPresence.SAME, versions = two)
        assertTrue(i.selectable)
        assertFalse(i.defaultSelectable, "本地已经一致的东西不能默认勾，覆盖必须是人主动点的")
    }

    @Test
    fun `不可选中的项点了也没反应`() = runTest {        val p = plan(
            item("psp:A", local = LocalPresence.MISSING),
            item("psp:B", local = LocalPresence.SAME),
        )
        val c = RestoreController({ Result.success(p) }, { _, _, _, _ -> PullOutcome() })
        c.start()
        c.toggle(item("psp:A").key)

        c.toggle(item("psp:B").key)

        assertEquals(setOf(item("psp:A").defaultVersionKey!!), c.state.value.selected)
    }

    @Test
    fun `勾选与取消往返`() = runTest {
        val p = plan(item("psp:A", local = LocalPresence.DIFFERENT))
        val c = RestoreController({ Result.success(p) }, { _, _, _, _ -> PullOutcome() })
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
        val c = RestoreController({ Result.success(p) }, { _, _, _, _ -> PullOutcome() })
        c.start()

        c.toggleGroup("PPSSPP", SaveKind.BATTERY, true)
        assertEquals(2, c.state.value.selectedCount, "已一致的不该被整组勾上")

        c.toggleGroup("PPSSPP", SaveKind.BATTERY, false)
        assertEquals(0, c.state.value.selectedCount)
    }

    @Test
    fun `整组全选只影响同一种存档`() = runTest {
        // 恢复页上 RetroArch 会拆成两张卡（游戏存档 / 即时存档），点其中一张的"全选"
        // 不能把另一张也勾上——那等于把 86 MB 内存快照悄悄带下来
        val p = plan(
            item("psp:A", name = "电池档", local = LocalPresence.DIFFERENT),
            item("psp:B", name = "即时档", local = LocalPresence.DIFFERENT)
                .copy(saveKind = SaveKind.STATE),
        )
        val c = RestoreController({ Result.success(p) }, { _, _, _, _ -> PullOutcome() })
        c.start()
        assertEquals(0, c.state.value.selectedCount, "本地都有差异时默认一个都不勾")

        c.toggleGroup("PPSSPP", SaveKind.STATE, true)

        assertEquals(
            setOf(item("psp:B").defaultVersionKey!!),
            c.state.value.selected,
            "只勾即时存档那一张卡",
        )

        c.toggleGroup("PPSSPP", SaveKind.STATE, false)
        assertEquals(0, c.state.value.selectedCount)
    }

    @Test
    fun `一个都没勾时不发请求并提示`() = runTest {
        var calls = 0
        val p = plan(item("psp:A", local = LocalPresence.SAME))
        val c = RestoreController({ Result.success(p) }, { _, _, _, _ -> calls++; PullOutcome() })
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
            { _, sel, _, _ -> received = sel; PullOutcome(downloaded = 1, manifestPublished = true) },
        )
        c.start()
        c.toggle(item("psp:A").key)

        val ok = c.restore()

        assertTrue(ok)
        assertEquals(setOf(item("psp:A").defaultVersionKey!!), received)
        assertEquals(0, c.state.value.selectedCount)
        val outcome = assertNotNull(c.state.value.outcome)
        assertEquals(1, outcome.downloaded)
        assertTrue(c.state.value.finished)
        assertTrue(c.state.value.message!!.contains("已恢复 1 个"))
    }

    @Test
    fun `恢复汇总报跳过数 但不展开原因`() = runTest {
        // 一个能恢复 + 两个落到本机无门的（未绑目录那种）。跳过只报数，不把
        // "还没确认目录"之类逐条原因堆到结果文案里——列表里已经有原因了。
        val p = plan(
            item("psp:A"),
            item("psp:B", problem = "还没有确认 PPSSPP 的存档目录"),
            item("psp:C", problem = "还没有确认 DraStic 的存档目录"),
        )
        var planCalls = 0
        val c = RestoreController(
            { planCalls++; Result.success(if (planCalls == 1) p else PullPlan(emptyList(), 1_000L)) },
            { _, _, _, _ -> PullOutcome(downloaded = 1) },
        )
        c.start()
        c.toggle(item("psp:A").key)

        c.restore()

        assertTrue(c.state.value.message!!.contains("已恢复 1 个存档"))
        assertTrue(c.state.value.message!!.contains("跳过 2 个"))
        assertFalse(c.state.value.message!!.contains("PPSSPP 的存档目录"), "跳过原因不进汇总文案")
    }

    @Test
    fun `没有跳过项时汇总不提跳过`() = runTest {
        val c = RestoreController(
            { Result.success(plan(item("psp:A"))) },
            { _, _, _, _ -> PullOutcome(downloaded = 1) },
        )
        c.start()
        c.toggle(item("psp:A").key)

        c.restore()

        assertEquals("已恢复 1 个存档", c.state.value.message)
    }

    @Test
    fun `恢复成功后重扫列表 已恢复项变已一致`() = runTest {
        val missing = item("psp:A")
        val same = missing.copy(local = LocalPresence.SAME)
        var planCalls = 0
        val c = RestoreController(
            planner = { planCalls++; Result.success(if (planCalls == 1) plan(missing) else plan(same)) },
            puller = { _, _, _, _ -> PullOutcome(downloaded = 1) },
        )
        c.start()
        assertEquals(LocalPresence.MISSING, c.state.value.plan!!.items.single().local)
        c.toggle(missing.key)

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
            puller = { _, _, _, _ -> PullOutcome(downloaded = 1) },
        )
        c.start()
        c.toggle(item("psp:A").key)

        c.restore()

        assertEquals(1, c.state.value.plan!!.items.size, "重扫失败不该把列表清空")
    }

    @Test
    fun `部分失败时 clean 为 false 且提示带失败数`() = runTest {
        val p = plan(item("psp:A"), item("psp:B"))
        val c = RestoreController(
            { Result.success(p) },
            { _, _, _, _ -> PullOutcome(downloaded = 1, failed = 1, errors = listOf("B：写回失败")) },
        )
        c.start()
        c.selectSuggested()

        val ok = c.restore()

        assertFalse(ok)
        assertEquals(1, c.state.value.outcome?.failed)
        assertFalse(c.state.value.outcome!!.clean)
        assertTrue(c.state.value.message!!.contains("1 个失败"))
    }

    @Test
    fun `puller 抛异常时回到可重试状态`() = runTest {
        val p = plan(item("psp:A"))
        val c = RestoreController({ Result.success(p) }, { _, _, _, _ -> throw IllegalStateException("网络断了") })
        c.start()
        c.toggle(item("psp:A").key)

        val ok = c.restore()

        assertFalse(ok)
        assertFalse(c.state.value.pulling)
        assertEquals("网络断了", c.state.value.message)
        assertTrue(c.state.value.canRestore, "失败后还能再点一次")
    }

    @Test
    fun `云端为空时给明确提示`() = runTest {
        val c = RestoreController({ Result.success(PullPlan(emptyList(), 1_000L)) }, { _, _, _, _ -> PullOutcome() })

        c.start()

        assertEquals("云端还没有可恢复的存档", c.state.value.message)
        assertFalse(c.state.value.canRestore)
    }

    @Test
    fun `plan 失败时进 error 且不显示列表`() = runTest {
        val c = RestoreController({ Result.failure(IllegalStateException("连接超时")) }, { _, _, _, _ -> PullOutcome() })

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
        val c = RestoreController({ Result.success(guarded) }, { _, _, _, _ -> PullOutcome() })

        c.start()

        assertEquals("云端列出了 800 个存档，已暂停恢复", c.state.value.error)
        assertEquals(null, c.state.value.message, "不能同时显示'云端还没有可恢复的存档'")
        assertTrue(c.state.value.selected.isEmpty())
        assertFalse(c.state.value.canRestore)
    }

    // ── 同一槽位多版本 ──────────────────────────────────────────────────────────

    private fun multiVersionItem() = item(
        "psp:A",
        versions = listOf(
            RemoteSlot("v-new-devB", "bbbb1111", 2_000L, "devB", 100L),
            RemoteSlot("v-old-devA", "aaaa2222", 1_000L, "devA", 100L),
        ),
    )

    @Test
    fun `多版本时整行点击选默认最新版 再点取消`() = runTest {
        val multi = multiVersionItem()
        val c = RestoreController({ Result.success(plan(multi)) }, { _, _, _, _ -> PullOutcome() })
        c.start()
        assertTrue(c.state.value.selected.isEmpty(), "进页不预勾")

        c.toggle(multi.key)
        assertEquals("v-new-devB", c.chosenVersionOf(multi))
        assertEquals(setOf("v-new-devB"), c.state.value.selected)

        c.toggle(multi.key)
        assertTrue(c.state.value.selected.isEmpty(), "点已勾选项要连它名下的所有版本一起清掉")
    }

    @Test
    fun `选旧版会互斥掉同槽位的新版`() = runTest {
        val multi = multiVersionItem()
        val c = RestoreController({ Result.success(plan(multi)) }, { _, _, _, _ -> PullOutcome() })
        c.start()
        c.toggle(multi.key)

        c.selectVersion(multi.key, "v-old-devA")

        assertEquals(setOf("v-old-devA"), c.state.value.selected)
        assertEquals("v-old-devA", c.chosenVersionOf(multi))
        assertEquals(1, c.state.value.selectedCount)
    }

    @Test
    fun `选不属于该槽位的版本键被忽略`() = runTest {
        val multi = multiVersionItem()
        val c = RestoreController({ Result.success(plan(multi)) }, { _, _, _, _ -> PullOutcome() })
        c.start()
        c.toggle(multi.key)

        c.selectVersion(multi.key, "v-from-other-slot")

        assertEquals(setOf("v-new-devB"), c.state.value.selected, "传错版本键不能把正确选择清掉")
    }

    @Test
    fun `选旧版后再点整行会取消而不是切回新版`() = runTest {
        val multi = multiVersionItem()
        val c = RestoreController({ Result.success(plan(multi)) }, { _, _, _, _ -> PullOutcome() })
        c.start()
        c.toggle(multi.key)

        c.selectVersion(multi.key, "v-old-devA")
        c.toggle(multi.key)

        assertTrue(c.state.value.selected.isEmpty(), "已选中任意版本时点整行=取消，不该悄悄换成新版")
    }

    // ── 云端版本删除（v1.74）─────────────────────────────────────────────────

    @Test
    fun `删除云端版本后重取清单并说明别的设备会跟着删`() = runTest {
        val i = item("psp:A", versions = listOf(
            RemoteSlot("v1-old", "aaaa1111", 1_000L, "other", 100L),
            RemoteSlot("v2-new", "bbbb2222", 2_000L, "other", 100L),
        ))
        var plans = 0
        val deleted = mutableListOf<String>()
        val c = RestoreController(
            planner = { plans++; Result.success(plan(i)) },
            puller = { _, _, _, _ -> PullOutcome() },
            deleter = { _, key -> deleted += key; Result.success(Unit) },
        )
        c.start()

        val ok = c.deleteVersion(i.key, "v1-old")

        assertTrue(ok)
        assertEquals(listOf("v1-old"), deleted)
        assertEquals(2, plans, "删除改了云端事实，必须重取清单")
        assertTrue(c.state.value.message!!.contains("不会马上传回来"), "v1.77 起同步会读回收站跟着删，旧说法不再成立")
    }

    @Test
    fun `没有删除能力或被拦的条目都拒删`() = runTest {
        val okItem = item("psp:A")
        val blocked = item("psp:B", problem = "还没有确认存档目录")
        val noAbility = RestoreController({ Result.success(plan(okItem)) }, { _, _, _, _ -> PullOutcome() })
        noAbility.start()
        assertFalse(noAbility.deleteVersion(okItem.key, okItem.versions.first().versionKey))

        var called = 0
        val withAbility = RestoreController(
            { Result.success(plan(blocked)) }, { _, _, _, _ -> PullOutcome() },
            deleter = { _, _ -> called++; Result.success(Unit) },
        )
        withAbility.start()
        assertFalse(withAbility.deleteVersion(blocked.key, blocked.versions.first().versionKey))
        assertEquals(0, called, "连恢复都不能的条目不该能删")
    }

    @Test
    fun `删除失败保留原清单并给出原因`() = runTest {
        val i = item("psp:A")
        val c = RestoreController(
            { Result.success(plan(i)) }, { _, _, _, _ -> PullOutcome() },
            deleter = { _, _ -> Result.failure(IllegalStateException("服务端 MOVE 失败")) },
        )
        c.start()

        assertFalse(c.deleteVersion(i.key, i.versions.first().versionKey))
        assertTrue(c.state.value.message!!.contains("删除失败"))
        assertTrue(c.state.value.message!!.contains("MOVE 失败"))
        assertEquals(null, c.state.value.deletingKey)
    }

    // ===== v0.56 / 0.3.47：恢复页搜索与分组折叠 =====

    @Test
    fun `搜索按显示名 原名 模拟器名不区分大小写子串匹配`() = runTest {
        val p = plan(
            item("psp:A", name = "PokemonBlack", emulator = "Drastic"),
            item("psp:B", name = "黄金太阳", emulator = "PPSSPP", nameOriginal = "GoldenSun_CN"),
            item("psp:C", name = "超级马里奥", emulator = "Vita3K"),
        )
        val c = RestoreController({ Result.success(p) }, { _, _, _, _ -> PullOutcome() })
        c.start()

        c.setQuery("pokemon")
        assertEquals(listOf("psp:A"), c.state.value.visibleItems.map { it.ref.gameId })
        c.setQuery("golden")
        assertEquals(listOf("psp:B"), c.state.value.visibleItems.map { it.ref.gameId })
        c.setQuery(" vita3k ")
        assertEquals(listOf("psp:C"), c.state.value.visibleItems.map { it.ref.gameId })
        c.setQuery("   ")
        assertEquals(3, c.state.value.visibleItems.size, "纯空白等于不过滤")
        c.setQuery("不存在的游戏")
        assertTrue(c.state.value.visibleItems.isEmpty())
    }

    @Test
    fun `搜索时组内全选只勾当前匹配项`() = runTest {
        val p = plan(
            item("psp:A", name = "PokemonBlack", emulator = "Drastic"),
            item("psp:B", name = "黄金太阳", emulator = "Drastic"),
        )
        val c = RestoreController({ Result.success(p) }, { _, _, _, _ -> PullOutcome() })
        c.start()

        c.setQuery("pokemon")
        c.toggleGroup("Drastic", SaveKind.BATTERY, true)

        assertEquals(
            setOf(item("psp:A").defaultVersionKey!!),
            c.state.value.selected,
            "被筛掉、用户看不见的黄金太阳不能被一起勾上",
        )
    }

    @Test
    fun `搜索时全选本机没有只选匹配项 已选项被筛掉仍保留并计数`() = runTest {
        val p = plan(
            item("psp:A", name = "PokemonBlack", emulator = "Drastic", local = LocalPresence.MISSING),
            item("psp:B", name = "黄金太阳", emulator = "PPSSPP", local = LocalPresence.MISSING),
        )
        val c = RestoreController({ Result.success(p) }, { _, _, _, _ -> PullOutcome() })
        c.start()
        assertEquals(2, c.state.value.visibleSuggestedCount)

        c.setQuery("pokemon")
        assertEquals(1, c.state.value.visibleSuggestedCount)
        c.selectSuggested()
        assertEquals(setOf(item("psp:A").defaultVersionKey!!), c.state.value.selected)

        // 已选 A，再搜 B：A 被筛掉但仍在选，且计入"不在当前结果中"
        c.setQuery("黄金")
        assertEquals(1, c.state.value.selectedCount)
        assertEquals(1, c.state.value.hiddenSelectedCount)
        assertTrue(c.state.value.canRestore, "被筛掉的已选项照样能恢复")

        c.setQuery("pokemon")
        assertEquals(0, c.state.value.hiddenSelectedCount)
        c.setQuery("")
        assertEquals(2, c.state.value.visibleSuggestedCount)
    }

    @Test
    fun `折叠只改视图状态 重扫保留 新组默认展开`() = runTest {
        val p1 = plan(item("psp:A", emulator = "PPSSPP"), item("psp:B", emulator = "Drastic"))
        val p2 = plan(
            item("psp:A", emulator = "PPSSPP"),
            item("psp:B", emulator = "Drastic"),
            item("psp:C", emulator = "Vita3K"),
        )
        var calls = 0
        val c = RestoreController(
            { calls++; Result.success(if (calls == 1) p1 else p2) },
            { _, _, _, _ -> PullOutcome() },
        )
        c.start()
        assertTrue(c.state.value.collapsedGroups.isEmpty(), "进页默认全部展开")

        val groupId = "PPSSPP|${SaveKind.BATTERY.code}"
        c.toggle(item("psp:A", emulator = "PPSSPP").key)
        c.toggleGroupCollapsed(groupId)
        assertEquals(setOf(groupId), c.state.value.collapsedGroups)
        assertEquals(1, c.state.value.selectedCount, "折叠是纯视图状态，不碰已选")

        c.start()
        assertEquals(setOf(groupId), c.state.value.collapsedGroups, "重扫后仍折叠；新出现的 Vita3K 组不在集合里=默认展开")
        assertEquals(0, c.state.value.selectedCount, "重扫仍清空选择（原语义不变）")

        c.toggleGroupCollapsed(groupId)
        assertTrue(c.state.value.collapsedGroups.isEmpty())
    }

    /** v0.3.48：恢复进度写进状态（pulling 期间）；操作一结束立刻清空。 */
    @Test
    fun `恢复进度在 pulling 期间可见 结束后清空`() = runTest {
        val p = plan(item("psp:A", name = "PokemonBlack"), item("psp:B", name = "黄金太阳"))
        lateinit var c: RestoreController
        val seen = mutableListOf<PullProgress?>()
        c = RestoreController(
            planner = { Result.success(p) },
            puller = { _, _, onProgress, _ ->
                onProgress(PullProgress(1, 2, "PokemonBlack", PullPhase.DOWNLOADING))
                seen += c.state.value.pullProgress
                onProgress(PullProgress(1, 2, "PokemonBlack", PullPhase.VERIFYING))
                seen += c.state.value.pullProgress
                onProgress(PullProgress(2, 2, "黄金太阳", PullPhase.WRITING))
                seen += c.state.value.pullProgress
                PullOutcome(downloaded = 2)
            },
        )
        c.start()
        c.selectSuggested()
        assertTrue(c.restore())

        assertEquals(
            listOf<PullProgress?>(
                PullProgress(1, 2, "PokemonBlack", PullPhase.DOWNLOADING),
                PullProgress(1, 2, "PokemonBlack", PullPhase.VERIFYING),
                PullProgress(2, 2, "黄金太阳", PullPhase.WRITING),
            ),
            seen,
        )
        assertNull(c.state.value.pullProgress, "结束后进度必须清空，由结果文案接管")
        assertFalse(c.state.value.pulling)
        assertNotNull(c.state.value.outcome)
    }

    /** v0.3.48：恢复中途抛错时进度清空、原因照旧落到 message；操作结束后迟到回调不能再写回进度。 */
    @Test
    fun `恢复失败清空进度 迟到回调不写回`() = runTest {
        val p = plan(item("psp:A", name = "游戏"))
        var late: (suspend (PullProgress) -> Unit)? = null
        val c = RestoreController(
            planner = { Result.success(p) },
            puller = { _, _, onProgress, _ ->
                onProgress(PullProgress(1, 1, "游戏", PullPhase.DOWNLOADING))
                late = onProgress
                throw IllegalStateException("网络断了")
            },
        )
        c.start()
        c.toggle(item("psp:A").key)

        assertFalse(c.restore())
        assertNull(c.state.value.pullProgress)
        assertTrue(c.state.value.message!!.contains("网络断了"))

        late!!.invoke(PullProgress(1, 1, "游戏", PullPhase.WRITING))
        assertNull(c.state.value.pullProgress, "操作结束后迟到的进度不能写回来")
    }

    /** v0.3.49：请求停止 → 当前份收尾（stopping=true）→ 停止文案 + 保留原选择集、不重扫。 */
    @Test
    fun `请求停止后显示停止态 保留选择集并给停止文案`() = runTest {
        val p = plan(item("psp:A", name = "游戏A"), item("psp:B", name = "游戏B"))
        var plannerCalls = 0
        lateinit var c: RestoreController
        c = RestoreController(
            planner = { plannerCalls++; Result.success(p) },
            puller = { _, _, onProgress, cancel ->
                onProgress(PullProgress(1, 2, "游戏A", PullPhase.WRITING))
                assertTrue(c.state.value.pulling)
                assertFalse(c.state.value.stopping)
                c.requestCancel()
                c.requestCancel() // 重复请求应被忽略
                assertTrue(cancel!!.isRequested)
                assertTrue(c.state.value.stopping)
                // 收尾期间进度还在，供进度块显示「正在停止…（已完成 0/2）」
                assertEquals(PullProgress(1, 2, "游戏A", PullPhase.WRITING), c.state.value.pullProgress)
                PullOutcome(downloaded = 1, cancelled = true, total = 2)
            },
        )
        c.start()
        c.toggle(item("psp:A").key)
        c.toggle(item("psp:B").key)
        val selected = c.state.value.selected

        assertFalse(c.restore())
        assertFalse(c.state.value.pulling)
        assertFalse(c.state.value.stopping)
        assertNull(c.state.value.pullProgress)
        assertNull(c.state.value.outcome, "主动停止不是完成态，不给「完成」按钮")
        assertEquals("已停止：已恢复 1 个，剩余 1 个未恢复", c.state.value.message)
        assertEquals(selected, c.state.value.selected, "保留原勾选便于续恢复")
        assertEquals(1, plannerCalls, "停止后不重扫，否则会把选择集清掉")
    }
}
