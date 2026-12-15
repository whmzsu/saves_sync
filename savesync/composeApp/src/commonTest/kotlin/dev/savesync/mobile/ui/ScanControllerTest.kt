package dev.savesync.mobile.ui

import dev.savesync.mobile.domain.RootBinding
import dev.savesync.mobile.domain.RootCapability
import dev.savesync.mobile.domain.RootSource
import dev.savesync.mobile.emulator.WholeDirAdapter
import dev.savesync.mobile.sync.ConfirmOutcome
import dev.savesync.mobile.sync.CustomProbeResult
import dev.savesync.mobile.sync.CustomRootType
import dev.savesync.mobile.sync.EmulatorScan
import dev.savesync.mobile.sync.RefusedBinding
import dev.savesync.mobile.sync.RootCandidate
import dev.savesync.mobile.sync.RootEvidence
import dev.savesync.mobile.sync.ScanReport
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 扫描确认页逻辑：默认选择、自动确认、只提交可用项三条。 */
class ScanControllerTest {

    private fun candidate(
        path: String,
        usable: Boolean = true,
        saveCount: Int = 1,
        alreadyActive: Boolean = false,
        source: RootSource = RootSource.DEFAULT,
        conflict: String? = null,
        rootKey: String = "memstick",
    ): RootCandidate {
        val b = RootBinding(
            emulatorId = "ppsspp",
            rootKey = rootKey,
            path = path,
            displayPath = path,
            source = source,
            capability = if (usable) RootCapability.READ_WRITE else RootCapability.READ_ONLY,
        )
        return RootCandidate(
            binding = b,
            evidence = RootEvidence(saveCount = saveCount),
            validationMessage = if (usable) null else "目录不可写",
            alreadyActive = alreadyActive,
            conflict = conflict,
        )
    }

    private fun scanOf(vararg roots: RootCandidate) = ScanReport(
        emulators = listOf(
            EmulatorScan("ppsspp", "PPSSPP", "org.ppsspp.ppsspp", "1.17", roots.toList())
        ),
        scannedAt = 0,
    )

    @Test
    fun `默认全选可用根 不可用根不选`() = runBlocking<Unit> {
        val c = ScanController(
            scanner = { scanOf(candidate("/a"), candidate("/b", usable = false)) },
            confirmer = { ConfirmOutcome() },
        )
        c.start()
        val s = c.state.value
        assertEquals(1, s.selectedCount)
        assertEquals(ScanController.keyOf(s.report!!.emulators.single().roots[0].binding), s.selected.single())
        assertEquals(2, s.report!!.emulators.single().roots.size, "候选中可用 1 个、不可用 1 个")
    }

    @Test
    fun `单命中自动确认并留痕`() = runBlocking<Unit> {
        var confirmed: List<RootBinding> = emptyList()
        val c = ScanController(
            scanner = { scanOf(candidate("/only")) },
            confirmer = { confirmed = it; ConfirmOutcome(it.size) },
        )
        c.start()
        val s = c.state.value
        assertEquals(1, s.autoConfirmed)
        assertEquals(1, confirmed.size)
        assertNotNull(s.message)
        assertTrue(s.message!!.contains("自动确认"))
    }

    @Test
    fun `多命中不自动确认`() = runBlocking<Unit> {
        var calls = 0
        val c = ScanController(
            scanner = { scanOf(candidate("/a"), candidate("/b")) },
            confirmer = { calls++; ConfirmOutcome(it.size) },
        )
        c.start()
        assertEquals(0, c.state.value.autoConfirmed)
        assertEquals(0, calls, "多命中必须等用户确认")
    }

    @Test
    fun `取消与重新选中`() = runBlocking<Unit> {
        val a = candidate("/a")
        val c = ScanController(scanner = { scanOf(a) }, confirmer = { ConfirmOutcome() })
        c.start()
        val key = ScanController.keyOf(a.binding)
        c.toggle(a.binding)
        assertFalse(key in c.state.value.selected)
        c.toggle(a.binding)
        assertTrue(key in c.state.value.selected)
    }

    @Test
    fun `不可用根点选无效`() = runBlocking<Unit> {
        val bad = candidate("/bad", usable = false)
        val c = ScanController(scanner = { scanOf(bad) }, confirmer = { ConfirmOutcome() })
        c.start()
        c.toggle(bad.binding)
        assertTrue(c.state.value.selected.isEmpty())
    }

