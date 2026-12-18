package dev.savesync.mobile.net

import dev.savesync.mobile.domain.DeviceName
import dev.savesync.mobile.domain.SlotKind
import dev.savesync.mobile.spi.RemoteSlotRef

/**
 * 设备清单的编解码（`devices/<deviceId8>/manifest.txt`）。
 *
 * **为什么不是 JSON**：项目刻意不引 `kotlinx.serialization`（云盘配置也是逐字段存 key），
 * 而清单结构只有三层，用制表符分隔的纯文本足够，还能手工排查——真机上 `curl` 一眼能看懂。
 *
 * 格式（`\t` 是真制表符）：
 * ```
 * savesync-manifest 1
 * device <deviceId>
 * name <设备名>            ← 可选（v0.3.39）；归一后为空时不写这一行
 * slot <gameId>\t<slotPath>\t<FILE|DIRECTORY>
 * ```
 *
 * 字段里的 `\`、制表符、换行按 `\\` `\t` `\n` `\r` 转义。行首未知的关键字**忽略而不报错**：
 * 旧客户端读到带 `name` 的新清单照常工作；新客户端读到没有 `name` 的老清单时 `Decoded.name` 为空串。
 */
object DavManifest {

    const val VERSION = 1
    private const val HEADER = "savesync-manifest $VERSION"
    private const val SLOT = "slot"
    private const val DEVICE = "device"
    private const val NAME = "name"

    data class Decoded(
        val deviceId: String,
        val slots: List<RemoteSlotRef>,
        /** 设备名（已归一，最长 [DeviceName.MAX_LENGTH] 字符）；老清单 / 没写 / 空名称为空串。 */
        val name: String = "",
    )

    /**
     * [name] 为空（或归一后为空）时输出与老版本**逐字节一致**——已发布过的清单不会因为升级
     * 而被迫多传一次；有名字时在 `device` 行之后多写一行 `name`。
     */
    fun encode(deviceId: String, slots: List<RemoteSlotRef>, name: String = ""): String {
        val sb = StringBuilder()
        sb.append(HEADER).append('\n')
        sb.append(DEVICE).append(' ').append(escape(deviceId)).append('\n')
        val cleanName = DeviceName.normalize(name)
        if (cleanName.isNotEmpty()) {
            sb.append(NAME).append(' ').append(escape(cleanName)).append('\n')
        }
        // 排序后再写：同样的集合必须产出逐字节相同的文本，
        // 实现方才能用"文本没变就不 PUT"来省掉每次同步的一次上传
        slots
            .distinctBy { it.key }
            .sortedWith(compareBy({ it.gameId }, { it.slotPath }))
            .forEach { ref ->
                sb.append(SLOT).append(' ')
                    .append(escape(ref.gameId)).append('\t')
                    .append(escape(ref.slotPath)).append('\t')
                    .append(ref.slotKind.name)
                    .append('\n')
            }
        return sb.toString()
    }

    /** 解析失败返回 `null`（不是空表）：空表意味着"这台设备什么都没有"，与"文件坏了"必须区分。 */
    fun decode(text: String): Decoded? {
        val lines = text.lineSequence().toList()
        if (lines.firstOrNull()?.trim() != HEADER) return null
        var deviceId = ""
        var name = ""
        val slots = ArrayList<RemoteSlotRef>()
        for (raw in lines.drop(1)) {
            val line = raw.trimEnd('\r')
            if (line.isEmpty()) continue
            when {
                line.startsWith("$DEVICE ") -> deviceId = unescape(line.removePrefix("$DEVICE "))
                line.startsWith("$NAME ") -> if (name.isEmpty()) {
                    name = DeviceName.normalize(unescape(line.removePrefix("$NAME ")))
                }
                line.startsWith("$SLOT ") -> {
                    val parts = line.removePrefix("$SLOT ").split('\t')
                    if (parts.size < 3) continue // 坏行跳过，不让一行毁掉整份清单
                    val kind = runCatching { SlotKind.valueOf(parts[2].trim()) }.getOrNull() ?: continue
                    val gameId = unescape(parts[0])
                    val slotPath = unescape(parts[1])
                    if (gameId.isEmpty()) continue
                    slots += RemoteSlotRef(gameId, slotPath, kind)
                }
                else -> Unit // 未知关键字：向前兼容，忽略
            }
        }
        return Decoded(deviceId, slots, name)
    }

    private fun escape(s: String): String = buildString(s.length + 8) {
        for (ch in s) {
            when (ch) {
                '\\' -> append("\\\\")
                '\t' -> append("\\t")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                else -> append(ch)
            }
        }
    }

    private fun unescape(s: String): String = buildString(s.length) {
        var i = 0
        while (i < s.length) {
            val ch = s[i]
            if (ch == '\\' && i + 1 < s.length) {
                when (s[i + 1]) {
                    '\\' -> { append('\\'); i += 2 }
                    't' -> { append('\t'); i += 2 }
                    'n' -> { append('\n'); i += 2 }
                    'r' -> { append('\r'); i += 2 }
                    else -> { append(ch); i++ }
                }
            } else {
                append(ch)
                i++
            }
        }
    }
}
