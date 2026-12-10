package dev.savesync.mobile.emulator

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * `PARAM.SFO` 解析（§5.7）。用**真实的二进制布局**构造样例，而不是 Mock：
 * 这个解析器一旦错位，表现是"所有游戏都显示成 gameId"，很难在真机上发现。
 */
class PsfTest {

    @Test
    fun `读出 TITLE`() {
        val sfo = buildSfo(
            "TITLE" to "Monster Hunter Portable 3rd",
            "CATEGORY" to "UG",
        )

        assertEquals("Monster Hunter Portable 3rd", Psf.title(sfo))
        assertEquals(2, Psf.readStrings(sfo).size, "非字符串型之外的条目都应读到")
    }

    @Test
    fun `非 PSF 字节不抛异常 返回空`() {
        assertTrue(Psf.readStrings(byteArrayOf(1, 2, 3, 4, 5)).isEmpty())
        assertNull(Psf.title("not a sfo file at all".encodeToByteArray()))
    }

    @Test
    fun `TITLE 为空串或纯空白时当作没有`() {
        assertNull(Psf.title(buildSfo("TITLE" to "   ")))
    }

    @Test
    fun `data_len 含结尾零字节 不能把零字节读进字符串`() {
        val title = Psf.title(buildSfo("TITLE" to "AB"))
        assertEquals(2, title!!.length, "按 data_len 切片会多出一个 \\u0000")
    }

    /**
     * 构造真实格式的 PARAM.SFO：
     * 头 20 字节（magic `00 PSF`、版本、key 表起点、data 表起点、条目数），
     * 之后每条 16 字节（key 偏移 / 格式 / 长度 / 最大长度 / data 偏移），全小端。
     */
    private fun buildSfo(vararg entries: Pair<String, String>): ByteArray {
        val keyTableStart = 20 + entries.size * 16

        val keys = StringBuilder()
        val keyOffsets = entries.map { (k, _) -> keys.length.also { keys.append(k).append('\u0000') } }
        val dataTableStart = keyTableStart + keys.length

        val data = ArrayList<Byte>()
        val dataOffsets = entries.map { (_, v) ->
            data.size.also {
                data.addAll(v.encodeToByteArray().toList())
                data.add(0)
            }
        }

        val out = ArrayList<Byte>()
        out += byteArrayOf(0, 'P'.code.toByte(), 'S'.code.toByte(), 'F'.code.toByte()).toList()
        out += byteArrayOf(0x01, 0x01, 0, 0).toList()
        out.le32(keyTableStart)
        out.le32(dataTableStart)
        out.le32(entries.size)

        entries.forEachIndexed { i, (_, v) ->
            val len = v.encodeToByteArray().size + 1
            out.le16(keyOffsets[i])
            out.le16(0x0204)
            out.le32(len)
            out.le32(len)
            out.le32(dataOffsets[i])
        }
        out += keys.toString().encodeToByteArray().toList()
        out += data
        return out.toByteArray()
    }

    private fun MutableList<Byte>.le16(v: Int) {
        add((v and 0xFF).toByte())
        add(((v shr 8) and 0xFF).toByte())
    }

    private fun MutableList<Byte>.le32(v: Int) {
        add((v and 0xFF).toByte())
        add(((v shr 8) and 0xFF).toByte())
        add(((v shr 16) and 0xFF).toByte())
        add(((v shr 24) and 0xFF).toByte())
    }
}
