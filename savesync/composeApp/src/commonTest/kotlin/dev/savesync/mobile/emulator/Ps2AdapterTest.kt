package dev.savesync.mobile.emulator

import dev.savesync.mobile.domain.ResourceRef
import dev.savesync.mobile.domain.RootBinding
import dev.savesync.mobile.domain.RootCapability
import dev.savesync.mobile.domain.RootSource
import dev.savesync.mobile.domain.SaveKind
import dev.savesync.mobile.domain.SlotKind
import dev.savesync.mobile.spi.PackageInventory
import dev.savesync.mobile.spi.RootPath
import dev.savesync.mobile.sync.EmulatorNames
import dev.savesync.mobile.testing.MemoryFs
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * PS2（ARMSX2）适配器契约测试。
 *
 * 重点在五条会真让用户丢档或误判的判据：
 * ① 指到 `memcards` / `sstates` / 卡文件上时**上跳回同一个数据根**（否则槽位拼到没人读的层级）
 * ② 槽位只有 `memcards` 与 `sstates` 两个，`bios` / `hostfs` / 整数据根一律不认
 * ③ 空目录不产槽位——"0 个存档"是事实，不能让上传侧报"没有可上传的文件"
 * ④ 写回只允许落在 `<数据根>/{memcards,sstates}`，云端脏路径一律拒绝
 * ⑤ 只有 `sstates` 打版本段（`ps2-<版本>`），记忆卡是 PS2 的文件系统镜像，与版本无关
 */
class Ps2AdapterTest {

    private val home = "/storage/emulated/0"
    private val root = "$home/ARMSX2"
    private val pkg = "com.armsx2"

    private fun withSaves(
        fs: MemoryFs,
        card: Boolean = true,
        state: Boolean = true,
        base: String = root,
    ): MemoryFs {
        fs.mkdir("$base/memcards").mkdir("$base/sstates")
        if (card) fs.write("$base/memcards/Mcd001.ps2", ByteArray(8 * 1024 * 1024) { 1 })
        if (state) {
            // 实测命名：`{serial} ({crc8}).{slot:02d}.p2s`
            fs.write("$base/sstates/SLUS-20062 (0F32A1C4).00.p2s", ByteArray(64) { 2 })
            fs.write("$base/sstates/SLUS-20062 (0F32A1C4).autosave.p2s", ByteArray(64) { 3 })
        }
        return fs
    }

    private fun fs(): MemoryFs = MemoryFs().mkdir(root)

    private fun adapter(fs: MemoryFs, version: String? = "3.0.3") =
        Ps2Adapter(fs, FakeInventory(listOf(pkg), version), home)

    private fun binding(
        path: String = root,
        capability: RootCapability = RootCapability.READ_WRITE,
    ) = RootBinding(
        emulatorId = Ps2Adapter.ID,
        rootKey = Ps2Adapter.ROOT_KEY,
        path = path,
        displayPath = path,
        source = RootSource.USER_SELECTED,
        capability = capability,
    )

    // ------------------------------------------------------------------ 归一

    @Test
    fun `指到 memcards 或 sstates 都上跳回同一个数据根`() {
        val fs = withSaves(fs())
        val a = adapter(fs)

        assertEquals(RootPath.Resolved(root), a.normalizeRootPath("$root/memcards"))
        assertEquals(RootPath.Resolved(root), a.normalizeRootPath("$root/sstates"))
        // 手输到卡文件也要救：用户常从文件管理器里复制路径
        assertEquals(RootPath.Resolved(root), a.normalizeRootPath("$root/memcards/Mcd001.ps2"))
    }

    @Test
    fun `已经是数据根时原样使用 不改写`() {
        val fs = withSaves(fs())
        // 不能返回 Resolved(root)：那会让扫描页对每次手输都多一句"已定位到 …"
        assertEquals(RootPath.Unchanged, adapter(fs).normalizeRootPath(root))
    }

    @Test
    fun `还没跑过游戏的空数据根也允许绑定`() {
        // 向导刚选完目录、一次游戏都没跑：此刻两个子目录都不存在。
        // 这里拒绝会让用户连绑定都建不了，而"0 个存档"本来就该由 identify 说
        val fs = MemoryFs().mkdir(root)
        assertEquals(RootPath.Unchanged, adapter(fs).normalizeRootPath(root))
    }

    // ------------------------------------------------------------------ 发现

    @Test
    fun `未安装时不产出任何实例`() = runBlocking<Unit> {
        val fs = withSaves(fs())
        assertTrue(Ps2Adapter(fs, FakeInventory(emptyList()), home).discover().isEmpty())
    }

