package dev.savesync.mobile.net

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * 「云端有几份存档版本」的口径测试（v1.56）。
 *
 * 这个数现在有两处出口：配置页「测试连接」的状态行，以及同步成功后主页那一行。
 * 两处共用 [DavVersionCounter]，所以这里的每一条都是在钉住**同一个**口径——
 * 尤其"没数完时返回 null 而不是 0"：0 份会被用户读成"云端是空的"。
 */
class DavVersionCounterTest {

    private val root = "/save-sync/v1"
    private val games = "$root/games"

    private fun entry(path: String, dir: Boolean = false) =
        DavEntry(path = path, name = path.substringAfterLast('/'), isCollection = dir, size = 0, lastModified = null)

    /** 树：`路径 → 子项`；路径按去掉尾斜杠比较（与真实 PROPFIND 的 href 一致）。 */
    private fun propfindOf(tree: Map<String, List<DavEntry>>, broken: Set<String> = emptySet()):
        suspend (String) -> List<DavEntry>? = { path ->
            val key = path.trimEnd('/')
            when {
                key in broken -> null
                else -> tree[key] ?: emptyList()
            }
        }

    @Test
    fun `PSP 目录型与 RetroArch 文件型都算 版本内部文件不重复计数`() = runTest {
        val pspGame = "$games/psp_ULJM05440-9bb4ac36"
        val slot = "$pspGame/SAVEDATA/ULJM05440"
        val v1 = "$slot/v20261210T090008Z-d34612c0-8fc91f89"
        val v2 = "$slot/v20261209T090008Z-d34612c0-11111111"
        val raGame = "$games/retroarch__flat_034-54286525"
        val raSlot = "$raGame/034.sav"
        val tree = mapOf(
            games to listOf(entry(pspGame, dir = true), entry(raGame, dir = true)),
            pspGame to listOf(entry("$pspGame/SAVEDATA", dir = true)),
            "$pspGame/SAVEDATA" to listOf(entry(slot, dir = true)),
            slot to listOf(entry(v1, dir = true), entry(v2, dir = true)),
            // 版本目录里的文件属于同一个存档，不是新的一份
            v1 to listOf(entry("$v1/DATA.BIN"), entry("$v1/PARAM.SFS")),
            raGame to listOf(entry(raSlot, dir = true)),
            raSlot to listOf(entry("$raSlot/v20261210T124912Z-d34612c0-42ffb80e.sav")),
        )
        assertEquals(3, DavVersionCounter.count(propfindOf(tree)))
    }

    @Test
    fun `空云端算 0 份 而不是数不出来`() = runTest {
        // games/ 还不存在：刚装好、还没传过档的正常状态
        assertEquals(0, DavVersionCounter.count(propfindOf(emptyMap())))
    }

    @Test
    fun `有一条目录读不到就返回 null 绝不写 0`() = runTest {
        val game = "$games/psp_X"
        val slot = "$game/SAVEDATA/X"
        val tree = mapOf(
            games to listOf(entry(game, dir = true), entry("$games/psp_Y", dir = true)),
            game to listOf(entry("$game/SAVEDATA", dir = true)),
            "$game/SAVEDATA" to listOf(entry(slot, dir = true)),
            slot to listOf(entry("$slot/v20261210T090008Z-d34612c0-8fc91f89", dir = true)),
        )
        // 第二个游戏目录读不到：这时只数到 1 份，但不能把它当成"云端只有 1 份"
        assertNull(DavVersionCounter.count(propfindOf(tree, broken = setOf("$games/psp_Y"))))
    }

    @Test
    fun `同一槽位两种内容才算冲突 重复上传同内容不算`() = runTest {
        // 口径必须与恢复页 distinctContentCount 一致（都按版本名里的 checksum8 去重）：
        // 同一份内容被两台设备各传一次不算冲突，否则主页会把普通的重复上传报成"要你挑一版"
        val game = "$games/psp_X"
        val slot = "$game/SAVEDATA/X"
        val a = "$slot/v20261210T090008Z-d34612c0-aaaaaaaa"
        val aAgain = "$slot/v20261211T090008Z-11111111-aaaaaaaa"
        val b = "$slot/v20261212T090008Z-d34612c0-bbbbbbbb"
        val otherGame = "$games/psp_Y"
        val otherSlot = "$otherGame/SAVEDATA/Y"
        val only = "$otherSlot/v20261210T090008Z-d34612c0-cccccccc"
        val tree = mapOf(
            games to listOf(entry(game, dir = true), entry(otherGame, dir = true)),
            game to listOf(entry("$game/SAVEDATA", dir = true)),
            "$game/SAVEDATA" to listOf(entry(slot, dir = true)),
            slot to listOf(entry(a, dir = true), entry(aAgain, dir = true), entry(b, dir = true)),
            otherGame to listOf(entry(otherSlot, dir = true)),
            otherSlot to listOf(entry(only, dir = true)),
        )

        val stats = DavVersionCounter.stats(propfindOf(tree))!!
        assertEquals(4, stats.versions)
        // 槽位 X 有 a / a（同内容）与 b（不同）→ 1 个冲突槽位；槽位 Y 只有一份 → 不算
        assertEquals(1, stats.conflictingSlots)
    }

    @Test
    fun `没数完时两个数一起返回 null 不许只信其中一个`() = runTest {
        val game = "$games/psp_X"
        val slot = "$game/SAVEDATA/X"
        val tree = mapOf(
            games to listOf(entry(game, dir = true), entry("$games/psp_Y", dir = true)),
            game to listOf(entry("$game/SAVEDATA", dir = true)),
            "$game/SAVEDATA" to listOf(entry(slot, dir = true)),
            slot to listOf(
                entry("$slot/v20261210T090008Z-d34612c0-aaaaaaaa", dir = true),
                entry("$slot/v20261211T090008Z-d34612c0-bbbbbbbb", dir = true),
            ),
        )
        // 已经看到 1 个"像冲突"的槽位，但另一支没读完，所以冲突数也不可信
        assertNull(DavVersionCounter.stats(propfindOf(tree, broken = setOf("$games/psp_Y"))))
    }

    @Test
    fun `games 本体读不到也算没数完`() = runTest {
        assertNull(DavVersionCounter.count(propfindOf(emptyMap(), broken = setOf(games))))
    }

    @Test
    fun `层数上限之外的深层目录不计入 也不会打转`() = runTest {
        // 第 5 层以内的版本照数，超过 MAX_SLOT_DEPTH 的子树直接放弃（防自引用结构）
        var path = games
        val tree = mutableMapOf<String, List<DavEntry>>()
        val gameDir = "$games/deep"
        tree[games] = listOf(entry(gameDir, dir = true))
        path = gameDir
        repeat(DavVersionCounter.MAX_SLOT_DEPTH) { i ->
            val child = "$path/l$i"
            tree[path] = listOf(entry(child, dir = true))
            path = child
        }
        tree[path] = listOf(entry("$path/v20261210T090008Z-d34612c0-8fc91f89", dir = true))
        assertEquals(0, DavVersionCounter.count(propfindOf(tree)))
    }
}
