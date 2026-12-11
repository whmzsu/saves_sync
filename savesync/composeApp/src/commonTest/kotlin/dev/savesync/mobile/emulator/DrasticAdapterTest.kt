package dev.savesync.mobile.emulator

import dev.savesync.mobile.domain.GameIds
import dev.savesync.mobile.domain.ResourceRef
import dev.savesync.mobile.domain.RootBinding
import dev.savesync.mobile.domain.RootCapability
import dev.savesync.mobile.domain.RootSource
import dev.savesync.mobile.domain.SaveKind
import dev.savesync.mobile.domain.SlotKind
import dev.savesync.mobile.spi.PackageInventory
import dev.savesync.mobile.testing.MemoryFs
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * DraStic 适配器契约测试。
 *
 * 重点在四条会真正让用户丢档或误判的判据：
 * ① 骨架必须**两个子目录都命中**才算根——只有 `backup/` 的目录不许绑
 * ② 三类候选路径都要探（官方 / 中文渠道包 / Android/data）
 * ③ `.dsv` 与 `.dss` 同名要归到**同一个 gameId**，否则同一个游戏会被拆成两个
 * ④ 即时存档带版本标签、电池存档不带（`.dss` 跨版本读不出）
 */
class DrasticAdapterTest {

    private val home = "/storage/emulated/0"
    private val root = "$home/DraStic"
    private val pkg = "com.dsemu.drastic"

    private fun adapter(
        fs: MemoryFs,
        installed: List<String> = listOf(pkg),
    ) = DrasticAdapter(fs, FakeInventory(installed), home)

    private fun binding(
        path: String = root,
        capability: RootCapability = RootCapability.READ_WRITE,
    ) = RootBinding(
        emulatorId = DrasticAdapter.ID,
        rootKey = DrasticAdapter.ROOT_KEY,
        path = path,
        displayPath = path,
        source = RootSource.USER_SELECTED,
        capability = capability,
    )

    // ------------------------------------------------------------------ discover

    @Test
    fun `backup 与 savestates 都在时认出根目录`() = runBlocking<Unit> {
        val fs = MemoryFs().mkdir("$root/backup").mkdir("$root/savestates")

        val roots = adapter(fs).discover().single().roots

        assertEquals(1, roots.size)
        assertEquals(root, roots.single().path)
        assertTrue(roots.single().note!!.contains("backup"), "说明里要写清凭什么认出来的")
    }

    @Test
    fun `只有 backup 没有 savestates 的目录不算 DraStic 根`() = runBlocking<Unit> {
        // 别的模拟器/手游玩家的目录也可能叫 backup，单靠一个子目录认根太松
        val fs = MemoryFs().mkdir("$root/backup")

        assertTrue(adapter(fs).discover().single().roots.isEmpty())
    }

    @Test
    fun `中文渠道包的 DraSticCN 也能命中`() = runBlocking<Unit> {
        val fs = MemoryFs().mkdir("$home/DraSticCN/backup").mkdir("$home/DraSticCN/savestates")

        val roots = adapter(fs).discover().single().roots

        assertEquals(listOf("$home/DraSticCN"), roots.map { it.path })
    }

    @Test
    fun `两个落点同时存在时都返回 由用户确认`() = runBlocking<Unit> {
        val fs = MemoryFs()
            .mkdir("$home/DraStic/backup").mkdir("$home/DraStic/savestates")
            .mkdir("$home/DraSticCN/backup").mkdir("$home/DraSticCN/savestates")

        val roots = adapter(fs).discover().single().roots

        assertEquals(2, roots.size, "多命中不许替用户挑一个")
    }

    @Test
    fun `Android data 下的候选读不到时只是不命中 不抛异常`() = runBlocking<Unit> {
        val fs = MemoryFs()
        val roots = adapter(fs).discover().single().roots
        assertTrue(roots.isEmpty())
        assertTrue(
            adapter(fs).candidatePaths(adapter(fs).discover().single())
                .any { it.contains("Android/data/com.dsemu.drastic") },
            "找不到时要能说清找过哪儿，包括那个读不到的私有目录",
        )
    }

    @Test
    fun `没装 DraStic 时即使目录存在也不报已接入`() = runBlocking<Unit> {
        val fs = MemoryFs().mkdir("$root/backup").mkdir("$root/savestates")

        assertTrue(adapter(fs, installed = emptyList()).discover().isEmpty())
    }

    // ------------------------------------------------------------------ identify

    @Test
    fun `电池与即时存档归到同一个 gameId`() = runBlocking<Unit> {
        val fs = MemoryFs()
            .mkdir("$root/backup").mkdir("$root/savestates")
            .writeText("$root/backup/Pokemon White.dsv", "battery")
            .writeText("$root/savestates/Pokemon White.dss", "state")

        val slots = adapter(fs).identify(binding())

        assertEquals(2, slots.size)
        assertEquals(1, slots.map { it.game.gameId }.distinct().size, "同名 .dsv/.dss 是一个游戏")
        assertEquals("${GameIds.PLATFORM_NDS}:Pokemon White", slots.first().game.gameId)
    }

