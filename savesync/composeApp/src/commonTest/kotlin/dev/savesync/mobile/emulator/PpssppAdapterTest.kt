package dev.savesync.mobile.emulator

import dev.savesync.mobile.domain.RootCapability
import dev.savesync.mobile.domain.RootSource
import dev.savesync.mobile.domain.SaveKind
import dev.savesync.mobile.domain.SlotKind
import dev.savesync.mobile.domain.ResourceRef
import dev.savesync.mobile.spi.PackageInventory
import dev.savesync.mobile.testing.MemoryFs
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * PPSSPP 适配器契约测试（§4.1 / §5.7）。
 *
 * 重点在三条会真正让用户丢档的判据：
 * ① 骨架是空的也要能认出根（M0 那台机器就是空的）
 * ② 状态文件 `_1` 后缀要归到同一个 gameId（否则每次存档位+1 就多出一个"新游戏"）
 * ③ 只读根不许枚举槽位（枚举了会同步进模拟器读不到的地方）
 */
class PpssppAdapterTest {

    private val home = "/storage/emulated/0"
    private val psP = "$home/Documents/PSP"
    private val pkg = "org.ppsspp.ppsspp"

    private fun adapter(
        fs: MemoryFs,
        installed: List<String> = listOf(pkg),
    ) = PpssppAdapter(fs, FakeInventory(installed), home)

    // ------------------------------------------------------------------ discover

    @Test
    fun `骨架齐全但没有任何游戏时仍认出根目录`() = runBlocking<Unit> {
        // 就是 M0 实测的那台机器：7 个子目录都在，SAVEDATA 里空的
        val fs = MemoryFs().mkdir("$psP/SAVEDATA").mkdir("$psP/PPSSPP_STATE").mkdir("$psP/SYSTEM/CACHE")

        val roots = adapter(fs).discover().single().roots

        assertEquals(1, roots.size)
        assertEquals(psP, roots[0].path)
        assertEquals(RootSource.DEFAULT, roots[0].source, "启发式命中不能冒充 DETECTED")
        assertNotNull(roots[0].note, "推断出来的根必须请用户确认")
    }

    @Test
    fun `读到 memstick_dir_txt 时优先用它且只返回一个`() = runBlocking<Unit> {
        val fs = MemoryFs()
            .mkdir("$psP/SAVEDATA").mkdir("$psP/PPSSPP_STATE")
            .mkdir("$home/Download/PSP/SAVEDATA").mkdir("$home/Download/PSP/PPSSPP_STATE")
            .writeText("/data/data/$pkg/files/memstick_dir.txt", "/storage/emulated/0/Download/PSP\n")

        val roots = adapter(fs).discover().single().roots

        assertEquals(1, roots.size, "配置里写的路径最可信，不该再去猜 hint")
        assertEquals(RootSource.DETECTED, roots[0].source)
        assertEquals("$home/Download/PSP", roots[0].path)
    }

    @Test
    fun `一个根都没找到时报出找过的位置且不建目录`() = runBlocking<Unit> {
        // 换机用户第一次打开扫描页：PPSSPP 装了但一次都没启动过，一个目录都没有
        val fs = MemoryFs()
        val a = adapter(fs)
        val instance = a.discover().single()

        assertTrue(a.locate(instance).isEmpty(), "没有骨架就认不出根")
        val paths = a.candidatePaths(instance)

        // 顺序即扫描顺序：`ppsspp/PSP` 是 Android 10+ 的实际落点，排第一（v1.47）
        assertEquals("$home/ppsspp/PSP", paths.first())
        assertEquals(4, paths.size)
        assertTrue(fs.files.keys.none { it.startsWith("$home/") }, "只报位置，不替模拟器建目录")
    }

