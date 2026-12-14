package dev.savesync.mobile.emulator

import dev.savesync.mobile.domain.GameIds
import dev.savesync.mobile.domain.ResourceRef
import dev.savesync.mobile.domain.RootBinding
import dev.savesync.mobile.domain.RootCapability
import dev.savesync.mobile.domain.RootSource
import dev.savesync.mobile.domain.SaveKind
import dev.savesync.mobile.domain.SaveVariant
import dev.savesync.mobile.domain.SlotKind
import dev.savesync.mobile.spi.EmulatorInstance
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
 * DuckStation（PS1）适配器契约测试。
 *
 * 判据来自 2026-12-14 razr 2022 真机实测的落盘形态：
 * - 根固定 `/storage/emulated/0/duckstation`（Android 版路径不可配置）
 * - `memcards/<游戏标题>_1.mcd`（每游戏一张 128 KB 卡，默认）/ `shared_card_1.mcd`（共享卡）
 * - `savestates/<序列号>_1.sav` 与 `<序列号>_resume.sav`（退出时自动存的 resume 档）
 *
 * 重点在会真正让用户丢档或误判的判据：一文件一槽位、`_1`/`_resume` 后缀不拆游戏、
 * 只认两个子目录 + 对应扩展名（恢复闸门与写回共用同一判据）。
 */
class DuckStationAdapterTest {

    private val home = "/storage/emulated/0"
    private val root = "$home/duckstation"
    private val pkg = "com.github.stenzek.duckstation"
    private val version = "0.1-4582"

    private fun adapter(
        fs: MemoryFs,
        installed: List<String> = listOf(pkg),
    ) = DuckStationAdapter(fs, FakeInventory(installed), home)

    private fun binding(
        path: String = root,
        capability: RootCapability = RootCapability.READ_WRITE,
    ) = RootBinding(
        emulatorId = DuckStationAdapter.ID,
        rootKey = DuckStationAdapter.ROOT_KEY,
        path = path,
        displayPath = path,
        source = RootSource.USER_SELECTED,
        capability = capability,
    )

    private fun fsWithDirs() = MemoryFs().mkdir("$root/memcards").mkdir("$root/savestates")

    // ------------------------------------------------------------------ discover / locate

    @Test
    fun `装了 DuckStation 且用户目录存在时认出根目录`() = runBlocking<Unit> {
        val fs = fsWithDirs()

        val roots = adapter(fs).discover().single().roots

        assertEquals(1, roots.size)
        assertEquals(root, roots.single().path)
        assertFalse(roots.single().note?.contains("Android/data") == true, "路径固定，不存在私有落点候选")
    }

    @Test
    fun `没装 DuckStation 时即使目录存在也不报已接入`() = runBlocking<Unit> {
        val fs = fsWithDirs()

        assertTrue(adapter(fs, installed = emptyList()).discover().isEmpty())
    }

    @Test
    fun `装了就报实例 即使用户目录还没生成`() = runBlocking<Unit> {
        val fs = MemoryFs()

        val inst = adapter(fs).discover().single()

        assertEquals("DuckStation", inst.displayName)
        assertEquals(pkg, inst.packageName)
        assertTrue(inst.roots.isEmpty(), "目录不存在时不能瞎绑一个")
    }

    @Test
    fun `找不到时候选路径只报固定的 duckstation 目录`() = runBlocking<Unit> {
        val a = adapter(MemoryFs())
        val paths = a.candidatePaths(a.discover().single())

        assertEquals(listOf(root), paths)
        assertTrue(paths.none { it.contains("Android/data") }, "不编造 Android/data 候选")
    }

    @Test
    fun `用户确认过的绑定优先于默认探测`() = runBlocking<Unit> {
        val fs = fsWithDirs()
        val custom = RootBinding(
            emulatorId = DuckStationAdapter.ID,
            rootKey = DuckStationAdapter.ROOT_KEY,
            path = "/storage/ABCD-1234/duckstation",
            displayPath = "/storage/ABCD-1234/duckstation",
            source = RootSource.USER_SELECTED,
            capability = RootCapability.READ_WRITE,
        )
        val inst = EmulatorInstance(DuckStationAdapter.ID, pkg, "DuckStation", version, roots = listOf(custom))

        assertEquals(listOf(custom), adapter(fs).locate(inst))
    }

