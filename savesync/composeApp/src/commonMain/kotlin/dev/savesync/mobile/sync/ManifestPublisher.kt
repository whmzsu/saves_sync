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
}
