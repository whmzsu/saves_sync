package dev.savesync.mobile.emulator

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
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * melonDS 适配器契约测试。
 *
 * 这个适配器和前三家的根本差别是**根目录里躺着 ROM**，所以测试重点不是"能不能读到"，
 * 而是"会不会碰到不该碰的东西"：
 *
 * ① 只认同名配对的 `.sav`（`Game.gba` + `Game.sav` 不许被当成 NDS）
 * ② 写回白名单只有 `.sav` / `.ml0`-`.ml8`，改成 `.nds` 必须失败且原文件不动
 * ③ `.sav` 与 `.mlN` 同属一个 `melonds:` gameId，但版本标签只给即时存档
 * ④ 子目录里的 ROM 也要递归找到（melonDS 的 parentTreeUri 是 ROM 直接所在目录）
 */
class MelonDsAdapterTest {

    private val home = "/storage/emulated/0"
    private val roms = "$home/Roms/NDS"
    private val pkg = "me.magnum.melonds"

    private fun adapter(
        fs: MemoryFs,
        installed: List<String> = listOf(pkg),
    ) = MelonDsAdapter(fs, FakeInventory(installed), home)

    private fun binding(
        path: String = roms,
        capability: RootCapability = RootCapability.READ_WRITE,
    ) = RootBinding(
        emulatorId = MelonDsAdapter.ID,
        rootKey = MelonDsAdapter.ROOT_KEY,
        path = path,
        displayPath = path,
        source = RootSource.USER_SELECTED,
        capability = capability,
    )

    private fun romAndSave(fs: MemoryFs, stem: String, dir: String = roms): MemoryFs =
        fs.write("$dir/$stem.nds", ByteArray(16)).write("$dir/$stem.sav", ByteArray(8) { 1 })

    // ------------------------------------------------------------------ discover

    @Test
    fun `同名 ROM 与 sav 配对时认出 ROM 目录`() = runBlocking<Unit> {
        val fs = romAndSave(MemoryFs(), "Pokemon")

        val roots = adapter(fs).discover().single().roots

        assertEquals(1, roots.size)
        assertEquals(roms, roots.single().path)
        assertTrue(roots.single().note!!.contains("sav"), "说明里要写清判据是 .sav 与同名 ROM")
    }

    @Test
    fun `只有 ROM 没有存档的目录不算命中`() = runBlocking<Unit> {
        // 只玩过模拟器没存过档、或者这根本不是 melonDS 的目录——列出来只会给用户一堆空候选
        val fs = MemoryFs().write("$roms/Zelda.nds", ByteArray(16))

        assertTrue(adapter(fs).discover().single().roots.isEmpty())
    }

    @Test
    fun `有 ml 即时存档时说明里点出更强证据`() = runBlocking<Unit> {
        val fs = romAndSave(MemoryFs(), "Pokemon").write("$roms/Pokemon.ml0", ByteArray(32))

        val note = adapter(fs).discover().single().roots.single().note!!

        assertTrue(note.contains("ml"), "有 .mlN 是铁证（只有 melonDS 用这个扩展名），说明要讲出来")
    }

    @Test
    fun `没装 melonDS 时即使目录存在也不报已接入`() = runBlocking<Unit> {
        val fs = romAndSave(MemoryFs(), "Pokemon")

        assertTrue(adapter(fs, installed = emptyList()).discover().isEmpty())
    }

    @Test
    fun `子目录里的 ROM 也能递归命中`() = runBlocking<Unit> {
        // melonDS 的 parentTreeUri 是 ROM 直接所在目录，用户按游戏分子目录很常见
        val fs = romAndSave(MemoryFs(), "Pokemon", "$roms/Pokemon")

        val roots = adapter(fs).discover().single().roots

        assertEquals(listOf(roms), roots.map { it.path })
    }

