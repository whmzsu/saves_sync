package dev.savesync.mobile.domain

/**
 * 合并输入的三态（架构 §5.2.1）。
 *
 * **绝不用 `null` 兼表「本来就没有」与「有过但被删了」**——这是最常见的毁档 bug 来源：
 * 前者应上传/下载，后者应走删除流程，混在一起就会把「换机后目录是空的」判成「用户删光了」。
 */
sealed interface Presence {

    /** 文件存在，带内容校验和（SHA-256 小写 hex）。 */
    data class Present(val checksum: String) : Presence

    /** 文件不在，且没有任何删除记录。 */
    data object Absent : Presence

    /** 明确删除（墓碑）。`deletedAt` 为 epoch millis。 */
    data class Deleted(val deletedAt: Long) : Presence

    val checksumOrNull: String?
        get() = (this as? Present)?.checksum

    val isPresent: Boolean get() = this is Present
}

/**
 * 合并的「基线」——上一次成功同步时的状态。
 *
 * 比 v0.3 多了 [Deleted] 与 [ConflictGroup]：
 * - [Deleted]：上一轮是墓碑，本地又冒出文件 = 用户恢复（§5.2.1 恢复路径）
 * - [ConflictGroup]：KEEP_BOTH 之后 base 不是一个值，而是一组并列版本（§5.2 末）
 */
sealed interface BaseState {

    /** 从未同步过（新设备 / 新游戏 / 云端被清空）。 */
    data object None : BaseState

    /** 单一已知版本。 */
    data class Single(val checksum: String) : BaseState

    /** KEEP_BOTH 遗留的并列版本组；任一方再改不重复开新组。 */
    data class ConflictGroup(val checksums: Set<String>) : BaseState

    /** 上次结论是删除（墓碑已生效）。 */
    data class Deleted(val deletedAt: Long) : BaseState
}
