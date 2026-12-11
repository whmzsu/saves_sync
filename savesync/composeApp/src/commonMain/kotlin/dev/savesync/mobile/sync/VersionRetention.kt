package dev.savesync.mobile.sync

import dev.savesync.mobile.domain.RemoteSlot

/**
 * 云端版本保留策略（v1.49）。
 *
 * 背景：本地 `savesync-bak` 有「保留份数」，云端没有——每轮同步只在新内容出现时上传，
 * 但上传出去的版本**永不淘汰**。电池存档几十 KB 无所谓，即时存档单个 9.5 MB 起
 * （真机 9 个 `.ppst` 共 86 MB），一天改几次、一年下来单个槽位就是几个 GB，
 * 恢复页的下拉也会长得没法看。
 *
 * 规则刻意保持简单：**按到达时间倒序，保留最近 [DEFAULT_KEEP] 个，其余归档到 `_trash/`**
 * （`StorageBackend.archive` 是可回滚的 MOVE，不是 DELETE）。
 *
 * 一条附加保险：**每个不同的平台标签至少保留最新的一份**。
 * 即时存档的价值有一半在"换台机器还能读"，如果一台 a64 设备传了 40 版、
 * 另一台 x64 设备传了 1 版，纯按时间淘汰会把那唯一一份异平台版本删掉——
 * 恢复页会从"另有 1 个不同架构/系统的版本"变成静默消失，这是最不该发生的事。
 * 标签为 null（电池存档、老客户端）不享受这条保险：它们本来就哪台机器都能用。
 *
 * 判据只用 `list()` 已经给出的顺序信息（`modifiedAt` + `versionKey` 里的时间戳），
 * 不解析文件内容、不发额外请求。
 */
object VersionRetention {

    /** 默认保留 30 个。这个值对电池存档"多到用不完"，对 9.5 MB 的即时存档约 300 MB/槽位。 */
    const val DEFAULT_KEEP = 30

    data class Plan(
        val keep: List<RemoteSlot>,
        val evict: List<RemoteSlot>,
    )

    /**
     * @param versions `list()` 的结果（顺序不作要求，本函数自己排）
     * @param keep 保留几个；**小于 1 时不清理**——"0 份"等于删库，不是配置项
     * @param protect 刚上传的那个 `versionKey`，永不淘汰（正常情况下它最新，本就在保留区）
     */
    fun plan(versions: List<RemoteSlot>, keep: Int, protect: String? = null): Plan {
        if (keep < 1 || versions.size <= keep) return Plan(versions, emptyList())

        // modifiedAt 是服务端 mtime，目录型槽位在某些服务端会给 0/同值；
        // 此时用 versionKey 兜底——它本身以 `v<UTC 时间戳>` 开头，字典序即时间序
        val ordered = versions.sortedWith(
            compareByDescending<RemoteSlot> { it.modifiedAt }.thenByDescending { it.versionKey }
        )

        val kept = ordered.take(keep).toMutableSet()
        val rest = ordered.drop(keep)

        // 平台保险：保留区里没有的标签，各留最新的一份
        val keptTags = kept.mapNotNullTo(HashSet()) { it.platform?.encoded }
        val floors = HashSet<String>()
        for (v in rest) {
            val tag = v.platform?.encoded
            if (v.versionKey == protect || (tag != null && tag !in keptTags && floors.add(tag))) {
                kept += v
            }
        }
        return Plan(
            keep = ordered.filter { it in kept },
            evict = rest.filter { it !in kept },
        )
    }
}