    // ------------------------------------------------------------------ 归一

    @Test
    fun `指到 memcards 或 savestates 或存档文件上都能上跳到数据根`() = runBlocking<Unit> {
        val fs = fsWithDirs().writeText("$root/memcards/a_1.mcd", "mcd")

        val a = adapter(fs)

        assertEquals(root, a.resolveRoot("$root/memcards"))
        assertEquals(root, a.resolveRoot("$root/savestates"))
        assertEquals(root, a.resolveRoot("$root/memcards/a_1.mcd"))
        assertEquals(RootPath.Resolved(root), a.normalizeRootPath("$root/memcards"))
        assertEquals(RootPath.Unchanged, a.normalizeRootPath(root))
    }

    @Test
    fun `上跳目标不存在时不伪造路径`() = runBlocking<Unit> {
        val a = adapter(MemoryFs())

        assertNull(a.resolveRoot("$root/memcards"))
        assertEquals(RootPath.Unchanged, a.normalizeRootPath("$root/memcards"))
    }

    // ------------------------------------------------------------------ identify

    @Test
    fun `真机形态 记忆卡与即时存档都是一文件一槽位`() = runBlocking<Unit> {
        val fs = fsWithDirs()
            .writeText("$root/memcards/Akumajou Dracula X - Gekka no Yasoukyoku (Japan)_1.mcd", "card")
            .writeText("$root/savestates/SLPM-86023_1.sav", "state")
            .writeText("$root/savestates/SLPM-86023_resume.sav", "resume")

        val slots = adapter(fs).identify(binding())

        assertEquals(3, slots.size)
        assertTrue(slots.all { it.kind == SlotKind.FILE }, "DuckStation 两类存档都是单文件槽位")
        val card = slots.single { it.relativePath.startsWith("memcards/") }
        val states = slots.filter { it.relativePath.startsWith("savestates/") }
        assertEquals(2, states.size)
        assertEquals("memcards/Akumajou Dracula X - Gekka no Yasoukyoku (Japan)_1.mcd", card.relativePath)
        assertEquals("savestates/SLPM-86023_1.sav", states.first().relativePath)
        assertEquals(SaveKind.BATTERY, card.saveKind)
        assertNull(card.variant, "128 KB 记忆卡镜像与模拟器版本无关")
        assertTrue(states.all { it.saveKind == SaveKind.STATE })
        assertTrue(states.all { it.variant == "duck-0.1_4582" }, "快照要带 DuckStation 版本段")
    }

    @Test
    fun `存档位与 resume 后缀归到同一个 gameId`() = runBlocking<Unit> {
        val fs = fsWithDirs()
            .writeText("$root/savestates/SLPM-86023_1.sav", "1")
            .writeText("$root/savestates/SLPM-86023_2.sav", "2")
            .writeText("$root/savestates/SLPM-86023_resume.sav", "r")
            .writeText("$root/memcards/shared_card_1.mcd", "c1")
            .writeText("$root/memcards/shared_card_2.mcd", "c2")

        val slots = adapter(fs).identify(binding())

        val stateIds = slots.filter { it.saveKind == SaveKind.STATE }.map { it.game.gameId }.distinct()
        val cardIds = slots.filter { it.saveKind == SaveKind.BATTERY }.map { it.game.gameId }.distinct()
        assertEquals(listOf("ps1:SLPM-86023"), stateIds, "_1/_2/_resume 是一个游戏")
        assertEquals(listOf("ps1:shared_card"), cardIds, "共享卡 1/2 槽仍是整卡，但同属一个 gameId")
    }

    @Test
    fun `每游戏记忆卡去掉卡槽号后 gameId 是游戏标题`() = runBlocking<Unit> {
        val fs = fsWithDirs()
            .writeText("$root/memcards/Akumajou Dracula X - Gekka no Yasoukyoku (Japan)_1.mcd", "card")

        val slot = adapter(fs).identify(binding()).single()

        assertEquals("ps1:Akumajou Dracula X - Gekka no Yasoukyoku (Japan)", slot.game.gameId)
        assertEquals("Akumajou Dracula X - Gekka no Yasoukyoku (Japan)", slot.game.displayName)
        assertEquals(GameIds.PLATFORM_PS1, slot.game.platform)
    }