    @Test
    fun `已经确认过的根优先于重新探测`() = runBlocking<Unit> {
        // SD 卡上的目录不在 hintDirs 里，重扫时不能退回默认位置
        val sd = "/storage/9C33-6BBD/Roms/NDS"
        val fs = romAndSave(MemoryFs(), "Pokemon", sd)
        val instance = adapter(fs).discover().single().copy(roots = listOf(binding(sd)))

        val roots = adapter(fs).locate(instance)

        assertEquals(listOf(sd), roots.map { it.path })
    }

    // ------------------------------------------------------------------ identify

    @Test
    fun `sav 与 ml 归到同一个 gameId 且只有即时存档带版本标签`() = runBlocking<Unit> {
        val fs = romAndSave(MemoryFs(), "Pokemon")
            .write("$roms/Pokemon.ml0", ByteArray(32))
            .write("$roms/Pokemon.ml3", ByteArray(32))

        val slots = adapter(fs).identify(binding())

        assertEquals(3, slots.size)
        assertEquals(setOf("melonds:Pokemon"), slots.map { it.game.gameId }.toSet())
        val battery = slots.single { it.saveKind == SaveKind.BATTERY }
        assertEquals(SlotKind.FILE, battery.kind)
        assertEquals(null, battery.variant, ".sav 是裸 SRAM，不该带版本段")
        val states = slots.filter { it.saveKind == SaveKind.STATE }
        assertEquals(2, states.size)
        assertTrue(states.all { it.variant == "ml-2.0" }, "即时存档要带 melonDS 版本，实际 ${states.map { it.variant }}")
    }

    @Test
    fun `ROM 目录里没有同名 ROM 的孤儿 sav 不参与同步`() = runBlocking<Unit> {
        // 目录里还有别的 ROM（ROM 旁模式）→ 只认同名配对，孤儿 sav 不认
        val fs = MemoryFs()
            .write("$roms/Pokemon.nds", ByteArray(16))
            .write("$roms/Leftover.sav", ByteArray(8))

        assertEquals(
            emptyList(),
            adapter(fs).identify(binding()).map { it.game.gameId },
        )
    }

    @Test
    fun `独立存档目录里全部 sav 与 ml 都认且 gameId 按文件名`() = runBlocking<Unit> {
        // 关掉 Save next to ROM file + sram_dir 指向这里：目录里没有任何 ROM
        val fs = MemoryFs()
            .write("$home/melonDS/saves/Pokemon.sav", ByteArray(8))
            .write("$home/melonDS/saves/Pokemon.ml0", ByteArray(32))
            .write("$home/melonDS/saves/Zelda.sav", ByteArray(8))
        val standalone = binding("$home/melonDS/saves")

        val slots = adapter(fs).identify(standalone)

        assertEquals(
            setOf("melonds:Pokemon", "melonds:Zelda"),
            slots.map { it.game.gameId }.toSet(),
        )
        assertEquals(3, slots.size)
        assertTrue(slots.single { it.relativePath == "Pokemon.ml0" }.saveKind == SaveKind.STATE)
        assertTrue(slots.single { it.relativePath == "Pokemon.sav" }.saveKind == SaveKind.BATTERY)
    }

    @Test
    fun `独立存档目录的子目录存档也认`() = runBlocking<Unit> {
        // 用户按游戏分子目录放 .sav，仍然没有任何 ROM
        val fs = MemoryFs()
            .write("$home/melonDS/saves/Pokemon/Pokemon.sav", ByteArray(8))
            .write("$home/melonDS/saves/Pokemon/Pokemon.ml3", ByteArray(32))

        val slots = adapter(fs).identify(binding("$home/melonDS/saves"))

        assertEquals(2, slots.size)
        assertEquals(setOf("melonds:Pokemon"), slots.map { it.game.gameId }.toSet())
        assertTrue(slots.any { it.relativePath == "Pokemon/Pokemon.ml3" })
    }

