package dev.savesync.mobile.spi

/**
 * 已安装包清单（架构 §4.1.1 的 L1 层，唯一免权限 100% 可得的证据）。
 *
 * 为什么单独开一个端口而不是塞进 `PlatformRuntime`：
 * `PlatformRuntime` 管的是"会话结束信号 / 权限档位 / 存储根"这类**运行时环境**，
 * 而包清单是"设备上装了什么"，语义不同；分开也方便在单测里注入假清单。
 *
 * 它**不是** §16.2 冻结的三个 SPI 之一，所以新增不破坏契约。
 */
interface PackageInventory {

    /** 包名 → 版本名（部分 ROM 拿不到 `versionName`，值为 `null`）。 */
    suspend fun installed(): Map<String, String?>
}
