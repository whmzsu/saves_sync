package dev.savesync.mobile.domain

/**
 * 设备名（v0.3.39）：一台设备给自己起的名字，写进设备清单的 `name` 行、显示在恢复页顶部横幅，
 * 也出现在别的设备的版本行里（`来自 <名字>（<短ID>）`）。
 *
 * 唯一判据源：默认取系统机型名（`Build.MODEL`），设置页可自定义；两者都先过 [normalize]，
 * 所以「本机看到的名字」「别人看到的名字」「上传到云端的名字」永远是同一个字符串。
 *
 * 名字**只给人看**：不参与 `gameId`、`versionKey`、合并/冲突/勾选任何判据。
 */
object DeviceName {

    /** 上传与展示的最长字符数（超出截断）。短 ID 仍在括号里，不会因为名字长就认不出是哪台。 */
    const val MAX_LENGTH = 24

    /**
     * 归一化：控制字符当空白、连续空白折叠成一个空格、去首尾空白、最多 [MAX_LENGTH] 个字符。
     *
     * 空串表示「没有名字」——调用方据此不写清单的 `name` 行、界面退回「另一台设备」旧文案。
     */
    fun normalize(raw: String): String = cap(clean(raw), MAX_LENGTH).trimEnd()

    /** 展示用：超过 [MAX_LENGTH] 的原始名字截成前 24 字符 + `…`（远端名字不可信，先清洗再截断）。 */
    fun display(raw: String): String {
        val cleaned = clean(raw)
        if (cleaned.length <= MAX_LENGTH) return cleaned
        return cap(cleaned, MAX_LENGTH).trimEnd() + "…"
    }

    /**
     * 生效名 = 设置页自定义名（若归一后非空），否则系统机型名（同样归一）。
     * 两者都空则返回空串——不编造名字。
     */
    fun resolve(override: String?, model: String): String {
        val custom = normalize(override.orEmpty())
        return custom.ifEmpty { normalize(model) }
    }

    private fun clean(raw: String): String {
        val sb = StringBuilder(raw.length)
        var pendingSpace = false
        for (ch in raw) {
            val code = ch.code
            val control = code < 0x20 || code == 0x7F || code in 0x80..0x9F
            if (control || ch.isWhitespace()) {
                if (sb.isNotEmpty()) pendingSpace = true
                continue
            }
            if (pendingSpace) {
                sb.append(' ')
                pendingSpace = false
            }
            sb.append(ch)
        }
        return sb.toString().trimEnd()
    }

    /** 截到最多 [max] 个字符，不把代理对（emoji 等）从中间劈开。 */
    private fun cap(s: String, max: Int): String {
        if (s.length <= max) return s
        var end = max
        if (end > 0 && s[end - 1].code in 0xD800..0xDBFF) end--
        return s.substring(0, end)
    }
}