    @Test
    fun `配置里有记忆棒路径时 报的第一条是它`() = runBlocking<Unit> {
        val fs = MemoryFs()
            .writeText("/data/data/$pkg/files/memstick_dir.txt", "/storage/emulated/0/Download/PSP\n")

        val a = adapter(fs)
        val paths = a.candidatePaths(a.discover().single())

        assertEquals("$home/Download/PSP", paths.first(), "配置里写的路径最可信，先报它")
        assertEquals(paths.size, paths.distinct().size, "配置路径与 hint 重合时不该重复列")
    }

    @Test
    fun `多个 hint 命中时全部返回 交给用户选`() = runBlocking<Unit> {
        val fs = MemoryFs()
            .mkdir("$psP/SAVEDATA").mkdir("$psP/PPSSPP_STATE")
            .mkdir("$home/Download/PSP/SAVEDATA").mkdir("$home/Download/PSP/PPSSPP_STATE")

        val roots = adapter(fs).discover().single().roots

        assertEquals(2, roots.size, "多命中绝不猜（§4.1.1）")
        assertEquals(setOf(psP, "$home/Download/PSP"), roots.map { it.path }.toSet())
    }

    @Test
    fun `骨架不全的目录不算命中`() = runBlocking<Unit> {
        // 只有 SAVEDATA 没有 PPSSPP_STATE：可能是别的模拟器的目录，不能认
        val fs = MemoryFs().mkdir("$psP/SAVEDATA")

        assertTrue(adapter(fs).discover().single().roots.isEmpty())
    }

    @Test
    fun `ppsspp 子目录下的记忆棒也能认出来`() = runBlocking<Unit> {
        // 真机实测：Android 10+ 上 PPSSPP 把记忆棒放在 /storage/emulated/0/ppsspp/PSP，
        // 而 Documents/PSP 那些一个都不存在——漏了这个 hint，重新扫描就会说"没有找到存档目录"
        val mine = "$home/ppsspp/PSP"
        val fs = MemoryFs().mkdir("$mine/SAVEDATA").mkdir("$mine/PPSSPP_STATE")

        val roots = adapter(fs).discover().single().roots

        assertEquals(1, roots.size)
        assertEquals(mine, roots[0].path)
    }

    @Test
    fun `即时存档与游戏存档分开报种类`() {
        val a = adapter(MemoryFs())

        assertEquals(SaveKind.STATE, a.saveKindOfSlot("PPSSPP_STATE/ULJM05440.ppst"))
        assertEquals(SaveKind.BATTERY, a.saveKindOfSlot("SAVEDATA/ULJM05440"))
    }

    @Test
    fun `没装 PPSSPP 时返回空`() = runBlocking<Unit> {
        val fs = MemoryFs().mkdir("$psP/SAVEDATA").mkdir("$psP/PPSSPP_STATE")

        assertTrue(adapter(fs, installed = emptyList()).discover().isEmpty())
    }

    // ------------------------------------------------------------------ identify

    @Test
    fun `一个存档目录就是一个目录型槽位`() = runBlocking<Unit> {
        val dir = "$psP/SAVEDATA/ULJM05440"
        val fs = MemoryFs()
            .write("$dir/DATA.BIN", ByteArray(1000), mtime = 500)
            .write("$dir/PARAM.SFO", ByteArray(300), mtime = 700)

        val slots = adapter(fs).identify(binding(psP))

        assertEquals(1, slots.size)
        val s = slots.single()
        assertEquals("psp:ULJM05440", s.game.gameId)
        assertEquals(SlotKind.DIRECTORY, s.kind, "多文件存档必须整目录同步（§5.2.2）")
        assertEquals("SAVEDATA/ULJM05440", s.relativePath)
        assertEquals(1300L, s.sizeBytes)
        assertEquals(700L, s.modifiedAt, "取组内最新 mtime")
        assertEquals(SaveKind.BATTERY, s.saveKind)
    }

