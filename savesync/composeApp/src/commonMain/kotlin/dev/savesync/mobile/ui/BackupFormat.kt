package dev.savesync.mobile.ui

import androidx.compose.ui.graphics.ImageBitmap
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
 * 一个能"打开这个备份目录"的应用（v1.43）。
 *
 * 为什么要列清单让用户选，而不是像 v1.42 那样在代码里排好优先级直接开：
 * 安卓**没有**"打开某个目录"的标准 Intent，各家文件管理器对
 * `ACTION_VIEW` + 目录 MIME 的支持五花八门——有的定点到位，有的只认 `content://`
 * 目录 URI，有的收下 Intent 却打开自己的首页。谁行谁不行只有点开才知道，
 * 所以**把系统查出来的候选原样摆出来**，选错了是他自己选的。
 *
 * 清单**完全由 PackageManager 的查询结果生成**（v1.44 起）：这里没有包名白名单，
 * 也没有"这个应用能删"之类的说明。理由很实际——白名单得跟着每台手机、
 * 每个应用版本手工维护，维护不动的那天它就开始说假话。
 */
data class FolderApp(
    /** 显示用的应用名（来自 PackageManager，不是包里写死的）。 */
    val label: String,
    val packageName: String,
    /** 点名启动用的活动名。同一个应用可能声明多个入口，这里只留一个。 */
    val activityName: String,
    /** 用哪种 URI 点火：`file://` 还是 `content://…/document/…`。 */
    val kind: FolderUriKind,
    val icon: ImageBitmap? = null,
)

enum class FolderUriKind { FILE, DOCUMENT }

/**
 * 点「备份目录」后的结果：要么给出候选清单让人挑，要么说清为什么没有清单。
 *
 * [apps] 的顺序就是界面显示顺序——同一包名只留第一次出现的那个入口
 * （ES 就声明了两个 Activity，全列出来会变成"ES 文件浏览器"两条，看着像 bug）。
 */
data class FolderApps(
    val apps: List<FolderApp> = emptyList(),
    val blocked: FolderBlock = FolderBlock.NONE,
) {
    val isEmpty: Boolean get() = apps.isEmpty()
}

/** 为什么连候选清单都给不出——这三种都不是"打不开"，是"根本轮不到选"。 */
enum class FolderBlock {
    NONE,

    /** 备份在应用私有目录里，外部应用读不到，任何文件管理器都看不见。 */
    PRIVATE,

    /** 备份目录还不存在（这个模拟器还没备份过）。 */
    MISSING,
}

/**
 * 按包名去重，先到先得（v1.43）。
 *
 * 同一个应用可能同时声明 `file://` 与 `content://` 两种入口（ES 还额外声明了"传输站"），
 * 逐个列出来会变成好几条同名项，看着像 bug。保留第一次出现的那个——
 * 调用方先查 `file://`、再查 `content://`，所以留下的是更可能定点到位的那个。
 *
 * 纯函数，方便在 JVM 单测里钉住"去重 + 保序"这两件事：真机上没法断言顺序，
 * 但这恰恰是用户最先看到的东西。
 */
fun dedupeFolderApps(apps: List<FolderApp>): List<FolderApp> {
    val seen = HashSet<String>(apps.size)
    val out = ArrayList<FolderApp>(apps.size)
    for (app in apps) {
        if (!seen.add(app.packageName)) continue
        out.add(app)
    }
    return out
}

/** 点「用哪个应用打开」之后的结果。 */
enum class OpenFolderResult {
    /** 已经交给选中的那个应用了。停在哪、能不能删，由那个应用自己决定。 */
    OPENED,

    /** 选中的应用调不起来（被卸载、被禁用、或者拒绝了这个 Intent）。 */
    FAILED,

    /** 一个能接收这个目录的应用都没有。 */
    NO_APP,

    /** 备份在应用私有目录里，外部应用根本读不到——不是"打不开"，是"看不到"。 */
    PRIVATE,

    /** 备份目录还不存在（这个模拟器还没备份过）。 */
    MISSING,
}