    @Test
    fun `保存只提交选中的可用根`() = runBlocking<Unit> {
        val a = candidate("/a")
        // 换一个 rootKey：同一 rootKey 的两条是"同一个位置的候选"，互斥（见 v1.60 的用例），
        // 这条测的是"多选后只提交勾上的"，得用两个真正并存的根
        val b = candidate("/b", rootKey = "alt")
        var submitted: List<RootBinding> = emptyList()
        val c = ScanController(
            scanner = { scanOf(a, b) },
            confirmer = { submitted = it; ConfirmOutcome(it.size) },
        )
        c.start()
        c.toggle(b.binding)
        assertTrue(c.save())
        assertEquals(listOf(a.binding.path), submitted.map { it.path })
        assertTrue(c.state.value.saved)
    }

    @Test
    fun `一个都没选时明确提示且不调用保存`() = runBlocking<Unit> {
        // 两个候选：避免走"单命中自动确认"，否则 confirmer 在 start() 就会被调一次
        val a = candidate("/a")
        val b = candidate("/b", rootKey = "alt")
        var calls = 0
        val c = ScanController(scanner = { scanOf(a, b) }, confirmer = { calls++; ConfirmOutcome(it.size) })
        c.start()
        c.toggle(a.binding)
        c.toggle(b.binding)
        assertFalse(c.save())
        assertEquals(0, calls)
        assertTrue(c.state.value.message!!.contains("至少选择一个"))
    }

    @Test
    fun `保存失败把原因写进 message`() = runBlocking<Unit> {
        val a = candidate("/a")
        val c = ScanController(
            scanner = { scanOf(a) },
            confirmer = { throw IllegalStateException("磁盘满了") },
        )
        c.start()
        assertFalse(c.save())
        assertEquals("磁盘满了", c.state.value.message)
        assertFalse(c.state.value.saved)
    }

    @Test
    fun `扫描异常落到 error 不留在 loading`() = runBlocking<Unit> {
        val c = ScanController(
            scanner = { throw IllegalStateException("没有权限") },
            confirmer = { ConfirmOutcome() },
        )
        c.start()
        val s = c.state.value
        assertFalse(s.loading)
        assertEquals("没有权限", s.error)
    }

    // ── 路径重叠（v1.37）────────────────────────────────────────────────────────

    /**
     * 与已确认目录重叠的根**连勾都不给勾**：它探针是通的，长相和"可以用的根"一模一样，
     * 一旦允许勾选、又在保存时被拒，用户只会看到"我勾了它，怎么没生效"。
     */
    @Test
    fun `路径重叠的根默认不选且点不动`() = runBlocking<Unit> {
        val ok = candidate("/a")
        val bad = candidate("/a/sub", conflict = "这个目录在「PPSSPP」的存档目录里面（/a）")
        val c = ScanController(
            scanner = { scanOf(ok, bad) },
            confirmer = { ConfirmOutcome(it.size) },
        )
        c.start()

        assertEquals(1, c.state.value.selectedCount, "只有不重叠的那个进默认选中")
        c.toggle(bad.binding)
        assertEquals(1, c.state.value.selectedCount, "重叠的根点了也不能选中")
    }

    /** 有被拒条目时不能说"已启用 N 个"就完事——少的那条去哪了必须当面说。 */
    @Test
    fun `保存被拒时把服务端给的原因展示出来`() = runBlocking<Unit> {
        val a = candidate("/a")
        val reason = "这个目录已经是「小霸王」的存档目录（/a）。同一个目录挂两次…"
        val c = ScanController(
            scanner = { scanOf(a) },
            confirmer = { ConfirmOutcome(saved = 0, refused = listOf(RefusedBinding(it.first(), reason))) },
        )
        c.start()

        assertFalse(c.save())
        assertEquals(reason, c.state.value.message)
        assertFalse(c.state.value.saved)
    }

    // ── 手动指定目录（v1.24）───────────────────────────────────────────────────

    private val types = listOf(
        CustomRootType("ppsspp", "PPSSPP", "memstick", "/storage/emulated/0/PSP"),
        CustomRootType("retroarch", "RetroArch", "saves", "/storage/emulated/0/RetroArch/saves"),
        // v1.35：添加自定义走"整目录"，它排在列表最后；openCustom 会优先选它
        CustomRootType("custom", "整个目录", "dir", "/storage/emulated/0/…"),
    )

