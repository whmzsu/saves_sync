package dev.savesync.mobile.data

import android.os.SystemClock
import dev.savesync.mobile.sync.Clock
import dev.savesync.mobile.sync.RebootDetector

/**
 * 安卓时钟（架构 §9.1.1 / §9.1.2）。
 *
 * 两个时间源不可互换：`nowMillis` 跨重启但可被改表/NTP 跳变；`uptimeMillis`
 * 重启归零，**判重启只认它**。混用会让"重启补账"要么永远触发、要么永远不触发。
 */
class AndroidClock : Clock {
    override fun nowMillis(): Long = System.currentTimeMillis()
    override fun uptimeMillis(): Long = SystemClock.elapsedRealtime()
}

/**
 * 本地日历日序号（年×1000 + 一年中的第几天）：同一本地日相同，后一天更大。
 *
 * 专门用来判"今天/昨天"。不能用 `now - at < 24h` 代替——昨晚 22:17 的存档在第二天 13:22
 * 只隔 15 小时，会被写成"今天 22:17"（真机上就是这么错的）。
 * 逐次新建 Calendar：调用点只有几处（每行一次），不值得为它做线程缓存/时区监听。
 */
fun localDayIndexOf(ts: Long): Long {
    val c = java.util.Calendar.getInstance()
    c.timeInMillis = ts
    return c.get(java.util.Calendar.YEAR) * 1000L + c.get(java.util.Calendar.DAY_OF_YEAR)
}

/**
 * 重启探测：把上次巡检的 uptime 存进 `app_setting`。
 *
 * 当前 uptime < 上次记录 → 判定发生过重启（`elapsedRealtime` 归零后变小）。
 * 存内存不够：进程被杀后重启判定就丢了，而那正是最需要补账的时候。
 */
class SharedPrefsRebootDetector(
    private val queries: dev.savesync.mobile.db.AppSettingQueries,
) : RebootDetector {

    override fun wasReboot(currentUptime: Long): Boolean {
        val last = queries.select(KEY).executeAsOneOrNull()?.toLongOrNull() ?: return true
        return currentUptime < last
    }

    override fun markCheck(uptime: Long) {
        queries.put(KEY, uptime.toString())
    }

    private companion object {
        const val KEY = "runtime.lastUptime"
    }
}
