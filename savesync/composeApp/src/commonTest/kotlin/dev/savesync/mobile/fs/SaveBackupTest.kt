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
