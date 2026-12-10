package dev.savesync.mobile.sync

import dev.savesync.mobile.domain.BaseState
import dev.savesync.mobile.domain.DeletePolicy
import dev.savesync.mobile.domain.KeepBothPolicy
import dev.savesync.mobile.domain.Presence
import dev.savesync.mobile.domain.SyncDecision
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * 三向合并契约表（架构 §5.2 的 16 例 + 4 例补充）。
 *
 * **这张表就是契约**：改判定逻辑必须先改这张表，否则不允许合并。
 */
class ThreeWayMergeTest {

    private data class Case(
        val no: Int,
        val desc: String,
        val base: BaseState,
        val local: Presence,
        val remote: Presence,
        val expected: SyncDecision,
        val stable: Boolean = true,
        val deletePolicy: DeletePolicy = DeletePolicy.KEEP_CLOUD,
    )

    private fun p(ck: String) = Presence.Present(ck)
    private fun d(at: Long = 1_000L) = Presence.Deleted(at)
    private val absent = Presence.Absent
    private fun b1(ck: String = "v1") = BaseState.Single(ck)

    private val cases = listOf(
        // ── #1–#5 常规三向 ────────────────────────────────────────────────────
        Case(1, "三方一致", b1(), p("v1"), p("v1"), SyncDecision.NOOP),
        Case(2, "仅本地改", b1(), p("v2"), p("v1"), SyncDecision.UPLOAD),
        Case(3, "仅云端改", b1(), p("v1"), p("v2"), SyncDecision.DOWNLOAD),
        Case(4, "两边改成一样", b1(), p("v2"), p("v2"), SyncDecision.NOOP),
        Case(5, "两边都改且不同", b1(), p("v2"), p("v3"), SyncDecision.KEEP_BOTH),

        // ── #6–#8 冷启动 ─────────────────────────────────────────────────────
        Case(6, "冷启动：只有本地", BaseState.None, p("v1"), absent, SyncDecision.UPLOAD),
        Case(7, "冷启动：只有云端", BaseState.None, absent, p("v1"), SyncDecision.DOWNLOAD),
        Case(8, "冷启动：两边都有且不同", BaseState.None, p("v1"), p("v2"), SyncDecision.KEEP_BOTH),

        // ── #9 写入中 ─────────────────────────────────────────────────────────
        Case(9, "本地文件仍在变动", b1(), p("v1"), p("v1"), SyncDecision.DEFERRED, stable = false),

        // ── #10 冲突组：不重复冲突 ────────────────────────────────────────────
        Case(
            10, "矛盾双方仍是组内版本",
            BaseState.ConflictGroup(setOf("a", "b")), p("a"), p("b"), SyncDecision.NOOP,
        ),

        // ── #11–#16 删除维 ───────────────────────────────────────────────────
        Case(11, "云端已删、本地没动", b1(), p("v1"), d(), SyncDecision.KEEP_LOCAL_CLOUD_DELETED),
        Case(12, "云端已删、本地改过", b1(), p("v2"), d(), SyncDecision.LOCAL_MODIFIED_CLOUD_DELETED),
        Case(13, "本地消失、云端未改", b1(), absent, p("v1"), SyncDecision.PENDING_DELETE_DECISION),
        Case(14, "本地消失、云端改过", b1(), absent, p("v2"), SyncDecision.LOCAL_DELETED_REMOTE_MODIFIED),
        Case(15, "墓碑已生效、双方都没有", BaseState.Deleted(1_000L), absent, absent, SyncDecision.NOOP),
        Case(16, "用户恢复本地档", BaseState.Deleted(1_000L), p("v1"), absent, SyncDecision.UPLOAD),
    )

    private val extraCases = listOf(
        Case(
            17, "显式开启传播：本地删除传到云端",
            b1(), d(), p("v1"), SyncDecision.PROPAGATE_DELETE,
            deletePolicy = DeletePolicy.PROPAGATE,
        ),
        Case(18, "默认不传播：本地删了云端保留", b1(), d(), p("v1"), SyncDecision.NOOP),
        Case(19, "冷启动且两边都空", BaseState.None, absent, absent, SyncDecision.NOOP),
        Case(20, "云端墓碑 + 本地也空", b1(), absent, d(), SyncDecision.NOOP),
    )

    private fun run(c: Case): SyncDecision = ThreeWayMerge.merge(
        MergeInput(
            base = c.base,
            local = c.local,
            remote = c.remote,
            localStable = c.stable,
            policy = KeepBothPolicy,
            deletePolicy = c.deletePolicy,
        ),
    )

    @Test
    fun contractTable() {
        cases.forEach { c ->
            assertEquals(c.expected, run(c), "契约 #${c.no}（${c.desc}）")
        }
    }

    @Test
    fun supplementaryTable() {
        extraCases.forEach { c ->
            assertEquals(c.expected, run(c), "补充 #${c.no}（${c.desc}）")
        }
    }

    /** #9 的反向：文件已稳定时才继续判定，避免「一有变化就永远 DEFERRED」。 */
    @Test
    fun stableFlagOnlyBlocksPresentLocal() {
        val result = ThreeWayMerge.merge(
            MergeInput(BaseState.Single("v1"), Presence.Absent, Presence.Present("v1"), localStable = false),
        )
        assertEquals(SyncDecision.PENDING_DELETE_DECISION, result)
    }
}
