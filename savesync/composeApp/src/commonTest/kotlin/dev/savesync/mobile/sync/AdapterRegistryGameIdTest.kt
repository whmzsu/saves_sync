package dev.savesync.mobile.sync

import dev.savesync.mobile.testing.FakeAdapter
import dev.savesync.mobile.testing.FakeRegistry
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * `gameId` → 适配器的认领规则（v1.59）。
 *
 * 这条规则错了不会崩，只会**悄悄写错地方**：加 NDS 时 `nds:` 落到兜底分支，
 * 被当成 PPSSPP，恢复页把 NDS 档列进「PPSSPP · 游戏存档」，本地路径按 PPSSPP 的根拼，
 * 于是明明本机有档却显示「云端有 · 本地没有」——界面说的每句话都是假的。
 *
 * 所以这里钉死两件事：四个平台各自认领对人；**认不出的平台必须返回 null，不许兜底**。
 */
class AdapterRegistryGameIdTest {

    /** 顺序刻意让 PPSSPP 排第一：兜底分支当年就是"取列表里第一个非 custom"。 */
    private val registry = FakeRegistry(
        listOf(
            FakeAdapter(id = "ppsspp"),
            FakeAdapter(id = "retroarch"),
            FakeAdapter(id = "custom"),
            FakeAdapter(id = "drastic"),
        ),
    )

    @Test
    fun `nds 归 DraStic 而不是兜底的 PPSSPP`() {
        assertEquals("drastic", registry.byGameId("nds:NewSuperMarioBros")?.id)
    }

    @Test
    fun `四个平台各自认领`() {
        assertEquals("ppsspp", registry.byGameId("psp:ULJM05440")?.id)
        assertEquals("retroarch", registry.byGameId("retroarch:snes9x:SuperMarioWorld")?.id)
        assertEquals("custom", registry.byGameId("custom:GBA")?.id)
        assertEquals("drastic", registry.byGameId("nds:Pokemon")?.id)
    }

    @Test
    fun `认不出的平台返回 null 不兜底`() {
        // GBA/3DS 之类还没适配的平台：宁可让恢复页说"没有能写回这个游戏的模拟器"，
        // 也不能拿 PPSSPP 的规则往别的模拟器目录里写
        assertNull(registry.byGameId("gba:PokemonEmerald"))
        assertNull(registry.byGameId(""))
        assertNull(registry.byGameId("没有冒号的脏数据"))
    }

    @Test
    fun `平台认领但适配器未注册时也返回 null`() {
        val onlyPsp = FakeRegistry(listOf(FakeAdapter(id = "ppsspp")))
        assertNull(onlyPsp.byGameId("nds:NewSuperMarioBros"))
    }
}
