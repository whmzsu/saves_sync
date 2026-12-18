package dev.savesync.mobile.domain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 游戏名接入判据测试（v1.84 / 0.3.36）。
 *
 * 样本取自 `savesync/tools/name-db-sample1000.json` 与真实产物 `game-names.tsv`
 * （单文件：platform / id / nameKey / nameZh / nameEn / nameJa），
 * 都是已经被 Python 侧 build/verify 两个脚本交叉验证过的真实条目。
 */
class GameNamesTest {

    private val tsv = listOf(
        "platform\tid\tnameKey\tnameZh\tnameEn\tnameJa",
        // 以下 ID 行摘自真实产物，不是测试自造的期望值
        "psp\tULJM05440\t\t幻想高尔夫 - 魔法飞球 携带版\tFantasy Golf Pangya Portable\t",
        "psp\tULUS10041\t\t侠盗猎车 - 自由城的故事\tGrand Theft Auto: Liberty City Stories\t",
        "psp\tNPHG00092\t\t战神 - 斯巴达之魂\tGod of War: Ghost of Sparta\t",
        "psp\tULJM05798\t\t\tThe 3rd Birthday\t",
        "psp\tULJM05800\t\t怪物猎人 3 携带版\tMonster Hunter Portable 3rd\t",
        "psp\tUCJS10090\t\t抵抗 - 复仇之刻\tResistance: Houfuku no Toki\t",
        "vita\tPCSH10008\t\t蒼藍革命之女武神\tVALKYRIA: AZURE REVOLUTION\t",
        "vita\tPCSC00001\t\t\tEverybody's Golf 6\tみんなのGOLF 6",
        "ps1\tSLUS-01158\t\t女神异闻录 2 - 罚\tPersona 2: Eternal Punishment\t",
        // 判据专用合成行：只有日文名，用来验最后一级兜底（真实条目几乎都有英文名）
        "psp\tJAONLY\t\t\t\t日本語のみ",
        // 文件名派生行：同一 nameKey 在不同平台各占一行（旧产物会互相覆盖）
        "nds\t\tpokemonwhiteversion\t口袋妖怪 - 白\tPokemon - White Version (USA, Europe) (NDSi Enhanced)\t",
        "snes\t\tsupermarioworld\t超级马里奥世界\tSuper Mario World (Europe)\t",
        "megadrive\t\tsupermarioworld\t超级马里奥世界\tSuper Mario World (Taiwan) (En) (Unl)\t",
        "snes\t\t101dalmatas\t101忠狗\t101 Dalmatas (USA) (Pirate)\t",
        "atari2600\t\tassault\t突击\tAssault (USA)\t",
        "ps1\t\tassault\t星河战队\tAssault (Europe) (En,Fr,De,Es,It)\t",
        "3ds\t\t3dmahjongg\t3D麻将\t3D MahJongg (Europe) (En,Fr,De,Nl)\t上海3D",
    ).joinToString("\n")

    private val db = GameNames.parse(tsv)
    private val dbEn = GameNames.parse(tsv, GameNames.Language.EN)
    private val dbJa = GameNames.parse(tsv, GameNames.Language.JA)
    private val dbOther = GameNames.parse(tsv, GameNames.Language.OTHER)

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
        assertEquals("日本語のみ", dbOther.of("psp:JAONLY", "JAONLY").title)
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
    fun `文件名派生平台按数据平台命中 不再被其它平台覆盖`() {
        assertEquals("口袋妖怪 - 白", db.of("nds:Pokemon - White Version (USA, Europe) (NDSi Enhanced)",
            "Pokemon - White Version (USA, Europe) (NDSi Enhanced)").title)
        // melonDS 与 nds 共用 NDS 名字表
        assertEquals("口袋妖怪 - 白", db.of("melonds:Pokemon - White Version (USA, Europe) (NDSi Enhanced)",
            "Pokemon - White Version (USA, Europe) (NDSi Enhanced)").title)
        // 带扩展名的文件名：第二步去掉扩展名后命中
        assertEquals("口袋妖怪 - 白", db.of("nds:Pokemon - White Version (USA, Europe) (NDSi Enhanced).nds",
            "Pokemon - White Version (USA, Europe) (NDSi Enhanced).nds").title)
        // 同一 nameKey 在 ps1 / atari2600 的中文名不同：ps1 查自己的行
        assertEquals("星河战队", db.of("ps1:assault", "assault").title)
        // NDS 没有 assault 行，且全局多平台冲突 → 不猜，回落原名
        assertEquals("assault", db.of("nds:assault", "assault").title)
    }

