package dev.savesync.mobile.data

import android.os.Build
import dev.savesync.mobile.domain.DeviceName
import dev.savesync.mobile.domain.DeviceProfile

/**
 * 本机运行环境（v1.45）。
 *
 * 取 `Build.SUPPORTED_ABIS.first()` 而不是 `Build.CPU_ABI`：后者早废弃，且在
 * 64 位设备上有时返回 32 位值 —— 用错会让标签写着 `a32` 而实际跑的是 `a64`，
 * 恢复页据此过滤等于把正确的版本藏起来。
 *
 * 注意这里**不判断**"能不能读"：本类只回答"这台机器是什么"，兼容性判断在
 * `PlatformTag.samePlatformAs/sameVariantAs`，而且结论永远只是"更像/更不像"。
 */
object AndroidDeviceProfile {

    fun current(): DeviceProfile = DeviceProfile(
        abi = Build.SUPPORTED_ABIS?.firstOrNull().orEmpty(),
        osSdk = Build.VERSION.SDK_INT,
    )

    /**
     * 默认设备名（v0.3.39）：系统机型名 `Build.MODEL`（如 `moto razr 2022`），与上传/展示共用归一化。
     *
     * 这是**唯一来源**：设置页清空自定义时回落到它，恢复页横幅显示的也是它，
     * 别人看到的设备名必须与我看到的是同一个字符串。
     */
    fun modelName(): String = DeviceName.normalize(Build.MODEL.orEmpty())
}
