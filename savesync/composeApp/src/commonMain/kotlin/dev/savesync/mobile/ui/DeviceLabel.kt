package dev.savesync.mobile.ui

import dev.savesync.mobile.domain.DeviceName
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
     *
     * v0.3.39：别的设备在清单里写了 `name` 时，把「另一台设备」换成真名字
     * （`来自 moto razr 2022（ab12cd34）`）。名字未知 / 为空 / 等于短 ID（拿十六进制当名字没有信息量）
     * 一律退回旧文案；本机那版永远是「来自本机」，不受影响。
     */
    fun sourceSuffix(versionDeviceId: String, fullDeviceId: String, deviceName: String? = null): String {
        if (isLocal(versionDeviceId, fullDeviceId)) return "来自本机"
        if (versionDeviceId.isBlank()) return "来自另一台设备"
        val name = DeviceName.display(deviceName.orEmpty())
        val usable = name.isNotEmpty() && !name.equals(versionDeviceId, ignoreCase = true)
        return if (usable) "来自 $name（$versionDeviceId）" else "来自另一台设备（$versionDeviceId）"
    }
}
