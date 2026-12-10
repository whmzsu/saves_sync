package dev.savesync.mobile.spi

import dev.savesync.mobile.domain.RemoteSlot
import dev.savesync.mobile.domain.ResourceRef
import dev.savesync.mobile.domain.SaveSlot

/**
 * 存储后端 SPI（架构 §7.2）。
 *
 * 设计要害是 [BackendCapabilities]：后端退化成纯文件仓库（WebDAV 就是）也能跑全套功能，
 * 因为版本历史 / 原子写 / 冲突处理都在客户端。能力差异只影响降级路径，不影响引擎。
 */
interface StorageBackend {

    val capabilities: BackendCapabilities

    /** 拉取远端槽位清单（`PROPFIND Depth:1`，按游戏目录，不做全库递归）。 */
    suspend fun list(gameId: String, slotPath: String): Result<List<RemoteSlot>>

    /** 上传单个槽位，返回远端 checksum 供校验。 */
    suspend fun upload(slot: SaveSlot, data: ResourceRef): Result<String>

    /** 下载指定槽位到临时文件。 */
    suspend fun download(remote: RemoteSlot, target: ResourceRef): Result<ResourceRef>

    /** 删除（WebDAV 下是 `MOVE` 到 `_trash/`，保留 90 天）。 */
    suspend fun archive(remote: RemoteSlot): Result<Unit>
}

data class BackendCapabilities(
    val versionHistory: Boolean = false,
    val atomicWrite: Boolean = false,
    val serverMerge: Boolean = false,
    val offlineQueue: Boolean = false,
    /** 仅探测记录，首版不调用 `LOCK`（§8.6 v1.11）。 */
    val serverLock: Boolean = false,
)
