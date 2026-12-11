package dev.savesync.mobile.emulator

import dev.savesync.mobile.domain.ResourceRef
import dev.savesync.mobile.domain.RootBinding
import dev.savesync.mobile.domain.RootCapability
import dev.savesync.mobile.domain.RootSource
import dev.savesync.mobile.domain.SaveKind
import dev.savesync.mobile.spi.PackageInventory
import dev.savesync.mobile.testing.MemoryFs
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * RetroArch 适配器契约测试（§5.7 v1.11 修正）。
 *
 * 最重要的一条：**core 必须进 gameId**。原文档写成 `saves/<ROM名>.srm`，漏了 core 层，
 * 按那个实现会把 `snes9x` 当成游戏名，整台机器的存档身份全部错位。
 */
class RetroArchAdapterTest {

    private val home = "/storage/emulated/0"
    private val saves = "$home/RetroArch/saves"
    private val states = "$home/RetroArch/states"
    private val pkg = "com.retroarch.aarch64"

    private fun adapter(
        fs: MemoryFs,
        installed: List<String> = listOf(pkg),
    ) = RetroArchAdapter(fs, FakeInventory(installed), home)

    // ------------------------------------------------------------------ identify

    @Test
    fun `分层布局的 gameId 带 core`() = runBlocking<Unit> {
        val fs = MemoryFs().write("$saves/snes9x/Super Mario World.srm", ByteArray(8), mtime = 42)

        val slot = adapter(fs).identify(binding()).single()

        assertEquals("retroarch:snes9x/Super Mario World", slot.game.gameId)
        assertEquals("Super Mario World", slot.game.displayName, "显示名就是文件名去扩展名")
        assertEquals("snes9x/Super Mario World.srm", slot.relativePath)
        assertEquals(SaveKind.BATTERY, slot.saveKind)
        assertEquals(42L, slot.modifiedAt)
    }

    @Test
    fun `扁平布局的 core 段为 _flat`() = runBlocking<Unit> {
        val fs = MemoryFs().write("$saves/Super Mario World.srm", ByteArray(8))

        val slot = adapter(fs).identify(binding()).single()

        assertEquals("retroarch:_flat/Super Mario World", slot.game.gameId)
        assertEquals("Super Mario World.srm", slot.relativePath)
    }

    @Test
    fun `两种布局共存时都能认出来`() = runBlocking<Unit> {
        val fs = MemoryFs()
            .write("$saves/snes9x/Super Mario World.srm", ByteArray(8))
            .write("$saves/Pokemon Emerald.srm", ByteArray(8))

        val ids = adapter(fs).identify(binding()).map { it.game.gameId }.toSet()

        assertEquals(
            setOf("retroarch:snes9x/Super Mario World", "retroarch:_flat/Pokemon Emerald"),
            ids,
        )
    }

    @Test
    fun `电池存档与即时存档是两个槽位`() = runBlocking<Unit> {
        val fs = MemoryFs()
            .write("$saves/mgba/Pokemon Emerald.srm", ByteArray(8))
            .write("$saves/mgba/Pokemon Emerald.state", ByteArray(8))
            .write("$saves/mgba/Pokemon Emerald.state.auto", ByteArray(8))

        val slots = adapter(fs).identify(binding())

        assertEquals(3, slots.size)
        assertEquals(setOf("retroarch:mgba/Pokemon Emerald"), slots.map { it.game.gameId }.toSet())
        assertEquals(1, slots.count { it.saveKind == SaveKind.BATTERY })
        assertEquals(2, slots.count { it.saveKind == SaveKind.STATE })
        assertTrue(slots.filter { it.saveKind == SaveKind.STATE }.all { !it.saveKind.portable })
        // v1.45：即时存档带核心版本段（恢复时按它分组），电池存档不带
        assertTrue(slots.filter { it.saveKind == SaveKind.STATE }.all { it.variant == "ra-mgba" })
        assertTrue(slots.filter { it.saveKind == SaveKind.BATTERY }.all { it.variant == null })
    }

    @Test
    fun `非存档文件与隐藏文件一律忽略`() = runBlocking<Unit> {
        val fs = MemoryFs()
            .write("$saves/snes9x/Game.srm", ByteArray(8))
            .write("$saves/snes9x/Game.rtc", ByteArray(8))
            .write("$saves/snes9x/Game.state.png", ByteArray(8))
            .write("$saves/.nomedia", ByteArray(0))

        val slots = adapter(fs).identify(binding())

        assertEquals(1, slots.size, "只认 .srm/.sav 与 .state*：${slots.map { it.relativePath }}")
        assertEquals("retroarch:snes9x/Game", slots.single().game.gameId)
    }

    @Test
    fun `sav 扩展名也是电池存档`() = runBlocking<Unit> {
        val fs = MemoryFs().write("$saves/snes9x/Old Game.sav", ByteArray(8))

        val slot = adapter(fs).identify(binding()).single()

        assertEquals(SaveKind.BATTERY, slot.saveKind)
        assertEquals("retroarch:snes9x/Old Game", slot.game.gameId)
    }

