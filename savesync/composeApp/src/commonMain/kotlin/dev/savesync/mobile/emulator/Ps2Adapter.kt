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
import dev.savesync.mobile.fs.mkdirsDeep
import dev.savesync.mobile.spi.EmulatorAdapter
import dev.savesync.mobile.spi.EmulatorInstance
import dev.savesync.mobile.spi.PackageInventory
import dev.savesync.mobile.spi.RootPath
import dev.savesync.mobile.spi.SaveVariantResolver

/**
 * PS2（ARMSX2）适配器——X 档里**唯一一个把数据根交到用户手里**的模拟器。
 *
 * ## 形态（首启向导 + 发布包二进制 + 源码三处核对，见 `docs/设计-PS2适配器.md` §1）
 *
 * ```
 * <应用数据文件夹>/            ← 向导第 01 步选「自定义文件夹」，存的是**真实 POSIX 路径**
 *   memcards/                  ← 槽位 1：整张记忆卡（Mcd001.ps2 或 Mcd001/ 文件夹卡）
 *   sstates/                   ← 槽位 2：所有游戏的即时存档平铺在一起
 *     SLUS-20062 (0F32A1C4).00.p2s
 *   bios/ cache/ covers/ cheats/ logs/ patches/ textures/ inputprofiles/ hostfs/ snapshots/
 *                              ← 一律不采
 * ```
 *
 * ## 三个必须解释清楚的选择
 *
 * **1. 根 = 数据根，不是 `memcards` 或 `sstates`。** 引擎拼恢复目标是
 * `binding.path + "/" + slotPath`，且写后核对盯着那个路径。根若下探到某一类存档目录，
 * 另一类就得多绑一个根——主页会变成两张卡片、用户要指定两次目录，而它俩本来就是
 * 同一个向导选项产生的。
 *
 * **2. 槽位是整目录，按"槽位"而不是"游戏"建立身份。** PS2 的记忆卡是整卡共享
 * （一张 `Mcd001.ps2` 装着所有游戏的进度），即时存档平铺在 `sstates/` 里、靠文件名
 * `{serial} ({crc8}).{slot}.p2s` 区分。按游戏切快照技术上做得到，但卡片切不开：
 * 恢复 A 游戏的快照会连卡片里 B 游戏的存档一起换掉，制造"快照与卡片不一致"。
 * 所以如实定成两个整目录槽位，`gameId` 也如实是 `ps2:memcard` / `ps2:savestate`。
 *
 * **3. 即时存档带版本段（`ps2-3.0.3`）。** 快照是整机内存镜像，PCSX2 系跨版本格式会变，
 * 拿错版本恢复出来是坏档；记忆卡是 PS2 的文件系统镜像，与模拟器版本无关，不打标签。
 *
 * ## 只认 ARMSX2，且只认共享存储
 *
 * NetherSX2 / AetherSX2 的存档固定写在 `Android/data/xyz.aethersx2.android/files/`，
 * 官方明确不能改，只能手动 Transfer Data——那是"读不到 = 做不了"，不猜不绕过。
 * 同理，ARMSX2 向导里选「内部」的用户，数据根落在 `Android/data/com.armsx2/`，
 * 我们也读不到，所以 [candidatePaths] **不会列**这类路径：列出来等于骗人。
 */
