package dev.savesync.mobile.emulator

import dev.savesync.mobile.domain.GameIdentity
import dev.savesync.mobile.domain.GameIds
import dev.savesync.mobile.domain.ResourceRef
import dev.savesync.mobile.domain.RootBinding
import dev.savesync.mobile.domain.RootCapability
import dev.savesync.mobile.domain.RootSource
import dev.savesync.mobile.domain.SaveKind
import dev.savesync.mobile.domain.SaveSlot
import dev.savesync.mobile.domain.SaveVariant
import dev.savesync.mobile.domain.SlotKind
import dev.savesync.mobile.fs.EntryKind
import dev.savesync.mobile.fs.FileOps
import dev.savesync.mobile.fs.SaveBackup
import dev.savesync.mobile.spi.EmulatorAdapter
import dev.savesync.mobile.spi.EmulatorInstance
import dev.savesync.mobile.spi.PackageInventory
import dev.savesync.mobile.spi.SaveVariantResolver

/**
 * DraStic（NDS）适配器。
 *
 * 形态与 PPSSPP 同源：**两个子目录同在一个父目录下**，所以骨架是强证据——
 * `backup/` 与 `savestates/` 都在，才认为这个目录是 DraStic 的数据目录。
 * 槽位是**文件**（不是 PPSSPP 的目录型），一游戏一 `.dsv` + 一 `.dss`。
 *
 * ```
 * DraStic/ 或 DraSticCN/     ← 根
 *   backup/<游戏名>.dsv      ← 电池存档（游戏内存档）
 *   savestates/<游戏名>.dss  ← 即时存档
 *   cheats/  system/  ...    ← 不参与同步
 * ```
 *
 * ## 为什么必须多候选而不是写死一个路径
 *
 * 目前三种说法并存，没有一份官方口径：
 * - `/sdcard/DraStic/`（多数来源）
 * - `/sdcard/DraSticCN/`（中文渠道包，属于另一个包名）
 * - `/sdcard/Android/data/com.dsemu.drastic/files/`（少数来源提到的私有目录）
 *
 * 这与 PPSSPP 当年面对的问题同构（`memstick_dir.txt` 免 root 读不到），
 * 解法也照搬：**列全候选 + 探骨架 + 多命中交给用户确认**，不猜。
 *
 * 第三个候选（`Android/data`）列进来是有意的：它大概率**读不到**（scoped storage），
 * 但"找过、读不到"正是用户需要知道的信息——否则他会以为本 App 没认真找。
 * 真读到了也会在绑定前的校验里被判 `INVALID`（卸载模拟器会连存档一起删），
 * 那一层的理由不该在这里重写一遍。
 *
 * ## 已知的两个坑（都不在本适配器能解决的范围）
 *
 * 1. **"在即时存档中保存电池存档"开关**（DraStic 设置里，默认开启）：开了以后 `.dss`
 *    内部就带着电池存档，恢复一个即时存档会顺带覆盖 `.dsv`。上层按两类分卡展示，
 *    但用户看到"只恢复了即时存档"时，电池存档也可能已经跟着变了。
 * 2. **`.dss` 跨版本读不出**：2.2.1.2 改过实时时钟算法，之前之后互不兼容。
 *    所以即时存档按版本打标签（[SaveVariant.drastic]），电池存档不打。
 */
