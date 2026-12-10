package dev.savesync.mobile.sync

import dev.savesync.mobile.domain.RootBinding
import dev.savesync.mobile.domain.SyncScope

/**
 * 协调器依赖的三个工作端口。
 *
 * 它们**不是**新的 SPI——§16.2 只冻结了 `EmulatorAdapter` / `StorageBackend` / `PlatformRuntime`。
 * 这里只是把"巡检"和"对账"两步切成可替换的端口，让调度逻辑能在纯 JVM 上用假实现咬住，
 * 真实现分别是 ① 的 `FileOps` 扫描与 ② 的 `WebDavBackend` + `ThreeWayMerge`（④ 接线）。
 */

/** 本地巡检结果（§5.1.3 第 ① 步：只读 mtime/size，不联网）。 */
data class LocalScan(
    val rootKey: String,
    /** 与上次快照相比有变化（mtime/size/checksum 任一不同）。 */
    val changed: Boolean,
    /** 文件已稳定（连续 5–8 秒 checksum 不变，§5.1.2）；false → 本轮传输延后。 */
    val stable: Boolean = true,
    val slotCount: Int = 0,
)

interface LocalScanner {
    suspend fun scan(binding: RootBinding): LocalScan
}

/** 云端对账结果（§5.1.3 第 ② 步：PROPFIND → 三向合并 → 只传差异）。 */
data class ReconcileResult(
    val uploaded: Int = 0,
    val downloaded: Int = 0,
    val keptBoth: Int = 0,
    val deferred: Int = 0,
    val pendingDelete: Int = 0,
    val failed: Int = 0,
    val errorMessage: String? = null,
    /**
     * 被保护性拦下的槽位数（一个都没传）。
     *
     * 与 [failed] 分开：这不是出错，是我们**主动不干**——典型场景是存档根设太宽，
     * 一次检出上百个"存档"且没有任何历史记录。混进 failed 会让主页报"出错"，
     * 混进 deferred 会被解释成"文件还在写入，等等就好"，两种都是假话。
     */
    val blocked: Int = 0,
    val blockedReason: String? = null,
)

interface RemoteReconciler {
    /** [allowTransfer]=false 时（AUTO_OFF）本方法不会被调用，仅巡检。 */
    suspend fun reconcile(binding: RootBinding): ReconcileResult
}

/** 把 `SyncScope` 解析成要扫的 root——"scope 唯一影响的就是扫哪些 root"（§5.1.6）。 */
interface RootResolver {
    suspend fun resolve(scope: SyncScope): List<RootBinding>
}
