package dev.savesync.mobile.ui

import dev.savesync.mobile.domain.RootBinding
import dev.savesync.mobile.domain.RootCapability
import dev.savesync.mobile.domain.RootSource
import dev.savesync.mobile.sync.EmulatorScan
import dev.savesync.mobile.sync.RootCandidate
import dev.savesync.mobile.sync.RootEvidence
import dev.savesync.mobile.sync.ScanReport
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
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
}
