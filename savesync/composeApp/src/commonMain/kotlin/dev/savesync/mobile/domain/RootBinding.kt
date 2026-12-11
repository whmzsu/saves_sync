package dev.savesync.mobile.domain

/**
 * 存档根目录绑定（架构 §3.5）。
 *
 * 根目录是**每台设备各自的状态**，不是 yaml 里的常量、更不是代码里的 `Documents/PSP`。
 * 因此它只存本地 SQLDelight、不进云端、不回写 yaml（§16.2 第 8 条）。
 */
data class RootBinding(
    val emulatorId: String,
    /** yaml `saveRoots[].key`，如 `memstick`。 */
    val rootKey: String,
    /** canonical 路径：唯一性判定用。 */
    val path: String,
    /** 用户看到的原文：UI 的「唯一锚点」，不许显示成 `emulated/0`。 */
    val displayPath: String,
    val state: BindingState = BindingState.ACTIVE,
    val source: RootSource,
    val capability: RootCapability = RootCapability.UNKNOWN,
    val validatedAt: Long? = null,
    /** 校验时的开机时长（`elapsedRealtime`）；`nowUptime < validatedUptime` 即判定重启失效。 */
    val validatedUptime: Long? = null,
    val note: String? = null,
    /**
     * 用户给自定义目录起的名字（v1.35）。
     *
     * 只对「自定义目录」有意义：这类根没有 yaml 定义，`emulatorId` 是 `custom:<hash>`，
     * 拿它当标题就成了乱码。内置模拟器恒为 null，标题仍由适配器决定。
     * 空串按 null 处理——界面上不许出现一张空白标题的卡片。
     */
    val customLabel: String? = null,
)

enum class BindingState {
    ACTIVE,
    /** 改目录后的旧行：迁移回滚要用，也要能告诉用户「旧目录里还有存档」，所以不删。 */
    SUPERSEDED,
}

enum class RootSource {
    /** yaml `defaultTemplate` 展开。 */
    DEFAULT,

    /** 从第三方配置回读（`memstick_dir.txt` / `retroarch.cfg`）——最可信，但免 root 基本拿不到。 */
    DETECTED,

    /** 用户在设置里手动指定。 */
    USER_SELECTED,
}

enum class RootCapability {
    READ_WRITE,
    READ_ONLY,
    INVALID,

    /** 权限被回收后没人会来改这个字段，重探前必须是 UNKNOWN，不能沿用上次的 READ_WRITE。 */
    UNKNOWN,
}

/** 绑定是否因设备重启而需要重探（§9.1.2 第 3 条）。 */
fun RootBinding.isStaleAfterReboot(nowUptime: Long): Boolean {
    val v = validatedUptime ?: return true
    return nowUptime < v
}
