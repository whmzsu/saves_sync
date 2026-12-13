package dev.savesync.mobile.fs

import dev.savesync.mobile.domain.SlotKind
import dev.savesync.mobile.testing.MemoryFs
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * 临时工作区的回收契约（v1.54）。
 *
 * 这几条一旦错了，后果都不是"多占几 MB"：删错 → 正在进行的恢复失败且原因莫名其妙；
 * 不删 → 私有缓存里攒下整份存档副本，用户看不见也删不掉。
 */
class TempWorkspaceTest {

    private val tempDir = "/cache/savesync-pull"
    private val now = 1_700_000_000_000L

    private fun fs(): MemoryFs = MemoryFs().mkdir("/cache").mkdir("/cache/savesync-pull")

    @Test
    fun `prepare 目录型会先建好目录 文件型不建`() {
        val fs = fs()

        val dir = TempWorkspace.prepare(fs, tempDir, "pull", SlotKind.DIRECTORY, now, 0)
        val file = TempWorkspace.prepare(fs, tempDir, "pull", SlotKind.FILE, now, 1)

        assertEquals(EntryKind.DIRECTORY, fs.kind(dir))
        assertEquals(EntryKind.MISSING, fs.kind(file), "文件型由下载端写文件时自己创建，先建成目录会挡住它")
    }

    @Test
    fun `prepare 会建出不存在的临时根目录`() {
        // 真机上 mkdirs 只建最后一级：`cacheDir/savesync-pull` 的父目录（cacheDir）一定在，
        // 工作区自己那一层要由这里建出来
        val fs = MemoryFs().mkdir("/cache")
        val dir = TempWorkspace.prepare(fs, tempDir, "pull", SlotKind.DIRECTORY, now, 0)

        assertEquals(EntryKind.DIRECTORY, fs.kind(dir))
    }

    @Test
    fun `remove 递归删掉整棵目录`() {
        val fs = fs()
        val dir = TempWorkspace.prepare(fs, tempDir, "pull", SlotKind.DIRECTORY, now, 0)
        fs.write("$dir/DATA.BIN", byteArrayOf(1, 2, 3))
        fs.mkdirs("$dir/sub")
        fs.write("$dir/sub/PARAM.SFO", byteArrayOf(4))

        TempWorkspace.remove(fs, dir)

        assertEquals(EntryKind.MISSING, fs.kind(dir), "非空目录必须连子文件一起删掉")
    }

    @Test
    fun `remove 对不存在的路径不抛也不报错`() {
        TempWorkspace.remove(fs(), "$tempDir/pull-1-0")
    }

    @Test
    fun `Session 连建两个工作区不会撞名`() {
        // 同一毫秒内恢复两个存档：只靠时间戳会重名，后一个把前一个的临时文件当自己的
        val fs = fs()
        val session = TempWorkspace.Session(fs, tempDir, "pull") { now }

        val a = session.prepare(SlotKind.FILE)
        val b = session.prepare(SlotKind.FILE)

        assertEquals("$tempDir/pull-$now-0", a)
        assertEquals("$tempDir/pull-$now-1", b, "序号必须递增，不能用同一个时间戳给两份工作区")
    }

    @Test
    fun `sweep 只删超龄的 留下刚建的`() {
        val fs = fs()
        val stale = "$tempDir/pull-${now - TempWorkspace.STALE_AFTER_MS - 1}-0"
        val fresh = "$tempDir/pull-${now - 1_000}-0"
        fs.mkdirs(stale)
        fs.write("$stale/DATA.BIN", byteArrayOf(1))
        fs.mkdirs(fresh)

        val removed = TempWorkspace.sweep(fs, tempDir, "pull", now)

        assertEquals(1, removed)
        assertEquals(EntryKind.MISSING, fs.kind(stale))
        assertEquals(EntryKind.DIRECTORY, fs.kind(fresh), "可能正在用的工作区不能删")
    }

    @Test
    fun `sweep 不动别的服务的前缀`() {
        // 恢复（pull-）与同步（dl-）共用一个缓存根：各自只清自己的
        val fs = fs()
        val other = "$tempDir/dl-${now - 10 * TempWorkspace.STALE_AFTER_MS}-0"
        fs.mkdirs(other)

        assertEquals(0, TempWorkspace.sweep(fs, tempDir, "pull", now))
        assertEquals(EntryKind.DIRECTORY, fs.kind(other))
    }

    @Test
    fun `sweep 跳过名字里没有时间戳的目录`() {
        val fs = fs()
        fs.mkdirs("$tempDir/pull-not-a-timestamp")

        assertEquals(0, TempWorkspace.sweep(fs, tempDir, "pull", now))
        assertEquals(EntryKind.DIRECTORY, fs.kind("$tempDir/pull-not-a-timestamp"))
    }

    @Test
    fun `sweep 在目录不存在时返回 0`() {
        assertEquals(0, TempWorkspace.sweep(MemoryFs(), "/nope", "pull", now))
    }

    @Test
    fun `remove 吞掉清理失败 不让一次成功的恢复跟着失败`() {
        // 清理失败只是多占几 MB；把它抛出去，用户会看到"恢复失败"而存档其实已经写好了
        val base = fs()
        val dir = TempWorkspace.prepare(base, tempDir, "pull", SlotKind.DIRECTORY, now, 0)
        val broken = object : FileOps by base {
            override fun removeTree(path: String): Boolean = error("磁盘只读")
        }

        TempWorkspace.remove(broken, dir)

        assertEquals(EntryKind.DIRECTORY, base.kind(dir), "删不掉就留着，但不能因此报错")
    }
}
