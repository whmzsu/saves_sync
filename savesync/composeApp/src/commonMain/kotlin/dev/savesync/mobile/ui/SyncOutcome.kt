package dev.savesync.mobile.ui

/**
 * 一次手动同步的结果投影（UI 只认这个，不认引擎内部类型）。
 *
 * [ran] = false 表示"根本没跑"（未连云盘），与"跑了但无变化"必须区分：
 * 前者要告诉用户还差什么，后者说"已是最新"。
 */
data class SyncOutcome(
    val ran: Boolean = true,
    val uploaded: Int = 0,
    val downloaded: Int = 0,
    val keptBoth: Int = 0,
    val deferred: Int = 0,
    val pendingDelete: Int = 0,
    val failed: Int = 0,
    /** 被保护性拦下的槽位数：不是失败，是"目录看着不对，先没传"。 */
    val blocked: Int = 0,
    val blockedReason: String? = null,
    val scannedRoots: Int = 0,
    val note: String? = null,
    val errorMessage: String? = null,
) {
    val changed: Int get() = uploaded + downloaded
    val isClean: Boolean
        get() = ran && changed == 0 && keptBoth == 0 && pendingDelete == 0 &&
            failed == 0 && blocked == 0
}
