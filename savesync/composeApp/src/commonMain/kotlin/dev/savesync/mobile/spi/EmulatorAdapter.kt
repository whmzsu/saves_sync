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
 * 模拟器适配 SPI。核心方法对应四个真实差异点：装在哪 / 存档在哪 / 属于哪个游戏 / 怎么安全写回。
 *
 * 冻结的是**这些既有方法的签名**（§16.2 第 2 条），不是"不许有新能力"（v1.72 把这条话术改真）：
 * - 新能力优先走旁路端口（[RemoteEnumerator]、`SaveVariantResolver`）——引擎 `as?` 探测、缺能力就降级；
 * - 确实要按槽位/根定制时，加**带默认实现的可选方法**（现有 11 个），老适配器不用改，不构成 v2；
 * - 只是数据形状变化时加**数据字段**（如 [EmulatorInstance.roots]）。
 *
 * 别再写成"四个方法、不许加方法"——那与代码实际不符，正是判据外溢到引擎的起点。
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

    /**
     * 可选（v1.52）：[locate] 会去探查的位置——仅供"一个都没找到"时告诉用户找过哪儿。
     *
     * 为什么必须有：换机用户第一次打开扫描页，看到的是"没有找到存档目录"。
     * 而他刚在模拟器里存过档——分不清是"我还没存过"还是"存到别处去了"（SD 卡、
     * 改过 `savefile_directory`、双开空间）。不给位置清单，这句话对他没有信息量。
     *
     * **只报位置，不建目录**：创建目录是模拟器自己的事，替用户 `mkdirs` 出来的空目录
     * 一旦被绑上，下一轮巡检会把它读成"存档全没了"（M0 那个毁档形态）。
     *
     * 实现必须与 [locate] 共用同一批常量（同一份 hint 列表 / 同一份配置解析），
     * 否则会变成第二份真相：界面说"找过 A"，实际找的是 B。
     *
     * 默认空表 = 不报。自定义目录本来就由用户指定，没有"预期位置"可讲。
     */
    suspend fun candidatePaths(instance: EmulatorInstance): List<String> = emptyList()

    /**
     * 可选（v1.89）：扫描页"一个目录都没找到"时，这个模拟器要不要换一句说明（原文给用户看）。
     *
     * 为什么不是通用那句"启动玩一下，目录由它自己建出来"：melonDS 的 ROM 目录和存档目录
     * 都是用户在它自己的设置里挑的，没有固定位置，"由它自己建"对它是假话；而且两种配置
     * （ROM 旁 / 独立存档目录）该指定哪个目录也不一样，这句里说不清。
     *
     * 默认 null = 沿用通用文案。只在没有任何候选时求值。
     */
    suspend fun noRootsHint(instance: EmulatorInstance): String? = null

    /**
     * 可选（v1.78）：把手输路径归一成**真正的存档根**，见 [RootPath]。
     *
     * 默认 [RootPath.Unchanged]：绝大多数适配器的"用户可选目录"就是存档根，
     * 用户填什么就用什么（老适配器一行都不用改）。
     *
     * 只有"用户能选的层级 ≠ 引擎需要的根"时才实现，3DS 是第一个：Azahar 让用户选
     * user folder，而存档在 `<user folder>/sdmc/Nintendo 3DS/<id0>/<id1>/title/…`。
     * 归一必须在绑定落库前完成，事后改写目标会被写后核对判成"内容不符"。
     *
     * 实现方注意：**只能返回已存在的目录**，不许 `mkdirs`。替用户造出一个空根，
     * 下一轮巡检会把它读成"存档全没了"（M0 那个毁档形态）。
     */
    fun normalizeRootPath(path: String): RootPath = RootPath.Unchanged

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

    /**
     * 可选（v1.71）：这个根现在有**扫不到**的情况要告诉用户；null = 一切正常。
     *
     * 为什么不能只靠"0 个存档"表达：RetroArch 的存档布局受 4 个开关影响，"有档但没采集"
     * 与"真的没档"在卡片上都是 `0 个存档`——前者是配置问题、动一下开关就能解决，
     * 后者无事可做。混成一个数字，用户只会以为自己的档丢了。
     *
     * 与原 `RootBinding.note` 分开：那个字段被探针的 warning 顶掉过（见 `ScanService` 的
     * `caveat`），根级说明必须走独立通道。
     */
    suspend fun rootNotice(binding: RootBinding): String? = null

    /**
     * 可选（v1.71）：这个**云端槽位**在当前支持范围内能不能恢复；返回非 null 即不能，原文作为原因。
     *
     * 与 [restoreBlocker] 的分工：那个判"目标旁边缺不缺配套文件"（要看盘），
     * 这个判"槽位本身的形态还支持吗"（只看路径）。RetroArch 划掉了扁平布局之后，
     * 历史上按扁平上传的槽位（`slotPath` 没有核心层）就落进这一类：
     * 写得进去，但排过序的 RetroArch 读不到——属于"恢复成功、进游戏还是旧档"，
     * 必须在勾选前就说清楚，而不是让它默默写到一个没人读的位置。
     */
    fun restoreBlockerOfSlot(slotPath: String): String? = null

    /**
     * 可选（v1.62）：恢复前问适配器"本机能不能写这个档"。
     *
     * 云端只记 `(gameId, slotPath)`，恢复目标 = 本机确认过的根 + slotPath。有些模拟器的存档
     * 和别的东西混在一个目录里（melonDS 的 ROM 目录），档写进去却因为缺配套文件而永远不会被
     * 模拟器读到——写回本身成功，用户却看到"恢复完成、进游戏还是没进度"。这类局面只有适配器
     * 自己知道判据，通用引擎不该硬编码某个模拟器的文件形态。
     *
     * 返回非 null = 不能恢复，原文作为 `problem` 展示、该条不可勾（在勾选前就能看见）；
     * null = 没有额外限制。默认 null：绝大多数模拟器不需要。
     * 跟 [rootKeyOfSlot] / [saveKindOfSlot] 一样，加带默认实现的可选方法不破坏 §16.2 第 2 条。
     *
     * **别在这里判"文件内容非空"**：0 字节是合法状态（melonDS 加载 ROM 时就创建空 SRAM），
     * 当损坏拦会让新设备恢复合法空档时被误伤。
     */
    fun restoreBlocker(targetPath: String): String? = null
}
