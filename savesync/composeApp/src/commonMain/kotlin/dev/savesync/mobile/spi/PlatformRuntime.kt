package dev.savesync.mobile.spi

/**
 * 平台运行时 SPI（架构 §14）——所有 `android.*` 只能出现在这个接口的实现里。
 *
 * 为什么必须存在：会话结束信号、权限档位、存储根路径都是**平台属性，不是模拟器属性**。
 * 放进 `emulator.yaml` 会让同一款 PPSSPP 在安卓/Windows 上被迫共用一份错误配置。
 */
interface PlatformRuntime {

    val capabilities: PlatformCapabilities

    /** wall clock（epoch millis）。跨重启，所以不能用于判重启。 */
    fun nowMillis(): Long

    /** `SystemClock.elapsedRealtime()`：重启归零，判重启只认这个（§9.1.2）。 */
    fun uptimeMillis(): Long

    /** 写回前必须确认模拟器已退出，否则写进去会被它覆盖（§5.4）。 */
    suspend fun isEmulatorRunning(packageName: String): Boolean

    /** 外部存储根（`/storage/emulated/0`、SD 卡），用于展开 yaml 模板。 */
    suspend fun externalStorageRoots(): List<String>
}

data class PlatformCapabilities(
    /** targetSdk ≤ 29 + legacy：无需用户跳转即可全盘读写。 */
    val legacyFullAccess: Boolean = false,
    /** 用户在系统设置里开了「所有文件访问」。 */
    val manageAllFiles: Boolean = false,
    /** 可用 SAF 目录选择器（廉价 ROM 上常被裁掉，§6.2）。 */
    val safTree: Boolean = false,
    /** 能收到会话结束信号（`ACTIVITY_STOP` 类）。 */
    val sessionEndSignal: Boolean = false,
)
