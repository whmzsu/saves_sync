package dev.savesync.mobile.sync

import dev.savesync.mobile.domain.BaseState
import dev.savesync.mobile.domain.ConflictContext
import dev.savesync.mobile.domain.ConflictPolicy
import dev.savesync.mobile.domain.DeletePolicy
import dev.savesync.mobile.domain.KeepBothPolicy
import dev.savesync.mobile.domain.Presence
import dev.savesync.mobile.domain.SyncDecision

/** 一次合并的全部输入（架构 §5.2 / §5.2.1）。 */
data class MergeInput(
    val base: BaseState,
    val local: Presence,
    val remote: Presence,
    /** 本地文件是否已稳定（连续 5–8 秒 checksum 不变，§5.1.2）。false 时直接 DEFERRED。 */
    val localStable: Boolean = true,
    /** 真冲突时的策略，默认 KEEP_BOTH。 */
    val policy: ConflictPolicy = KeepBothPolicy,
    /** 删除传播策略，默认 KEEP_CLOUD（不传播）。 */
    val deletePolicy: DeletePolicy = DeletePolicy.KEEP_CLOUD,
)

/**
 * 三向合并——全系统唯一的状态爆炸点（架构 §5.2）。
 *
 * 输入是**四值**：base / local / remote / 稳定性；local 与 remote 各自是**三态**
 * （PRESENT / ABSENT / DELETED）。任何把三态压成 `null` 的「简化」都会毁档。
 *
 * 判定顺序不是随意的：
 * 1. 先看稳定性——文件还在写，其余判断都不可靠（#9）
 * 2. 再看墓碑——删除的语义与「改」正交，必须先分流（#11–#16）
 * 3. 最后才是常规三向比对（#1–#5）与冷启动（#6–#8）
 */
object ThreeWayMerge {

    fun merge(input: MergeInput): SyncDecision {
        val base = input.base
        val local = input.local
        val remote = input.remote

        // #9 本地仍在写：此时算出来的 checksum 半新半旧，上传等于传半个档
        if (!input.localStable && local is Presence.Present) return SyncDecision.DEFERRED

        // ── 云端墓碑 ────────────────────────────────────────────────────────────
        if (remote is Presence.Deleted) {
            return when (local) {
                is Presence.Present -> {
                    // #11 本地没动过 → 默认保留本地，只提示，不自动跟随删除
                    val unchanged = base is BaseState.Single && local.checksum == base.checksum
                    if (unchanged) SyncDecision.KEEP_LOCAL_CLOUD_DELETED
                    // #12 本地改过 vs 云端删了 → 不算普通冲突，必须用户选
                    else SyncDecision.LOCAL_MODIFIED_CLOUD_DELETED
                }
                is Presence.Absent -> SyncDecision.NOOP
                is Presence.Deleted -> SyncDecision.NOOP // 双方都删了
            }
        }

        // ── 本地墓碑 ────────────────────────────────────────────────────────────
        if (local is Presence.Deleted) {
            return when (remote) {
                is Presence.Present ->
                    if (input.deletePolicy == DeletePolicy.PROPAGATE) {
                        SyncDecision.PROPAGATE_DELETE
                    } else {
                        // KEEP_CLOUD：云端保留，本地记 localDeletedAt，之后再提示
                        SyncDecision.NOOP
                    }
                else -> SyncDecision.NOOP
            }
        }

        // ── 本地消失且 base 有记录：疑似删除，绝不能当成「没变化」───────────────
        if (local is Presence.Absent && base is BaseState.Single) {
            if (remote is Presence.Present) {
                return if (remote.checksum == base.checksum) {
                    // #13 疑似本地删除 → 挂起等确认（调用方还要做一次 list 复核）
                    SyncDecision.PENDING_DELETE_DECISION
                } else {
                    // #14 本地删 + 云端改 → 必须用户选，默认倾向恢复
                    SyncDecision.LOCAL_DELETED_REMOTE_MODIFIED
                }
            }
            return SyncDecision.NOOP // 两边都没有
        }

        // ── base 是墓碑：用户把本地档恢复了 ─────────────────────────────────────
        if (base is BaseState.Deleted) {
            return when {
                local is Presence.Present && remote is Presence.Absent ->
                    SyncDecision.UPLOAD // #16 恢复本地 → 上传并清墓碑

                local is Presence.Present && remote is Presence.Present ->
                    if (local.checksum == remote.checksum) SyncDecision.NOOP
                    else input.policy.resolve(ConflictContext(base, local, remote))

                else -> SyncDecision.NOOP
            }
        }

        // ── 冷启动：从未同步过 ──────────────────────────────────────────────────
        if (base is BaseState.None) {
            return when {
                local is Presence.Present && remote is Presence.Absent ->
                    SyncDecision.UPLOAD // #6

                local is Presence.Absent && remote is Presence.Present ->
                    SyncDecision.DOWNLOAD // #7

                local is Presence.Present && remote is Presence.Present ->
                    if (local.checksum == remote.checksum) SyncDecision.NOOP
                    else input.policy.resolve(ConflictContext(base, local, remote)) // #8

                else -> SyncDecision.NOOP
            }
        }

        // ── 冲突组：不重复开新冲突（#10）───────────────────────────────────────
        if (base is BaseState.ConflictGroup) {
            return when {
                local is Presence.Present && remote is Presence.Absent -> SyncDecision.UPLOAD

                local is Presence.Absent && remote is Presence.Present ->
                    // 本地没了但云端仍是组内已知版本：不确定是不是用户删的，挂起确认
                    if (remote.checksum in base.checksums) SyncDecision.PENDING_DELETE_DECISION
                    else SyncDecision.DOWNLOAD

                local is Presence.Present && remote is Presence.Present -> when {
                    local.checksum == remote.checksum -> SyncDecision.NOOP
                    // #10 两边都还是组内那几个版本 → 已在冲突组里，不再生成新组
                    local.checksum in base.checksums && remote.checksum in base.checksums ->
                        SyncDecision.NOOP
                    else -> input.policy.resolve(ConflictContext(base, local, remote))
                }

                else -> SyncDecision.NOOP
            }
        }

        // ── 常规：base 为单一版本（#1–#5）───────────────────────────────────────
        if (base is BaseState.Single) {
            return when {
                local is Presence.Present && remote is Presence.Absent ->
                    // v1.77：这一条仍是 UPLOAD，但调用方在动手前会去回收站问一句——
                    // 墓碑里有同 checksum 的归档 = 这版是被删的，跟随删除、不传（见 DavRemoteReconciler）
                    SyncDecision.UPLOAD // 云端版本没了，默认保守重传

                local is Presence.Present && remote is Presence.Present -> when {
                    local.checksum == remote.checksum -> SyncDecision.NOOP // #1 / #4
                    remote.checksum == base.checksum -> SyncDecision.UPLOAD // #2
                    local.checksum == base.checksum -> SyncDecision.DOWNLOAD // #3
                    else -> input.policy.resolve(ConflictContext(base, local, remote)) // #5
                }

                local is Presence.Absent && remote is Presence.Present ->
                    if (remote.checksum == base.checksum) SyncDecision.PENDING_DELETE_DECISION
                    else SyncDecision.LOCAL_DELETED_REMOTE_MODIFIED

                else -> SyncDecision.NOOP
            }
        }

        return SyncDecision.NOOP
    }
}