    @Test
    fun `状态文件按存档位归到同一个 gameId`() = runBlocking<Unit> {
        val fs = MemoryFs()
            .mkdir("$psP/SAVEDATA")
            .write("$psP/PPSSPP_STATE/ULJM05440.ppst", ByteArray(10))
            .write("$psP/PPSSPP_STATE/ULJM05440_1.ppst", ByteArray(10))

        val slots = adapter(fs).identify(binding(psP))

        assertEquals(2, slots.size)
        assertEquals(setOf("psp:ULJM05440"), slots.map { it.game.gameId }.toSet())
        assertTrue(slots.all { it.saveKind == SaveKind.STATE })
        assertTrue(slots.all { !it.saveKind.portable }, "即时存档不能无条件跨端")
        // v1.45：版本段来自已安装包（测试里没装 → unknown，写"不知道"而不是装作兼容）
        assertTrue(slots.all { it.variant?.startsWith("pp-") == true })
    }

    @Test
    fun `只读根不枚举槽位`() = runBlocking<Unit> {
        val fs = MemoryFs().mkdir("$psP/SAVEDATA/ULJM05440")

        val slots = adapter(fs).identify(binding(psP, RootCapability.READ_ONLY))

        assertTrue(slots.isEmpty(), "枚举只读根会让我们同步到模拟器写不进的地方")
    }

    // ------------------------------------------------------- 显示名 / 图标

    @Test
    fun `PARAM_SFO 的 TITLE 作为显示名`() = runBlocking<Unit> {
        val dir = "$psP/SAVEDATA/ULJM05440"
        val fs = MemoryFs()
            .mkdir("$psP/SAVEDATA")
            .write("$dir/PARAM.SFO", sfo("TITLE" to "Monster Hunter Portable 3rd"))

        val slot = adapter(fs).identify(binding(psP)).single()
        val id = adapter(fs).identityOf(slot)

        assertEquals("Monster Hunter Portable 3rd", id.displayName)
        assertEquals("psp:ULJM05440", id.gameId, "显示名不许影响匹配键")
    }

    @Test
    fun `SFO 损坏时显示名退回 gameId 而不是失败`() = runBlocking<Unit> {
        val dir = "$psP/SAVEDATA/ULJM05440"
        val fs = MemoryFs()
            .mkdir("$psP/SAVEDATA")
            .write("$dir/PARAM.SFO", byteArrayOf(1, 2, 3))

        val slot = adapter(fs).identify(binding(psP)).single()

        assertEquals("ULJM05440", adapter(fs).identityOf(slot).displayName)
    }

    @Test
    fun `ICON0_PNG 存在时给出图标路径`() = runBlocking<Unit> {
        val dir = "$psP/SAVEDATA/ULJM05440"
        val fs = MemoryFs()
            .mkdir("$psP/SAVEDATA")
            .write("$dir/ICON0.PNG", ByteArray(5 * 1024))
            .write("$psP/SAVEDATA/ULJN00001/ICON0.PNG", ByteArray(1))

        val slots = adapter(fs).identify(binding(psP))
        val icon = adapter(fs).iconPathOf(slots.first { it.game.gameId == "psp:ULJM05440" })

        assertEquals("$dir/ICON0.PNG", icon)
    }

    // ------------------------------------------------------------------ writeBack

    @Test
    fun `目录型写回把源目录全部文件覆盖进去`() = runBlocking<Unit> {
        val target = "$psP/SAVEDATA/ULJM05440"
        val src = "/data/user/0/dev.savesync.mobile/cache/dl/v1"
        val fs = MemoryFs()
            .mkdir("$psP/SAVEDATA")
            .write("$target/DATA.BIN", ByteArray(3))
            .write("$src/DATA.BIN", byteArrayOf(9, 9, 9))
            .write("$src/PARAM.SFO", byteArrayOf(7))
            .mkdir("$target/sub")

        val slot = adapter(fs).identify(binding(psP)).single()
        val result = adapter(fs).writeBack(slot, ResourceRef.FsPath(src))

        assertTrue(result.isSuccess, "$result")
        assertEquals(listOf<Byte>(9, 9, 9), fs.readBytes("$target/DATA.BIN")!!.toList())
        assertEquals(1, fs.readBytes("$target/PARAM.SFO")!!.size, "新增文件也要写进去")
    }

