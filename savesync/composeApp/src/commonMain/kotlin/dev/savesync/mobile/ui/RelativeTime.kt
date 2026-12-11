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

    /**
     * 证据行里的"今天 11:54"。
     *
     * "今天/昨天"必须按**本地日历日**判断，不能用"相隔不到 24 小时"代替：
     * 昨晚 22:17 改过的存档，今早 13:22 看只隔了 15 小时，按 24 小时判就会写成
     * "今天 22:17"——一个还没到的时刻，用户第一反应是"这 App 的时间是假的"。
     * 真机上就撞到了这一条（红米 / PPSSPP，14 个存档 · 今天 22:17）。
     *
     * 本地日历日由平台提供 [localDay]（同一本地日返回同值、后一天更大）：commonMain 不碰时区，
     * 也不引 `kotlinx-datetime`。默认实现按 UTC 日切，只用于单测/未注入的降级场景。
     */
    fun evidence(
        now: Long,
        at: Long?,
        formatClock: (Long) -> String,
        localDay: (Long) -> Long = { it / 86_400_000L },
    ): String {
        if (at == null || at <= 0L) return "暂无存档"
        // 未来时间（另一台机时钟偏、文件 mtime 被改过）：绝不贴"今天"，直接给带日期的绝对时间
        if (at > now) return formatClock(at)
        val days = localDay(now) - localDay(at)
        return when (days) {
            0L -> "今天 ${formatClock(at)}"
            1L -> "昨天 ${formatClock(at)}"
            // 两天以上：formatClock 给的是"MM/dd HH:mm"，本身就带日期，不再加前缀
            else -> formatClock(at)
        }
    }
}
