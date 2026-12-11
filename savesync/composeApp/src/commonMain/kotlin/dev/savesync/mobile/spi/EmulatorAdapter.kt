package dev.savesync.mobile.spi

import dev.savesync.mobile.domain.GameIdentity
import dev.savesync.mobile.domain.ResourceRef
import dev.savesync.mobile.domain.RootBinding
import dev.savesync.mobile.domain.SaveKind
import dev.savesync.mobile.domain.SaveSlot

/**
 * 一个已安装的模拟器实例（架构 §4.1）。
 *
 * `roots` 是**可变数据**而不是 SPI 参数：这样加「改目录」不需要动接口签名（§16.2 冻结）。
 */
data class EmulatorInstance(
    val adapterId: String,
    val packageName: String?,
    val displayName: String,
    val versionName: String? = null,
    val roots: List<RootBinding> = emptyList(),
)

/**
 * 模拟器适配 SPI——四个方法对应四个真实差异点：装在哪 / 存档在哪 / 属于哪个游戏 / 怎么安全写回。
 *
 * 方法签名已冻结（§16.2 第 2 条）：加方法 = 破坏契约，必须走 v2。
 * 需要增加能力时，加**数据字段**（如 [EmulatorInstance.roots]），不加方法。
 */
interface EmulatorAdapter {

    /** 稳定标识，进 `root_binding.emulatorId` 与 `sync_state`。 */
    val id: String

    /** 需要用到的包名，**变体要列全**（RetroArch 是 `com.retroarch.aarch64` 等，不止一个）。 */
    val packageNames: List<String>

    /** 仅凭已安装包列表判断（L1，免权限 100% 可得的唯一一层）。 */
    fun isInstalled(installedPackages: Set<String>): Boolean =
        packageNames.any { it in installedPackages }

    /** L1：返回本机装了哪些实例。 */
    suspend fun discover(): List<EmulatorInstance>

    /** L3：定位该实例的存档根目录，返回候选绑定（可能多个，**不猜**）。 */
    suspend fun locate(instance: EmulatorInstance): List<RootBinding>

    /** 该 root 下有哪些同步单元。 */
    suspend fun identify(binding: RootBinding): List<SaveSlot>

    /** 写回单个槽位（调用方已做完进程校验 / `.bak` / checksum 校验，§5.4）。 */
    suspend fun writeBack(slot: SaveSlot, source: ResourceRef): Result<Unit>

    /** 可选：从配置回读路径（L2），免 root 通常不可得，失败返回 null 即可。 */
    suspend fun detectedRoot(instance: EmulatorInstance, rootKey: String): RootBinding? = null

    /** 可选：解析显示名（§5.7），只读小文件。失败退回 `slot.game`。 */
    suspend fun identityOf(slot: SaveSlot): GameIdentity = slot.game

    /**
     * 可选：图标文件路径（`ICON0.PNG`）。`null` = 没有图标，UI 显示占位。
     *
     * 加**带默认实现**的可选方法不破坏 §16.2 第 2 条：老适配器不实现即可，
     * 不需要改任何已有代码。返回路径而不是字节，是为了让 UI 层自己决定缓存与缩放，
     * 领域层不碰 `Bitmap`。
     */
    suspend fun iconPathOf(slot: SaveSlot): String? = null

    /**
     * 可选（v1.46）：这个槽位属于哪个 `rootKey`。
     *
     * 云端只记 `(gameId, slotPath)`，**不记它来自哪个根**——单根模拟器无所谓，
     * 但有了第二个根（RetroArch 的 `saves/` + `states/`）就必须说清楚：
     * 恢复时若随便取第一个可写根，`.state` 会被写进 `saves/`，写是写成功了，
     * 模拟器却从 `states/` 读，用户只会看到"恢复完成、进游戏还是旧档"。
     *
     * 默认 `null` = 由调用方决定（单根 / 这个适配器不区分）。同样是加可选方法，不改老适配器。
     */
    fun rootKeyOfSlot(slotPath: String): String? = null

    /**
     * 可选（v1.47）：这个槽位是电池存档还是即时存档（[SaveKind]）。
     *
     * 恢复页要把两类分开列：即时存档是内存快照，换机后只有同架构/同系统的版本才读得出，
     * 混在一张卡里时，那条"能不能用不保证"的提醒会被几十个电池存档稀释掉。
     * 云端槽位不带种类字段（协议没变），只能按路径回来问适配器。
     *
     * 默认 [SaveKind.BATTERY]：只有一种存档的适配器（如自定义目录）不用实现。
     */
    fun saveKindOfSlot(slotPath: String): SaveKind = SaveKind.BATTERY
}