    @Test
    fun `没跑探针就不能确认`() = runBlocking<Unit> {
        var written = -1
        val c = ScanController(
            scanner = { ScanReport(emptyList(), 0) },
            confirmer = { written = it.size; ConfirmOutcome(it.size) },
            customTypes = { types },
            customProber = { _, _, _, _ -> error("不该被调用：用户还没点检查") },
        )
        c.start()
        c.openCustom()

        assertFalse(c.confirmCustom(), "手输路径不经检查直接落库，等于把猜测当事实")
        assertEquals(-1, written, "confirmer 一次都不该被调用")
    }

    @Test
    fun `检查通过后确认写一条`() = runBlocking<Unit> {
        val probed = candidate("/storage/emulated/0/MyPSP")
        val written = mutableListOf<RootBinding>()
        val c = ScanController(
            scanner = { ScanReport(emptyList(), 0) },
            confirmer = { written += it; ConfirmOutcome(it.size) },
            customTypes = { types },
            customProber = { _, _, _, _ -> CustomProbeResult.Probed(probed, types.first()) },
        )
        c.start()
        c.openCustom()
        c.setCustomName("测试目录")
        // v1.35：自定义目录不再预填示例路径——猜一个路径出来，用户很容易直接点检查，
        // 结果是在一个不存在的目录上跑探针
        assertEquals("", c.state.value.custom.path, "路径必须由用户自己指定或从文件管理器选")
        c.setCustomPath("/storage/emulated/0/MyPSP")

        c.checkCustom()
        assertNotNull(c.state.value.custom.checked)

        assertTrue(c.confirmCustom())
        assertEquals(1, written.size)
        assertTrue(c.state.value.saved, "写完要跳回主页，saved 是那个信号")
    }

    @Test
    fun `换类型清掉上一次的探针结论`() = runBlocking<Unit> {
        val c = ScanController(
            scanner = { ScanReport(emptyList(), 0) },
            confirmer = { ConfirmOutcome(it.size) },
            customTypes = { types },
            customProber = { _, _, _, _ -> CustomProbeResult.Probed(candidate("/a"), types.first()) },
        )
        c.start()
        c.openCustom()
        c.setCustomName("测试目录")
        c.setCustomPath("/storage/emulated/0/MyPSP")
        c.checkCustom()
        assertNotNull(c.state.value.custom.checked)

        c.selectCustomType("retroarch")

        assertEquals(null, c.state.value.custom.checked, "换了类型，旧结论不再适用——不能让它继续亮绿灯")
        // 路径是用户自己填的（不是上一个类型的示例），换类型不能把它冲掉
        assertEquals("/storage/emulated/0/MyPSP", c.state.value.custom.path, "用户填过的路径不跟着换类型走")
        assertFalse(c.state.value.custom.canConfirm)
    }

    /**
     * 真机抓到的：从主页行内「改」进来时，弹窗和扫描同时开始，扫描结果一回来
     * `start()` 就把整个状态换掉，弹窗被抹掉——用户看到的是"点了没反应"。
     */
    @Test
    fun `扫描回来不会关掉已打开的弹窗`() = runBlocking<Unit> {
        val c = ScanController(
            scanner = { scanOf(candidate("/a")) },
            confirmer = { ConfirmOutcome() },
            customTypes = { types },
        )
        c.openCustom("ppsspp", "/storage/emulated/0/Documents/PSP")
        c.start()

        assertTrue(c.state.value.custom.open, "扫描结果不该把用户正看着的弹窗抹掉")
        assertEquals("/storage/emulated/0/Documents/PSP", c.state.value.custom.path, "预填的路径也要留着")
        // v1.35：添加自定义不再让用户选类型，固定走"整目录"；prefillAdapterId 已不参与选择
        assertEquals("custom", c.state.value.custom.typeId)
    }

    @Test
    fun `路径被拒绝时说明原因且不能确认`() = runBlocking<Unit> {        val c = ScanController(
            scanner = { ScanReport(emptyList(), 0) },
            confirmer = { ConfirmOutcome(it.size) },
            customTypes = { types },
            customProber = { _, _, _, _ -> CustomProbeResult.Refused("/storage/emulated/0/MyPSP 不存在") },
        )
        c.start()
        c.openCustom()
        c.setCustomName("测试目录")
        c.setCustomPath("/storage/emulated/0/MyPSP")
        c.checkCustom()

        assertEquals("/storage/emulated/0/MyPSP 不存在", c.state.value.custom.refused)
        assertFalse(c.state.value.custom.canConfirm)
        assertFalse(c.confirmCustom())
    }