    @Test
    fun `根级说明在独立存档目录模式下点出 sram_dir 前提`() = runBlocking<Unit> {
        val fs = MemoryFs().write("$home/melonDS/saves/Pokemon.sav", ByteArray(8))

        val notice = adapter(fs).rootNotice(binding("$home/melonDS/saves"))

        assertNotNull(notice)
        assertTrue(notice.contains("独立存档目录"), notice)
        assertTrue(notice.contains("sram_dir"), notice)
        assertTrue(notice.contains("读不到"), "要说清 SaveSync 读不到设置、请用户自己确认：$notice")
    }

    @Test
    fun `根级说明在 ROM 旁模式下也点出开关前提`() = runBlocking<Unit> {
        // v1.89：手动指定的 ROM 目录没有探针 note，ROM 旁模式若不说，主页卡片上一个字都没有
        val fs = romAndSave(MemoryFs(), "Pokemon")

        val notice = adapter(fs).rootNotice(binding())

        assertNotNull(notice)
        assertTrue(notice.contains("ROM 旁"), notice)
        assertTrue(notice.contains("Save next to ROM file"), notice)
        assertTrue(notice.contains("是打开的"), notice)
    }

    @Test
    fun `空目录也按独立存档目录模式说明`() = runBlocking<Unit> {
        // 刚手动绑上一个空目录时，最需要知道它会被当成哪种目录
        val fs = MemoryFs().mkdir("$home/melonDS/saves")

        val notice = adapter(fs).rootNotice(binding("$home/melonDS/saves"))

        assertNotNull(notice)
        assertTrue(notice.contains("独立存档目录"), notice)
    }

    @Test
    fun `没找到目录时的说明点出两种位置由 melonDS 设置决定`() = runBlocking<Unit> {
        val adapter = adapter(MemoryFs())

        val hint = adapter.noRootsHint(adapter.discover().single())

        assertNotNull(hint)
        assertTrue(hint.contains("Save next to ROM file"), hint)
        assertTrue(hint.contains("存档目录"), hint)
    }

    @Test
    fun `GBA 的 gba 加 sav 不会被认成 NDS 存档`() = runBlocking<Unit> {
        // 用户把各平台 ROM 混放时最容易踩的一条：.sav 这个扩展名 GBA 模拟器也在用
        val fs = MemoryFs()
            .write("$roms/Metroid.gba", ByteArray(16))
            .write("$roms/Metroid.sav", ByteArray(8))
            .write("$roms/Pokemon.nds", ByteArray(16))
            .write("$roms/Pokemon.sav", ByteArray(8))

        val slots = adapter(fs).identify(binding())

        assertEquals(listOf("melonds:Pokemon"), slots.map { it.game.gameId })
    }

    @Test
    fun `zip 压缩 ROM 用同一个命名规则配对`() = runBlocking<Unit> {
        val fs = MemoryFs()
            .write("$roms/Mario.zip", ByteArray(16))
            .write("$roms/Mario.sav", ByteArray(8))

        val slots = adapter(fs).identify(binding())

        assertEquals(listOf("melonds:Mario"), slots.map { it.game.gameId })
    }

    @Test
    fun `子目录槽位的 relativePath 带子目录`() = runBlocking<Unit> {
        val fs = romAndSave(MemoryFs(), "Pokemon", "$roms/Pokemon")

        val slot = adapter(fs).identify(binding()).single()

        assertEquals("Pokemon/Pokemon.sav", slot.relativePath)
        assertEquals("$roms/Pokemon/Pokemon.sav", (slot.localRef as dev.savesync.mobile.domain.ResourceRef.FsPath).path)
    }

    @Test
    fun `只读根的槽位不列出`() = runBlocking<Unit> {
        val fs = romAndSave(MemoryFs(), "Pokemon")

        assertTrue(adapter(fs).identify(binding(capability = RootCapability.READ_ONLY)).isEmpty())
    }

