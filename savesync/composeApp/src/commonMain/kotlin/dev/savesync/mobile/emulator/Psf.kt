package dev.savesync.mobile.emulator

/**
 * `PARAM.SFO` 解析（架构 §5.7）。
 *
 * PSP 存档目录自己就带着名字：`SAVEDATA/<gameId>/PARAM.SFO` 里的 `TITLE` 字段。
 * 格式很简单，但有三个坑会让"顺手写的解析器"在某些存档上静默失败：
 *
 * 1. **magic 是 `00 'P' 'S' 'F'`**（第一个字节是 0x00，不是字符串 `\0PSF` 的可见部分）
 * 2. 所有整数都是**小端**
 * 3. `data_len` **包含结尾的 `\0`**，按它切片会多出一个字节；按 C 字符串读才干净
 *
 * 解析失败一律返回空 Map / `null`，**绝不抛异常**：一个损坏的 SFO 不该让整次同步失败，
 * 显示名退化成 `gameId` 即可（§5.7「有就用、没有显示 ID」）。
 */
object Psf {

    /** 只取字符串型条目；整数型（如 `PARENTAL_LEVEL`）不需要。 */
    fun readStrings(bytes: ByteArray): Map<String, String> {
        if (bytes.size < 20) return emptyMap()
        if (bytes[0] != 0.toByte() ||
            bytes[1] != 'P'.code.toByte() ||
            bytes[2] != 'S'.code.toByte() ||
            bytes[3] != 'F'.code.toByte()
        ) {
            return emptyMap()
        }

        val keyTableStart = le32(bytes, 8)
        val dataTableStart = le32(bytes, 12)
        val count = le32(bytes, 16)
        // 损坏的长度字段会让我们越界读；正常 SFO 条目数是个位数
        if (count <= 0 || count > MAX_ENTRIES) return emptyMap()
        if (keyTableStart < 0 || dataTableStart < 0) return emptyMap()

        val out = LinkedHashMap<String, String>()
        for (i in 0 until count) {
            val base = HEADER_SIZE + i * ENTRY_SIZE
            if (base + ENTRY_SIZE > bytes.size) break

            val keyOffset = le16(bytes, base)
            val dataFmt = le16(bytes, base + 2)
            val dataLen = le32(bytes, base + 4)
            val dataOffset = le32(bytes, base + 12)

            val key = cString(bytes, keyTableStart + keyOffset, Int.MAX_VALUE)
            if (key.isEmpty()) continue

            // 字符串型的低字节都是 0x04（0x0204 / 0x0404 / 0x0004 各版本都用过），
            // 按低字节判比按具体值判稳，不会因为某个变体整份 SFO 全读不出来
            if ((dataFmt and 0xFF) == 0x04) {
                out[key] = cString(bytes, dataTableStart + dataOffset, dataLen)
            }
        }
        return out
    }

    /** `TITLE` 就是游戏名；空串与纯空白都当没有（有些存档会写 `" "`）。 */
    fun title(bytes: ByteArray): String? =
        readStrings(bytes)["TITLE"]?.trim()?.takeIf { it.isNotEmpty() }

    private fun cString(bytes: ByteArray, start: Int, maxLen: Int): String {
        if (start < 0 || start >= bytes.size) return ""
        val end = minOf(bytes.size, if (maxLen == Int.MAX_VALUE) bytes.size else start + maxLen)
        var i = start
        while (i < end && bytes[i] != 0.toByte()) i++
        return bytes.decodeToString(start, i)
    }

    private fun le16(b: ByteArray, at: Int): Int =
        (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8)

    private fun le32(b: ByteArray, at: Int): Int =
        (b[at].toInt() and 0xFF) or
            ((b[at + 1].toInt() and 0xFF) shl 8) or
            ((b[at + 2].toInt() and 0xFF) shl 16) or
            ((b[at + 3].toInt() and 0xFF) shl 24)

    private const val HEADER_SIZE = 20
    private const val ENTRY_SIZE = 16
    private const val MAX_ENTRIES = 1024
}