    @Test
    fun `目录型槽位给的是文件源时拒绝写回`() = runBlocking<Unit> {
        val fs = MemoryFs()
            .mkdir("$psP/SAVEDATA/ULJM05440")
            .write("/cache/single.sav", ByteArray(1))

        val slot = adapter(fs).identify(binding(psP)).single()
        val result = adapter(fs).writeBack(slot, ResourceRef.FsPath("/cache/single.sav"))

        assertTrue(result.isFailure, "类型不匹配宁可失败，也不能写半个存档进去")
    }

    // -------------------------------------------------------------------- helpers

    @Test
    fun `备份目录不会被当成一个游戏`() = runBlocking<Unit> {
        // SAVEDATA 下"一个目录 = 一个游戏"。备份目录若被认成游戏，下一轮同步就会把
        // 整份备份当存档传上云——一次就够把云端目录搅乱
        val fs = MemoryFs()
            .write("$psP/SAVEDATA/ULJM05440/DATA.BIN", ByteArray(8))
            .write("$psP/SAVEDATA/savesync-bak/ULJM05440.bak-1/DATA.BIN", ByteArray(8))

        val slots = adapter(fs).identify(binding(psP))

        assertEquals(listOf("SAVEDATA/ULJM05440"), slots.map { it.relativePath })
    }

    private fun binding(path: String, capability: RootCapability = RootCapability.READ_WRITE) =
        dev.savesync.mobile.domain.RootBinding(
            emulatorId = "ppsspp",
            rootKey = "memstick",
            path = path,
            displayPath = "Documents/PSP",
            source = RootSource.USER_SELECTED,
            capability = capability,
        )

    private class FakeInventory(private val packages: List<String>) : PackageInventory {
        override suspend fun installed(): Map<String, String?> =
            packages.associateWith { "2.0" }
    }

    /** 构造一个真实格式的 PARAM.SFO（小端、字符串型 0x0204、data_len 含结尾 `\0`）。 */
    private fun sfo(vararg entries: Pair<String, String>): ByteArray {
        val keyTableStart = 20 + entries.size * 16

        val keys = StringBuilder()
        val keyOffsets = entries.map { (k, _) -> keys.length.also { keys.append(k).append('\u0000') } }
        val dataTableStart = keyTableStart + keys.length

        val data = ArrayList<Byte>()
        val dataOffsets = entries.map { (_, v) ->
            data.size.also {
                data.addAll(v.encodeToByteArray().toList())
                data.add(0)
            }
        }

        val out = ArrayList<Byte>()
        out += byteArrayOf(0, 'P'.code.toByte(), 'S'.code.toByte(), 'F'.code.toByte()).toList()
        out += byteArrayOf(0x01, 0x01, 0, 0).toList()
        out.le32(keyTableStart)
        out.le32(dataTableStart)
        out.le32(entries.size)

        entries.forEachIndexed { i, (_, v) ->
            val len = v.encodeToByteArray().size + 1
            out.le16(keyOffsets[i])
            out.le16(0x0204)
            out.le32(len)
            out.le32(len)
            out.le32(dataOffsets[i])
        }
        out += keys.toString().encodeToByteArray().toList()
        out += data
        return out.toByteArray()
    }

    private fun MutableList<Byte>.le16(v: Int) {
        add((v and 0xFF).toByte())
        add(((v shr 8) and 0xFF).toByte())
    }

    private fun MutableList<Byte>.le32(v: Int) {
        add((v and 0xFF).toByte())
        add(((v shr 8) and 0xFF).toByte())
        add(((v shr 16) and 0xFF).toByte())
        add(((v shr 24) and 0xFF).toByte())
    }
}