    @Test
    fun `隐藏文件 非对应扩展名 与子目录都不算槽位`() = runBlocking<Unit> {
        val fs = fsWithDirs()
            .writeText("$root/memcards/a_1.mcd", "ok")
            .writeText("$root/memcards/.hidden_1.mcd", "x")
            .writeText("$root/memcards/a_1.mcd.bak-1700000000000", "x")
            .writeText("$root/memcards/notacard.sav", "wrong dir ext")
            .writeText("$root/savestates/notastate.mcd", "wrong dir ext")
            .mkdir("$root/savestates/subdir_1.sav")
            .writeText("$root/bios/scph5501.bin", "bios")

        val slots = adapter(fs).identify(binding())

        assertEquals(listOf("memcards/a_1.mcd"), slots.map { it.relativePath })
    }

    @Test
    fun `只读根不枚举槽位`() = runBlocking<Unit> {
        val fs = fsWithDirs().writeText("$root/memcards/a_1.mcd", "ok")

        assertTrue(adapter(fs).identify(binding(capability = RootCapability.READ_ONLY)).isEmpty())
    }

    @Test
    fun `不是本适配器的 rootKey 一律不枚举`() = runBlocking<Unit> {
        val fs = fsWithDirs().writeText("$root/memcards/a_1.mcd", "ok")

        assertTrue(adapter(fs).identify(binding().copy(rootKey = "ARMSX2")).isEmpty())
    }

    @Test
    fun `空目录不产槽位`() = runBlocking<Unit> {
        assertTrue(adapter(fsWithDirs()).identify(binding()).isEmpty())
    }

    // ------------------------------------------------------------------ writeBack

    @Test
    fun `写回单文件成功 保留原文件名`() = runBlocking<Unit> {
        val fs = fsWithDirs()
            .writeText("$root/savestates/SLPM-86023_1.sav", "old")
            .writeText("/tmp/new.sav", "new")

        val slot = adapter(fs).identify(binding()).single()
        val r = adapter(fs).writeBack(slot, ResourceRef.FsPath("/tmp/new.sav"))

        assertTrue(r.isSuccess)
        assertEquals("new", fs.files.getValue("$root/savestates/SLPM-86023_1.sav").decodeToString())
    }

    @Test
    fun `写回源是目录时失败 不猜`() = runBlocking<Unit> {
        val fs = fsWithDirs()
            .mkdir("/tmp/adir")
            .writeText("$root/memcards/a_1.mcd", "old")

        val slot = adapter(fs).identify(binding()).single()
        val r = adapter(fs).writeBack(slot, ResourceRef.FsPath("/tmp/adir"))

        assertTrue(r.isFailure)
        assertEquals("old", fs.files.getValue("$root/memcards/a_1.mcd").decodeToString())
    }

    @Test
    fun `路径不在白名单的槽位拒绝写入`() = runBlocking<Unit> {
        val fs = fsWithDirs()
            .writeText("$root/bios/x.mcd", "x")
            .writeText("/tmp/new.mcd", "new")
        val slot = dev.savesync.mobile.domain.SaveSlot(
            game = dev.savesync.mobile.domain.GameIdentity(
                platform = GameIds.PLATFORM_PS1,
                gameId = "ps1:x",
                displayName = "x",
                sourceEmulator = DuckStationAdapter.ID,
            ),
            kind = SlotKind.FILE,
            relativePath = "bios/x.mcd",
            checksum = "",
            sizeBytes = 1,
            modifiedAt = 0,
            localRef = ResourceRef.FsPath("$root/bios/x.mcd"),
            saveKind = SaveKind.BATTERY,
        )

        val r = adapter(fs).writeBack(slot, ResourceRef.FsPath("/tmp/new.mcd"))

        assertTrue(r.isFailure, "往 bios/ 写是往程序目录里塞文件，不是存档")
        assertEquals("x", fs.files.getValue("$root/bios/x.mcd").decodeToString(), "失败时不动原文件")
    }