    @Test
    fun `自定义目录没起名字不许检查`() = runBlocking<Unit> {
        var probed = 0
        val c = ScanController(
            scanner = { ScanReport(emptyList(), 0) },
            confirmer = { ConfirmOutcome(it.size) },
            customTypes = { types },
            customProber = { _, _, _, _ -> probed++; CustomProbeResult.Probed(candidate("/x"), types.last()) },
        )
        c.start()
        c.openCustom()
        c.setCustomPath("/storage/emulated/0/GBA")

        assertFalse(c.state.value.custom.canCheck, "没名字就没法跨设备对齐同一份存档")
        c.checkCustom()
        assertEquals(0, probed, "按钮该是灰的，检查只可能被代码绕过；这里确认它连一次都没跑")
    }

    @Test
    fun `名字就是身份 落库时用它当 emulatorId`() = runBlocking<Unit> {
        val written = mutableListOf<RootBinding>()
        val c = ScanController(
            scanner = { ScanReport(emptyList(), 0) },
            confirmer = { written += it; ConfirmOutcome(it.size) },
            customTypes = { types },
            customProber = { _, _, name, _ ->
                // 探针按名字派生身份（与 ScanService 一致），这里模拟同样的结果
                CustomProbeResult.Probed(
                    candidate("/storage/emulated/0/GBA").let {
                        it.copy(binding = it.binding.copy(emulatorId = "custom:$name", customLabel = name))
                    },
                    types.last(),
                )
            },
        )
        c.start()
        c.openCustom()
        c.setCustomName("小霸王")
        c.setCustomPath("/storage/emulated/0/GBA")
        c.checkCustom()
        assertTrue(c.confirmCustom())

        assertEquals("custom:小霸王", written.single().emulatorId, "换机后靠这个名字对上云端，路径不参与")
        assertEquals("小霸王", written.single().customLabel)
    }

    // ── 重名（v1.36）────────────────────────────────────────────────────────────

    /**
     * 用户明确的规则：**不允许同名，且要当场说**。
     *
     * 这条如果不拦，落库时旧的那条会被 `activate()` 静默取代——界面上一张卡片消失，
     * 用户根本不知道发生了什么。所以既要在输入框里立刻提示，也要让「检查」变成灰的。
     */
    @Test
    fun `名字已被用过时直接提示 检查与确认都不可用`() = runBlocking<Unit> {
        var probed = 0
        val c = ScanController(
            scanner = { ScanReport(emptyList(), 0) },
            confirmer = { ConfirmOutcome(it.size) },
            customTypes = { types },
            customProber = { _, _, _, _ -> probed++; CustomProbeResult.Probed(candidate("/x"), types.last()) },
            customNames = { listOf("小霸王", "GBA") },
        )
        c.start()
        c.openCustom()
        c.setCustomName("小霸王 ")
        c.setCustomPath("/storage/emulated/0/GBA")

        assertTrue(c.state.value.custom.nameTaken, "首尾空白不算新名字")
        assertFalse(c.state.value.custom.canCheck, "「检查」要是灰的，别让用户白跑一次探针")

        c.checkCustom()
        assertEquals(0, probed, "按钮灰了还要保证代码路径也不许跑")
        assertFalse(c.state.value.custom.canConfirm)
        assertFalse(c.confirmCustom(), "重名绝不允许落库")
    }

    @Test
    fun `改名字后不再报重名并恢复可检查`() = runBlocking<Unit> {
        val c = ScanController(
            scanner = { ScanReport(emptyList(), 0) },
            confirmer = { ConfirmOutcome(it.size) },
            customTypes = { types },
            customNames = { listOf("小霸王") },
        )
        c.start()
        c.openCustom()
        c.setCustomPath("/storage/emulated/0/GBA")
        c.setCustomName("小霸王")
        assertTrue(c.state.value.custom.nameTaken)
        assertFalse(c.state.value.custom.canCheck)

        c.setCustomName("超任")

        assertFalse(c.state.value.custom.nameTaken)
        assertTrue(c.state.value.custom.canCheck)
    }

