package dev.savesync.mobile.fs

import dev.savesync.mobile.testing.MemoryFs
import dev.savesync.mobile.util.sha256Hex
import kotlinx.coroutines.runBlocking
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 槽位哈希（§3.2 / §8.3）。
 *
 * 这套公式是"本地算的"和"上传时算的"必须共用的唯一实现——两处各写一份，
 * 一旦漂移就会每轮判"改了"、把整库反复重传（这正是 v1.13 踩过的坑）。
 * 所以这里把**聚合公式本身**写死成断言值，改实现必须同步改契约。
 *
 * v1.53 起算哈希要过一遍文件，所以这些用例都跑在协程里。
 */
class SlotHasherTest {

    private fun fs() = MemoryFs()

    @Test
    fun `单文件 checksum 就是内容的 sha256`() = runBlocking<Unit> {
        val f = fs().write("/a/x.srm", "hello".encodeToByteArray())
        assertEquals(sha256Hex("hello".encodeToByteArray()), SlotHasher.file(f, "/a/x.srm"))
    }

    @Test
    fun `读不到返回 null 而不是空哈希`() = runBlocking<Unit> {
        assertNull(SlotHasher.file(fs(), "/nope.srm"))
    }

    @Test
    fun `short 取前 8 位小写`() {
        assertEquals("9f8e7d6c", SlotHasher.short("9F8E7D6CABCDEF00"))
        assertEquals("abc", SlotHasher.short("ABC"))
    }

    @Test
    fun `目录聚合公式固定 排序后按 相对路径_内容哈希 连接再取哈希`() = runBlocking<Unit> {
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
    fun `目录聚合对子目录递归 且相对路径带层级`() = runBlocking<Unit> {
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
    fun `目录读不到返回 null 不能当成空目录`() = runBlocking<Unit> {
        assertNull(SlotHasher.directory(fs(), "/missing"))
    }

    @Test
    fun `空目录返回 null 因为无法构成有效版本`() = runBlocking<Unit> {
        val f = fs().mkdir("/empty")
        assertNull(SlotHasher.directory(f, "/empty"))
    }

    @Test
    fun `verifiedLeaves 与 directory 共用同一套收集和非空判据`() = runBlocking<Unit> {
        // 恢复链要拿叶子做写回后核对，同步链只要聚合值；两者必须走同一个入口，
        // 否则"能传上去但下不来"会在某次改动后悄悄出现
        val f = fs().mkdir("/d").write("/d/a", "1".encodeToByteArray())
        val leaves = SlotHasher.verifiedLeaves(f, "/d")
        assertEquals(1, leaves?.size)
        assertEquals(
            SlotHasher.directory(f, "/d"),
            SlotHasher.aggregateHashes(leaves!!.map { it.rel to it.sha256 }),
            "两条链算出来的 checksum 必须一字不差",
        )
        assertNull(SlotHasher.verifiedLeaves(fs().mkdir("/empty"), "/empty"))
        assertNull(SlotHasher.verifiedLeaves(fs(), "/missing"))
    }

    @Test
    fun `内容相同则 checksum 相同 与文件顺序无关`() = runBlocking<Unit> {
        val f1 = fs().write("/d/a", "1".encodeToByteArray()).write("/d/b", "2".encodeToByteArray())
        val f2 = fs().write("/d/b", "2".encodeToByteArray()).write("/d/a", "1".encodeToByteArray())
        assertEquals(SlotHasher.directory(f1, "/d"), SlotHasher.directory(f2, "/d"))
    }

    @Test
    fun `内容一变 checksum 就变`() = runBlocking<Unit> {
        val a = fs().write("/d/a", "1".encodeToByteArray())
        val b = fs().write("/d/a", "1!".encodeToByteArray())
        assertTrue(SlotHasher.directory(a, "/d") != SlotHasher.directory(b, "/d"))
    }

    @Test
    fun `备份目录不参与目录哈希`() = runBlocking<Unit> {
        // 普通根的备份目录就在存档根里面。把它算进 hash = 每覆盖一次 hash 就变，
        // 于是每轮都判"改了"，把整个目录反复重传
        val withBak = fs()
            .write("/d/save.dat", "S".encodeToByteArray())
            .write("/d/savesync-bak/save.dat.bak-1", "OLD".encodeToByteArray())
            .write("/d/.savesync-bak/save.dat.bak-2", "OLDER".encodeToByteArray())
        val plain = fs().write("/d/save.dat", "S".encodeToByteArray())

        assertEquals(SlotHasher.directory(plain, "/d"), SlotHasher.directory(withBak, "/d"))
    }

    // ── v1.53 流式化：等式不变，只是不再整块读 ─────────────────────────────────

    @Test
    fun `流式哈希与整块哈希逐字节一致 跨多个读块也一样`() = runBlocking<Unit> {
        // 故意做一块比 CHUNK 大、且不可压缩的数据：分块边界只要有一个字节错位，
        // 哈希就会完全不同，这个用例就是拿来钉死"分块不会改变结果"的
        val big = Random(20261211).nextBytes(FileOps.CHUNK * 3 + 137)
        val f = fs().write("/big/state.bin", big)

        val facts = SlotHasher.facts(f, "/big/state.bin")!!
        assertEquals(sha256Hex(big), facts.sha256)
        assertEquals(big.size.toLong(), facts.size)
    }

    @Test
    fun `目录哈希不受文件大小影响 与逐文件整块哈希的结果相同`() = runBlocking<Unit> {
        val big = Random(7).nextBytes(FileOps.CHUNK * 2 + 1)
        val f = fs().write("/d/big.bin", big).write("/d/small.bin", "s".encodeToByteArray())

        val expected = sha256Hex(
            ("big.bin:" + sha256Hex(big) + "small.bin:" + sha256Hex("s".encodeToByteArray())).encodeToByteArray()
        )
        assertEquals(expected, SlotHasher.directory(f, "/d"))
    }

    @Test
    fun `streamWrite 失败时删掉半成品 不留一个短文件`() = runBlocking<Unit> {
        val f = fs()
        assertFailsWith<IllegalStateException> {
            f.streamWrite("/half.bin") { sink ->
                sink.write(ByteArray(10), 0, 10)
                throw IllegalStateException("网络断了")
            }
        }
        // 半成品留下比没有更糟：下一轮巡检会把它当成"内容变少了的合法存档"
        assertEquals(EntryKind.MISSING, f.kind("/half.bin"))
    }

    @Test
    fun `copyFile 复制内容且保留源`() = runBlocking<Unit> {
        val f = fs().write("/a/src.bin", "payload".encodeToByteArray())
        assertTrue(f.copyFile("/a/src.bin", "/a/dst.bin"))
        assertEquals("payload", f.readBytes("/a/dst.bin")!!.decodeToString())
        assertEquals("payload", f.readBytes("/a/src.bin")!!.decodeToString())
    }

    @Test
    fun `move 覆盖目标且不留下源`() = runBlocking<Unit> {
        val f = fs().write("/a/new.bin", "NEW".encodeToByteArray()).write("/a/target.bin", "OLD".encodeToByteArray())

        assertTrue(f.move("/a/new.bin", "/a/target.bin"))
        assertEquals("NEW", f.readBytes("/a/target.bin")!!.decodeToString())
        assertFalse(f.kind("/a/new.bin") == EntryKind.FILE, "源应当已经移走")
    }
}