    @Test
    fun `恢复闸门只放行两个子目录下对应扩展名的单文件`() {
        val a = adapter(MemoryFs())

        assertNull(a.restoreBlockerOfSlot("memcards/a_1.mcd"))
        assertNull(a.restoreBlockerOfSlot("savestates/SLPM-86023_1.sav"))
        assertNull(a.restoreBlockerOfSlot("savestates/SLPM-86023_resume.sav"))

        assertNotNull(a.restoreBlockerOfSlot("memcards/a_1.sav"), "卡片目录里的 .sav 是错放")
        assertNotNull(a.restoreBlockerOfSlot("savestates/a_1.mcd"), "快照目录里的 .mcd 是错放")
        assertNotNull(a.restoreBlockerOfSlot("bios/scph5501.bin"))
        assertNotNull(a.restoreBlockerOfSlot("memcards/sub/a_1.mcd"), "子目录不接受")
        assertNotNull(a.restoreBlockerOfSlot("../memcards/a_1.mcd"))
        assertNotNull(a.restoreBlockerOfSlot("memcards/.hidden_1.mcd"))
    }

    // ------------------------------------------------------------------ 槽位属性 / 版本段

    @Test
    fun `槽位属性按目录判定`() {
        val a = adapter(MemoryFs())

        assertEquals(DuckStationAdapter.ROOT_KEY, a.rootKeyOfSlot("memcards/a_1.mcd"))
        assertEquals(DuckStationAdapter.ROOT_KEY, a.rootKeyOfSlot("savestates/a_1.sav"))
        assertNull(a.rootKeyOfSlot("bios/a.bin"))
        assertEquals(SaveKind.BATTERY, a.saveKindOfSlot("memcards/a_1.mcd"))
        assertEquals(SaveKind.STATE, a.saveKindOfSlot("savestates/a_1.sav"))
    }

    @Test
    fun `只有即时存档打版本段 记忆卡不打`() = runBlocking<Unit> {
        val a = adapter(MemoryFs())

        assertNull(a.variantFor("ps1:a", "memcards/a_1.mcd"))
        assertEquals("duck-0.1_4582", a.variantFor("ps1:SLPM-86023", "savestates/SLPM-86023_1.sav"))
        assertEquals("DuckStation 0.1_4582", SaveVariant.variantLabel("duck-0.1_4582"))
        assertEquals("DuckStation 版本未知", SaveVariant.variantLabel("duck-unknown"))
    }

    @Test
    fun `rootNotice 三种空态分开说`() = runBlocking<Unit> {
        val a = adapter(MemoryFs())

        val empty = a.rootNotice(binding())
        assertNull(empty, "目录不存在时不报账")

        val fs0 = fsWithDirs()
        assertTrue(adapter(fs0).rootNotice(binding())!!.contains("还没有 PS1 存档"))

        val fs1 = fsWithDirs().writeText("$root/memcards/a_1.mcd", "c")
        assertTrue(adapter(fs1).rootNotice(binding())!!.contains("没找到即时存档"))

        val fs2 = fsWithDirs().writeText("$root/savestates/SLPM-86023_1.sav", "s")
        assertTrue(adapter(fs2).rootNotice(binding())!!.contains("没找到记忆卡"))

        val fs3 = fsWithDirs()
            .writeText("$root/memcards/a_1.mcd", "c")
            .writeText("$root/savestates/SLPM-86023_1.sav", "s")
        assertNull(adapter(fs3).rootNotice(binding()))
    }

    @Test
    fun `显示名与包名登记`() {
        val a = adapter(MemoryFs())

        assertEquals(listOf("com.github.stenzek.duckstation"), a.packageNames)
        assertEquals("DuckStation", EmulatorNames.of("duckstation"))
    }

    private class FakeInventory(private val packages: List<String>) : PackageInventory {
        override suspend fun installed(): Map<String, String?> = packages.associateWith { "0.1-4582" }
    }
}