    /** 改目录场景：表单里预填的就是自己那条，不能被判成重名（否则一进页面就红）。 */
    @Test
    fun `修改已存在的自定义目录时不算重名`() = runBlocking<Unit> {
        val c = ScanController(
            scanner = { ScanReport(emptyList(), 0) },
            confirmer = { ConfirmOutcome(it.size) },
            customTypes = { types },
            customNames = { listOf("小霸王", "GBA") },
        )
        c.openEditRoot("custom:小霸王", "/storage/emulated/0/GBA", "小霸王")

        assertFalse(c.state.value.custom.nameTaken, "自己当然用过这个名字")
        assertTrue(c.state.value.custom.canCheck, "名字只读、路径可改，应当允许重新检查")
        assertEquals(listOf("GBA"), c.state.value.custom.takenNames, "别人占用的名字仍要留着")
    }

    /** 改名字 = 换身份：旧探针结论带着旧 emulatorId，必须清掉，否则会落下名实不符的绑定。 */
    @Test
    fun `改名会清掉旧探针结论`() = runBlocking<Unit> {
        val c = ScanController(
            scanner = { ScanReport(emptyList(), 0) },
            confirmer = { ConfirmOutcome(it.size) },
            customTypes = { types },
            customProber = { _, _, name, _ ->
                CustomProbeResult.Probed(
                    candidate("/storage/emulated/0/GBA").let {
                        it.copy(binding = it.binding.copy(emulatorId = "custom:$name", customLabel = name))
                    },
                    types.last(),
                )
            },
        )
        c.start()
        c.openCustom()
        c.setCustomName("小霸王")
        c.setCustomPath("/storage/emulated/0/GBA")
        c.checkCustom()
        assertNotNull(c.state.value.custom.checked, "先确认探针真跑过了")

        c.setCustomName("超任")

        assertNull(c.state.value.custom.checked, "名字是身份，改名等于换一份存档")
        assertFalse(c.state.value.custom.canConfirm)
    }

    // ── 系统目录选择器（v1.27）───────────────────────────────────────────────────

    @Test
    fun `选中目录填入路径且清掉旧探针结论`() = runBlocking<Unit> {
        val c = ScanController(
            scanner = { ScanReport(emptyList(), 0) },
            confirmer = { ConfirmOutcome(it.size) },
            customTypes = { types },
            customProber = { _, _, _, _ -> CustomProbeResult.Probed(candidate("/old"), types.first()) },
            pickDirectory = { "/storage/emulated/0/ppsspp/PSP" },
        )
        c.start()
        c.openCustom()
        c.setCustomName("测试目录")
        c.setCustomPath("/old")
        c.checkCustom()
        assertNotNull(c.state.value.custom.checked, "先跑过探针，确认下面的测试真的清掉了它")

        c.pickCustomPath()

        assertEquals("/storage/emulated/0/ppsspp/PSP", c.state.value.custom.path)
        assertEquals(null, c.state.value.custom.checked, "换了路径，旧探针结论不能继续亮绿灯")
        assertNull(c.state.value.custom.pickerNote)
        assertFalse(c.state.value.custom.canConfirm, "选中后仍要手动点检查，不自动落库")
    }

    @Test
    fun `选择器取消或不支持时保留手填路径并给说明`() = runBlocking<Unit> {
        val c = ScanController(
            scanner = { ScanReport(emptyList(), 0) },
            confirmer = { ConfirmOutcome(it.size) },
            customTypes = { types },
            pickDirectory = { null },
        )
        c.start()
        c.openCustom()
        c.setCustomName("测试目录")
        c.setCustomPath("/storage/emulated/0/Documents/PSP")

        c.pickCustomPath()

        assertEquals("/storage/emulated/0/Documents/PSP", c.state.value.custom.path, "不能把用户已填的路清掉")
        assertNotNull(c.state.value.custom.pickerNote)
        assertTrue(c.state.value.custom.pickerNote!!.contains("手动输入"))
    }

    /**
     * 同一 `(emulatorId, rootKey)` 的多个候选是"同一个位置的几种可能"，不是"两个都要同步"。
     *
     * 从前默认全勾：界面上两个都打勾，落库时后者把前者标 SUPERSEDED，用户以为两个都在同步，
     * 实际只剩一个——而且往往留下的是空目录那个（v1.60 真机上 PPSSPP 就这样显示成 0 个存档）。
     */
    @Test
    fun `同一 rootKey 的候选默认只选一条 且优先有存档的`() = runBlocking<Unit> {
        val c = ScanController(
            scanner = { scanOf(candidate("/storage/emulated/0/ppsspp/PSP", saveCount = 14), candidate("/storage/emulated/0/PSP", saveCount = 0)) },
            confirmer = { ConfirmOutcome() },
        )
        c.start()
        val s = c.state.value
        assertEquals(1, s.selectedCount, "两条是同一个逻辑位置，只能留一条")
        assertTrue(s.selected.single().endsWith("/ppsspp/PSP"), "默认要选有 14 个存档的那个，不是空目录")
    }

