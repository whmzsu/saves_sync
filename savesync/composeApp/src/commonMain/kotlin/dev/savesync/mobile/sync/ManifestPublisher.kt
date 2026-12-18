package dev.savesync.mobile.sync

import dev.savesync.mobile.domain.VersionState
import dev.savesync.mobile.spi.RemoteEnumerator
import dev.savesync.mobile.spi.RemoteSlotRef

/**
 * 发布本机清单（`devices/<device8>/manifest.txt`）。
 *
 * 内容取自 `save_version` 的最新一行——**不另建一份状态**：清单是索引，不是事实；
 * 事实永远是 `save_version` / `local_snapshot`。这样"什么时候发布"就变成了
 * "什么时候调用"，重复调用也不会产生重复条目（[RemoteEnumerator.publishManifest] 幂等）。
 *
 * 上传完成后、拉取完成后、以及手动"重建云端索引"都可以调它。
 */
class ManifestPublisher(
    private val versions: SaveVersionStore,
    private val enumerator: RemoteEnumerator?,
    private val deviceId: String,
    /** 本机设备名（v0.3.39，可空）：空串 = 不写 `name` 行，输出与老版本逐字节一致。 */
    private val deviceName: String = "",
) {

    /** 后端不支持枚举时返回 false（不是错误：老后端仍可做本地驱动同步）。 */
    suspend fun publish(): Boolean {
        val e = enumerator ?: return false
        val slots = versions.latestPerSlot()
            .filter { it.state == VersionState.PRESENT }
            .map { RemoteSlotRef(it.gameId, it.slotPath, it.slotKind) }
        return e.publishManifest(deviceId, slots, deviceName).isSuccess
    }

    companion object {
        /**
         * 只重发本机清单（v0.3.40，改设备名后立即调用，不等下次同步/恢复）。
         *
         * 与同步/恢复走同一个 [ManifestPublisher]，不另写一份"发哪些槽位、带什么名字"：
         * 槽位仍是 `save_version` 里 PRESENT 的最新一行，名字仍是调用方算好的生效名。
         * 未连云端（没有枚举器）或发布失败返回 false、不抛——名字已存本地，下次同步/恢复会再带。
         */
        suspend fun republish(
            versions: SaveVersionStore,
            enumerator: RemoteEnumerator?,
            deviceId: String,
            deviceName: String,
        ): Boolean {
            val e = enumerator ?: return false
            return runCatching { ManifestPublisher(versions, e, deviceId, deviceName).publish() }
                .getOrDefault(false)
        }
    }
}