    @Test
    fun `电池存档是 FILE 且不带版本 即时存档带版本标签`() = runBlocking<Unit> {
        val fs = MemoryFs()
            .mkdir("$root/backup").mkdir("$root/savestates")
            .writeText("$root/backup/a.dsv", "b")
            .writeText("$root/savestates/a.dss", "s")

        val slots = adapter(fs).identify(binding())
        val battery = slots.single { it.saveKind == SaveKind.BATTERY }
        val state = slots.single { it.saveKind == SaveKind.STATE }

        assertEquals(SlotKind.FILE, battery.kind, "DraStic 两类存档都是单文件")
        assertNull(battery.variant, "电池存档不依赖版本，打标签只会让恢复页多一层筛选")
        assertEquals("dr-2.0", state.variant, "2.2.1.2 前后 .dss 互不兼容，必须带版本")
    }

    @Test
    fun `即时存档多存档位后缀归到同一个 gameId`() = runBlocking<Unit> {
        val fs = MemoryFs()
            .mkdir("$root/backup").mkdir("$root/savestates")
            .writeText("$root/savestates/a.dss", "1")
            .writeText("$root/savestates/a_1.dss", "2")

        val ids = adapter(fs).identify(binding()).map { it.game.gameId }.distinct()

        assertEquals(1, ids.size, "存档位 +1 不该多出一个'新游戏'")
    }

    @Test
    fun `隐藏文件与备份文件不算存档`() = runBlocking<Unit> {
        val fs = MemoryFs()
            .mkdir("$root/backup").mkdir("$root/savestates")
            .writeText("$root/backup/a.dsv", "ok")
            .writeText("$root/backup/.hidden.dsv", "x")
            .writeText("$root/backup/a.dsv.bak-1700000000000", "x")

        val slots = adapter(fs).identify(binding())

        assertEquals(1, slots.size)
        assertEquals("a.dsv", slots.single().relativePath.substringAfterLast('/'))
    }

    @Test
    fun `只读根不枚举槽位`() = runBlocking<Unit> {
        val fs = MemoryFs()
            .mkdir("$root/backup").mkdir("$root/savestates")
            .writeText("$root/backup/a.dsv", "ok")

        val slots = adapter(fs).identify(binding(capability = RootCapability.READ_ONLY))

        assertTrue(slots.isEmpty(), "枚举了会同步进模拟器读不到的地方")
    }

    @Test
    fun `不是本适配器的 rootKey 一律不枚举`() = runBlocking<Unit> {
        val fs = MemoryFs()
            .mkdir("$root/backup").mkdir("$root/savestates")
            .writeText("$root/backup/a.dsv", "ok")

        val other = binding().copy(rootKey = "memstick")

        assertTrue(adapter(fs).identify(other).isEmpty())
    }

    @Test
    fun `槽位路径相对根目录 便于换机后按同一结构写回`() = runBlocking<Unit> {
        val fs = MemoryFs()
            .mkdir("$root/backup").mkdir("$root/savestates")
            .writeText("$root/backup/a.dsv", "ok")

        val slot = adapter(fs).identify(binding()).single()

        assertEquals("backup/a.dsv", slot.relativePath)
        assertEquals(SaveKind.BATTERY, slot.saveKind)
    }

    // ------------------------------------------------------------------ writeBack

    @Test
    fun `写回单文件成功`() = runBlocking<Unit> {
        val fs = MemoryFs()
            .mkdir("$root/backup").mkdir("$root/savestates")
            .writeText("$root/backup/a.dsv", "old")
            .writeText("/tmp/new.dsv", "new")

        val slot = adapter(fs).identify(binding()).single()
        val r = adapter(fs).writeBack(slot, ResourceRef.FsPath("/tmp/new.dsv"))

        assertTrue(r.isSuccess)
        assertEquals("new", fs.files.getValue("$root/backup/a.dsv").decodeToString())
    }

    @Test
    fun `写回源是目录时失败 不猜`() = runBlocking<Unit> {
        val fs = MemoryFs()
            .mkdir("$root/backup").mkdir("$root/savestates").mkdir("/tmp/adir")
            .writeText("$root/backup/a.dsv", "old")

        val slot = adapter(fs).identify(binding()).single()
        val r = adapter(fs).writeBack(slot, ResourceRef.FsPath("/tmp/adir"))

        assertTrue(r.isFailure, "把目录塞进 .dsv 的位置，模拟器读到的就是坏档")
        assertEquals("old", fs.files.getValue("$root/backup/a.dsv").decodeToString(), "失败时不许动原文件")
    }

    // -------------------------------------------------------------------- 杂项

    @Test
    fun `saveKindOfSlot 按扩展名判定`() {
        val a = adapter(MemoryFs())

        assertEquals(SaveKind.STATE, a.saveKindOfSlot("savestates/a.dss"))
        assertEquals(SaveKind.BATTERY, a.saveKindOfSlot("backup/a.dsv"))
        assertEquals(SaveKind.STATE, a.saveKindOfSlot("savestates/A.DSS"), "扩展名大小写不敏感")
    }

    @Test
    fun `只认 com_dsemu_drastic 一个包名`() {
        assertEquals(listOf("com.dsemu.drastic"), adapter(MemoryFs()).packageNames)
    }

    private class FakeInventory(private val packages: List<String>) : PackageInventory {
        override suspend fun installed(): Map<String, String?> = packages.associateWith { "2.0" }
    }
}