    @Test
    fun `同组勾另一条会自动取消原条`() = runBlocking<Unit> {
        val roots = listOf(
            candidate("/storage/emulated/0/ppsspp/PSP", saveCount = 14, alreadyActive = true),
            candidate("/storage/emulated/0/PSP", saveCount = 0),
        )
        val c = ScanController(scanner = { scanOf(*roots.toTypedArray()) }, confirmer = { ConfirmOutcome() })
        c.start()
        assertEquals(1, c.state.value.selectedCount)

        c.toggle(roots[1].binding)

        val s = c.state.value
        assertEquals(1, s.selectedCount, "勾新的会把同组旧的取消，不能两条都在")
        assertEquals(ScanController.keyOf(roots[1].binding), s.selected.single())
    }

    @Test
    fun `同组已启用但空目录 另一条有存档时选有存档的`() = runBlocking<Unit> {
        // 上一次错误确认可能把空目录写成了 ACTIVE：默认选择不能被它绑住，
        // 否则用户每次扫描都看到勾着空目录、主页 0 个存档、真正的档在上一行
        val emptyActive = candidate("/storage/emulated/0/PSP", saveCount = 0, alreadyActive = true)
        val withSaves = candidate("/storage/emulated/0/ppsspp/PSP", saveCount = 14)
        val c = ScanController(
            scanner = { scanOf(emptyActive, withSaves) },
            confirmer = { ConfirmOutcome() },
        )
        c.start()
        assertEquals(1, c.state.value.selectedCount)
        assertTrue(c.state.value.selected.single().endsWith("/ppsspp/PSP"))
    }

    @Test
    fun `同组都空时保留已启用的那条`() = runBlocking<Unit> {
        val active = candidate("/storage/emulated/0/PSP", saveCount = 0, alreadyActive = true)
        val other = candidate("/storage/emulated/0/ppsspp/PSP", saveCount = 0)
        val c = ScanController(scanner = { scanOf(other, active) }, confirmer = { ConfirmOutcome() })
        c.start()
        assertEquals(ScanController.keyOf(active.binding), c.state.value.selected.single())
    }

    @Test
    fun `不同 rootKey 的候选可以并存`() = runBlocking<Unit> {
        // RetroArch 的 saves/ 与 states/ 是两个真正的根，不该被互斥掉
        val saves = candidate("/storage/emulated/0/RetroArch/saves")
        val states = RootCandidate(
            binding = saves.binding.copy(rootKey = "states", path = "/storage/emulated/0/RetroArch/states"),
            evidence = RootEvidence(saveCount = 2),
        )
        val c = ScanController(
            scanner = { scanOf(saves, states) },
            confirmer = { ConfirmOutcome() },
        )
        c.start()
        assertEquals(2, c.state.value.selectedCount)
    }

    @Test
    fun `只为添加目录进来时不扫描 也不假装扫过`() = runBlocking<Unit> {
        var scans = 0
        val c = ScanController(
            scanner = { scans++; scanOf(candidate("/a")) },
            confirmer = { ConfirmOutcome() },
        )
        c.skipInitialScan()
        val s = c.state.value
        assertEquals(0, scans, "「添加自定义」不该在背后跑一遍扫描")
        assertFalse(s.loading, "不扫就别一直转圈")
        assertFalse(s.scanned, "没扫过就是没扫过——界面不能据此说\"没有找到模拟器\"")
        assertNull(s.report)
        // 用户随后点「重新扫描」照常走
        c.start()
        assertTrue(c.state.value.scanned)
        assertEquals(1, scans)
    }

    @Test
    fun `不扫描也不会抹掉已经打开的弹窗`() = runBlocking<Unit> {
        // 两个 effect 的先后顺序不定：skipInitialScan 只放下 loading，不许整块重建状态
        val c = ScanController(
            scanner = { scanOf() },
            confirmer = { ConfirmOutcome() },
            customTypes = { types },
        )
        c.openCustom()
        c.skipInitialScan()
        assertTrue(c.state.value.custom.open)
    }