class Ps2Adapter(
    private val fs: FileOps,
    private val inventory: PackageInventory,
    private val home: String = DEFAULT_HOME,
    /** `/storage` 一级卷的枚举上限（数据根可以放 SD 卡，向导里就有「SD 卡」选项）。 */
    private val maxVolumes: Int = 8,
) : EmulatorAdapter, SaveVariantResolver {

    override val id: String = ID

    override val packageNames: List<String> = PACKAGES

    // ------------------------------------------------------------------ 归一

    /**
     * 用户可选的目录 → 引擎要的根。**唯一判据源**：[locate]、[candidatePaths]、
     * [normalizeRootPath] 全部经这一条。
     *
     * PS2 只做**上跳**（用户指到 `memcards/`、`sstates/` 甚至卡文件上都能救回来），
     * 不做下钻：数据根就是用户自己在向导里选的那一层，没有更深的目标。
     * 返回 `null` 只有一种情况——路径本身不存在或不是目录。
     */
    internal fun resolveRoot(path: String): String? {
        val p = fs.canonical(path).trimEnd('/')
        if (p.isEmpty()) return null
        val root = dataRootOf(p)
        return root.takeIf { fs.kind(it) == EntryKind.DIRECTORY }
    }

    override fun normalizeRootPath(path: String): RootPath {
        val p = fs.canonical(path).trimEnd('/')
        if (p.isEmpty()) return RootPath.Unchanged
        val root = dataRootOf(p)
        if (root == p) {
            // 已经是数据根（或用户填了一个我们无从判断的目录）：原样用。
            // **不在这里拒绝**——"这个目录里还没有存档"是 identify 的事实，
            // 而不是"路径不合法"。拒绝会让"刚设好数据目录、还没跑过游戏"的用户
            // 连绑定都建不了。
            return RootPath.Unchanged
        }
        // 上跳过：说明用户指到了 memcards/sstates（或卡文件）里面。
        // 只在目标真的存在时才算数，否则交给引擎报"不存在"，别编一个路径出去
        return if (fs.kind(root) == EntryKind.DIRECTORY) RootPath.Resolved(root) else RootPath.Unchanged
    }

    /**
     * 往上跳到数据根：`…/memcards`、`…/sstates`、`…/memcards/Mcd001.ps2` 都能救回来。
     *
     * 没有"标志子目录"可依赖（还没跑过游戏的机器上两个目录都不存在），
     * 所以判据只能是"末段是不是那两个名字"——这是**结构判据**，不是"猜某个目录像存档根"。
     */
    private fun dataRootOf(path: String): String {
        val p = path.trimEnd('/')
        if (p.substringAfterLast('/') in SLOT_DIRS) return p.substringBeforeLast('/', "")
        val parent = p.substringBeforeLast('/', "")
        if (parent.substringAfterLast('/') in SLOT_DIRS) return parent.substringBeforeLast('/', "")
        return p
    }

    // ------------------------------------------------------------------ 发现

    override suspend fun discover(): List<EmulatorInstance> {
        val installed = inventory.installed()
        // 装没装由包名决定：只剩一个数据根但模拟器已卸载，不该报"已接入"
        val pkg = packageNames.firstOrNull { installed.containsKey(it) } ?: return emptyList()
        val instance = EmulatorInstance(
            adapterId = id,
            packageName = pkg,
            displayName = displayNameOf(pkg),
            versionName = installed[pkg],
        )
        return listOf(instance.copy(roots = locateRoots()))
    }

    override suspend fun locate(instance: EmulatorInstance): List<RootBinding> {
        // 用户确认过的绑定优先（数据根可能在任何自定义目录、可能在 SD 卡），
        // 否则每次启动都会退回默认路径，等于把用户的「改目录」悄悄撤掉
        val existing = instance.roots.filter { it.rootKey == ROOT_KEY }
        if (existing.isNotEmpty()) return existing
        return locateRoots()
    }

    /**
     * 一个都没找到时告诉用户"找过哪儿"（与 [locateRoots] 同一份候选，不另编一套）。
     *
     * `Android/data/com.armsx2/…` **不在其中**：向导里选「内部」就落在那儿，
     * 我们读不到，列出来只会让用户以为我们没认真找。
     */
    override suspend fun candidatePaths(instance: EmulatorInstance): List<String> =
        rootHints().map { fs.canonical(it) }.distinct()

    // ------------------------------------------------------------------ 枚举槽位

    override suspend fun identify(binding: RootBinding): List<SaveSlot> {
        if (binding.rootKey != ROOT_KEY) return emptyList()
        // 只认可写根：只读根同步进去模拟器也读不到，扫了只会制造假象
        if (binding.capability != RootCapability.READ_WRITE) return emptyList()

        val root = binding.path.trimEnd('/')
        if (fs.kind(root) != EntryKind.DIRECTORY) return emptyList()

        val version = packageVersion()
        val out = ArrayList<SaveSlot>()
        // 记忆卡：整卡一个槽位。空目录不产槽位——让上传侧报"没有可上传的文件"
        // 不如这里就说 0 个（与 WholeDirAdapter 同一条规矩）
        slotOf(root, MEMCARDS_DIR, SLOT_MEMCARD, LABEL_MEMCARD, SaveKind.BATTERY, variant = null)
            ?.let { out += it }
        // 即时存档：整目录一个槽位，带版本段（跨 ARMSX2 版本读不出）
        slotOf(root, SSTATES_DIR, SLOT_SAVESTATE, LABEL_SAVESTATE, SaveKind.STATE, version?.let(SaveVariant::armsx2))
            ?.let { out += it }
        return out
    }

    private fun slotOf(
        root: String,
        dirName: String,
        slotKey: String,
        label: String,
        kind: SaveKind,
        variant: String?,
    ): SaveSlot? {
        val dir = "$root/$dirName"
        if (fs.kind(dir) != EntryKind.DIRECTORY) return null
        // 只有隐藏文件也算空：否则一个只剩 `.nomedia` 的目录会被当成一份有效存档
        val visible = AdapterIo.filesUnder(fs, dir).filterNot { rel ->
            rel.relativePath.split('/').any { it.startsWith(".") }
        }
        if (visible.isEmpty()) return null
        val (size, mtime) = AdapterIo.stats(fs, dir)
        return SaveSlot(
            game = GameIdentity(
                platform = GameIds.PLATFORM_PS2,
                gameId = GameIds.ps2(slotKey),
                displayName = label,
                sourceEmulator = id,
            ),
            kind = SlotKind.DIRECTORY,
            // 槽位名固定为目录名，**不随数据根变**：换目录是这台机器的事，
            // 云端槽位应保持不变，否则同一份存档会因为"换了个目录"在云端裂成两条
            relativePath = dirName,
            checksum = "", // 与其余适配器一致：识别阶段不算 checksum
            sizeBytes = size,
            modifiedAt = mtime,
            localRef = ResourceRef.FsPath(dir),
            saveKind = kind,
            variant = variant,
        )
    }

    // ------------------------------------------------------------------ 写回

    override suspend fun writeBack(slot: SaveSlot, source: ResourceRef): Result<Unit> {
        if (slot.kind != SlotKind.DIRECTORY) {
            return Result.failure(IllegalStateException("PS2 槽位是整目录：${slot.relativePath}"))
        }
        // 形态白名单：云端记录的路径不可信（历史数据、手工改过的服务端）。
        // 写错一处就是往 bios/ 或 hostfs/ 里塞文件——那是程序目录，不是存档
        val dirName = slotDirOf(slot.relativePath)
            ?: return Result.failure(
                IllegalStateException(
                    "这一版的路径不是 PS2 存档目录（只认 $MEMCARDS_DIR 与 $SSTATES_DIR），" +
                        "恢复后 ARMSX2 也读不到：${slot.relativePath}",
                ),
            )
        val target = (slot.localRef as? ResourceRef.FsPath)?.path?.trimEnd('/')
            ?: return Result.failure(IllegalArgumentException("PS2 槽位必须是文件系统路径"))
        val from = (source as? ResourceRef.FsPath)?.path
            ?: return Result.failure(IllegalArgumentException("写回源必须是文件系统路径"))

        // 目标必须是 `<数据根>/<槽位>`：绑定若被手工改成 memcards 本身，拼出来的路径
        // 能通过后缀检查却与引擎的根不一致（写后核对会盯另一个路径）
        val root = target.removeSuffix("/$dirName")
        if (root == target || dataRootOf(root) != root) {
            return Result.failure(
                IllegalStateException("写入目标不在 PS2 数据根下（根应是包含 $MEMCARDS_DIR 与 $SSTATES_DIR 的那一层）：$target"),
            )
        }
        if (fs.kind(from) != EntryKind.DIRECTORY) {
            return Result.failure(IllegalStateException("槽位是整目录，但写回源不是目录：$from"))
        }
        if (fs.kind(target) != EntryKind.DIRECTORY && !fs.mkdirsDeep(target)) {
            return Result.failure(IllegalStateException("无法创建存档目录：$target"))
        }

        // 合并语义：按相对路径覆盖，**本地多出来的文件保留**——删文件等于替用户执行删除。
        // 文件夹格式的记忆卡（Mcd001/）会有两层，所以每一级的父目录都要逐级建
        val failed = ArrayList<String>()
        for (f in AdapterIo.filesUnder(fs, from)) {
            val dest = "$target/${f.relativePath}"
            if (!fs.mkdirsDeep(dest.substringBeforeLast('/', "")) || !AdapterIo.copyFile(fs, f.absolutePath, dest)) {
                failed += f.relativePath
            }
        }
        return if (failed.isEmpty()) Result.success(Unit)
        else Result.failure(IllegalStateException("有 ${failed.size} 个文件写入失败：${failed.take(3)}"))
    }

    /**
     * 恢复前的形态闸门（v1.79）：`slotPath` 不是那两个目录名就不许勾。
     *
     * 历史数据里可能躺着"整数据根"或 `bios/`、`hostfs/` 这类路径——写得进去，
     * 但 ARMSX2 不从那儿读存档，属于"恢复成功、进游戏还是旧档"，必须在勾选前说清。
     */
    override fun restoreBlockerOfSlot(slotPath: String): String? =
        if (slotDirOf(slotPath) != null) null
        else "这一版的路径不是 PS2 存档目录（只认 $MEMCARDS_DIR 与 $SSTATES_DIR），恢复后 ARMSX2 也读不到"

    /**
     * 根级说明（独立通道，不许塞 `note`——那个字段会被探针 warning 顶掉）。
     *
     * 三种"有根但看着没东西"的局面必须分开说，否则用户只会以为自己的档丢了：
     * ① 两个都没有（还没存过档）② 只有记忆卡（没存过快照）③ 只有快照（没在游戏内存过）。
     */
    override suspend fun rootNotice(binding: RootBinding): String? {
        val root = binding.path.trimEnd('/')
        if (fs.kind(root) != EntryKind.DIRECTORY) return null
        val hasCard = hasVisibleFiles("$root/$MEMCARDS_DIR")
        val hasState = hasVisibleFiles("$root/$SSTATES_DIR")
        return when {
            !hasCard && !hasState ->
                "这个目录里还没有 PS2 存档——在 ARMSX2 里存过档后才会出现"
            !hasCard ->
                "没找到记忆卡（$MEMCARDS_DIR/）——先在 ARMSX2 里存一次游戏内进度"
            !hasState ->
                "没找到即时存档（$SSTATES_DIR/）——在 ARMSX2 里存过快照后才会出现"
            else -> null
        }
    }

    // ---------------------------------------------------------------- 版本段

    /**
     * 只有 `sstates` 打标签：快照是整机内存镜像，跨 ARMSX2 版本格式会变。
     * 记忆卡是 PS2 的文件系统镜像，与模拟器版本无关。
     */
    override suspend fun variantFor(gameId: String, slotPath: String): String? =
        if (slotDirOf(slotPath) == SSTATES_DIR) packageVersion()?.let(SaveVariant::armsx2) else null

    // ---------------------------------------------------------------- 槽位属性

    /** 单根：两个槽位都在同一个数据根下，恢复目标只能是它。 */
    override fun rootKeyOfSlot(slotPath: String): String? =
        if (slotDirOf(slotPath) != null) ROOT_KEY else null

    override fun saveKindOfSlot(slotPath: String): SaveKind =
        if (slotDirOf(slotPath) == SSTATES_DIR) SaveKind.STATE else SaveKind.BATTERY

    // -------------------------------------------------------------------- 内部

    private suspend fun packageVersion(): String? {
        val installed = inventory.installed()
        return packageNames.firstNotNullOfOrNull { installed[it] }
    }

    private fun hasVisibleFiles(dir: String): Boolean {
        if (fs.kind(dir) != EntryKind.DIRECTORY) return false
        return AdapterIo.filesUnder(fs, dir).any { rel ->
            rel.relativePath.split('/').none { it.startsWith(".") }
        }
    }

    private fun locateRoots(): List<RootBinding> =
        rootHints()
            .mapNotNull { resolveRoot(it) }
            .distinct()
            .map { root ->
                RootBinding(
                    emulatorId = id,
                    rootKey = ROOT_KEY,
                    path = root,
                    displayPath = AdapterIo.displayPath(home, root),
                    // 启发式命中不升级为 DETECTED：目录结构对不等于 ARMSX2 现在往这写
                    source = RootSource.DEFAULT,
                    capability = RootCapability.UNKNOWN,
                    note = CAVEAT,
                )
            }

    /** 候选数据根：主存储与各外置卷上的常见名字。顺序即展示顺序。 */
    private fun rootHints(): List<String> {
        val bases = ArrayList<String>()
        bases += home
        // `/storage` 一级枚举：跳过 `emulated`（就是主存储）与 `self`（指向自己的软链）
        val volumes = fs.list("/storage").orEmpty()
            .filter { it.isDirectory && it.name !in VOLUME_SKIP }
            .map { it.path }
            .sorted()
            .take(maxVolumes)
        bases += volumes
        return bases.flatMap { b -> DIR_NAMES.map { "$b/$it" } }
    }

    private fun displayNameOf(pkg: String): String = when (pkg) {
        "com.armsx2" -> "ARMSX2"
        else -> pkg
    }

    companion object {
        const val ID = "ps2"

        /** `rootKey` 必须与 [locate] 产出一致，否则同一份存档会被绑成两个 ACTIVE 根。 */
        const val ROOT_KEY = "ARMSX2"

        const val DEFAULT_HOME = "/storage/emulated/0"

        /** 引擎认的两个槽位目录名，也是云端槽位路径（唯一形态白名单）。 */
        const val MEMCARDS_DIR = "memcards"
        const val SSTATES_DIR = "sstates"

        /** `gameId` 的尾段，与 `GameIds.ps2` 同源。 */
        const val SLOT_MEMCARD = "memcard"
        const val SLOT_SAVESTATE = "savestate"

        /**
         * 槽位名**自带"整卡 / 全部游戏"**，不是修饰。
         *
         * 恢复页/主页只有 `displayName` 这一个能由适配器自由填的文本位，而 PS2 的槽位粒度
         * 恰恰是用户最容易误解的地方——"恢复一版记忆卡"听起来像只影响一个游戏，
         * 实际是整张卡（含所有游戏的进度）一起换。把这层意思写进名字，是唯一不改引擎
         * 又能在**恢复那一刻**说清的办法。
         */
        const val LABEL_MEMCARD = "PS2 记忆卡（整卡）"
        const val LABEL_SAVESTATE = "PS2 即时存档（全部游戏）"

        private val PACKAGES = listOf("com.armsx2")

        /** 数据根下真正装存档的两个目录。其余（bios/cache/hostfs…）一律不采。 */
        private val SLOT_DIRS = setOf(MEMCARDS_DIR, SSTATES_DIR)

        /** 数据根的常见名字（向导里用户自己挑，这几个是默认会想到的）。 */
        private val DIR_NAMES = listOf("ARMSX2", "armsx2", "ARMSX2 Data")

        private val VOLUME_SKIP = setOf("emulated", "self")

        private const val CAVEAT =
            "记忆卡是整卡同步、即时存档是所有游戏放一起，两者都不按游戏分开。" +
                "前提：ARMSX2 的「应用数据文件夹」选在共享存储里（不能是内部的 Android/data）"

        /**
         * 云端槽位形态白名单（唯一判据源，[writeBack] 与 [restoreBlockerOfSlot] 共用）。
         * 返回目录名；不是这个形态返回 null。
         */
        internal fun slotDirOf(slotPath: String): String? {
            val p = slotPath.trim('/')
            return if (p in SLOT_DIRS) p else null
        }
    }
}