    @Test
    fun `只读根不枚举槽位`() = runBlocking<Unit> {
        val fs = MemoryFs().write("$saves/snes9x/Game.srm", ByteArray(8))

        assertTrue(adapter(fs).identify(binding(RootCapability.READ_ONLY)).isEmpty())
    }

    // ------------------------------------------------------------------ discover

    @Test
    fun `读到 retroarch_cfg 的 savefile_directory 时用它`() = runBlocking<Unit> {
        val custom = "$home/MySaves"
        val fs = MemoryFs()
            .mkdir("$saves")
            .mkdir(custom)
            .writeText(
                "$home/Android/data/$pkg/files/retroarch.cfg",
                """
                # 注释行不该被当成配置
                video_vsync = "true"
                savefile_directory = "$custom"
                sort_savefiles_enable = "true"
                """.trimIndent(),
            )

        val root = adapter(fs).discover().single().roots.first { it.rootKey == "saves" }

        assertEquals(custom, root.path)
        assertEquals(RootSource.DETECTED, root.source)
    }

    @Test
    fun `savefile_directory 为 default 时不用它`() = runBlocking<Unit> {
        val fs = MemoryFs()
            .mkdir(saves)
            .writeText("$home/Android/data/$pkg/files/retroarch.cfg", "savefile_directory = \"default\"")

        val root = adapter(fs).discover().single().roots.first { it.rootKey == "saves" }

        assertEquals(RootSource.DEFAULT, root.source, "default 表示没设过，退回默认模板")
        assertEquals(saves, root.path)
    }

    @Test
    fun `存档目录存在但没有骨架时要提示确认`() = runBlocking<Unit> {
        val fs = MemoryFs().mkdir(saves)

        val root = adapter(fs).discover().single().roots.first { it.rootKey == "saves" }

        assertEquals(RootSource.DEFAULT, root.source)
        assertTrue(root.note != null, "空目录无法自证是 RA 的存档目录")
    }

    @Test
    fun `没装 RetroArch 时返回空`() = runBlocking<Unit> {
        val fs = MemoryFs().mkdir(saves)

        assertTrue(adapter(fs, installed = emptyList()).discover().isEmpty())
    }

    // ------------------------------------------------------------------ states 根（v1.46）

    @Test
    fun `saves 与 states 各是一个根`() = runBlocking<Unit> {
        // 真机形态：RetroArch/saves 与 RetroArch/states 是兄弟目录，即时存档在后者
        val fs = MemoryFs().mkdir(saves).mkdir(states)

        val roots = adapter(fs).discover().single().roots

        assertEquals(listOf("saves", "states"), roots.map { it.rootKey }, "存档在前，即时存档在后")
        assertEquals(listOf(saves, states), roots.map { it.path })
        // 两个根都没有骨架可验：都要请用户确认，不能静默采用
        assertTrue(roots.all { it.note != null })
    }

    @Test
    fun `states 目录不存在时只给 saves 一个候选`() = runBlocking<Unit> {
        val fs = MemoryFs().mkdir(saves)

        val roots = adapter(fs).discover().single().roots

        assertEquals(listOf("saves"), roots.map { it.rootKey }, "没建过即时存档就不该凭空多一个根")
    }

    @Test
    fun `一个根都没找到时报出两个根的默认位置`() = runBlocking<Unit> {
        // 新机：RetroArch 装了但从没启动过，saves/ 与 states/ 都还不存在
        val fs = MemoryFs()
        val a = adapter(fs)
        val instance = a.discover().single()

        assertTrue(a.locate(instance).isEmpty())
        assertEquals(listOf(saves, states), a.candidatePaths(instance))
        assertTrue(fs.files.keys.none { it.startsWith("$home/RetroArch") }, "只报位置，不建目录")
    }

    @Test
    fun `配置里写死的路径排在 hint 前面`() = runBlocking<Unit> {
        // 存档被指到别处（SD 卡 / 自定目录）正是"我存过档却找不到"的主因
        val custom = "$home/MySaves"
        val fs = MemoryFs().writeText(
            "$home/Android/data/$pkg/files/retroarch.cfg",
            """savefile_directory = "$custom"""" + "\n",
        )
        val a = adapter(fs)

        val paths = a.candidatePaths(a.discover().single())

        assertEquals(custom, paths.first(), "配置里写的才是它真正会写的位置")
        assertEquals(listOf(custom, saves, states), paths)
    }