    @Test
    fun `PSP 存档目录带槽位后缀时回退基准标题 ID 命中`() {
        // 真机云端目录名：NPHG00092DATA00 / NPHG00092PROFILE00 / ULJM05798SYSDATA / UCJS100900000
        val got = db.of("psp:NPHG00092DATA00", "NPHG00092DATA00")
        assertEquals("战神 - 斯巴达之魂", got.title)
        assertEquals("NPHG00092DATA00", got.original)
        assertEquals("战神 - 斯巴达之魂", db.of("psp:NPHG00092PROFILE00", "NPHG00092PROFILE00").title)
        assertEquals("The 3rd Birthday", db.of("psp:ULJM05798SYSDATA", "ULJM05798SYSDATA").title)
        val digits = db.of("psp:UCJS100900000", "UCJS100900000")
        assertEquals("抵抗 - 复仇之刻", digits.title)
        assertEquals("UCJS100900000", digits.original)
    }

    @Test
    fun `PSP 即时存档带版本号槽位后缀时同样命中`() {
        // 真机云端：psp_ULJM05800_1.02（槽位 NPHG00092_1.00_0.ppst 同形）
        val got = db.of("psp:ULJM05800_1.02", "ULJM05800_1.02_0")
        assertEquals("怪物猎人 3 携带版", got.title)
        assertEquals("ULJM05800_1.02_0", got.original)
        assertEquals("怪物猎人 3 携带版", db.of("psp:ULJM05800_1.02_1.undo", "ULJM05800_1.02_1.undo").title)
        // 小写目录名也按同一基准 ID 命中（与库里大写键对齐）
        assertEquals("怪物猎人 3 携带版", db.of("psp:uljm05800_1.02", "uljm05800_1.02_0").title)
    }

    @Test
    fun `PSP 后缀回退不越过平台边界 也不猜未入库的标题`() {
        // 非 psp 平台不按 PSP 规则抽前缀
        val nds = db.of("nds:NPHG00092DATA00", "NPHG00092DATA00")
        assertEquals("NPHG00092DATA00", nds.title)
        assertNull(nds.original)
        // 未在库里的标题 ID 原样兜底
        val unknown = db.of("psp:ULJM99999DATA00", "ULJM99999DATA00")
        assertEquals("ULJM99999DATA00", unknown.title)
        assertNull(unknown.original)
        // 不是标题 ID 形态的串不抽前缀
        val undo = db.of("psp:load_undo", "load_undo")
        assertEquals("load_undo", undo.title)
        assertNull(undo.original)
    }

    @Test
    fun `RetroArch 先按 core 前缀剥离并用 gameId 末段兜底`() {
        val got = db.of("retroarch:snes9x/101 Dalmatas (USA) (Pirate)",
            "snes9x · 101 Dalmatas (USA) (Pirate)")
        assertEquals("101忠狗", got.title)
        assertEquals("snes9x · 101 Dalmatas (USA) (Pirate)", got.original)
        // 同名跨平台冲突（supermarioworld 两个平台的英文名不同）→ 不猜
        val ambiguous = db.of("retroarch:bsnes/supermarioworld", "bsnes · supermarioworld")
        assertEquals("bsnes · supermarioworld", ambiguous.title)
        assertNull(ambiguous.original)
    }

    @Test
    fun `文件名派生行日文列同样按语言选取`() {
        assertEquals("上海3D", dbJa.of("3ds:3D MahJongg (Europe) (En,Fr,De,Nl)",
            "3D MahJongg (Europe) (En,Fr,De,Nl)").title)
    }

    @Test
    fun `custom 与 ps2 不查库 名字即身份`() {
        assertEquals("101dalmatas", db.of("custom:101dalmatas", "101dalmatas").title)
        assertEquals("memcards", db.of("ps2:memcards", "memcards").title)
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
        val escaped = "platform\tid\tnameKey\tnameZh\tnameEn\tnameJa\n" +
            "psp\tA\t\t名字\\t带tab\tName\\nWith\\tEscape\t\n"
        val parsed = GameNames.parse(escaped)
        val got = parsed.of("psp:A", "A")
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
            "platform\tid\tnameKey\tnameZh\tnameEn\tnameJa\npsp\tX\t\tULJM05440\t\t\n",
        ).of("psp:X", "ULJM05440")
        assertEquals("ULJM05440", same.title)
        assertNull(same.original)
    }
}