    @Test
    fun `已安装且数据根有存档时自动认出根`() = runBlocking<Unit> {
        val fs = withSaves(fs())
        val roots = adapter(fs).discover().single().roots
        assertEquals(listOf(root), roots.map { it.path })
        assertEquals(Ps2Adapter.ROOT_KEY, roots.single().rootKey, "rootKey 必须与手动指定那一侧一致")
    }

    @Test
    fun `候选路径里绝不出现 Android data`() = runBlocking<Unit> {
        val fs = withSaves(fs())
        val hints = adapter(fs).candidatePaths(adapter(fs).discover().single())
        assertTrue(hints.none { it.contains("Android/data") }, "读不到的位置不许列出来：$hints")
    }

    // ------------------------------------------------------------------ 槽位

    @Test
    fun `两个子目录都有文件时产出两个槽位`() = runBlocking<Unit> {
        val fs = withSaves(fs())
        val slots = adapter(fs).identify(binding())

        assertEquals(2, slots.size)
        assertEquals(setOf("memcards", "sstates"), slots.map { it.relativePath }.toSet())
        assertEquals(setOf("ps2:memcard", "ps2:savestate"), slots.map { it.game.gameId }.toSet())
        assertTrue(slots.all { it.kind == SlotKind.DIRECTORY }, "两类都是整目录，不是一个文件")
    }

    @Test
    fun `槽位路径不含数据根的路径段`() = runBlocking<Unit> {
        // 换机后数据根可能换地方（/sdcard/ARMSX2 → /storage/XXXX/ARMSX2）。
        // 槽位路径里一旦掺进根，同一份存档在云端就会裂成两条互不认识的身份
        val other = "/storage/1234-5678/ARMSX2"
        val a = withSaves(fs(), base = other)
        val otherSlots = Ps2Adapter(a, FakeInventory(listOf(pkg), "3.0.3"), home).identify(binding(path = other))

        assertEquals(
            adapter(withSaves(fs())).identify(binding()).map { it.relativePath },
            otherSlots.map { it.relativePath },
        )
        assertEquals(
            adapter(withSaves(fs())).identify(binding()).map { it.game.gameId },
            otherSlots.map { it.game.gameId },
        )
    }

    @Test
    fun `只有记忆卡时只产出一个槽位`() = runBlocking<Unit> {
        val fs = withSaves(fs(), state = false)
        val slots = adapter(fs).identify(binding())
        assertEquals(listOf("memcards"), slots.map { it.relativePath })
    }

    @Test
    fun `空目录不产槽位`() = runBlocking<Unit> {
        // 空目录若算一个槽位，上传侧会以"没有可上传的文件"失败——
        // 与其让它在同步时变成一条错误，不如这里就说 0 个
        val fs = fs().mkdir("$root/memcards").mkdir("$root/sstates")
        assertTrue(adapter(fs).identify(binding()).isEmpty())
    }

    @Test
    fun `只剩隐藏文件也算空`() = runBlocking<Unit> {
        val fs = fs().mkdir("$root/memcards").write("$root/memcards/.nomedia", ByteArray(0))
        assertTrue(adapter(fs).identify(binding()).isEmpty())
    }

    @Test
    fun `bios 与 hostfs 不是存档 不产槽位`() = runBlocking<Unit> {
        val fs = fs()
            .mkdir("$root/bios").write("$root/bios/scph10000.bin", ByteArray(4 * 1024 * 1024))
            .mkdir("$root/hostfs").write("$root/hostfs/tmp.iso", ByteArray(16))
            .mkdir("$root/covers").write("$root/covers/SLUS-20062.jpg", ByteArray(16))
        assertTrue(adapter(fs).identify(binding()).isEmpty())
    }

    @Test
    fun `只读根不产槽位`() = runBlocking<Unit> {
        val fs = withSaves(fs())
        assertTrue(adapter(fs).identify(binding(capability = RootCapability.READ_ONLY)).isEmpty())
    }

    // ------------------------------------------------------------------ 种类与版本段

    @Test
    fun `记忆卡是电池存档 即时存档是快照`() {
        val a = adapter(withSaves(fs()))
        assertEquals(SaveKind.BATTERY, a.saveKindOfSlot("memcards"))
        assertEquals(SaveKind.STATE, a.saveKindOfSlot("sstates"))
    }

