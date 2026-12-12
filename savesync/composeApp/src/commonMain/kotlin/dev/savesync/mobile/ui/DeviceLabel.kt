package dev.savesync.mobile.ui

import dev.savesync.mobile.net.DavProtocol

/**
 * 本机 ID 的展示口径（"这样好区分存档版本"）。
 *
 * 关键点：云端版本列表里 `RemoteSlot.deviceId` 不是完整的 `device.id`，而是 [DavProtocol.deviceShort]
 * 生成的 8 位短 ID（`versionKey` 里那段）。所以本机 ID 要能和列表对上，必须走**同一个**函数转换——
 * 拿完整 ID 去和短 ID 比会永远不相等，"本机"标记就一个都标不出来。
 *
 * 纯函数、无 Compose 依赖，可在 JVM 单测里直接驱动。
 */
object DeviceLabel {

    /** 完整 deviceId → 与云端版本列表同格式的短 ID。空 ID 原样返回空，界面据此不显示标记。 */
    fun shortId(fullDeviceId: String): String =
        if (fullDeviceId.isBlank()) "" else DavProtocol.deviceShort(fullDeviceId)

    /** 某个云端版本是不是本机上传的。两边都归一到短 ID 再比，避免长短格式不一致。 */
    fun isLocal(versionDeviceId: String, fullDeviceId: String): Boolean {
        val local = shortId(fullDeviceId)
        return local.isNotEmpty() && versionDeviceId == local
    }

    /**
     * 版本行的"来自 xxx"后缀（v1.68）。
     *
     * 以前两种都写成 `来自 ab12cd34`：本机那版也要用户自己去认那串十六进制。
     * 挑版本的时候这个判断是硬需求——"这是我这台刚存的，还是另一台传的"，看 hex 认不出来。
     * 所以本机直说"本机"，别人的先说"另一台设备"，再把短 ID 放括号里当**辅助**（两台以上时靠它区分）。
     */
    fun sourceSuffix(versionDeviceId: String, fullDeviceId: String): String = when {
        isLocal(versionDeviceId, fullDeviceId) -> "来自本机"
        versionDeviceId.isBlank() -> "来自另一台设备"
        else -> "来自另一台设备（$versionDeviceId）"
    }
}
