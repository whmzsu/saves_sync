package dev.savesync.mobile.ui

import dev.savesync.mobile.domain.RootBinding
import dev.savesync.mobile.domain.RootCapability
import dev.savesync.mobile.domain.RootSource
import dev.savesync.mobile.sync.CustomProbeResult
import dev.savesync.mobile.sync.CustomRootType
import dev.savesync.mobile.sync.EmulatorScan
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
    ): RootCandidate {
        val b = RootBinding(
            emulatorId = "ppsspp",
            rootKey = "memstick",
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
            confirmer = { 0 },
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
            confirmer = { confirmed = it; it.size },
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
            confirmer = { calls++; it.size },
        )
        c.start()
        assertEquals(0, c.state.value.autoConfirmed)
        assertEquals(0, calls, "多命中必须等用户确认")
    }

    @Test
    fun `取消与重新选中`() = runBlocking<Unit> {
        val a = candidate("/a")
        val c = ScanController(scanner = { scanOf(a) }, confirmer = { 0 })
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
        val c = ScanController(scanner = { scanOf(bad) }, confirmer = { 0 })
        c.start()
        c.toggle(bad.binding)
        assertTrue(c.state.value.selected.isEmpty())
    }

    @Test
    fun `保存只提交选中的可用根`() = runBlocking<Unit> {
        val a = candidate("/a")
        val b = candidate("/b")
        var submitted: List<RootBinding> = emptyList()
        val c = ScanController(
            scanner = { scanOf(a, b) },
            confirmer = { submitted = it; it.size },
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
        val b = candidate("/b")
        var calls = 0
        val c = ScanController(scanner = { scanOf(a, b) }, confirmer = { calls++; it.size })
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
            confirmer = { 0 },
        )
        c.start()
        val s = c.state.value
        assertFalse(s.loading)
        assertEquals("没有权限", s.error)
    }

    // ── 手动指定目录（v1.24）───────────────────────────────────────────────────

    private val types = listOf(
        CustomRootType("ppsspp", "PPSSPP", "memstick", "/storage/emulated/0/PSP"),
        CustomRootType("retroarch", "RetroArch", "saves", "/storage/emulated/0/RetroArch/saves"),
    )

    @Test
    fun `没跑探针就不能确认`() = runBlocking<Unit> {
        var written = -1
        val c = ScanController(
            scanner = { ScanReport(emptyList(), 0) },
            confirmer = { written = it.size; it.size },
            customTypes = { types },
            customProber = { _, _ -> error("不该被调用：用户还没点检查") },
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
            confirmer = { written += it; it.size },
            customTypes = { types },
            customProber = { _, _ -> CustomProbeResult.Probed(probed, types.first()) },
        )
        c.start()
        c.openCustom()
        assertEquals("/storage/emulated/0/PSP", c.state.value.custom.path, "预填示例路径，省得用户从零开始打")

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
            confirmer = { it.size },
            customTypes = { types },
            customProber = { _, _ -> CustomProbeResult.Probed(candidate("/a"), types.first()) },
        )
        c.start()
        c.openCustom()
        c.checkCustom()
        assertNotNull(c.state.value.custom.checked)

        c.selectCustomType("retroarch")

        assertEquals(null, c.state.value.custom.checked, "换了类型，旧结论不再适用——不能让它继续亮绿灯")
        assertEquals("/storage/emulated/0/RetroArch/saves", c.state.value.custom.path, "没改过路径就跟着换示例")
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
            confirmer = { 0 },
            customTypes = { types },
        )
        c.openCustom("ppsspp", "/storage/emulated/0/Documents/PSP")
        c.start()

        assertTrue(c.state.value.custom.open, "扫描结果不该把用户正看着的弹窗抹掉")
        assertEquals("/storage/emulated/0/Documents/PSP", c.state.value.custom.path, "预填的路径也要留着")
        assertEquals("ppsspp", c.state.value.custom.typeId)
    }

    @Test
    fun `路径被拒绝时说明原因且不能确认`() = runBlocking<Unit> {        val c = ScanController(
            scanner = { ScanReport(emptyList(), 0) },
            confirmer = { it.size },
            customTypes = { types },
            customProber = { _, _ -> CustomProbeResult.Refused("/storage/emulated/0/MyPSP 不存在") },
        )
        c.start()
        c.openCustom()
        c.setCustomPath("/storage/emulated/0/MyPSP")
        c.checkCustom()

        assertEquals("/storage/emulated/0/MyPSP 不存在", c.state.value.custom.refused)
        assertFalse(c.state.value.custom.canConfirm)
        assertFalse(c.confirmCustom())
    }

    // ── 系统目录选择器（v1.27）───────────────────────────────────────────────────

    @Test
    fun `选中目录填入路径且清掉旧探针结论`() = runBlocking<Unit> {
        val c = ScanController(
            scanner = { ScanReport(emptyList(), 0) },
            confirmer = { it.size },
            customTypes = { types },
            customProber = { _, _ -> CustomProbeResult.Probed(candidate("/old"), types.first()) },
            pickDirectory = { "/storage/emulated/0/ppsspp/PSP" },
        )
        c.start()
        c.openCustom()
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
            confirmer = { it.size },
            customTypes = { types },
            pickDirectory = { null },
        )
        c.start()
        c.openCustom()
        c.setCustomPath("/storage/emulated/0/Documents/PSP")

        c.pickCustomPath()

        assertEquals("/storage/emulated/0/Documents/PSP", c.state.value.custom.path, "不能把用户已填的路清掉")
        assertNotNull(c.state.value.custom.pickerNote)
        assertTrue(c.state.value.custom.pickerNote!!.contains("手动输入"))
    }
}
