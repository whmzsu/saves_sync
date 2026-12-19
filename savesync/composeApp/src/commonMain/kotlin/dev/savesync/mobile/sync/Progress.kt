package dev.savesync.mobile.sync

import dev.savesync.mobile.domain.RootBinding

/**
 * 同步 / 恢复的实时进度模型（v0.3.48）。
 *
 * 口径（用户拍板）：**以数量为主、阶段为骨、字节只作可选项**——本版不做字节。
 * - 恢复：份数 N = 本次真正进入下载队列的份数（`chosen.size`），`index/N` 是确定的；
 * - 同步：根数 R 来自 `resolver.resolve(scope)`（确定的）；「第 k 个传输」只是本轮累计
 *   发起次数（上传+下载合并、失败也计入），**不声称总数**——同步是边判边传，开始前算不出总量；
 * - 量化不了就不显示百分比/剩余时间：界面永不说假话。
 */

/** 同步中的实时阶段（v0.3.48）。 */
enum class SyncPhase {
    /** 本机巡检某个根（`SyncCoordinator` 逐个根调 `localScanner.scan`）。 */
    SCAN,

    /** 对账某个根（进入 `reconciler.reconcile` 时上报一次）。 */
    RECONCILE,

    /** 发起一次上传（含 KEEP_BOTH 的第二份、失败/重试也计入序号）。 */
    UPLOAD,

    /** 发起一次下载（失败、坏版本隔离后的重试也计入序号）。 */
    DOWNLOAD,
}

/**
 * 一次同步的进度快照（v0.3.48）。
 *
 * - [phase] 为 `SCAN` / `RECONCILE` 时：[rootIndex]（1 起）/ [rootTotal] 是当前根与根总数，[emulatorName] 是显示名；
 * - [phase] 为 `UPLOAD` / `DOWNLOAD` 时：[transferOrdinal] 本轮累计发起第几次传输（1 起），[slotName] 是槽位显示名。
 */
data class SyncProgress(
    val phase: SyncPhase,
    /** SCAN / RECONCILE：第几个根（1-based）。 */
    val rootIndex: Int = 0,
    /** SCAN / RECONCILE：本轮共几个根。 */
    val rootTotal: Int = 0,
    /** SCAN / RECONCILE：根所属模拟器（或自定义目录）的显示名。 */
    val emulatorName: String = "",
    /** UPLOAD / DOWNLOAD：本轮累计发起的传输序号（1-based）。 */
    val transferOrdinal: Int = 0,
    /** UPLOAD / DOWNLOAD：当前槽位的显示名。 */
    val slotName: String = "",
)

/**
 * 对账过程中「要发起一次传输」的事件（v0.3.48）。
 *
 * 由对账器在**真正调用上传/下载之前**上报；协调器把它加上本轮累计序号再交给界面。
 * 它不是新的 SPI：`StorageBackend` / `EmulatorAdapter` 的签名一个都没动。
 */
data class TransferEvent(
    val phase: SyncPhase,
    val slotName: String,
)

/**
 * 能上报传输事件的对账器（v0.3.48）。
 *
 * 做成独立旁路接口而不是改 [RemoteReconciler] 的签名：既有假实现（单测/自检）不用改一行，
 * 协调器用 `as?` 探测；没实现就只是没有槽位级明细，阶段句照常上报。
 */
interface ProgressAwareReconciler : RemoteReconciler {
    /**
     * 与 [RemoteReconciler.reconcile] 相同，额外把每次发起的上传/下载经 [onTransfer] 实时报出。
     *
     * [onTransfer] 在真正开工**之前**调用；随后这次传输失败也已计入（用户看到的是"曾经在传"）。
     */
    suspend fun reconcile(binding: RootBinding, onTransfer: suspend (TransferEvent) -> Unit): ReconcileResult
}

/** 恢复一份存档时的当前步骤（v0.3.48）：取自 `CloudPullService.pullOne` 的真实阶段。 */
enum class PullPhase {
    /** 取版本信息 + 下载到临时区（文件型的校验随下载流式完成）。 */
    DOWNLOADING,

    /** 下载后校验（目录型聚合校验；文件型也过一遍这一步的校验入口）。 */
    VERIFYING,

    /** 覆盖前备份 + 写回本地 + 写后核对。 */
    WRITING,
}

/**
 * 一次恢复（`CloudPullService.pull`）的进度快照（v0.3.48）。
 *
 * [total] 恒等于本次真正进入下载队列的份数（`chosen.size`，含随后可能失败的份）；
 * [index] 从 1 开始。失败不改变 [total]，循环继续，下一份照常报下一个 [index]。
 */
data class PullProgress(
    val index: Int,
    val total: Int,
    val displayName: String,
    val phase: PullPhase,
)
