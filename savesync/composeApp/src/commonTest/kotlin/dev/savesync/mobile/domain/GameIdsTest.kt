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
