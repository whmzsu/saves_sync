package dev.savesync.mobile.ui

/**
 * T2 周期检查的排期（v1.23）。
 *
 * 之前 `T2_PERIODIC` 只在 `SyncTrigger` 里判过、在自检里跑过，**生产代码里一次都没被调用**——
 * 主页却照着它写了"每 10 分钟检查 · 下次 X 后"。节奏带在向用户承诺一件不会发生的事，
 * 这比不写更糟：用户以为关掉 App 也有人在看，实际只有他手动点那一下。
 *
 * 这里只算"还要等多久"，不碰协程也不碰时钟——平台层（`App` 的 `LaunchedEffect`）拿它 `delay`，
 * 到期就 `run(T2_PERIODIC)`。判定仍然全在 `SyncTrigger`：这里算早了它 SKIP，算晚了大不了晚一轮，
 * 不会出现"两个地方各判一次、结论不一致"。
 */
object PeriodicSchedule {

    /** 到期后至少等这么久再叫醒：防止 `period=0` 或时钟异常时变成忙循环。 */
    const val MIN_DELAY_MS: Long = 5_000L

    /**
     * 到期之后再宽限这么久才叫醒。
     *
     * **不是保守，是必须**：`SyncTrigger.periodicDecision` 的判据是 `elapsed >= period`，
     * 而"上一轮跑完"的时刻由协调器落到库里，比排期算出的到期点晚零点几秒到一两秒。
     * 正好卡在到期点醒来 → 判定 `period-not-due` → 静默跳过 → 下一轮又早同样的零点几秒
     * → **永远轮不到**。真机上就是这么停摆的：19:03:50 跑了一轮，19:13:50 再来一轮被判"还没到"。
     *
     * 所以宁可晚 3 秒：晚一轮没人察觉，早一秒就永远不跑。
     */
    const val GRACE_MS: Long = 3_000L

    /**
     * 距离下次周期检查还有多久（毫秒）。
     *
     * 计时起点是**上次检查结束**（`lastLocalCheckAt`），与 `SyncTrigger.periodicDecision`
     * 同一依据——否则节奏带显示"下次 30 秒后"、实际却要等满 10 分钟。
     *
     * @return `null` = 不会再有下次（周期关了）。调用方应停掉循环，而不是拿 0 去空转。
     */
    fun delayUntilNextCheck(now: Long, lastLocalCheckAt: Long?, periodMinutes: Int): Long? {
        if (periodMinutes <= 0) return null
        // 从没检查过 / 时钟回拨（base 在未来）：立刻查一次，别让用户干等一个周期
        val base = lastLocalCheckAt?.takeIf { it <= now } ?: return 0L
        val due = base + periodMinutes * 60_000L + GRACE_MS
        return (due - now).coerceAtLeast(MIN_DELAY_MS)
    }
}