    @Test
    fun `ml9 不是合法槽位`() = runBlocking<Unit> {
        // 源码里是 Array(9) + 正则 .ml[0-8]，.ml9 读不出来，同步它等于存个假档
        val fs = romAndSave(MemoryFs(), "Pokemon").write("$roms/Pokemon.ml9", ByteArray(32))

        assertEquals(SaveKind.BATTERY, adapter(fs).saveKindOfSlot("$roms/Pokemon.ml9"))
        assertEquals(1, adapter(fs).identify(binding()).size)
    }

    // ------------------------------------------------------------------ writeBack

    @Test
    fun `写回 sav 覆盖本地文件`() = runBlocking<Unit> {
        val fs = romAndSave(MemoryFs(), "Pokemon")
        fs.write("$home/tmp.sav", byteArrayOf(9, 9, 9))
        val slot = adapter(fs).identify(binding()).single()

        val result = adapter(fs).writeBack(
            slot,
            dev.savesync.mobile.domain.ResourceRef.FsPath("$home/tmp.sav"),
        )

        assertTrue(result.isSuccess, "正常 .sav 写回不该失败：${result.exceptionOrNull()}")
        assertEquals(listOf<Byte>(9, 9, 9), fs.files["$roms/Pokemon.sav"]!!.toList())
    }

