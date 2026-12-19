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

    /** 主页同步按钮：同步中固定「同步中…」，只有预检阶段（尚无进度句）沿用阶段名。 */
    fun homeButtonLabel(syncing: Boolean, progress: SyncProgress?, stageLabel: String?): String = when {
        !syncing -> "同步存档"
        progress != null -> "同步中…"
        else -> stageLabel ?: "同步中…"
    }

    /** 主页节奏带那一行：未同步时是原有节奏文案；同步中优先具体进度句。 */
    fun homeSyncLine(
        syncing: Boolean,
        progress: SyncProgress?,
        stageLabel: String?,
        idle: String,
    ): String = when {
        !syncing -> idle
        progress != null -> sync(progress)
        // 预检阶段（首次相遇检查）只有阶段名「检查云端…」→ 补成「正在检查云端…」
        stageLabel != null -> "正在${stageLabel.trimEnd('…', '.')}…"
        else -> "同步中…"
    }
}
