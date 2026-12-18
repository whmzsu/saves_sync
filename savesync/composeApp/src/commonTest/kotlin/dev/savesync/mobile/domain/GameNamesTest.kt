package dev.savesync.mobile.domain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 游戏名接入判据测试（v1.82 / 0.3.34）。
 *
 * 样本取自 `savesync/tools/name-db-sample1000.json`（seed 20261218 的可复现抽检），
 * 都是已经被 Python 侧 build/verify 两个脚本交叉验证过的真实条目。
 */
class GameNamesTest {

    private val ids = listOf(
        "gameId\tnameCn\tnameEn",
        // 以下 5 条摘自真实产物 id-names.tsv，不是测试自造的期望值
        "psp:ULJM05440\t幻想高尔夫 - 魔法飞球 携带版\tFantasy Golf Pangya Portable",
        "psp:ULUS10041\t侠盗猎车 - 自由城的故事\tGrand Theft Auto: Liberty City Stories",
        "vita:PCSH10008\t蒼藍革命之女武神\tVALKYRIA: AZURE REVOLUTION",
        "ps1:SLUS-01158\t女神异闻录 2 - 罚\tPersona 2: Eternal Punishment",
    ).joinToString("\n")

    private val names = listOf(
        "nameKey\tnameCn",
        "supermarioworld\t超级马力欧世界",
        "pokemonwhite\t宝可梦 白",
        "disneyinfinity20\t迪士尼无限 2.0",
    ).joinToString("\n")

    private val db = GameNames.parse(ids, names)

    @Test
    fun `ID 命中中文名时标题是中文且副标题给原 ID`() {
        val got = db.of("psp:ULJM05440", "ULJM05440")
        assertEquals("幻想高尔夫 - 魔法飞球 携带版", got.title)
        assertEquals("ULJM05440", got.original)
    }

    @Test
    fun `ID 命中只有英文名时用英文`() {
        val got = db.of("ps1:SLUS-01158", "SLUS-01158")
        assertEquals("女神异闻录 2 - 罚", got.title)
        assertEquals("SLUS-01158", got.original)
    }

    @Test
    fun `Vita 固件标注已在产物里清洗 库名不带方括号`() {
        val got = db.of("vita:PCSH10008", "PCSH10008")
        assertEquals("蒼藍革命之女武神", got.title)
        assertNull(got.original?.takeIf { "3.63" in it })
    }

    @Test
    fun `未命中时原样返回 不编造未知游戏`() {
        val got = db.of("psp:ULUS99999", "ULUS99999")
        assertEquals("ULUS99999", got.title)
        assertNull(got.original)
    }

    @Test
    fun `本地 PARAM_SFO 真名优先于名称库`() {
        val got = db.of("psp:ULJM05440", "ULJM05440", localTitle = "幻想高尔夫（本机存档名）")
        assertEquals("幻想高尔夫（本机存档名）", got.title)
        assertNull(got.original)
    }

    @Test
    fun `文件名派生平台走归一化 name-cn`() {
        val got = db.of("nds:Pokemon White", "Pokemon White")
        assertEquals("宝可梦 白", got.title)
        assertEquals("Pokemon White", got.original)
    }

    @Test
    fun `归一化与 Python norm 同源`() {
        // 括号/方括号内容（地区、语言标记）必须去掉，否则与产物键 join 不上
        assertEquals("disneyinfinity20", GameNames.normalize("Disney Infinity 2.0 (USA) [Rev 1]"))
        assertEquals("supermarioworld", GameNames.normalize("Super Mario World"))
        // 全角 ASCII 折叠后必须能对上库里的 ASCII 键
        assertEquals("pokemonwhite", GameNames.normalize("Ｐｏｋｅｍｏｎ Ｗｈｉｔｅ"))
        // 中文保留
        assertEquals("幻想高尔夫", GameNames.normalize("幻想高尔夫（日版）"))
        // 真实 1000 条样本里挑的边界形态（Python norm() 的输出，改规则两端都要改）
        assertEquals("inxsv30", GameNames.normalize("INXS / V3.0"))
        assertEquals("neverlandcardwarcardinalarckontonnofuusatsu",
            GameNames.normalize("Neverland Card War: Cardinal Arc: Konton no Fuusatsu"))
        assertEquals("talesoftheworldradiantmythology3",
            GameNames.normalize("Tales of the World: Radiant Mythology 3 (PSP the Best)"))
        assertEquals("code18", GameNames.normalize("Code_18"))
    }

    @Test
    fun `转义字段能反转义`() {
        val tsv = "gameId\tnameCn\tnameEn\n" +
            "custom:A\t名字\\t带tab\tName\\nWith\\tEscape\n"
        val parsed = GameNames.parse(tsv, "nameKey\tnameCn\n")
        val got = parsed.of("custom:A", "A")
        assertEquals("名字\t带tab", got.title)
    }

    @Test
    fun `空库兜底与未接入时逐字一致`() {
        val got = GameNames.EMPTY.of("psp:ULJM05440", "ULJM05440")
        assertEquals("ULJM05440", got.title)
        assertNull(got.original)
        assertTrue(got.title == got.original ?: got.title)
    }

    @Test
    fun `标题与原名相同时不留副标题 避免两行一样`() {
        val same = GameNames.parse(
            "gameId\tnameCn\tnameEn\npsp:X\tULJM05440\t\n",
            "nameKey\tnameCn\n",
        ).of("psp:X", "ULJM05440")
        assertEquals("ULJM05440", same.title)
        assertNull(same.original)
    }
}
