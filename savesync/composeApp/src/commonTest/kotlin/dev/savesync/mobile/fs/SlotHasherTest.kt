package dev.savesync.mobile.fs

import dev.savesync.mobile.testing.MemoryFs
import dev.savesync.mobile.util.sha256Hex
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 槽位哈希（§3.2 / §8.3）。
 *
 * 这套公式是"本地算的"和"上传时算的"必须共用的唯一实现——两处各写一份，
 * 一旦漂移就会每轮判"改了"、把整库反复重传（这正是 v1.13 踩过的坑）。
 * 所以这里把**聚合公式本身**写死成断言值，改实现必须同步改契约。
 */
class SlotHasherTest {

    private fun fs() = MemoryFs()

    @Test
    fun `单文件 checksum 就是内容的 sha256`() {
        val f = fs().write("/a/x.srm", "hello".encodeToByteArray())
        assertEquals(sha256Hex("hello".encodeToByteArray()), SlotHasher.file(f, "/a/x.srm"))
    }

    @Test
    fun `读不到返回 null 而不是空哈希`() {
        assertNull(SlotHasher.file(fs(), "/nope.srm"))
    }

    @Test
    fun `short 取前 8 位小写`() {
        assertEquals("9f8e7d6c", SlotHasher.short("9F8E7D6CABCDEF00"))
        assertEquals("abc", SlotHasher.short("ABC"))
    }

    @Test
    fun `目录聚合公式固定 排序后按 相对路径_内容哈希 连接再取哈希`() {
        val f = fs()
            .write("/d/B.BIN", "b".encodeToByteArray())
            .write("/d/A.BIN", "a".encodeToByteArray())
        // 手算：排序后 A.BIN:<sha(a)>B.BIN:<sha(b)> 再 sha256
        val expected = sha256Hex(
            ("A.BIN:" + sha256Hex("a".encodeToByteArray()) +
                "B.BIN:" + sha256Hex("b".encodeToByteArray())).encodeToByteArray()
        )
        assertEquals(expected, SlotHasher.directory(f, "/d"))
    }

    @Test
    fun `目录聚合对子目录递归 且相对路径带层级`() {
        val f = fs()
            .write("/d/sub/x.bin", "x".encodeToByteArray())
            .write("/d/top.bin", "t".encodeToByteArray())
        val expected = sha256Hex(
            ("sub/x.bin:" + sha256Hex("x".encodeToByteArray()) +
                "top.bin:" + sha256Hex("t".encodeToByteArray())).encodeToByteArray()
        )
        assertEquals(expected, SlotHasher.directory(f, "/d"))
    }

    @Test
    fun `目录读不到返回 null 不能当成空目录`() {
        assertNull(SlotHasher.directory(fs(), "/missing"))
    }

    @Test
    fun `空目录返回 null 因为无法构成有效版本`() {
        val f = fs().mkdir("/empty")
        assertNull(SlotHasher.directory(f, "/empty"))
    }

    @Test
    fun `内容相同则 checksum 相同 与文件顺序无关`() {
        val f1 = fs().write("/d/a", "1".encodeToByteArray()).write("/d/b", "2".encodeToByteArray())
        val f2 = fs().write("/d/b", "2".encodeToByteArray()).write("/d/a", "1".encodeToByteArray())
        assertEquals(SlotHasher.directory(f1, "/d"), SlotHasher.directory(f2, "/d"))
    }

    @Test
    fun `内容一变 checksum 就变`() {
        val a = fs().write("/d/a", "1".encodeToByteArray())
        val b = fs().write("/d/a", "1!".encodeToByteArray())
        assertTrue(SlotHasher.directory(a, "/d") != SlotHasher.directory(b, "/d"))
    }

    @Test
    fun `备份目录不参与目录哈希`() {
        // 普通根的备份目录就在存档根里面。把它算进 hash = 每覆盖一次 hash 就变，
        // 于是每轮都判"改了"，把整个目录反复重传
        val withBak = fs()
            .write("/d/save.dat", "S".encodeToByteArray())
            .write("/d/savesync-bak/save.dat.bak-1", "OLD".encodeToByteArray())
            .write("/d/.savesync-bak/save.dat.bak-2", "OLDER".encodeToByteArray())
        val plain = fs().write("/d/save.dat", "S".encodeToByteArray())

        assertEquals(SlotHasher.directory(plain, "/d"), SlotHasher.directory(withBak, "/d"))
    }
}
