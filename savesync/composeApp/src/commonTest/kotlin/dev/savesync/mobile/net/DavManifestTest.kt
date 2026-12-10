package dev.savesync.mobile.net

import dev.savesync.mobile.domain.SlotKind
import dev.savesync.mobile.spi.RemoteSlotRef
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class DavManifestTest {

    private fun ref(gameId: String, path: String, kind: SlotKind = SlotKind.FILE) =
        RemoteSlotRef(gameId, path, kind)

    @Test
    fun `往返保留中文空格与斜杠`() {
        val slots = listOf(
            ref("retroarch:snes9x/Super Mario World", "snes9x/Super Mario World.srm"),
            ref("psp:ULJM05440", "SAVEDATA/ULJM05440", SlotKind.DIRECTORY),
        )
        val text = DavManifest.encode("dev-1234-abcd", slots)
        val decoded = assertNotNull(DavManifest.decode(text))
        assertEquals("dev-1234-abcd", decoded.deviceId)
        assertEquals(slots.map { it.key }.toSet(), decoded.slots.map { it.key }.toSet())
        assertEquals(SlotKind.DIRECTORY, decoded.slots.first { it.gameId == "psp:ULJM05440" }.slotKind)
    }

    @Test
    fun `制表符与换行被转义`() {
        val slots = listOf(ref("a\tb", "c\nd"))
        val text = DavManifest.encode("dev", slots)
        // 一行一条：转义失败会让行数变成 4
        assertEquals(3, text.trimEnd('\n').lines().size)
        val decoded = assertNotNull(DavManifest.decode(text))
        assertEquals("a\tb", decoded.slots.single().gameId)
        assertEquals("c\nd", decoded.slots.single().slotPath)
    }

    @Test
    fun `同一集合不同顺序产出逐字节相同`() {
        val a = listOf(ref("g2", "s2"), ref("g1", "s1"))
        val b = listOf(ref("g1", "s1"), ref("g2", "s2"))
        assertEquals(DavManifest.encode("dev", a), DavManifest.encode("dev", b))
    }

    @Test
    fun `重复槽位只写一次`() {
        val slots = listOf(ref("g1", "s1"), ref("g1", "s1"))
        val decoded = assertNotNull(DavManifest.decode(DavManifest.encode("dev", slots)))
        assertEquals(1, decoded.slots.size)
    }

    @Test
    fun `头部不对返回 null 而不是空表`() {
        assertNull(DavManifest.decode(""))
        assertNull(DavManifest.decode("hello world\nslot a\tb\tFILE"))
        // 版本号不同也算不认识——宁可少拉，不要按错格式解析
        assertNull(DavManifest.decode("savesync-manifest 2\ndevice x"))
    }

    @Test
    fun `空清单是合法的`() {
        val decoded = assertNotNull(DavManifest.decode(DavManifest.encode("dev", emptyList())))
        assertEquals("dev", decoded.deviceId)
        assertEquals(0, decoded.slots.size)
    }

    @Test
    fun `坏行跳过 未知关键字忽略`() {
        val text = """
            savesync-manifest 1
            device devA
            name 我的手机
            slot 只有两个字段	FILE
            slot g1	s1	FILE
            slot g2	s2	WHAT
        """.trimIndent()
        val decoded = assertNotNull(DavManifest.decode(text))
        assertEquals(listOf("g1"), decoded.slots.map { it.gameId })
    }
}
