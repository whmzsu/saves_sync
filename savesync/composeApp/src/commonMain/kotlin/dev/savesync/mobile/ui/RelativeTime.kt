package dev.savesync.mobile.ui

/**
 * 相对时间的纯文案（不引 `kotlinx-datetime`：只需要差值，绝对时间由平台格式化）。
 *
 * 负数一律按"刚刚"处理：用户校时/NTP 跳变会让 `now - at` 变负，
 * 显示"−3 分钟前"比不显示更让人怀疑这个 App 的数据。
 */
object RelativeTime {

    fun ago(now: Long, at: Long?): String {
        if (at == null || at <= 0L) return "从未"
        val d = now - at
        return when {
            d < 60_000L -> "刚刚"
            d < 3_600_000L -> "${d / 60_000L} 分钟前"
            d < 86_400_000L -> "${d / 3_600_000L} 小时前"
            d < 2 * 86_400_000L -> "昨天"
            d < 30 * 86_400_000L -> "${d / 86_400_000L} 天前"
            else -> "${d / (30 * 86_400_000L)} 个月前"
        }
    }

    /** 倒计时："3 分 20 秒后" / "8 小时后" / "已到期"。 */
    fun countdown(now: Long, at: Long): String {
        val d = at - now
        if (d <= 0L) return "已到期"
        return when {
            d < 60_000L -> "${d / 1000L} 秒后"
            d < 3_600_000L -> {
                val m = d / 60_000L
                val s = (d % 60_000L) / 1000L
                if (s == 0L) "$m 分钟后" else "$m 分 $s 秒后"
            }
            else -> "${d / 3_600_000L} 小时后"
        }
    }

    /** 证据行里的"今天 11:54"——绝对部分交给平台格式化（[formatClock]），这里只给前缀。 */
    fun evidence(now: Long, at: Long?, formatClock: (Long) -> String): String {
        if (at == null || at <= 0L) return "暂无存档"
        val d = now - at
        return when {
            d < 0L || d < 86_400_000L -> "今天 ${formatClock(at)}"
            d < 2 * 86_400_000L -> "昨天 ${formatClock(at)}"
            else -> formatClock(at)
        }
    }
}