class DrasticAdapter(
    private val fs: FileOps,
    private val inventory: PackageInventory,
    private val home: String = DEFAULT_HOME,
) : EmulatorAdapter, SaveVariantResolver {

    override val id: String = ID

    override val packageNames: List<String> = listOf("com.dsemu.drastic")

    private val rootSpec = RootSpec(
        key = ROOT_KEY,
        label = "DraStic 存档目录",
        defaultTemplate = "$home/$DIR_DEFAULT",
        // 两个子目录必须同时存在才算命中：只建了 backup 的空目录不足以证明是 DraStic，
        // 而两个都在基本只可能是它自己建的（手游/其他模拟器不会这么取名）
        structure = DirStructure(
            save = listOf(BACKUP_DIR),
            state = listOf(SAVESTATES_DIR),
            marker = listOf("cheats", "system"),
        ),
        // 顺序即扫描页顺序。官方名在前，中文渠道包在后；Android/data 放最后且大概率读不到
        hintDirs = listOf(
            "$home/$DIR_DEFAULT",
            "$home/$DIR_CN",
            "$home/Android/data/com.dsemu.drastic/files",
        ),
    )

    // ------------------------------------------------------------------ 发现

    override suspend fun discover(): List<EmulatorInstance> {
        val installed = inventory.installed()
        // 装没装由包名决定，与目录在不在无关——卸载后残留的 DraStic/ 不该报"已接入"
        val pkg = packageNames.firstOrNull { installed.containsKey(it) } ?: return emptyList()

        val instance = EmulatorInstance(
            adapterId = id,
            packageName = pkg,
            displayName = "DraStic",
            versionName = installed[pkg],
        )

        // 不做 L2（回读配置）：DraStic 没有像 `memstick_dir.txt` 那样稳定的路径记录文件，
        // 猜一个配置文件去解析等于自己造一份真相。直接 L3 骨架探测。
        val hits = rootSpec.hintDirs.mapNotNull { skeletonBinding(it) }
        return listOf(instance.copy(roots = hits))
    }

    override suspend fun locate(instance: EmulatorInstance): List<RootBinding> {
        // 用户确认过的绑定优先（SD 卡、改名后的目录都可能在这里），否则会每次启动都退回默认路径
        val existing = instance.roots.filter { it.rootKey == ROOT_KEY }
        if (existing.isNotEmpty()) return existing
        return rootSpec.hintDirs.mapNotNull { skeletonBinding(it) }
    }

    /** 一个都没找到时告诉用户"找过哪儿"（与 [locate] 同一份 hintDirs，不另编一套）。 */
    override suspend fun candidatePaths(instance: EmulatorInstance): List<String> =
        rootSpec.hintDirs.map { fs.canonical(it) }.distinct()

    /** 槽位种类：`savestates` 下的 `.dss` 是即时存档，`backup` 下的 `.dsv` 是电池存档。 */
    override fun saveKindOfSlot(slotPath: String): SaveKind =
        if (slotPath.endsWith(STATE_EXT, ignoreCase = true)) SaveKind.STATE else SaveKind.BATTERY

    // ------------------------------------------------------------------ 枚举槽位

    override suspend fun identify(binding: RootBinding): List<SaveSlot> {
        if (binding.rootKey != ROOT_KEY) return emptyList()
        // 只认可写根：只读根同步进去模拟器也读不到，扫了只会制造假象
        if (binding.capability != RootCapability.READ_WRITE) return emptyList()

        val version = packageVersion()
        val out = ArrayList<SaveSlot>()
        out += fileSlots(binding, BACKUP_DIR, BATTERY_EXT, SaveKind.BATTERY, version = null)
        // 即时存档带版本标签：跨 DraStic 版本读不出（2.2.1.2 改过实时时钟算法）
        out += fileSlots(binding, SAVESTATES_DIR, STATE_EXT, SaveKind.STATE, version = version)
        return out
    }

    /**
     * 一个子目录下的所有存档文件。
     *
     * [version] 为 null 表示电池存档（恒不打标签，See [SaveSlot.variant]）。
     */
    private fun fileSlots(
        root: RootBinding,
        subDir: String,
        ext: String,
        kind: SaveKind,
        version: String?,
    ): List<SaveSlot> {
        val dir = "${root.path}/$subDir"
        // list() 返回 null 是"读不到"，不是"空目录"——但适配器层只能交空表，
        // 由巡检的 result 字段区分（§6.6），这里不伪造一个假槽位
        val entries = fs.list(dir) ?: return emptyList()
        val variant = version?.let { SaveVariant.drastic(it) }
        return entries
            .filter { !it.isDirectory && it.name.endsWith(ext, ignoreCase = true) && !it.name.startsWith(".") }
            .sortedBy { it.name }
            .map { e ->
                val stem = e.name.removeSuffix(ext).replace(SLOT_SUFFIX, "")
                SaveSlot(
                    game = GameIdentity(
                        platform = GameIds.PLATFORM_NDS,
                        gameId = GameIds.nds(stem),
                        // NDS 存档是裸数据，没有 PARAM.SFO 那样的内嵌标题；DraStic 用文件名当游戏名，
                        // 所以这里只能给文件名，identityOf 不做二次解析
                        displayName = stem,
                        sourceEmulator = id,
                    ),
                    kind = SlotKind.FILE,
                    relativePath = "$subDir/${e.name}",
                    checksum = "",
                    sizeBytes = e.size,
                    modifiedAt = e.lastModified,
                    localRef = ResourceRef.FsPath(e.path),
                    saveKind = kind,
                    variant = variant,
                )
            }
    }

    private suspend fun packageVersion(): String? {
        val installed = inventory.installed()
        return packageNames.firstNotNullOfOrNull { installed[it] }
    }

    // ------------------------------------------------------------------ 写回

    override suspend fun writeBack(slot: SaveSlot, source: ResourceRef): Result<Unit> {
        if (slot.kind != SlotKind.FILE) {
            return Result.failure(IllegalStateException("DraStic 槽位只支持单文件：${slot.relativePath}"))
        }
        val target = (slot.localRef as? ResourceRef.FsPath)?.path
            ?: return Result.failure(IllegalArgumentException("DraStic 槽位必须是文件系统路径"))
        val from = (source as? ResourceRef.FsPath)?.path
            ?: return Result.failure(IllegalArgumentException("写回源必须是文件系统路径"))

        // 类型不匹配宁可失败也不猜：把目录塞进 .dsv 的位置，模拟器读到的是坏档
        if (fs.kind(from) != EntryKind.FILE) {
            return Result.failure(IllegalStateException("槽位是单文件，但写回源不是文件：$from"))
        }
        return if (AdapterIo.copyFile(fs, from, target)) Result.success(Unit)
        else Result.failure(IllegalStateException("写入失败：$target"))
    }

    // -------------------------------------------------------------------- 内部

    private fun skeletonBinding(dir: String): RootBinding? {
        val match = rootSpec.structure.matchAt(fs, dir) ?: return null
        return RootBinding(
            emulatorId = id,
            rootKey = ROOT_KEY,
            path = fs.canonical(dir),
            displayPath = AdapterIo.displayPath(home, dir),
            // 启发式命中**不升级为 DETECTED**：目录里有 backup/ 不等于 DraStic 现在往这写
            source = RootSource.DEFAULT,
            capability = RootCapability.UNKNOWN,
            note = "按目录骨架推断（命中 ${match.required.joinToString(" + ")}），请确认后启用",
        )
    }

    /**
     * 恢复侧的版本段判据，与 [fileSlots] 的 `STATE_EXT` 分支同源：
     * 只有 `.dss` 打标签，`.dsv` 是裸电池档、与版本无关。
     */
    override suspend fun variantFor(gameId: String, slotPath: String): String? =
        if (slotPath.endsWith(STATE_EXT, ignoreCase = true)) {
            packageVersion()?.let { SaveVariant.drastic(it) }
        } else {
            null
        }

    companion object {
        const val ID = "drastic"
        const val ROOT_KEY = "drastic-data"
        const val DEFAULT_HOME = "/storage/emulated/0"

        /** 官方包建的是 `DraStic`；中文渠道包建 `DraSticCN`。Android 文件系统大小写敏感，不能合并。 */
        const val DIR_DEFAULT = "DraStic"
        const val DIR_CN = "DraSticCN"

        const val BACKUP_DIR = "backup"
        const val SAVESTATES_DIR = "savestates"
        const val BATTERY_EXT = ".dsv"
        const val STATE_EXT = ".dss"

        /** `.dss` 的多存档位后缀（`_1` / `_2`），归到同一个 gameId。格式待真机确认。 */
        private val SLOT_SUFFIX = Regex("_\\d+$")
    }
}
