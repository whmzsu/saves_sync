package dev.savesync.mobile.net

/**
 * 每个云端版本附带的「原始文件修改时间表」（v0.3.44，方案 A）。
 *
 * 为什么需要它：WebDAV `PUT` 不携带本地 mtime，服务端把文件的修改时间记成**上传时刻**；
 * 恢复下载又逐文件写新文件，mtime 变成**恢复时刻**。PPSSPP 的存档列表日期读的是
 * `PARAM.SFO` 的 mtime，于是同一份存档同步/恢复一次，游戏里显示的保存时间就换成了拷贝时间。
 * 时间戳不在存档内容里，只能自己带一份旁路表。
 *
 * 格式（`\t` 是真制表符，与 `DavManifest` 同一套纯文本风格）：
 * ```
 * savesync-mtime 1
 * <mtimeMillis>\t<转义相对路径>
 * ```
 * 相对路径按 [DavProtocol.escLeafPath] 转义（可逆、只含路径安全字符），排序后写出以便同样内容
 * 逐字节相同。**单文件槽位**只有一项，相对路径为空串（写出来就是行首一个制表符）。
 *
 * 缺表 / 表坏了 / 有未知行：调用方一律当作"这版没有时间信息"，照旧恢复（不拦流程）——
 * 时间表是附加信息，旧客户端上传的历史版本本来就没有。
 */
object SlotTimes {

    const val HEADER = "savesync-mtime 1"

    /** 单文件槽位在表里的键。 */
    const val SINGLE_KEY = ""

    fun encode(entries: Map<String, Long>): String {
        val sb = StringBuilder(HEADER).append('\n')
        for ((rel, millis) in entries.toSortedMap()) {
            if (millis <= 0L) continue
            sb.append(millis).append('\t').append(DavProtocol.escLeafPath(rel)).append('\n')
        }
        return sb.toString()
    }

    /** 解析失败（非本格式）返回空表：时间表永远只是"有则用"，不能因为坏了就挡住恢复。 */
    fun decode(text: String): Map<String, Long> {
        val lines = text.lineSequence().toList()
        if (lines.firstOrNull()?.trimEnd('\r') != HEADER) return emptyMap()
        val out = LinkedHashMap<String, Long>()
        for (raw in lines.drop(1)) {
            val line = raw.trimEnd('\r')
            if (line.isEmpty()) continue
            val tab = line.indexOf('\t')
            if (tab <= 0) continue
            val millis = line.substring(0, tab).toLongOrNull() ?: continue
            if (millis <= 0L) continue
            val rel = DavProtocol.unescLeafPath(line.substring(tab + 1))
            out[rel] = millis
        }
        return out
    }
}