    @Test
    fun `扫描页手动指定 锁成这个模拟器自己的类型`() = runBlocking<Unit> {
        val c = ScanController(
            scanner = { scanOf() },
            confirmer = { ConfirmOutcome() },
            customTypes = { types },
        )
        c.openSpecifyRoot("ppsspp")
        val cu = c.state.value.custom
        assertTrue(cu.open)
        assertTrue(cu.lockType, "对象已经确定，不该再让用户选类型")
        assertEquals("ppsspp", cu.typeId, "不能落到\"整个目录\"——那会把识别规则换成整包文件")
        assertEquals("", cu.path, "这个根还不存在，没有可预填的路径")
        assertFalse(cu.allowRename)
        assertNull(cu.refused)
    }

    // ── 从应用列表选名称（v1.66）──────────────────────────────────────────────

    @Test
    fun `应用列表按名字排序 并且能过滤`() = runBlocking<Unit> {
        val c = ScanController(
            scanner = { scanOf() },
            confirmer = { ConfirmOutcome() },
            customTypes = { types },
            installedApps = {
                listOf(
                    InstalledApp("小鸡模拟器", "com.xiaoji.emulator"),
                    InstalledApp("PPSSPP", "org.ppsspp.ppsspp"),
                    InstalledApp("AetherSX2", "xyz.aethersx2.android"),
                )
            },
        )
        c.openCustom()
        assertTrue(c.state.value.custom.appPickerAvailable)
        c.openAppPicker()
        val p = c.state.value.custom.appPicker
        assertFalse(p.loading)
        assertEquals(listOf("AetherSX2", "PPSSPP", "小鸡模拟器"), p.items.map { it.label })

        // 中文名、包名各命中一次；大小写不敏感
        c.setAppQuery("ppsspp")
        assertEquals(listOf("PPSSPP"), c.state.value.custom.appPicker.filtered.map { it.label })
        c.setAppQuery("xiaoji")
        assertEquals(listOf("小鸡模拟器"), c.state.value.custom.appPicker.filtered.map { it.label })
        c.setAppQuery("不存在的应用")
        assertTrue(c.state.value.custom.appPicker.filtered.isEmpty())
    }

    @Test
    fun `选中应用只填名字 并作废旧探针结论`() = runBlocking<Unit> {
        val c = ScanController(
            scanner = { scanOf() },
            confirmer = { ConfirmOutcome() },
            customTypes = { types },
            installedApps = { listOf(InstalledApp("小鸡模拟器", "com.xiaoji.emulator")) },
        )
        c.openCustom()
        c.setCustomName("旧名字")
        c.openAppPicker()
        c.pickApp(InstalledApp("小鸡模拟器", "com.xiaoji.emulator"))
        val cu = c.state.value.custom
        assertEquals("小鸡模拟器", cu.name)
        assertFalse(cu.appPicker.open, "选完就该关掉列表")
        // 名字就是身份：改名后旧的探针结论不能继续亮绿灯（与手输改名同一条规矩）
        assertNull(cu.checked)
        // 只填名字，不猜目录
        assertEquals("", cu.path)
    }

    @Test
    fun `读不到应用列表时说原因 而不是说没有应用`() = runBlocking<Unit> {
        val c = ScanController(
            scanner = { scanOf() },
            confirmer = { ConfirmOutcome() },
            customTypes = { types },
            installedApps = { error("PackageManager 忙") },
        )
        c.openCustom()
        c.openAppPicker()
        val p = c.state.value.custom.appPicker
        assertFalse(p.loading)
        assertTrue(p.items.isEmpty())
        assertEquals("PackageManager 忙", p.error)
    }

    @Test
    fun `没给应用列表端口就不显示按钮`() = runBlocking<Unit> {
        val c = ScanController(
            scanner = { scanOf() },
            confirmer = { ConfirmOutcome() },
            customTypes = { types },
        )
        c.openCustom()
        assertFalse(c.state.value.custom.appPickerAvailable)
        c.openAppPicker()
        assertFalse(c.state.value.custom.appPicker.open, "没有端口时点开也不该弹出一个空框")
    }

    @Test
    fun `改目录场景不提供选名字`() = runBlocking<Unit> {
        // 名字是身份，改目录时不能改名——按钮给了也没用
        val c = ScanController(
            scanner = { scanOf() },
            confirmer = { ConfirmOutcome() },
            customTypes = { types },
            installedApps = { listOf(InstalledApp("GBA", "com.gba")) },
        )
        c.openEditRoot(WholeDirAdapter.EMULATOR_PREFIX + "GBA", "/storage/emulated/0/GBA", "GBA")
        assertFalse(c.state.value.custom.appPickerAvailable)
    }