    @Test
    fun `只有即时存档打版本段`() = runBlocking<Unit> {
        val a = adapter(withSaves(fs()))
        val slots = a.identify(binding()).associateBy { it.relativePath }

        assertNull(slots.getValue("memcards").variant, "记忆卡是 PS2 的文件系统镜像，与模拟器版本无关")
        assertEquals("ps2-3.0.3", slots.getValue("sstates").variant)
        assertEquals("ps2-3.0.3", a.variantFor("ps2:savestate", "sstates"))
        assertNull(a.variantFor("ps2:memcard", "memcards"))
    }

    @Test
    fun `版本号空串写成 unknown 读不到就干脆不打标签`() = runBlocking<Unit> {
        // 空串（能确认装了但版本名是空的）→ `ps2-unknown`：明说"这台机器不知道版本"，
        // 与"没有版本段"是两回事（恢复页据此照实提示）。
        val blank = adapter(withSaves(fs()), version = "")
        assertEquals("ps2-unknown", blank.identify(binding()).first { it.relativePath == "sstates" }.variant)

        // 连版本名都读不到（null）→ 不打标签，与 PPSSPP / DraStic 同一条既有口径：
        // 猜一个版本比没有标签更危险
        val none = adapter(withSaves(fs()), version = null)
        assertNull(none.identify(binding()).first { it.relativePath == "sstates" }.variant)
    }

    // ------------------------------------------------------------------ 写回

    @Test
    fun `写回把整目录按相对路径落到目标`() = runBlocking<Unit> {
        // 云端的下载临时区
        val fs = withSaves(fs()).mkdir("/tmp/dl/memcards")
        fs.write("/tmp/dl/memcards/Mcd001.ps2", ByteArray(4) { 9 })
        fs.write("/tmp/dl/memcards/Mcd002.ps2", ByteArray(4) { 8 })

        val a = adapter(fs)
        val slot = a.identify(binding()).first { it.relativePath == "memcards" }
        val result = a.writeBack(slot, ResourceRef.FsPath("/tmp/dl/memcards"))

        assertTrue(result.isSuccess, "${result.exceptionOrNull()}")
        assertEquals(ByteArray(4) { 9 }.toList(), fs.readBytes("$root/memcards/Mcd001.ps2")!!.toList())
        assertEquals(ByteArray(4) { 8 }.toList(), fs.readBytes("$root/memcards/Mcd002.ps2")!!.toList())
    }

    @Test
    fun `写回保留本地独有的文件`() = runBlocking<Unit> {
        // 删掉本地多出来的文件等于替用户执行删除
        val fs = withSaves(fs()).mkdir("/tmp/dl/sstates")
        fs.write("/tmp/dl/sstates/SLUS-20062 (0F32A1C4).01.p2s", ByteArray(4) { 7 })

        val a = adapter(fs)
        val slot = a.identify(binding()).first { it.relativePath == "sstates" }
        assertTrue(a.writeBack(slot, ResourceRef.FsPath("/tmp/dl/sstates")).isSuccess)

        assertNotNull(fs.readBytes("$root/sstates/SLUS-20062 (0F32A1C4).00.p2s"), "本地原有文件不能被删")
        assertNotNull(fs.readBytes("$root/sstates/SLUS-20062 (0F32A1C4).01.p2s"))
    }

    @Test
    fun `写回建得起多级目录 文件夹格式的记忆卡`() = runBlocking<Unit> {
        // 文件夹格式记忆卡是 Memcards/Mcd001/ 下再嵌套，mkdirs 只建一级会在这里断
        val fs = fs().mkdir("/tmp/dl/memcards/Mcd001")
        fs.write("/tmp/dl/memcards/Mcd001/SCES-12345", ByteArray(4) { 5 })

        val a = Ps2Adapter(fs, FakeInventory(listOf(pkg), "3.0.3"), home)
        val slot = a.identify(binding()).firstOrNull() ?: run {
            // 本机还没有 memcards：手工造一个槽位（只测写回路径）
            dev.savesync.mobile.domain.SaveSlot(
                game = dev.savesync.mobile.domain.GameIdentity(
                    platform = "ps2",
                    gameId = "ps2:memcard",
                    displayName = "PS2 记忆卡",
                    sourceEmulator = Ps2Adapter.ID,
                ),
                kind = SlotKind.DIRECTORY,
                relativePath = "memcards",
                checksum = "",
                sizeBytes = 0,
                modifiedAt = 0,
                localRef = ResourceRef.FsPath("$root/memcards"),
            )
        }
        assertTrue(a.writeBack(slot, ResourceRef.FsPath("/tmp/dl/memcards")).isSuccess)
        assertNotNull(fs.readBytes("$root/memcards/Mcd001/SCES-12345"))
    }

