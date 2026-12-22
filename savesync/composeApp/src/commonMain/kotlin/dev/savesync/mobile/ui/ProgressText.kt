package dev.savesync.mobile.ui

import dev.savesync.mobile.sync.PullPhase
import dev.savesync.mobile.sync.PullProgress
import dev.savesync.mobile.sync.SyncPhase
import dev.savesync.mobile.sync.SyncProgress

/**
 * 同步 / 恢复进度的界面文案（v0.3.48）。
 *
 * 抽成纯函数便于单测：**口径是"数量为主、阶段为骨"**，不写百分比、不写剩余时间——
 * 同步的总传输量事先不可知，恢复的总份数可知，两者都只报确定为真的数。
 */
object ProgressText {

    /** 主页同步的实时进度句（节奏带那一行）。 */
    fun sync(p: SyncProgress): String = when (p.phase) {
        SyncPhase.SCAN -> "正在检查本机 ${p.rootIndex}/${p.rootTotal}：${p.emulatorName}"
        SyncPhase.RECONCILE -> "正在核对 ${p.rootIndex}/${p.rootTotal}：${p.emulatorName}"
        SyncPhase.UPLOAD -> "正在上传第 ${p.transferOrdinal} 个：${p.slotName}"
        SyncPhase.DOWNLOAD -> "正在下载第 ${p.transferOrdinal} 个：${p.slotName}"
    }

    /** 恢复页主进度句：「正在恢复 2/5：PokemonBlack」。 */
    fun pull(p: PullProgress): String = "正在恢复 ${p.index}/${p.total}：${p.displayName}"

    /** 恢复页份内阶段副行。 */
    fun pullPhase(phase: PullPhase): String = when (phase) {
        PullPhase.DOWNLOADING -> "下载中"
        PullPhase.VERIFYING -> "校验中"
        PullPhase.WRITING -> "写回中"
    }

    /**
     * 恢复进度条的确定值 = **已完成份数 / 总份数**（第 k 份进行中时是 k-1 / N）。
     *
     * 不按字节编造进度：目录型槽位拿不到可信总字节，按份走才与「正在恢复 k/N」同源。
     */
    fun pullFraction(p: PullProgress): Float =
        if (p.total <= 0) 0f else ((p.index - 1).toFloat() / p.total).coerceIn(0f, 1f)

    /** 恢复中已请求停止、当前份收尾中的主句（v0.3.49）。 */
    fun pullStopping(progress: PullProgress?): String =
        if (progress == null) "正在停止…"
        else "正在停止…（已完成 ${(progress.index - 1).coerceAtLeast(0)}/${progress.total}）"

    /** 恢复停止完成的结果句（v0.3.49）：[downloaded] 成功份数，[total] 本次队列总份数。 */
    fun pullStopped(downloaded: Int, total: Int): String =
        "已停止：已恢复 $downloaded 个，剩余 ${(total - downloaded).coerceAtLeast(0)} 个未恢复"

    /** 主页同步已请求停止、当前传输收尾中的节奏带句（v0.3.49）。 */
    fun homeSyncStopping(transfers: Int): String =
        if (transfers > 0) "正在停止…（已完成 $transfers 次传输）" else "正在停止…"

    /** 主页同步停止完成后的节奏带句（v0.3.49）；不写失败、也不说"同步完成"。 */
    fun syncStopped(transfers: Int): String =
        "已停止同步，完成 $transfers 次传输，其余未处理"

    /** 主页同步按钮：同步中固定「同步中…」，只有预检阶段（尚无进度句）沿用阶段名。 */
    fun homeButtonLabel(syncing: Boolean, progress: SyncProgress?, stageLabel: String?): String = when {
        !syncing -> "同步存档"
        progress != null -> "同步中…"
        else -> stageLabel ?: "同步中…"
    }

    /** 主页取消按钮：未请求停止时「取消」，已请求时「正在停止…」。 */
    fun homeCancelLabel(stopping: Boolean): String = if (stopping) "正在停止…" else "取消"

    /** 恢复页主按钮：恢复中变成取消入口，已请求停止后禁用。 */
    fun restoreButtonLabel(pulling: Boolean, stopping: Boolean, selectedCount: Int): String = when {
        !pulling -> "恢复 $selectedCount 个存档"
        stopping -> "正在停止…"
        else -> "取消恢复"
    }

    /**
     * 主页节奏带那一行：未同步时是原有节奏文案；同步中优先具体进度句。
     * [stoppedText] 非空 = 上一轮被用户停止（v0.3.49），一直显示到下次同步开始。
     */
    fun homeSyncLine(
        syncing: Boolean,
        progress: SyncProgress?,
        stageLabel: String?,
        idle: String,
        stoppedText: String? = null,
        stopping: Boolean = false,
        transfers: Int = 0,
    ): String = when {
        !syncing -> stoppedText ?: idle
        stopping -> homeSyncStopping(transfers)
        progress != null -> sync(progress)
        // 预检阶段（首次相遇检查）只有阶段名「检查云端…」→ 补成「正在检查云端…」
        stageLabel != null -> "正在${stageLabel.trimEnd('…', '.')}…"
        else -> "同步中…"
    }
}