    @Test
    fun `写回目标扩展名是 nds 时直接拒绝且不动原文件`() = runBlocking<Unit> {
        // 最坏的形态：云端 relativePath 被改成 Pokemon.nds，写进去就把 ROM 覆盖了
        val fs = romAndSave(MemoryFs(), "Pokemon")
        fs.write("$home/tmp.bin", byteArrayOf(1, 2, 3))
        val slot = adapter(fs).identify(binding()).single().copy(
            relativePath = "Pokemon.nds",
            localRef = dev.savesync.mobile.domain.ResourceRef.FsPath("$roms/Pokemon.nds"),
        )

        val result = adapter(fs).writeBack(
            slot,
            dev.savesync.mobile.domain.ResourceRef.FsPath("$home/tmp.bin"),
        )

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()!!.message!!.contains(".sav"), "错误信息要说明白名单")
        assertEquals(16, fs.files["$roms/Pokemon.nds"]!!.size, "ROM 一个字节都不许变")
    }

    @Test
    fun `写回源是目录时失败`() = runBlocking<Unit> {
        val fs = romAndSave(MemoryFs(), "Pokemon").mkdir("$home/dir")
        val slot = adapter(fs).identify(binding()).single()

        val result = adapter(fs).writeBack(
            slot,
            dev.savesync.mobile.domain.ResourceRef.FsPath("$home/dir"),
        )

        assertTrue(result.isFailure)
    }

    // ------------------------------------------------------------------ restoreBlocker

    @Test
    fun `目标旁有同名 ROM 时放行`() = runBlocking<Unit> {
        val fs = romAndSave(MemoryFs(), "Pokemon")

        assertNull(adapter(fs).restoreBlocker("$roms/Pokemon.sav"))
        assertNull(adapter(fs).restoreBlocker("$roms/Pokemon.ml0"), "即时档同样按同名 ROM 放行")
    }

    @Test
    fun `ROM 目录里没有同名 ROM 时拦下并说出原因`() = runBlocking<Unit> {
        // 目录里有别的 ROM（ROM 旁模式），但缺《Pokemon》这个 → 层级错位/孤儿档，拦下
        val fs = MemoryFs().write("$roms/Zelda.nds", ByteArray(16))

        val blocker = adapter(fs).restoreBlocker("$roms/Pokemon.sav")

        assertNotNull(blocker)
        assertTrue(blocker.contains("Pokemon"), blocker)
        assertTrue(blocker.contains("ROM"), blocker)
    }

    @Test
    fun `独立存档目录里没有 ROM 时放行恢复`() = runBlocking<Unit> {
        // 关掉开关 + sram_dir 的目录，形态就是"一个 ROM 都没有" → 写进去 melonDS 按文件名读得到
        val fs = MemoryFs().write("$home/melonDS/saves/Zelda.sav", ByteArray(8))

        assertNull(adapter(fs).restoreBlocker("$home/melonDS/saves/Pokemon.sav"))
        assertNull(adapter(fs).restoreBlocker("$home/melonDS/saves/Pokemon.ml0"))
    }

    @Test
    fun `五种 ROM 扩展名都算同名`() = runBlocking<Unit> {
        for (ext in listOf("nds", "dsi", "ids", "zip", "7z")) {
            val fs = MemoryFs().write("$roms/Mario.$ext", ByteArray(16))
            assertNull(adapter(fs).restoreBlocker("$roms/Mario.sav"), ".$ext 应放行")
        }
    }

    @Test
    fun `异层级的同名 ROM 不串台`() = runBlocking<Unit> {
        // A/ 里有 Pokemon.nds，但目标存档在 C/——A/ 的 ROM 救不了 C/ 的档
        // C/ 里放一个别的 ROM 以维持 ROM 旁模式（纯空目录会被当成独立存档目录放行）
        val fs = MemoryFs()
            .write("$roms/A/Pokemon.nds", ByteArray(16))
            .write("$roms/A/Pokemon.sav", ByteArray(8))
            .write("$roms/C/Other.nds", ByteArray(16))

        assertNull(adapter(fs).restoreBlocker("$roms/A/Pokemon.sav"), "同目录配对放行")
        assertNotNull(adapter(fs).restoreBlocker("$roms/C/Pokemon.sav"), "异目录同名 ROM 不能放行")
    }

    @Test
    fun `子目录存档按自己的父目录探测`() = runBlocking<Unit> {
        val fs = MemoryFs()
            .write("$roms/Pokemon/Pokemon.nds", ByteArray(16))
            .write("$roms/Other.nds", ByteArray(16)) // 根层有 ROM，维持 ROM 旁模式

        assertNull(adapter(fs).restoreBlocker("$roms/Pokemon/Pokemon.ml3"))
        assertNotNull(adapter(fs).restoreBlocker("$roms/Pokemon.sav"), "根层没有《Pokemon》同名 ROM，不能被子目录的救活")
    }

    @Test
    fun `0 字节存档不因内容为空被误拦`() = runBlocking<Unit> {
        // 真机踩过：加载 ROM 就创建的空 .sav 是合法档（md5 d41d8cd9…）。
        // 闸门只看同名 ROM 在不在，绝不读档内容、绝不判非空。
        val fs = MemoryFs()
            .write("$roms/Zelda.nds", ByteArray(16))
            .write("$roms/Zelda.sav", ByteArray(0))

        assertNull(adapter(fs).restoreBlocker("$roms/Zelda.sav"))
    }

    // ------------------------------------------------------------------ 其他

    @Test
    fun `探测位置清单与 locate 同源`() = runBlocking<Unit> {
        // 一个都没找到时界面要报"找过哪儿"，这份清单不能是另编的
        val fs = MemoryFs()
        val instance = adapter(fs).discover().single()

        val paths = adapter(fs).candidatePaths(instance)

        assertTrue(paths.isNotEmpty())
        assertTrue(paths.any { it.endsWith("Roms/NDS") }, "实际：$paths")
        assertNotNull(paths.firstOrNull { it.endsWith("Roms") })
    }

    @Test
    fun `gameId 前缀与 DraStic 分开`() = runBlocking<Unit> {
        // 共用 nds: 会让恢复页把 melonDS 的 .sav 交给 DraStic 适配器写回
        val fs = romAndSave(MemoryFs(), "Pokemon")

        val gameId = adapter(fs).identify(binding()).single().game.gameId

        assertEquals("melonds:Pokemon", gameId)
    }

    private class FakeInventory(private val packages: List<String>) : PackageInventory {
        override suspend fun installed(): Map<String, String?> = packages.associateWith { "2.0" }
    }
}