    @Test
    fun `云端脏路径一律拒绝写`() = runBlocking<Unit> {
        val fs = withSaves(fs()).mkdir("/tmp/dl/x")
        fs.write("/tmp/dl/x/a.bin", ByteArray(1))
        val a = adapter(fs)

        for (bad in listOf("bios", "hostfs", "covers", "memcards/Mcd001.ps2", "", ".")) {
            val slot = a.identify(binding()).first().copy(
                relativePath = bad,
                localRef = ResourceRef.FsPath("$root/$bad"),
            )
            val r = a.writeBack(slot, ResourceRef.FsPath("/tmp/dl/x"))
            assertTrue(r.isFailure, "这个路径不该被写：$bad")
            assertTrue(r.exceptionOrNull()!!.message!!.contains("PS2"), "错误信息要能读懂：$bad")
        }
    }

    @Test
    fun `写回目标不在数据根下时拒绝`() = runBlocking<Unit> {
        // 绑定被手工改成了 memcards 本身：拼出来的路径能过后缀检查，却与引擎的根不一致
        val fs = withSaves(fs()).mkdir("/tmp/dl/x")
        fs.write("/tmp/dl/x/a.bin", ByteArray(1))
        val a = adapter(fs)
        val slot = a.identify(binding()).first().copy(
            localRef = ResourceRef.FsPath("$root/memcards/memcards"),
        )
        assertTrue(a.writeBack(slot, ResourceRef.FsPath("/tmp/dl/x")).isFailure)
    }

    // ------------------------------------------------------------------ 闸门

    @Test
    fun `恢复闸门只放行两个槽位目录`() {
        val a = adapter(withSaves(fs()))
        assertNull(a.restoreBlockerOfSlot("memcards"))
        assertNull(a.restoreBlockerOfSlot("sstates"))
        for (bad in listOf("bios", "saves", "hostfs", "memcards/Mcd001.ps2", "")) {
            val reason = a.restoreBlockerOfSlot(bad)
            assertNotNull(reason, "这个路径不该放行：$bad")
            assertTrue(reason.contains("memcards") || reason.contains("sstates"), reason)
        }
    }

    @Test
    fun `根级说明分得清还没存档与只缺一半`() = runBlocking<Unit> {
        val empty = adapter(fs()).rootNotice(binding())!!
        assertTrue(empty.contains("还没有 PS2 存档"), empty)

        val onlyCard = adapter(withSaves(fs(), state = false)).rootNotice(binding())!!
        assertTrue(onlyCard.contains("即时存档"), "只缺快照时要指名道姓：$onlyCard")

        val onlyState = adapter(withSaves(fs(), card = false)).rootNotice(binding())!!
        assertTrue(onlyState.contains("记忆卡"), "只缺记忆卡时要指名道姓：$onlyState")

        assertNull(adapter(withSaves(fs())).rootNotice(binding()), "两个都在时不该再啰嗦")
    }

    @Test
    fun `槽位对应的根就是唯一那个数据根`() {
        val a = adapter(withSaves(fs()))
        assertEquals(Ps2Adapter.ROOT_KEY, a.rootKeyOfSlot("memcards"))
        assertEquals(Ps2Adapter.ROOT_KEY, a.rootKeyOfSlot("sstates"))
        assertNull(a.rootKeyOfSlot("bios"))
    }

    @Test
    fun `不是 PS2 的根不参与`() = runBlocking<Unit> {
        val fs = withSaves(fs())
        assertFalse(adapter(fs).identify(binding().copy(rootKey = "sdmc")).isNotEmpty())
    }

    @Test
    fun `恢复页的槽位名自带整卡与全部游戏`() {
        // 恢复页默认按槽位路径末段取名，PS2 会显示成一排 `memcards` / `sstates`——
        // 与自定义目录当年那排 `root` 是同一个毛病。名字只在 EmulatorNames 写一次
        assertEquals(Ps2Adapter.LABEL_MEMCARD, EmulatorNames.slotLabel("ps2:memcard"))
        assertEquals(Ps2Adapter.LABEL_SAVESTATE, EmulatorNames.slotLabel("ps2:savestate"))
        assertNull(EmulatorNames.slotLabel("psp:ULJM05440"), "其余适配器仍按文件名取名")
        assertTrue(EmulatorNames.slotLabel("ps2:memcard")!!.contains("整卡"), "粒度为整机级必须写在名字里")
    }

    private class FakeInventory(
        private val packages: List<String>,
        private val version: String? = "3.0.3",
    ) : PackageInventory {
        override suspend fun installed(): Map<String, String?> = packages.associateWith { version }
    }
}
