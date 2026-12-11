package dev.savesync.mobile.fs

import dev.savesync.mobile.testing.MemoryFs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 覆盖前备份的行为契约（v1.38）。
 *
 * 这个类存在的理由很具体：恢复页文案承诺"会留 `.bak`"，而 `CloudPullService` 里
 * 曾经根本没有备份调用——用户以为能退回，其实退不回。备份不是"顺手加一层"，
 * 是覆盖这个不可逆动作的**前置条件**，所以它的落点、失败语义、清理规则都得钉住。
 */
class SaveBackupTest {

    @Test
    fun `文件备份落在隐藏目录 且内容一致`() {
        val fs = MemoryFs()
            .mkdir("/root/SAVEDATA/X")
            .write("/root/SAVEDATA/X/a.sav", "OLD".encodeToByteArray())

        val dest = SaveBackup.of(fs, "/root/SAVEDATA/X/a.sav", "/root", "SAVEDATA/X/a.sav", 1_000)

        assertEquals("/root/.savesync-bak/SAVEDATA/X/a.sav.bak-1000", dest)
        assertEquals("OLD", fs.readBytes(dest!!)!!.decodeToString())
    }

    @Test
    fun `目录备份递归带上子文件`() {
        val fs = MemoryFs()
            .mkdir("/root/SAVEDATA/X")
            .write("/root/SAVEDATA/X/a.bin", "A".encodeToByteArray())
            .write("/root/SAVEDATA/X/sub/b.bin", "B".encodeToByteArray())

        val dest = SaveBackup.of(fs, "/root/SAVEDATA/X", "/root", "SAVEDATA/X", 2_000)

        assertEquals("A", fs.readBytes("$dest/a.bin")!!.decodeToString())
        assertEquals("B", fs.readBytes("$dest/sub/b.bin")!!.decodeToString())
    }

    @Test
    fun `源不存在时返回 null 而不是假装备份了`() {
        val fs = MemoryFs().mkdir("/root")

        assertNull(
            SaveBackup.of(fs, "/root/none.sav", "/root", "none.sav", 1_000),
            "备份不出来必须报 null——调用方靠它决定'不许覆盖'，不能返回一个不存在的落点",
        )
    }

    @Test
    fun `同一槽位只保留最近三份`() {
        val fs = MemoryFs().mkdir("/root").write("/root/a.sav", "X".encodeToByteArray())

        for (stamp in 1L..5L) SaveBackup.of(fs, "/root/a.sav", "/root", "a.sav", stamp)

        val names = fs.files.keys.filter { it.startsWith("/root/.savesync-bak/") }.sorted()
        assertEquals(SaveBackup.KEEP, names.size, names.toString())
        assertTrue(names.none { it.endsWith(".bak-1") || it.endsWith(".bak-2") }, names.toString())
    }

    @Test
    fun `目录槽位的旧备份也真的删掉 不给自己攒垃圾`() {
        // 安卓 File.delete() 删不掉非空目录：这里如果只用 fs.delete，旧备份会静静地留着，
        // 用户看到的是"越用越占地方"，而代码里写着 KEEP=3。
        val fs = MemoryFs()
            .mkdir("/root/SAVEDATA/G1/sub")
            .write("/root/SAVEDATA/G1/a.bin", "A".encodeToByteArray())
            .write("/root/SAVEDATA/G1/sub/b.bin", "B".encodeToByteArray())

        for (stamp in 1L..4L) SaveBackup.of(fs, "/root/SAVEDATA/G1", "/root", "SAVEDATA/G1", stamp)

        val kept = fs.dirs.filter { it.startsWith("/root/.savesync-bak/SAVEDATA/") }
            .map { it.removePrefix("/root/.savesync-bak/SAVEDATA/") }
            .toSet()
        assertTrue("G1.bak-1" !in kept, "最旧那份应被清掉，实际留下：$kept")
        assertTrue("G1.bak-2" in kept && "G1.bak-4" in kept, "最近三份要在：$kept")
        assertTrue(
            fs.dirs.none { it.startsWith("/root/.savesync-bak/SAVEDATA/G1.bak-1/") },
            "删目录要连子目录一起删，不能留空壳",
        )
    }

    @Test
    fun `份数由调用方决定 而不是写死三份`() {
        // v1.40：设置页可选 1/2/3/5/10。引擎只认传进来的数字，
        // 否则用户把份数调到 1 之后清理还是留 3 份，设置页上那句承诺就是假的。
        val fs = MemoryFs().mkdir("/root").write("/root/a.sav", "X".encodeToByteArray())

        for (stamp in 1L..3L) SaveBackup.of(fs, "/root/a.sav", "/root", "a.sav", stamp, keep = 1)

        val names = fs.files.keys.filter { it.startsWith("/root/.savesync-bak/") }
        assertEquals(1, names.size, names.toString())
        assertTrue(names.single().endsWith(".bak-3"), names.toString())
    }

    @Test
    fun `份数传 0 也按一份处理 不许变成不留备份`() {
        val fs = MemoryFs().mkdir("/root").write("/root/a.sav", "X".encodeToByteArray())

        for (stamp in 1L..2L) SaveBackup.of(fs, "/root/a.sav", "/root", "a.sav", stamp, keep = 0)

        val names = fs.files.keys.filter { it.startsWith("/root/.savesync-bak/") }
        assertEquals(1, names.size, "覆盖前必须留得下东西：$names")
    }

    @Test
    fun `备份根可以是被同步目录之外的位置`() {
        // 整目录自定义根的用法：根目录本身会被整体上传，备份必须落在别处
        val fs = MemoryFs()
            .mkdir("/root")
            .mkdir("/private")
            .write("/root/save.dat", "DIR".encodeToByteArray())

        val dest = SaveBackup.of(fs, "/root", "/private", "custom_GBA/root", 3_000)

        assertEquals("/private/.savesync-bak/custom_GBA/root.bak-3000", dest)
        assertEquals("DIR", fs.readBytes("$dest/save.dat")!!.decodeToString())
    }

    @Test
    fun `segment 保留中文 只压掉分隔符`() {
        assertEquals("custom_GBA", SaveBackup.segment("custom:GBA"))
        assertEquals("custom_小霸王", SaveBackup.segment("custom:小霸王"))
    }
}
