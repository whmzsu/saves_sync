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
            it.mkdir("/root/.savesync-bak/SAVEDATA")
            it.mkdir("/root/.savesync-bak/SAVEDATA/G1.bak-1000")
            it.write("/root/.savesync-bak/SAVEDATA/G1.bak-1000/a.bin", ByteArray(100))
            it.write("/root/.savesync-bak/SAVEDATA/G1.bak-1000/b.bin", ByteArray(50))
            it.mkdir("/root/.savesync-bak/SAVEDATA/G1.bak-2000")
            it.write("/root/.savesync-bak/SAVEDATA/G1.bak-2000/a.bin", ByteArray(100))
            // 单文件槽位一份
            it.mkdir("/root/.savesync-bak/SAVEDATA/G2")
            it.write("/root/.savesync-bak/SAVEDATA/G2/x.sav.bak-3000", ByteArray(10))
        }
        .mkdir("/sdcard/GBA")
        // 整目录自定义根：备份在应用私有目录
        .also {
            it.mkdir("/private/.savesync-bak/custom_GBA")
            it.mkdir("/private/.savesync-bak/custom_GBA/root.bak-4000")
            it.write("/private/.savesync-bak/custom_GBA/root.bak-4000/save.dat", ByteArray(200))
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
        assertEquals("/root/.savesync-bak", psp.path)
        assertEquals(3, psp.versions)
        assertEquals(260L, psp.bytes)
        assertEquals(BackupPlace.USER_STORAGE, psp.place)
        // 最新一份是 G2/x.sav.bak-3000，时间戳要能取出来给界面说"最近一次"用
        assertEquals(3_000L, psp.newestAt)

        val gba = usage.rows.first { it.emulatorId == "custom:GBA" }
        assertEquals("/private/.savesync-bak/custom_GBA", gba.path)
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
        // 用户自己往 .savesync-bak 里塞的东西（或老版本残留）不算份数，但仍计入占用
        val fs = MemoryFs()
            .mkdir("/root/.savesync-bak")
            .write("/root/.savesync-bak/readme.txt", ByteArray(7))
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
}
