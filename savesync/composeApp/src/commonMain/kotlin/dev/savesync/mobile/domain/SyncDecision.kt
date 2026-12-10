package dev.savesync.mobile.domain

/**
 * 三向合并的结论（架构 §3.3 / §5.2 / §5.2.1）。
 *
 * 前 6 个是 v0.4 定的；后 5 个是 v1.7 删除维引入的——**它们都不是「错误」，而是「需要人决定」**。
 * 把「需要人决定」硬塞进 [NOOP] 会让 UI 无法区分「真的没事」与「等你回话」。
 */
enum class SyncDecision {

    /** 本地较新或云端没有 → 上传。 */
    UPLOAD,

    /** 云端较新或本地没有 → 下载。 */
    DOWNLOAD,

    /** 两边都改且不同 → 保留双方（默认策略）。 */
    KEEP_BOTH,

    /** 无需动作：已一致，或双方都没有。 */
    NOOP,

    /** 即时存档等不可移植类型，默认不参与同步。 */
    SKIP_STATE,

    /** 本地文件仍在变动（写入中）→ 本轮跳过，下轮再来。 */
    DEFERRED,

    /** 本地文件消失且无删除意图记录 → 挂起等用户确认（§5.2.1 熔断 3）。 */
    PENDING_DELETE_DECISION,

    /** 云端有墓碑、本地未改 → 提示「云端已删除」，默认保留本地，不自动跟随。 */
    KEEP_LOCAL_CLOUD_DELETED,

    /** 本地改过、云端删了 → 不是普通冲突，必须用户选。 */
    LOCAL_MODIFIED_CLOUD_DELETED,

    /** 本地删了、云端改过 → 必须用户选（默认倾向恢复）。 */
    LOCAL_DELETED_REMOTE_MODIFIED,

    /** 显式开启 `PROPAGATE` 后，把本地删除传播到云端（MOVE 到 `_trash/`）。 */
    PROPAGATE_DELETE,
}

/** 删除传播策略（§5.2.1）。默认必须是安全那一侧。 */
enum class DeletePolicy {
    /** 本地删了，云端保留；只有云端出现新版本时才再提示一次。 */
    KEEP_CLOUD,

    /** 本地删 → 云端 MOVE 到 `_trash/` → 其他设备学到后也删。需用户显式开启。 */
    PROPAGATE,
}

/** 冲突策略（§3.3）。默认 [KeepBothPolicy]：不静默覆盖，这是竞品最大的短板。 */
interface ConflictPolicy {
    fun resolve(ctx: ConflictContext): SyncDecision
}

data class ConflictContext(
    val base: BaseState,
    val local: Presence,
    val remote: Presence,
)

object KeepBothPolicy : ConflictPolicy {
    override fun resolve(ctx: ConflictContext): SyncDecision = SyncDecision.KEEP_BOTH
}

/** 按时间较新者胜出；时间相同按 deviceId 字典序，保证两台设备算出同一个结果。 */
class PreferNewerPolicy(
    private val localModifiedAt: Long,
    private val remoteModifiedAt: Long,
    private val localDeviceId: String = "",
    private val remoteDeviceId: String = "",
) : ConflictPolicy {
    override fun resolve(ctx: ConflictContext): SyncDecision {
        if (localModifiedAt != remoteModifiedAt) {
            return if (localModifiedAt > remoteModifiedAt) SyncDecision.UPLOAD else SyncDecision.DOWNLOAD
        }
        return if (localDeviceId >= remoteDeviceId) SyncDecision.UPLOAD else SyncDecision.DOWNLOAD
    }
}