    // ── v0.54 / 0.3.32：底部汇总行 + 页级全不选 / 全选可用 ──────────────────────

    private fun multiEmulatorScan() = ScanReport(
        emulators = listOf(
            EmulatorScan(
                adapterId = "ppsspp",
                displayName = "PPSSPP",
                packageName = "org.ppsspp.ppsspp",
                versionName = "1.17",
                roots = listOf(candidate("/storage/emulated/0/PSP", saveCount = 3)),
            ),
            EmulatorScan(
                adapterId = "retroarch",
                displayName = "RetroArch",
                packageName = "com.retroarch",
                versionName = "1.20",
                roots = listOf(
                    candidate("/storage/emulated/0/RetroArch/saves", saveCount = 2, rootKey = "saves")
                        .let { it.copy(binding = it.binding.copy(emulatorId = "retroarch")) },
                    candidate("/storage/emulated/0/RetroArch/states", saveCount = 1, rootKey = "states")
                        .let { it.copy(binding = it.binding.copy(emulatorId = "retroarch")) },
                ),
            ),
        ),
        scannedAt = 0,
    )

    @Test
    fun `底部汇总按模拟器聚合 名字与存档数对得上`() = runBlocking<Unit> {
        val c = ScanController(scanner = { multiEmulatorScan() }, confirmer = { ConfirmOutcome() })
        c.start()

        val s = c.state.value
        assertEquals(3, s.selectedCount)
        assertEquals(3, s.groupCount, "PPSSPP 1 组 + RetroArch 2 组（saves / states 是不同 rootKey）")
        assertEquals(
            listOf(
                EnabledEmulator("PPSSPP", 1, 3),
                EnabledEmulator("RetroArch", 2, 3),
            ),
            s.enabledEmulators,
            "按显示名排序；同一家的两个根合并成一个片段、存档数相加",
        )
        assertEquals(
            "将启用 3 个目录：PPSSPP（3 个存档）、RetroArch（2 个目录 · 3 个存档）",
            EnabledEmulator.line(s.enabledEmulators, s.selectedCount),
        )
    }

    @Test
    fun `页级全不选清空 全选可用按组代表恢复`() = runBlocking<Unit> {
        val roots = listOf(
            candidate("/storage/emulated/0/ppsspp/PSP", saveCount = 14),
            candidate("/storage/emulated/0/PSP", saveCount = 0),
        )
        val report = ScanReport(
            emulators = listOf(
                EmulatorScan("ppsspp", "PPSSPP", "org.ppsspp.ppsspp", "1.17", roots),
                EmulatorScan(
                    "dolphin", "Dolphin", "org.dolphinemu.dolphinemu", "5.0",
                    listOf(
                        candidate("/storage/emulated/0/Dolphin/GC", saveCount = 0, rootKey = "gc")
                            .let { it.copy(binding = it.binding.copy(emulatorId = "dolphin")) },
                    ),
                ),
            ),
            scannedAt = 0,
        )
        val c = ScanController(scanner = { report }, confirmer = { ConfirmOutcome() })
        c.start()
        assertEquals(2, c.state.value.groupCount)
        assertEquals(2, c.state.value.selectedCount)

        c.clearSelection()
        assertEquals(0, c.state.value.selectedCount)
        assertTrue(c.state.value.enabledEmulators.isEmpty())
        assertEquals(2, c.state.value.groupCount, "全不选后仍然能一键全选回来")

        c.selectAllRepresentatives()
        val s = c.state.value
        assertEquals(2, s.selectedCount, "每组只选一条代表，不是所有可用根")
        assertTrue(s.selected.any { it.endsWith("/ppsspp/PSP") }, "代表要有存档的那条，不是空目录")
        assertEquals(
            listOf(EnabledEmulator("Dolphin", 1, 0), EnabledEmulator("PPSSPP", 1, 14)),
            s.enabledEmulators,
        )
    }

    @Test
    fun `汇总片段文案四种形态`() {
        assertEquals("Vita3K（1 个存档）", EnabledEmulator("Vita3K", 1, 1).fragment())
        assertEquals("PPSSPP（暂无存档）", EnabledEmulator("PPSSPP", 1, 0).fragment())
        assertEquals("RetroArch（2 个目录 · 3 个存档）", EnabledEmulator("RetroArch", 2, 3).fragment())
        assertEquals("RetroArch（2 个目录 · 暂无存档）", EnabledEmulator("RetroArch", 2, 0).fragment())
    }
}
