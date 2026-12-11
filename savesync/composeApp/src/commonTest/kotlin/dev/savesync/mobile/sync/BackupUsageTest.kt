package dev.savesync.mobile.sync

import dev.savesync.mobile.testing.FakeClock
import dev.savesync.mobile.testing.MemoryFs
import dev.savesync.mobile.testing.binding
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 「备份占了多少」必须是量出来的（v1.40）。
 *
 * 设置页把这个数字摆在份数选项旁边，它就是用户判断"要不要调小"的唯一依据；
 * 估算、或者按份数乘平均大小，都会让人以为自己在省空间而实际没有。
 */
class BackupUsageTest {

    private fun fs(): MemoryFs = MemoryFs()
        .mkdir("/root/SAVEDATA/G1/sub")
        .write("/root/SAVEDATA/G1/sub/a.bin", ByteArray(100))
        .mkdir("/root/SAVEDATA/G1/sub2")
        .write("/root/SAVEDATA/G1/sub2/b.bin", ByteArray(50))
        // 两份 PPSSPP 目录型备份（各含 100+50 字节）
        .also {
            it.mkdir("/root/savesync-bak/SAVEDATA")
            it.mkdir("/root/savesync-bak/SAVEDATA/G1.bak-1000")
            it.write("/root/savesync-bak/SAVEDATA/G1.bak-1000/a.bin", ByteArray(100))
            it.write("/root/savesync-bak/SAVEDATA/G1.bak-1000/b.bin", ByteArray(50))
            it.mkdir("/root/savesync-bak/SAVEDATA/G1.bak-2000")
            it.write("/root/savesync-bak/SAVEDATA/G1.bak-2000/a.bin", ByteArray(100))
            // 单文件槽位一份
            it.mkdir("/root/savesync-bak/SAVEDATA/G2")
            it.write("/root/savesync-bak/SAVEDATA/G2/x.sav.bak-3000", ByteArray(10))
        }
        .mkdir("/sdcard/GBA")
        // 整目录自定义根：备份在应用私有目录
        .also {
            it.mkdir("/private/savesync-bak/custom_GBA")
            it.mkdir("/private/savesync-bak/custom_GBA/root.bak-4000")
            it.write("/private/savesync-bak/custom_GBA/root.bak-4000/save.dat", ByteArray(200))
        }

    private suspend fun measure(fs: MemoryFs, keep: Int = 3): BackupUsage {
        val bindings = dev.savesync.mobile.testing.MemoryBindingStore()
        bindings.activate(binding("ppsspp", path = "/root"))
        bindings.activate(binding("custom:GBA", rootKey = "dir", path = "/sdcard/GBA"))
        return BackupUsageService(bindings, fs, "/private", FakeClock(9_000)).measure(keep)
    }

    @Test
    fun `按根分行统计份数与字节`() = runTest {
        val usage = measure(fs(), keep = 3)

        assertEquals(2, usage.rows.size)
        assertEquals(4, usage.totalVersions)
        assertEquals(100 + 50 + 100 + 10 + 200L, usage.totalBytes)

        val psp = usage.rows.first { it.emulatorId == "ppsspp" }
        assertEquals("/root/savesync-bak", psp.path)
        assertEquals(3, psp.versions)
        assertEquals(260L, psp.bytes)
        assertEquals(BackupPlace.USER_STORAGE, psp.place)
        // 最新一份是 G2/x.sav.bak-3000，时间戳要能取出来给界面说"最近一次"用
        assertEquals(3_000L, psp.newestAt)

        val gba = usage.rows.first { it.emulatorId == "custom:GBA" }
        assertEquals("/private/savesync-bak/custom_GBA", gba.path)
        assertEquals(1, gba.versions)
        assertEquals(200L, gba.bytes)
        assertEquals(BackupPlace.APP_PRIVATE, gba.place)
        assertTrue(gba.displayName.isNotBlank(), "私有目录那行也必须有名字，不许空标题")
    }

    @Test
    fun `每份明细都带自己的体积 且最新的排前面`() = runTest {
        val psp = measure(fs()).rows.first { it.emulatorId == "ppsspp" }

        assertEquals(3, psp.files.size)
        assertEquals(listOf(3_000L, 2_000L, 1_000L), psp.files.map { it.stamp })
        // 目录型备份的体积要算整棵子树（100+50），不是 0
        assertEquals(listOf(10L, 100L, 150L), psp.files.map { it.bytes })
    }

