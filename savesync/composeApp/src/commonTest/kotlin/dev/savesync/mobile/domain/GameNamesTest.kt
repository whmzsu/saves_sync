package dev.savesync.mobile.domain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 游戏名接入判据测试（v1.83 / 0.3.35）。
 *
 * 样本取自 `savesync/tools/name-db-sample1000.json`（seed 20261218 的可复现抽检），
 * 都是已经被 Python 侧 build/verify 两个脚本交叉验证过的真实条目。
 */
class GameNamesTest {

    private val ids = listOf(
        "gameId\tnameZh\tnameEn\tnameJa",
        // 以下 5 条摘自真实产物 id-names.tsv，不是测试自造的期望值
        "psp:ULJM05440\t幻想高尔夫 - 魔法飞球 携带版\tFantasy Golf Pangya Portable\t",
        "psp:ULUS10041\t侠盗猎车 - 自由城的故事\tGrand Theft Auto: Liberty City Stories\t",
        "vita:PCSH10008\t蒼藍革命之女武神\tVALKYRIA: AZURE REVOLUTION\t",
        "vita:PCSC00001\t\tEverybody's Golf 6\tみんなのGOLF 6",
        "ps1:SLUS-01158\t女神异闻录 2 - 罚\tPersona 2: Eternal Punishment\t",
        // 判据专用合成行：只有日文名，用来验最后一级兜底（真实条目几乎都有英文名）
        "custom:JAONLY\t\t\t日本語のみ",
    ).joinToString("\n")

    private val names = listOf(
        "nameKey\tnameZh\tnameEn\tnameJa",
        "supermarioworld\t超级马力欧世界\tSuper Mario World\t",
        "pokemonwhite\t宝可梦 白\tPokemon White\t",
        "disneyinfinity20\t迪士尼无限 2.0\tDisney Infinity 2.0\t",
    ).joinToString("\n")

    private val db = GameNames.parse(ids, names)
    private val dbEn = GameNames.parse(ids, names, GameNames.Language.EN)
    private val dbJa = GameNames.parse(ids, names, GameNames.Language.JA)
    private val dbOther = GameNames.parse(ids, names, GameNames.Language.OTHER)

    @Test
    fun `中文界面优先中文名 副标题给原 ID`() {
        val got = db.of("psp:ULJM05440", "ULJM05440")
        assertEquals("幻想高尔夫 - 魔法飞球 携带版", got.title)
        assertEquals("ULJM05440", got.original)
    }

    @Test
    fun `英文界面优先英文名 中文仍在库里`() {
        val got = dbEn.of("psp:ULJM05440", "ULJM05440")
        assertEquals("Fantasy Golf Pangya Portable", got.title)
        assertEquals("ULJM05440", got.original)
    }

    @Test
    fun `日文界面优先日文名 没有日文回落英文`() {
        assertEquals("みんなのGOLF 6", dbJa.of("vita:PCSC00001", "PCSC00001").title)
        assertEquals("VALKYRIA: AZURE REVOLUTION", dbJa.of("vita:PCSH10008", "PCSH10008").title)
        // 日文界面下不因为库里有中文就先显示中文
        assertEquals("Fantasy Golf Pangya Portable", dbJa.of("psp:ULJM05440", "ULJM05440").title)
    }

    @Test
    fun `当前语言没有名字时按英文 中文 日文兜底`() {
        // 中文界面 + 日文条目没有中文 → 英文（不是日文）
        assertEquals("Everybody's Golf 6", db.of("vita:PCSC00001", "PCSC00001").title)
        // 其他语言界面 → 英文 → 中文 → 日文（这条有英文名，不会落到日文）
        assertEquals("Fantasy Golf Pangya Portable", dbOther.of("psp:ULJM05440", "ULJM05440").title)
        assertEquals("Everybody's Golf 6", dbOther.of("vita:PCSC00001", "PCSC00001").title)
        assertEquals("日本語のみ", dbOther.of("custom:JAONLY", "JAONLY").title)
    }

    @Test
    fun `BCP47 语言标签映射到四类`() {
        assertEquals(GameNames.Language.ZH, GameNames.languageOf("zh-CN"))
        assertEquals(GameNames.Language.ZH, GameNames.languageOf("zh-Hant-TW"))
        assertEquals(GameNames.Language.JA, GameNames.languageOf("ja-JP"))
        assertEquals(GameNames.Language.EN, GameNames.languageOf("en-US"))
        assertEquals(GameNames.Language.OTHER, GameNames.languageOf("fr-FR"))
        assertEquals(GameNames.Language.OTHER, GameNames.languageOf(null))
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
    fun `文件名派生平台走归一化 name-localized`() {
        assertEquals("宝可梦 白", db.of("nds:Pokemon White", "Pokemon White").title)
        assertEquals("Pokemon White", dbEn.of("nds:Pokemon White", "Pokemon White").title)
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
        val tsv = "gameId\tnameZh\tnameEn\tnameJa\n" +
            "custom:A\t名字\\t带tab\tName\\nWith\\tEscape\t\n"
        val parsed = GameNames.parse(tsv, "nameKey\tnameZh\tnameEn\tnameJa\n")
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
            "gameId\tnameZh\tnameEn\tnameJa\npsp:X\tULJM05440\t\t\n",
            "nameKey\tnameZh\tnameEn\tnameJa\n",
        ).of("psp:X", "ULJM05440")
        assertEquals("ULJM05440", same.title)
        assertNull(same.original)
    }
}
