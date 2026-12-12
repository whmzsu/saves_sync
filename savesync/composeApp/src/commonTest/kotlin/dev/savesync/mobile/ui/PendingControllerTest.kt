package dev.savesync.mobile.ui

import dev.savesync.mobile.domain.SlotKind
import dev.savesync.mobile.sync.PendingEntry
import dev.savesync.mobile.sync.PendingReport
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 待确认删除页的状态机（v1.67）。
 *
 * 三条口径：云端未知不给清理入口；清理只清"云端确认没有版本"的；清完必须重读事实表。
 */
class PendingControllerTest {

    private fun entry(
        name: String,
        cloud: Int,
        emulator: String = "melonds",
    ) = PendingEntry(
        emulatorId = emulator,
        emulatorName = "melonDS",
        rootPath = "/sdcard/Roms/NDS",
        gameId = emulator,
        slotPath = name,
        slotKind = SlotKind.FILE,
        lastSyncedAt = null,
        cloudVersions = cloud,
    )

    private fun controller(
        report: () -> PendingReport,
        onClear: (List<PendingEntry>) -> Unit = {},
    ) = PendingController(loader = { report() }, clearer = { onClear(it) })

    /** 只要读、不清的用例：尾随 lambda 必须落在 report 上（两个参数时会被绑定到 onClear）。 */
    private fun controller(report: () -> PendingReport) =
        PendingController(loader = { report() }, clearer = {})

    @Test
    fun `按云端有没有版本分成两组`() = runBlocking {
        val c = controller {
            PendingReport(
                entries = listOf(entry("A.sav", 0), entry("B.sav", 2)),
                cloudAvailable = true,
            )
        }
        c.start()

        val s = c.state.value
        assertFalse(s.loading)
        assertEquals(listOf("A.sav"), s.clearable.map { it.displayName })
        assertEquals(listOf("B.sav"), s.restorable.map { it.displayName })
        assertNull(s.message)
    }

    @Test
    fun `云盘没连时给出提示且没有可清理项`() = runBlocking {
        val c = controller {
            PendingReport(entries = listOf(entry("A.sav", -1)), cloudAvailable = false)
        }
        c.start()

        val s = c.state.value
        assertTrue(s.clearable.isEmpty(), "版本未知不许清")
        assertNotNull(s.message)
        assertTrue(s.message!!.contains("云端版本数未知"))
    }

    @Test
    fun `清理后重读列表并说明没有动文件`() = runBlocking {
        var current = PendingReport(entries = listOf(entry("A.sav", 0)), cloudAvailable = true)
        var cleared: List<PendingEntry> = emptyList()
        val c = controller(
            report = { current },
            onClear = { targets ->
                cleared = targets
                current = current.copy(entries = emptyList())
            },
        )
        c.start()
        c.clearAllClearable()

        assertEquals(listOf("A.sav"), cleared.map { it.displayName })
        val s = c.state.value
        assertTrue(s.entries.isEmpty(), "清完必须重读，否则列表还挂着已删的条目")
        assertFalse(s.clearing)
        assertTrue(s.message!!.contains("已清理 1 条记录"))
        assertTrue(s.message!!.contains("没有动"), "文案要说清没动文件，否则用户以为删了存档")
    }

    @Test
    fun `云端有版本的条目点清理会被忽略`() = runBlocking {
        var cleared: List<PendingEntry> = emptyList()
        val c = controller(
            report = { PendingReport(entries = listOf(entry("B.sav", 3))) },
            onClear = { cleared = it },
        )
        c.start()
        c.clear(c.state.value.entries.single())

        assertTrue(cleared.isEmpty(), "云端有版本只能恢复，不能清记录")
    }

    @Test
    fun `批量清理只清云端没有版本的`() = runBlocking {
        var cleared: List<PendingEntry> = emptyList()
        val c = controller(
            report = {
                PendingReport(entries = listOf(entry("A.sav", 0), entry("C.sav", 0), entry("B.sav", 1)))
            },
            onClear = { cleared = it },
        )
        c.start()
        c.clearAllClearable()

        assertEquals(listOf("A.sav", "C.sav"), cleared.map { it.displayName })
    }

    @Test
    fun `清理失败时保留列表并报原因`() = runBlocking {
        val c = PendingController(
            loader = { PendingReport(entries = listOf(entry("A.sav", 0))) },
            clearer = { throw IllegalStateException("数据库被锁") },
        )
        c.start()
        c.clearAllClearable()

        val s = c.state.value
        assertEquals(1, s.entries.size, "失败不能把列表清空——用户会以为已经处理完了")
        assertFalse(s.clearing)
        assertTrue(s.message!!.contains("数据库被锁"))
    }

    @Test
    fun `读取失败落到 error 位`() = runBlocking {
        val c = PendingController(
            loader = { throw IllegalStateException("读不到绑定") },
            clearer = {},
        )
        c.start()

        val s = c.state.value
        assertFalse(s.loading)
        assertEquals("读不到绑定", s.error)
        assertTrue(s.isEmpty)
    }

    @Test
    fun `只剩打不开的目录时不算空页`() = runBlocking {
        val c = controller {
            PendingReport(entries = emptyList(), missingRoots = listOf("/sdcard/Roms/NDS"))
        }
        c.start()

        assertFalse(c.state.value.isEmpty, "要显示目录横幅，不能只写'没有待确认的槽位'")
    }
}
