package dev.savesync.mobile.ui

/**
 * 一次手动同步的结果投影（UI 只认这个，不认引擎内部类型）。
 *
 * 三种"没变化"必须区分开，它们对用户是完全不同的三件事：
 * - [ran] = false：根本没跑（未连云盘）。
 * - 跑了且真的没有差异：可以说"已是最新"。
 * - 跑了但**一个目录都没读到**：既没上传也没下载，"已是最新"是假话。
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
    /**
     * 本轮隔离掉的坏版本数（v1.50）：云端版本的内容与文件名里的 checksum 对不上，
     * 已移入云端回收站并当轮按上一版重新判过。
     *
     * 不算失败，但也不能藏起来——"已是最新"配上一句"顺便清掉一版坏的"才是实话。
     */
    val quarantined: Int = 0,
    /**
     * 跟随其他设备删除的槽位数（v1.77）：云端那版被删了、回收站里躺着同一份内容，
     * 本机这份没改过，所以没有重新上传。
     *
     * 它必须挡住 [isClean]：云端现在**没有**这些存档，说"本机已是最新"是假话。
     * 但也不能算进 [changed]——一个字节都没传。
     */
    val converged: Int = 0,
    /** 本轮没读到内容的目录数（不可达 / 不可写 / 未知适配器）。 */
    val uncheckedRoots: Int = 0,
    /** 第一条原因，原样展示给用户。 */
    val uncheckedReason: String? = null,
    val note: String? = null,
    val errorMessage: String? = null,
    /** 用户在阶段边界请求了停止（v0.3.49）：不是失败，也不能说"同步完成"。 */
    val cancelled: Boolean = false,
) {
    val changed: Int get() = uploaded + downloaded

    /**
     * 一个目录都没读到内容。
     *
     * 判据是"扫到的根全都没读到"，而不是"总数大于零"——部分目录打不开时，
     * 其余目录确实检查过了，不该把整次同步说成没跑。
     */
    val nothingChecked: Boolean
        get() = ran && failed == 0 && blocked == 0 &&
            scannedRoots > 0 && uncheckedRoots >= scannedRoots

    /**
     * 没有已确认的目录，本次什么也做不了。
     *
     * 必须排除"已经出错"的情况：协调器抛异常时也是 `scannedRoots = 0`，
     * 若不加 `failed`，真实错误会被"还没有可同步的目录"盖住——用户会去重新扫描，
     * 而不是看错误信息。
     */
    val noRoots: Boolean
        get() = ran && failed == 0 && blocked == 0 && scannedRoots == 0

    val isClean: Boolean
        get() = ran && changed == 0 && keptBoth == 0 && pendingDelete == 0 &&
            // v1.77：跟随删除（converged）也算"有话说"——云端确实没有这些存档了，
            // 一句"本机已是最新"会把"没传上去"说成"没有差异"
            converged == 0 &&
            // deferred 也必须为 0：那表示"有存档这轮压根没判"（读不到、延后）。
            // 把它算进"已是最新"就等于说"看过的都是最新"，而没看过的那些一个字都没提
            // —— M17 从零验收实测：刚写完的存档读不到 → deferred=1 → 页面显示"本机已是最新"，
            // 下面却孤零零一个「立即重试」，用户完全不知道发生了什么。
            failed == 0 && deferred == 0 && blocked == 0 && !nothingChecked && !noRoots
}
