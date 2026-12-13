package dev.savesync.mobile.fs

import dev.savesync.mobile.testing.MemoryFs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * [mkdirsDeep] 的契约。
 *
 * 这组用例锁的是 2026-12-13 在 OnePlus 9R 上踩到的真机故障：
 * 3DS 的存档槽位是 `data/00000001/savedata.dat` 两层新目录，
 * 恢复时 `WebDavBackend.downloadTree` 只调了一次 `fs.mkdirs("…/data/00000001")`，
 * 而 `mkdirs` 只建最后一级（父不存在就返回 false 且**不抛**），
 * 紧接着落文件才炸出 `写入失败：<看着完全正常的路径>` —— 恢复 100% 失败，报错还指不清方向。
 */
class DirsTest {

    /** 内存实现与安卓实现一样只建一级：父不存在返回 false。用例能复现真机行为。 */
    private fun fs() = MemoryFs().apply {
        mkdir("/storage")
        mkdir("/storage/emulated")
        mkdir("/storage/emulated/0")
    }

    @Test
    fun `mkdirs 本身只建最后一级（前提条件，防止用例前提失效）`() {
        val fs = fs()
        assertFalse(fs.mkdirs("/storage/emulated/0/a/b"), "父 a 不存在时不该成功")
        assertTrue(fs.mkdirs("/storage/emulated/0/a"), "父存在时能建一级")
        assertTrue(fs.mkdirs("/storage/emulated/0/a/b"), "现在父存在了")
    }

    @Test
    fun `mkdirsDeep 一次建出多层新目录`() {
        val fs = fs()
        assertTrue(fs.mkdirsDeep("/storage/emulated/0/cache/pull-1/data/00000001"))
        assertEquals(EntryKind.DIRECTORY, fs.kind("/storage/emulated/0/cache"))
        assertEquals(EntryKind.DIRECTORY, fs.kind("/storage/emulated/0/cache/pull-1"))
        assertEquals(EntryKind.DIRECTORY, fs.kind("/storage/emulated/0/cache/pull-1/data"))
        assertEquals(EntryKind.DIRECTORY, fs.kind("/storage/emulated/0/cache/pull-1/data/00000001"))
    }

    @Test
    fun `mkdirsDeep 对已存在的目录返回 true 且不报错`() {
        val fs = fs()
        assertTrue(fs.mkdirsDeep("/storage/emulated/0"))
        assertTrue(fs.mkdirsDeep("/storage/emulated/0/a/b/c"))
        assertTrue(fs.mkdirsDeep("/storage/emulated/0/a/b/c"), "第二次调用必须仍是成功")
    }

    /**
     * 关键约束：**不越权造根**。
     *
     * `mkdirs` 只建一级正是为了挡住"用户少打一个字符 → 凭空造出一串目录 → 同步 0 条却一切正常"。
     * [mkdirsDeep] 逐级推进时必须保留这条：路径的第一段不存在就整体失败，不许从 `/` 开始造。
     */
    @Test
    fun `mkdirsDeep 不会从根开始凭空造出不存在的路径`() {
        val fs = fs()
        assertFalse(fs.mkdirsDeep("/nope/emulated/0/a"), "第一段 /nope 不存在，必须失败")
        assertEquals(EntryKind.MISSING, fs.kind("/nope"), "不许把 /nope 造出来")
        assertEquals(EntryKind.MISSING, fs.kind("/nope/emulated"), "也不许造中间层")
    }

    @Test
    fun `mkdirsDeep 空串视为成功（调用方常用 substringBeforeLast 得到空串）`() {
        val fs = fs()
        assertTrue(fs.mkdirsDeep(""))
        assertTrue(fs.mkdirsDeep("/"))
    }

    @Test
    fun `mkdirsDeep 容忍尾部斜杠`() {
        val fs = fs()
        assertTrue(fs.mkdirsDeep("/storage/emulated/0/x/y/"))
        assertEquals(EntryKind.DIRECTORY, fs.kind("/storage/emulated/0/x/y"))
    }
}
