package dev.savesync.mobile.domain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * `gameId` 命名规则（架构 §3.1 / v1.11）。
 *
 * 这几条一旦写错，远端 `/games/<esc(gameId)>/` 目录会全部改名，旧版本索引集体失配。
 */
class GameIdsTest {

    @Test
    fun pspKeyUsesDiscId() {
        assertEquals("psp:ULJM05440", GameIds.psp("ULJM05440"))
    }

    /** 名字库匹配用：PSP 存档目录/即时存档名里抽出 9 位基准标题 ID（不用于 gameId 身份）。 */
    @Test
    fun pspBaseTitleIdStripsSavedataAndStateSuffixes() {
        assertEquals("NPHG00092", GameIds.pspBaseTitleId("NPHG00092DATA00"))
        assertEquals("NPHG00092", GameIds.pspBaseTitleId("NPHG00092PROFILE00"))
        assertEquals("ULJM05798", GameIds.pspBaseTitleId("ULJM05798SYSDATA"))
        assertEquals("UCJS10090", GameIds.pspBaseTitleId("UCJS100900000"))
        assertEquals("ULJM05800", GameIds.pspBaseTitleId("ULJM05800_1.02_0"))
        assertEquals("NPHG00092", GameIds.pspBaseTitleId("NPHG00092_1.00_4.undo"))
        assertEquals("ULJM05440", GameIds.pspBaseTitleId("uljm05440"))
        assertNull(GameIds.pspBaseTitleId("load_undo"))
        assertNull(GameIds.pspBaseTitleId("ULJM0544"))
    }

    @Test
    fun retroArchKeyIncludesCore() {
        assertEquals(
            "retroarch:snes9x/Super Mario World",
            GameIds.retroArch("snes9x", "Super Mario World"),
        )
    }

    /** `sort_savefiles_enable = false` 的扁平布局：没有 core 段，用 `_flat` 占位。 */
    @Test
    fun retroArchFlatLayoutUsesPlaceholder() {
        assertEquals("retroarch:_flat/Super Mario World", GameIds.retroArch(null, "Super Mario World"))
        assertEquals("retroarch:_flat/Super Mario World", GameIds.retroArch("  ", "Super Mario World"))
    }

    @Test
    fun coreOfParsesRetroArchOnly() {
        assertEquals("snes9x", GameIds.coreOf("retroarch:snes9x/Super Mario World"))
        assertEquals("mgba", GameIds.coreOf("retroarch:mgba/Pokemon Emerald"))
        assertNull(GameIds.coreOf("retroarch:_flat/Super Mario World"))
        assertNull(GameIds.coreOf("psp:ULJM05440"))
    }

    /** core 名字里允许带斜杠吗？不允许——它来自目录名，而目录名不能含 `/`。 */
    @Test
    fun coreIsFirstPathSegment() {
        assertEquals("snes9x", GameIds.coreOf("retroarch:snes9x/a/b"))
    }
}