    @Test
    fun `配置里的 savestate_directory 生效`() = runBlocking<Unit> {
        val custom = "$home/MyStates"
        val fs = MemoryFs()
            .mkdir(saves)
            .mkdir(custom)
            .writeText(
                "$home/Android/data/$pkg/files/retroarch.cfg",
                """
                savefile_directory = "default"
                savestate_directory = "$custom"
                """.trimIndent(),
            )

        val roots = adapter(fs).discover().single().roots
        val statesRoot = roots.first { it.rootKey == "states" }

        assertEquals(custom, statesRoot.path)
        assertEquals(RootSource.DETECTED, statesRoot.source)
    }

    @Test
    fun `states 根只认即时存档 混进来的电池存档不算槽位`() = runBlocking<Unit> {
        // 若把 states/ 里的 .srm 也认成电池存档，它会与 saves/ 下同名的槽位抢
        // 同一个 (gameId, slotPath)：两条绑定各说各的"已同步"，云端只有一份
        val fs = MemoryFs()
            .write("$states/mgba/Pokemon Emerald.state", ByteArray(8))
            .write("$states/mgba/Pokemon Emerald.srm", ByteArray(8))

        val slots = adapter(fs).identify(binding(rootKey = "states", path = states))

        assertEquals(listOf("mgba/Pokemon Emerald.state"), slots.map { it.relativePath })
        assertEquals(SaveKind.STATE, slots.single().saveKind)
        assertEquals("ra-mgba", slots.single().variant)
    }

    @Test
    fun `同一个游戏的两份存档分居两个根 互不遮挡`() = runBlocking<Unit> {
        val fs = MemoryFs()
            .write("$saves/mgba/Pokemon Emerald.srm", ByteArray(8))
            .write("$states/mgba/Pokemon Emerald.state", ByteArray(8))
        val a = adapter(fs)

        val battery = a.identify(binding(rootKey = "saves", path = saves))
        val state = a.identify(binding(rootKey = "states", path = states))

        // gameId 相同是对的：一个游戏就是一份身份；靠 slotPath 区分两个槽位
        assertEquals("retroarch:mgba/Pokemon Emerald", battery.single().game.gameId)
        assertEquals(battery.single().game.gameId, state.single().game.gameId)
        assertEquals("mgba/Pokemon Emerald.srm", battery.single().relativePath)
        assertEquals("mgba/Pokemon Emerald.state", state.single().relativePath)
    }

    @Test
    fun `按扩展名报槽位种类`() {
        // 恢复页拿它把同一台模拟器拆成两张卡；判据必须与 identify() 一致，
        // 否则会出现"扫描时是即时存档、恢复页当成游戏存档"的错位
        val a = adapter(MemoryFs())

        assertEquals(SaveKind.STATE, a.saveKindOfSlot("mgba/Pokemon.state"))
        assertEquals(SaveKind.STATE, a.saveKindOfSlot("mgba/Pokemon.state.auto"))
        assertEquals(SaveKind.BATTERY, a.saveKindOfSlot("mgba/Pokemon.srm"))
        assertEquals(SaveKind.BATTERY, a.saveKindOfSlot("snes9x/Super Mario World.sav"))
    }

    // ------------------------------------------------------------------ writeBack

    @Test
    fun `单文件写回覆盖目标`() = runBlocking<Unit> {
        val fs = MemoryFs()
            .write("$saves/snes9x/Game.srm", byteArrayOf(1))
            .write("/cache/dl.sav", byteArrayOf(2, 3))

        val slot = adapter(fs).identify(binding()).single()
        val result = adapter(fs).writeBack(slot, ResourceRef.FsPath("/cache/dl.sav"))

        assertTrue(result.isSuccess, "$result")
        assertEquals(listOf<Byte>(2, 3), fs.readBytes("$saves/snes9x/Game.srm")!!.toList())
    }

    // -------------------------------------------------------------------- helpers

    @Test
    fun `备份目录不会被当成 core`() = runBlocking<Unit> {
        // v1.41 起备份目录叫 savesync-bak，不再靠点开头隐藏。不点名跳过的话它就是一个 core：
        // 里面的 .srm 副本会变成"游戏"，同步时把备份当存档传上云
        val fs = MemoryFs()
            .write("$saves/snes9x/Game.srm", ByteArray(8))
            .write("$saves/savesync-bak/Game.srm", ByteArray(8))
            .write("$saves/.savesync-bak/Old.srm", ByteArray(8))

        val slots = adapter(fs).identify(binding())

        assertEquals(
            listOf("snes9x/Game.srm"),
            slots.map { it.relativePath },
            "备份目录（新旧两个名字）都不能出槽位",
        )
    }

    private fun binding(
        capability: RootCapability = RootCapability.READ_WRITE,
        rootKey: String = "saves",
        path: String = saves,
    ) = RootBinding(
        emulatorId = "retroarch",
        rootKey = rootKey,
        path = path,
        displayPath = "RetroArch/$rootKey",
        source = RootSource.USER_SELECTED,
        capability = capability,
    )

    private class FakeInventory(private val packages: List<String>) : PackageInventory {
        override suspend fun installed(): Map<String, String?> = packages.associateWith { "1.22.2" }
    }
}
