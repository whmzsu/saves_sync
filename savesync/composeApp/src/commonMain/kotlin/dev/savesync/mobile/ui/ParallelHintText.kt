package dev.savesync.mobile.ui

/**
 * 主页「N 个存档在云端有两份不同内容」这一条（v1.76）。
 *
 * **为什么要说**：两台设备各自改过一次 → 走 `KEEP_BOTH` → 云端从此并存两份不同内容，
 * 而两边本地各自看着"已同步"，永远不收敛。恢复页（v1.68 起）能看到并挑一版，
 * 但用户没理由主动去那一页——主页不提，这件事就只存在于别人的记忆里。
 *
 * **为什么不用实时查**：主页 `HomeRepository.load()` 只扫本地盘，不联网；
 * 这个数复用同步成功后那次整树 PROPFIND（`DavVersionCounter.stats`），零额外请求。
 * 代价是它可能比现状旧，所以过期时明确加「上次同步时数的」——宁可说是旧账，也不说假话。
 *
 * **-1 与 0 严格分开**：-1 = 从未量过（不显示，绝不写"0 处冲突"），
 * 0 = 量过、确实没有（也不显示，但没有骗人）。
 */
object ParallelHintText {

    /**
     * @param configured 是否已连云盘。
     * @param conflictSlots 上次数到的"有两份以上不同内容"的槽位数；-1 = 从未量过。
     * @param lastResult 上一轮同步结果（`sync_state['*'].lastResult`）。
     * @param stale 这轮同步发生在测量之后 = 缓存数是旧账（判据与 [CloudLineText] 同一条）。
     * @return `null` = 这一行不该出现。
     */
    fun of(
        configured: Boolean,
        conflictSlots: Int,
        lastResult: String,
        stale: Boolean,
    ): String? {
        if (!configured) return null
        if (conflictSlots < 0) return null
        if (conflictSlots == 0) return null
        // 上一轮同步失败：此刻云端连不上/写不进，点进去也恢复不了。
        // 这时把旧账当成现状摆出来，用户的第一个动作必然是点了没用——不如先不说
        if (lastResult == "FAILED") return null
        val head = "$conflictSlots 个存档在云端有两份不同内容"
        return if (stale) "$head（上次同步时数的）" else head
    }

    /** 那一行的副标题：说清成因与出口，别让人以为"两份不同内容"是故障。 */
    const val DETAIL: String =
        "两台设备各改过一次，云端就会并存两份 —— 这不算出错。点「从云端恢复」挑一版；" +
            "没被选的那份仍留在云端，不会自动删除。"
}
