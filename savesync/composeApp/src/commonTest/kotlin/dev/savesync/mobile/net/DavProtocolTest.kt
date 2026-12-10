package dev.savesync.mobile.net

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * 远端路径编码：`esc` 是"单段安全名"，必须满足三条硬约束。
 *
 * 这三条都不是审美问题——违反了服务端会 404 / 两个游戏互相覆盖 / 版本解析失败，
 * 而且全部只在真机 + 真 WebDAV 上才暴露（M3 实测踩过 `%2F` → Apache 404）。
 */
class DavProtocolTest {

    @Test
    fun `安全字符原样保留不加后缀`() {
        // versionKey 会被 esc 后再 parseVersionKey 解析，加任何后缀都会解析失败
        val key = DavProtocol.versionKey(1_700_000_000_000L, "device01", "abcdef0123456789", SlotKindTag.FILE)
        assertEquals(key, DavProtocol.esc(key))
        assertTrue(key.endsWith(".sav"))
    }

    @Test
    fun `含斜杠的游戏ID不产生路径分隔`() {
        val id = "retroarch:snes9x/Super Mario World"
        val seg = DavProtocol.esc(id)
        assertFalse(seg.contains('/'), "单段里出现 / 会把目录拆成多级")
        assertFalse(seg.contains('%'), "百分号编码在 Apache 上会被解码回 /，MKCOL 404")
        assertTrue(seg.startsWith("retroarch_snes9x_Super_Mario_World-"))
    }

    @Test
    fun `替换后追加短hash防碰撞`() {
        val a = DavProtocol.esc("a/b")
        val b = DavProtocol.esc("a_b")
        assertNotEquals(a, b, "a/b 与 a_b 替换后同形，必须靠 hash 区分")
        assertTrue(a.endsWith("-" + dev.savesync.mobile.util.sha256Hex("a/b".encodeToByteArray()).take(8)))
    }

    @Test
    fun `同一输入稳定`() {
        val id = "psp:ULJM05440"
        assertEquals(DavProtocol.esc(id), DavProtocol.esc(id))
    }

    @Test
    fun `存档路径保留层级`() {
        val p = DavProtocol.escPath("SAVEDATA/ULJM05440")
        assertEquals("SAVEDATA/ULJM05440", p, "安全字符不该被改动")
        assertEquals(2, p.split('/').size)
    }

    @Test
    fun `游戏目录与槽位目录拼接正确`() {
        val g = DavProtocol.gameDir("psp:ULJM05440")
        assertTrue(g.startsWith("${DavProtocol.ROOT}/${DavProtocol.GAMES}/"))
        assertFalse(g.substringAfterLast('/').contains(':'))

        val id = "retroarch:snes9x/Super Mario World"
        val s = DavProtocol.slotDir(id, "Super Mario World.srm")
        // 槽位是单文件时，相对路径就是文件名——不能因为空格把层级写坏
        assertEquals("${DavProtocol.gameDir(id)}/${DavProtocol.escPath("Super Mario World.srm")}", s)
        assertFalse(s.contains("//"))
    }

    @Test
    fun `版本URL末段是版本名`() {
        val url = DavProtocol.versionUrl("psp:ULJM05440", "SAVEDATA/ULJM05440", "v20261210T120000Z-dev00001-abcdef01")
        assertTrue(url.endsWith("/v20261210T120000Z-dev00001-abcdef01"))
    }
}
