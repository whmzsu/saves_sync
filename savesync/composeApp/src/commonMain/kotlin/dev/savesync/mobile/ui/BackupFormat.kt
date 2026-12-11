package dev.savesync.mobile.ui

import kotlin.math.roundToInt

/**
 * 字节数转人话（v1.40，备份占用用）。
 *
 * 只做一件事：把 `1234567` 变成 `1.2 MB`。规则写死在这里而不是各页自己拼，
 * 是因为同一个数字在两处显示成 `1.2 MB` 和 `1.18 MB` 时，用户会以为其中一个是错的。
 */
fun formatBytes(bytes: Long): String {
    if (bytes <= 0L) return "0 B"
    val units = listOf("B", "KB", "MB", "GB", "TB")
    var value = bytes.toDouble()
    var unit = 0
    while (value >= 1024 && unit < units.lastIndex) {
        value /= 1024
        unit += 1
    }
    val text = when {
        unit == 0 -> value.toLong().toString()
        // 三位数不带小数：`999 MB` 比 `999.0 MB` 好读，也更不容易被当成精确值
        value >= 100 -> value.roundToInt().toString()
        else -> oneDecimal(value)
    }
    return "$text ${units[unit]}"
}

private fun oneDecimal(v: Double): String = (v * 10).roundToInt().let { "${it / 10}.${it % 10}" }

/**
 * 「用文件管理器打开备份目录」的结果。
 *
 * 为什么要枚举结果而不是返回 Boolean：安卓**没有**"打开某个目录"的标准 Intent，
 * 各 ROM 的文件管理器支持度参差不齐（MIUI 会忽略 `resource/folder`）。硬说"已打开"
 * 就是这个项目一直在防的那种假话，所以每种失败都有自己的样子，界面才能说清为什么。
 */
enum class OpenFolderResult {
    /** 已交给某个文件管理器，且直接停在备份目录上。 */
    OPENED,

    /**
     * 文件浏览器打开了，但没停在备份目录上（安卓 7.x 不认 `EXTRA_INITIAL_URI`）。
     *
     * v1.40 时这是常态——目录叫 `.savesync-bak`，点开头是隐藏的，DocumentsUI 拒绝进入，
     * 只能定位到父目录。v1.41 改名后只剩老系统会走到这里，界面必须把这件事说出来，
     * 否则用户在自己眼前找不到目录，会以为"备份没了"。
     */
    OPENED_AT_PARENT,

    /** 没有任何应用认领这个目录（系统里没有能浏览该目录的文件浏览器）。 */
    NO_APP,

    /** 备份在应用私有目录里，外部应用根本读不到——不是"打不开"，是"看不到"。 */
    PRIVATE,

    /** 备份目录还不存在（这个模拟器还没备份过）。 */
    MISSING,
}
