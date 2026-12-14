package dev.savesync.mobile.net

import dev.savesync.mobile.domain.PlatformTag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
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
    fun `目录内文件名可逆转义`() {
        // PS2 的即时存档就是这个形状：空格 + 圆括号。按 esc() 有损转义后，
        // 恢复出来的文件名会变（模拟器找不到档），聚合校验还会当场对不上
        val name = "SLUS-20062 (0F32A1C4).00.p2s"
        val escaped = DavProtocol.escLeaf(name)
        assertEquals(name, DavProtocol.unescLeaf(escaped))
        assertTrue(
            escaped.all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '.' || it == '_' || it == '-' || it == '~' },
            "转义结果只能是 URL 安全字符：$escaped",
        )

        // 中文（多字节）与转义符本身
        for (n in listOf("存档~1.sav", "a~b", "100%~mixed.txt", "no_need.sav")) {
            assertEquals(n, DavProtocol.unescLeaf(DavProtocol.escLeaf(n)), n)
        }
    }

    @Test
    fun `目录内路径逐段转义且保留层级`() {
        val p = "Mcd001/SCES-12345 (E).mcd"
        val e = DavProtocol.escLeafPath(p)
        assertEquals(2, e.split('/').size, "层级不能被转义吃掉：$e")
        assertEquals(p, DavProtocol.unescLeafPath(e))
    }

    @Test
    fun `老数据的文件名原样返回 不被当成转义`() {
        // v1.79 之前按 esc() 存下的名字里没有 `~`，还原时必须原样返回，
        // 否则会把一批本来还能读到内容的老版本也读错
        val legacy = "SLUS-20062__0F32A1C4_.00.p2s-170b3b35"
        assertEquals(legacy, DavProtocol.unescLeaf(legacy))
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

    // ── 平台段（v1.45）：即时存档的版本名要能带架构/系统/核心版本 ──────────────

    @Test
    fun `带平台段的版本名可解析回三段`() {
        val tag = PlatformTag(abi = "a64", osSdk = 34, variant = "ra-snes9x")
        val key = DavProtocol.versionKey(1_767_000_000_000L, "device01", "abcdef0123456789", SlotKindTag.FILE, tag.encoded)
        val parsed = DavProtocol.parseVersionKey(key)
        assertNotNull(parsed, "带平台段的名字必须仍能解析：$key")
        assertEquals("a64", parsed.platform?.abi)
        assertEquals(34, parsed.platform?.osSdk)
        assertEquals("ra-snes9x", parsed.platform?.variant)
        assertEquals("abcdef01", parsed.checksum8)
    }

    @Test
    fun `平台段不影响安全字符判定`() {
        // 版本名会被 esc 后再落盘；esc 只要改动一个字符，parseVersionKey 就再也读不回来
        val key = DavProtocol.versionKey(
            1_767_000_000_000L, "device01", "abcdef0123456789", SlotKindTag.FILE,
            PlatformTag("a64", 34, "pp-1.17.1").encoded,
        )
        assertEquals(key, DavProtocol.esc(key))
        assertNotNull(DavProtocol.parseVersionKey(key))
    }

    @Test
    fun `老版本名没有平台段 解析为未知而不是同构`() {
        val old = "v20261210T120000Z-dev00001-abcdef01.sav"
        val parsed = DavProtocol.parseVersionKey(old)
        assertNotNull(parsed, "云端躺着大量 v1.44 之前上传的名字，必须继续认")
        assertNull(parsed.platform, "没有平台段 = 不知道，不能当成'与本机一致'")
    }

    @Test
    fun `平台段缺版本段也合法`() {
        // 电池存档不带这段；即时存档拿不到核心时也会只写 abi+os
        val key = DavProtocol.versionKey(
            1_767_000_000_000L, "device01", "abcdef0123456789", SlotKindTag.DIRECTORY, "x64-o33",
        )
        val parsed = DavProtocol.parseVersionKey(key)
        assertEquals("x64", parsed?.platform?.abi)
        assertEquals(33, parsed?.platform?.osSdk)
        assertNull(parsed?.platform?.variant)
    }

    @Test
    fun `地址归一化 补末尾斜杠`() {
        assertEquals("http://192.168.1.68:8080/", DavProtocol.normalizeBase("http://192.168.1.68:8080"))
        assertEquals("http://192.168.1.68:8080/", DavProtocol.normalizeBase("  http://192.168.1.68:8080/  "))
        assertEquals("https://dav.jianguoyun.com/dav/", DavProtocol.normalizeBase("https://dav.jianguoyun.com/dav/"))
    }

    @Test
    fun `地址归一化 剥掉用户粘进来的应用命名空间`() {
        // 用户把完整地址连同 /save-sync/v1 一起粘进来：不剥就会拼成 /save-sync/v1/save-sync/v1 → 404，
        // 而预检只会说"路径不存在，检查末尾斜杠"（M17 从零验收实测）
        assertEquals("http://192.168.1.68:8080/", DavProtocol.normalizeBase("http://192.168.1.68:8080/save-sync/v1/"))
        assertEquals("http://192.168.1.68:8080/", DavProtocol.normalizeBase("http://192.168.1.68:8080/save-sync/v1"))
        // 只剥一次：再多一层就说明用户填的不是本应用的命名空间，原样保留比乱猜安全
        assertEquals(
            "http://h/save-sync/v1/",
            DavProtocol.normalizeBase("http://h/save-sync/v1/save-sync/v1/"),
        )
    }

    @Test
    fun `地址归一化 空值仍然是空`() {
        assertEquals("", DavProtocol.normalizeBase("   "))
    }
}