    @Test
    fun `份数设置原样回传给界面`() = runTest {
        // 界面上 chip 显示的份数来自这里，不是自己另存一份状态
        assertEquals(5, measure(fs(), keep = 5).keep)
    }

    @Test
    fun `没有备份的根也在清单里 但明确说还没有`() = runTest {
        val empty = MemoryFs().mkdir("/root")
        val usage = measure(empty)
        val psp = usage.rows.first { it.emulatorId == "ppsspp" }
        assertEquals(0, psp.versions)
        assertEquals(0L, psp.bytes)
        assertTrue(!psp.exists, "目录不存在要如实标出来，界面才能说\"第一次覆盖时才出现\"")
        assertEquals(0, usage.totalVersions)
    }

    @Test
    fun `只有 bak 命名空间的条目算份数`() = runTest {
        // 用户自己往 savesync-bak 里塞的东西（或老版本残留）不算份数，但仍计入占用
        val fs = MemoryFs()
            .mkdir("/root/savesync-bak")
            .write("/root/savesync-bak/readme.txt", ByteArray(7))
        val usage = measure(fs)
        val psp = usage.rows.first { it.emulatorId == "ppsspp" }
        assertEquals(0, psp.versions)
        assertEquals(7L, psp.bytes)
    }

    @Test
    fun `版本号解析 只认 bak 加数字`() {
        assertEquals(1_700_000_000_000L, BackupUsageService.versionStamp("a.sav.bak-1700000000000"))
        assertEquals(1L, BackupUsageService.versionStamp("G1.bak-1"))
        assertNull(BackupUsageService.versionStamp("a.sav"))
        assertNull(BackupUsageService.versionStamp("a.sav.bak-"))
        assertNull(BackupUsageService.versionStamp("a.sav.bak-x"))
    }

    // ── v1.56：单遍走盘 + 逐根上报 ───────────────────────────────────────────────

    @Test
    fun `目录型版本的体积只走一遍 深度与多份都算对`() = runTest {
        // 三份整目录副本，每份 3 层、共 4 个文件：以前每份都要再走一遍 sizeOf，
        // 这个用例钉的是"数字对"——单遍之后必须一分不差
        val fs = MemoryFs()
            .mkdir("/root/savesync-bak")
        repeat(3) { i ->
            val v = "/root/savesync-bak/SAVEDATA/G1.bak-${1000 + i}"
            fs.mkdir(v).mkdir("$v/a/b")
            fs.write("$v/top.bin", ByteArray(10))
            fs.write("$v/a/mid.bin", ByteArray(20))
            fs.write("$v/a/b/deep.bin", ByteArray(30))
            fs.write("$v/a/b/deeper.bin", ByteArray(40))
        }
        val psp = measure(fs).rows.first { it.emulatorId == "ppsspp" }

        assertEquals(3, psp.versions)
        assertEquals(3 * (10 + 20 + 30 + 40).toLong(), psp.bytes)
        assertEquals(listOf(100L, 100L, 100L), psp.files.map { it.bytes })
    }

    @Test
    fun `每量完一个根就上报 中途结果标 measuring`() = runTest {
        val bindings = dev.savesync.mobile.testing.MemoryBindingStore()
        bindings.activate(binding("ppsspp", path = "/root"))
        bindings.activate(binding("custom:GBA", rootKey = "dir", path = "/sdcard/GBA"))
        val partials = mutableListOf<BackupUsage>()
        val final = BackupUsageService(bindings, fs(), "/private", FakeClock(9_000))
            .measure(3) { partials += it }

        assertEquals(2, partials.size, "两个根各报一次")
        assertTrue(partials.all { it.measuring }, "中途结果必须标 measuring——界面据此写'已量到'")
        assertTrue(
            partials.zipWithNext().all { (a, b) -> a.totalVersions < b.totalVersions },
            "份数只能随根累加，不能中途变小",
        )
        assertEquals(final.totalVersions, partials.last().totalVersions, "最后一次上报就是全量")
        assertTrue(partials.first().totalBytes < final.totalBytes, "第一根报出来的不是最终总数")
        assertEquals(false, final.measuring, "最终结果不能还挂着'统计中'")
    }
}
