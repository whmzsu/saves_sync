package dev.savesync.mobile.sync

/**
 * 云端回收站的清扫端口（v1.57）。
 *
 * `_trash/` 是"可回滚"的落点：超出版本保留数的旧版、被隔离的坏版本都 `MOVE` 到这里，
 * 注释与文案承诺"90 天可回滚"。但在此之前**没有任何代码读它、清它**——那句话是空头支票，
 * 回收站只进不出，「每个槽位保留 N 版」并没有真的省下云端空间。
 *
 * 清扫本身在 [dev.savesync.mobile.net.WebDavBackend.sweepTrash] 里（要知道 `_trash` 的布局、
 * 要按归档时刻判断），这里的端口只负责"什么时候扫"和"把时间记下来"。
 */
interface TrashSweeper {

    /** 上次成功清扫的时刻；0 = 从没扫过。 */
    suspend fun lastSweptAt(): Long

    /**
     * 扫一次并记下时刻。
     *
     * 返回 `false` = 没扫成（有子树没读到 / 云端不答话）。调用方**不要**当成同步失败：
     * 这是家务，失败只意味着下一轮再来。
     */
    suspend fun sweep(now: Long): Boolean
}

/**
 * 什么时候值得扫一次回收站（v1.57）。纯函数，单测直接咬。
 *
 * 扫一次要按 `_trash` 的层级发若干次 PROPFIND（每个游戏、每个还有归档的槽位各一次），
 * 不能每轮同步都做。回收站的条目只在"归档"发生时变多，而归档本身就是低频动作，
 * 一天扫一次足够——反正删除的判据是 90 天，早一小时晚一小时没有区别。
 */
object TrashSweepPolicy {

    /** 两次清扫之间的最小间隔。 */
    const val INTERVAL_MS: Long = 24L * 60 * 60 * 1000

    /**
     * @param lastSweptAt 上次成功清扫的时刻；0 或负数 = 从没扫过
     * @param now 当前时刻；0 = 时钟没接（自测装配），不扫
     */
    fun shouldSweep(lastSweptAt: Long, now: Long): Boolean {
        if (now <= 0L) return false
        if (lastSweptAt <= 0L) return true
        val age = now - lastSweptAt
        // 时钟回拨（age < 0）按到期处理：与周期检查同一个"永远差一秒"陷阱（§9.1.1）
        return age < 0 || age >= INTERVAL_MS
    }
}
