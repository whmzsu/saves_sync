package dev.savesync.mobile.ui

/**
 * 节奏带文案（UI §4.2 六种取值，**这是 A 路线的核心可见性**）。
 *
 * 判定顺序不是随意的：
 * - "总闸关闭"优先于"陈旧"：用户自己关的，不该被警告催
 * - "连不上"优先于"陈旧"：能连上但很久没同步，才叫"可能不是最新"
 * - "只同步了某一个"必须写出来：否则用户看到"1 分钟前"会以为全机都新（§4.2.1 规则 4）
 */
object RhythmText {

    data class Input(
        val now: Long,
        val autoSyncEnabled: Boolean,
        val periodMinutes: Int,
        /** `sync_state['*']` 的成功时间 = 上次全量同步。 */
        val lastFullSuccessAt: Long? = null,
        val lastLocalCheckAt: Long? = null,
        /** 上次只同步了某个模拟器（不与全量同时更新）。 */
        val lastSingleName: String? = null,
        val lastSingleAt: Long? = null,
        val lastResult: String = "NEVER",
        val errorMessage: String? = null,
        /**
         * 那次失败发生的时刻（`sync_state['*'].updatedAt`）；`null` = 不知道。
         *
         * 用来挡一件事：**失败之后又有一次成功的单模拟器同步**时，不能再说"云盘连不上"。
         * 那一刻云盘明明连得上——横幅却把"刚刚同步成功"和"连不上"拼在同一句里（v1.53 实测撞到）。
         * 不知道时刻时保持旧行为（该报还是报），宁可多提醒也不瞒着。
         */
        val lastFailedAt: Long? = null,
    )

    /** 超过这个时长就提醒"存档可能不是最新的"（UI §4.2 陈旧态）。 */
    const val STALE_MS = 24L * 60 * 60 * 1000

    fun of(i: Input): String {
        val lastAny = maxOf(i.lastFullSuccessAt ?: 0L, i.lastSingleAt ?: 0L).takeIf { it > 0L }

        if (lastAny == null && i.lastLocalCheckAt == null) {
            return "尚未同步 · 点「同步存档」开始"
        }

        val agoAny = RelativeTime.ago(i.now, lastAny)

        if (!i.autoSyncEnabled) {
            return "上次同步 $agoAny · 自动同步已关闭"
        }

        // 失败必须比最近一次成功更新才说"连不上"：失败之后又同步成功过，
        // 说明链路是通的，再说"连不上"就是在描述一个已经过去、且已被推翻的状态
        val failureIsNewest = i.lastFailedAt == null || lastAny == null || i.lastFailedAt >= lastAny
        if (i.lastResult == "FAILED" && failureIsNewest && isUnreachable(i.errorMessage)) {
            return "⚠ 上次同步 $agoAny · 云盘连不上"
        }

        if (lastAny != null && i.now - lastAny > STALE_MS) {
            return "⚠ 上次同步 $agoAny · 存档可能不是最新的"
        }

        // 单模拟器同步后 lastFull 不变：只报它，别让用户以为全量刚跑过
        val singleIsNewest = i.lastSingleAt != null &&
            (i.lastFullSuccessAt == null || i.lastSingleAt > i.lastFullSuccessAt)
        if (singleIsNewest) {
            val name = i.lastSingleName ?: "1 个模拟器"
            // 从没跑过全量时不能写"上次全量 从未"——那句读起来像故障
            if (i.lastFullSuccessAt == null) return "$name 已同步 · 还没跑过全量"
            return "$name 已同步 · 上次全量 ${RelativeTime.ago(i.now, i.lastFullSuccessAt)}"
        }

        if (i.periodMinutes <= 0) {
            return "上次同步 $agoAny · 自动检查已关闭"
        }

        // 周期从"上次检查结束"算（lastLocalCheckAt 承载），没检查过就从上次成功算
        val base = i.lastLocalCheckAt ?: lastAny
        val next = if (base == null) null else base + i.periodMinutes * 60_000L
        val nextText = next?.let { " · 下次 ${RelativeTime.countdown(i.now, it)}" } ?: ""
        return "上次同步 $agoAny · 每 ${i.periodMinutes} 分钟检查$nextText"
    }

    /** 只有网络类错误才说"云盘连不上"；其它错误（如写盘失败）不该甩锅给网络。 */
    private fun isUnreachable(message: String?): Boolean {
        val m = message ?: return true // 没有 message 的 FAILED 多半是链路层直接抛的
        val l = m.lowercase()
        return l.contains("http") || l.contains("connect") || l.contains("timeout") ||
            l.contains("unreachable") || l.contains("unknown host") || l.contains("socket")
    }
}
