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
 * DuckStation（PS1）适配器。
 *
 * ## 形态（razr 2022 真机实测，2026-12-14）
 *
 * ```
 * /storage/emulated/0/duckstation/      ← 用户目录（Android 版固定，设置里没有可改项）
 *   memcards/
 *     Akumajou Dracula X - Gekka no Yasoukyoku (Japan)_1.mcd   ← 每游戏一张 128 KB 卡（默认）
 *     shared_card_1.mcd                                       ← 改成"所有游戏共享"时的名字
 *   savestates/
 *     SLPM-86023_1.sav        ← 即时存档（按序列号 + 槽位平铺）
 *     SLPM-86023_resume.sav   ← 退出时自动存的 resume 档（默认开关是开的）
 *   bios/ cache/ covers/ cheats/ screenshots/ textures/ …      ← 一律不采
 * ```
 *
 * ## 三个必须解释清楚的选择
 *
 * **1. 根 = 用户目录那一层，不是 `memcards` 或 `savestates`。** 理由与 PS2 相同：引擎拼恢复目标
 * 是 `binding.path + "/" + slotPath`，根下探到某一个存档子目录，另一类就得多绑一个根。
 *
 * **2. 槽位是单文件（FILE），不是整目录。** 与 PS2 的整卡共享不同，DuckStation 默认就是
 * **每游戏一张记忆卡**（`<游戏名>_<卡槽号>.mcd`），即时存档也是**每游戏每槽位一个文件**
 * （`<序列号>_<槽位号>.sav`）。按文件建槽位天然做到"按游戏独立回滚"，不需要把整目录绑成
 * 一个版本。代价是改成"所有游戏共享一张卡"时 `shared_card_<n>.mcd` 本身就是整卡共享——
 * 那是模拟器自己的设置，文件名如实显示为 `shared_card_1`，不假装能按游戏切。
 *
 * **3. 即时存档带版本段（`duck-<DuckStation 版本>`）。** `.sav` 是整机内存镜像，跨版本格式
 * 不保证可读；`.mcd` 是 PS1 记忆卡镜像（128 KB），与模拟器版本无关，不打标签。
 *
 * ## 路径不可指定，但仍可同步
 *
 * DuckStation Android 的设置页只有「游戏目录」能选，没有记忆卡/即时存档/用户目录设置
 * （razr 真机设置页与 APK 资源表核对）；用户目录固定为 `/storage/emulated/0/duckstation`。
 * 好在它就在共享存储里、不在 `Android/data` 下，我们有"所有文件访问"权限，直接按普通目录读写。
 * 所以 [candidatePaths] 只有这一个固定位置，不列任何编造的候选。
 */
class DuckStationAdapter(
    private val fs: FileOps,
    private val inventory: PackageInventory,
    private val home: String = DEFAULT_HOME,
) : EmulatorAdapter, SaveVariantResolver {

    override val id: String = ID

    override val packageNames: List<String> = PACKAGES

    // ------------------------------------------------------------------ 归一

    /**
     * 用户可选的目录 → 引擎要的根。**唯一判据源**：[locate]、[candidatePaths]、
     * [normalizeRootPath] 全部经这一条。
     *
     * 只做上跳：用户指到 `memcards/`、`savestates/` 或其中某个存档文件上都能救回来。
     * 返回 null 只有一种情况——路径不存在或不是目录。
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
        if (root == p) return RootPath.Unchanged
        return if (fs.kind(root) == EntryKind.DIRECTORY) RootPath.Resolved(root) else RootPath.Unchanged
    }

    /**
     * 往上跳到数据根：`…/memcards`、`…/savestates`、`…/memcards/xxx.mcd` 都能救回来。
     * 判据是末段/父段是不是那两个目录名（结构判据，不猜任意目录）。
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
        // 装没装由包名决定：只剩数据目录但模拟器已卸载，不该报"已接入"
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
        // 用户确认过的绑定优先（手动指定过目录时不能每次退回默认路径）
        val existing = instance.roots.filter { it.rootKey == ROOT_KEY }
        if (existing.isNotEmpty()) return existing
        return locateRoots()
    }

    /**
     * 一个都没找到时告诉用户"找过哪儿"。Android 版路径不可配置，只有一个固定位置；
     * 不列 `Android/data`——那不是 DuckStation 的落点，列出来只会让人以为我们没认真找。
     */
    override suspend fun candidatePaths(instance: EmulatorInstance): List<String> =
        rootHints().map { fs.canonical(it) }.distinct()

    // ------------------------------------------------------------------ 枚举槽位

    override suspend fun identify(binding: RootBinding): List<SaveSlot> {
        if (binding.rootKey != ROOT_KEY) return emptyList()
        // 只认可写根：只读根同步进去模拟器也读不到
        if (binding.capability != RootCapability.READ_WRITE) return emptyList()

        val root = binding.path.trimEnd('/')
        if (fs.kind(root) != EntryKind.DIRECTORY) return emptyList()

        val version = packageVersion()
        val out = ArrayList<SaveSlot>()
        // 记忆卡：每游戏一张 128 KB 卡（或 shared_card_<n>.mcd 共享卡）→ 一文件一槽位，不打版本
        out += fileSlots(root, MEMCARDS_DIR, BATTERY_EXT, SaveKind.BATTERY, version = null)
        // 即时存档：`<序列号>_<槽位>.sav` / `<序列号>_resume.sav` → 一文件一槽位，带版本段
        out += fileSlots(root, SAVESTATES_DIR, STATE_EXT, SaveKind.STATE, version = version)
        return out
    }

    private fun fileSlots(
        root: String,
        subDir: String,
        ext: String,
        kind: SaveKind,
        version: String?,
    ): List<SaveSlot> {
        val dir = "$root/$subDir"
        // list() 返回 null 是"读不到"不是"空目录"，适配器层只能交空表（由巡检 result 区分）
        val entries = fs.list(dir) ?: return emptyList()
        val variant = version?.let { SaveVariant.duckStation(it) }
        return entries
            .filter { !it.isDirectory && it.name.endsWith(ext, ignoreCase = true) && !it.name.startsWith(".") }
            .sortedBy { it.name }
            .map { e ->
                val key = gameKeyOf(e.name, ext)
                SaveSlot(
                    game = GameIdentity(
                        platform = GameIds.PLATFORM_PS1,
                        gameId = GameIds.ps1(key),
                        displayName = key,
                        sourceEmulator = id,
                    ),
                    kind = SlotKind.FILE,
                    relativePath = "$subDir/${e.name}",
                    checksum = "",
                    sizeBytes = e.size,
                    modifiedAt = e.lastModified,
                    localRef = ResourceRef.FsPath(e.path),
                    saveKind = kind,
                    variant = if (kind == SaveKind.STATE) variant else null,
                )
            }
    }

    /**
     * 文件名 → 游戏键（`gameId` 的后半段）：
     * - `Akumajou Dracula X - Gekka no Yasoukyoku (Japan)_1.mcd` → `Akumajou ... (Japan)`
     * - `shared_card_1.mcd` → `shared_card`
     * - `SLPM-86023_1.sav` / `SLPM-86023_resume.sav` → `SLPM-86023`
     *
     * 记忆卡用游戏标题、即时存档用序列号，两者在同一游戏上并不同名——所以**卡片与快照
     * 是两个独立条目的 gameId**，不强行拼接（换机同 ROM 时两边各自按同一规则复现）。
     */
    private fun gameKeyOf(fileName: String, ext: String): String {
        val base = fileName.dropLast(ext.length)
        val key = base.replace(SLOT_SUFFIX, "")
        return key.ifBlank { base }
    }

    // ------------------------------------------------------------------ 写回

    override suspend fun writeBack(slot: SaveSlot, source: ResourceRef): Result<Unit> {
        if (slot.kind != SlotKind.FILE) {
            return Result.failure(IllegalStateException("DuckStation 槽位是单文件：${slot.relativePath}"))
        }
        // 形态白名单：云端记录的路径可能被历史数据/手工改动污染，只认两个存档子目录下的
        // 对应扩展名文件——写进 bios/ 或写一个 .mcd 到 savestates/ 都是模拟器读不到的
        val dirName = dirOfSlot(slot.relativePath)
            ?: return Result.failure(
                IllegalStateException(
                    "这一版的路径不是 DuckStation 存档文件（只认 $MEMCARDS_DIR/*$BATTERY_EXT 与 " +
                        "$SAVESTATES_DIR/*$STATE_EXT），恢复后 DuckStation 也读不到：${slot.relativePath}",
                ),
            )
        val target = (slot.localRef as? ResourceRef.FsPath)?.path?.trimEnd('/')
            ?: return Result.failure(IllegalArgumentException("DuckStation 槽位必须是文件系统路径"))
        val from = (source as? ResourceRef.FsPath)?.path
            ?: return Result.failure(IllegalArgumentException("写回源必须是文件系统路径"))

        // 目标必须是 `<数据根>/<槽位目录>/<文件名>`：绑定若被手工改成 memcards 本身，
        // 拼出来的路径能通过后缀检查却与引擎的根不一致（写后核对会盯另一个路径）
        val suffix = "/${slot.relativePath.trim('/')}"
        val root = if (target.endsWith(suffix)) target.removeSuffix(suffix) else target
        if (root == target || root.isEmpty() || root.substringAfterLast('/') in SLOT_DIRS) {
            return Result.failure(
                IllegalStateException("写入目标不在 DuckStation 数据根下（根应是包含 $MEMCARDS_DIR 与 $SAVESTATES_DIR 的那一层）：$target"),
            )
        }
        if (fs.kind(from) != EntryKind.FILE) {
            return Result.failure(IllegalStateException("槽位是单文件，但写回源不是文件：$from"))
        }
        val parent = target.substringBeforeLast('/', "")
        if (fs.kind(parent) != EntryKind.DIRECTORY && !fs.mkdirsDeep(parent)) {
            return Result.failure(IllegalStateException("无法创建存档目录：$parent"))
        }
        return if (AdapterIo.copyFile(fs, from, target)) Result.success(Unit)
        else Result.failure(IllegalStateException("写入失败：$target"))
    }

    /**
     * 恢复前的形态闸门：`slotPath` 不是 `memcards/` 下的 `.mcd` 或 `savestates/` 下的 `.sav` 就不许勾。
     * 写得进去但 DuckStation 不从那儿读，属于"恢复成功、进游戏还是旧档"。
     */
    override fun restoreBlockerOfSlot(slotPath: String): String? =
        if (dirOfSlot(slotPath) != null) null
        else "这一版的路径不是 DuckStation 存档文件（只认 $MEMCARDS_DIR/*$BATTERY_EXT 与 $SAVESTATES_DIR/*$STATE_EXT），恢复后 DuckStation 也读不到"

    /**
     * 根级说明（独立通道，不许塞 `note`——那个字段会被探针 warning 顶掉）。
     * 三种"有根但看着没东西"的局面分开说，否则用户只会以为自己的档丢了。
     */
    override suspend fun rootNotice(binding: RootBinding): String? {
        val root = binding.path.trimEnd('/')
        if (fs.kind(root) != EntryKind.DIRECTORY) return null
        val hasCard = hasVisibleFiles("$root/$MEMCARDS_DIR")
        val hasState = hasVisibleFiles("$root/$SAVESTATES_DIR")
        return when {
            !hasCard && !hasState ->
                "这个目录里还没有 PS1 存档——在 DuckStation 里存过档后才会出现"
            !hasCard ->
                "没找到记忆卡（$MEMCARDS_DIR/）——先在 DuckStation 里存一次游戏内进度"
            !hasState ->
                "没找到即时存档（$SAVESTATES_DIR/）——在 DuckStation 里存过快照后才会出现"
            else -> null
        }
    }

    // ---------------------------------------------------------------- 版本段

    /**
     * 只有 `savestates/` 下的 `.sav` 打标签：快照是整机内存镜像，跨 DuckStation 版本格式不保证可读。
     * 记忆卡是 PS1 记忆卡镜像（128 KB），与模拟器版本无关。
     */
    override suspend fun variantFor(gameId: String, slotPath: String): String? =
        if (dirOfSlot(slotPath) == SAVESTATES_DIR) packageVersion()?.let(SaveVariant::duckStation) else null

    // ---------------------------------------------------------------- 槽位属性

    /** 单根：两个槽位目录都在同一个用户目录下，恢复目标只能是它。 */
    override fun rootKeyOfSlot(slotPath: String): String? =
        if (dirOfSlot(slotPath) != null) ROOT_KEY else null

    override fun saveKindOfSlot(slotPath: String): SaveKind =
        if (dirOfSlot(slotPath) == SAVESTATES_DIR) SaveKind.STATE else SaveKind.BATTERY

    // -------------------------------------------------------------------- 内部

    private suspend fun packageVersion(): String? {
        val installed = inventory.installed()
        return packageNames.firstNotNullOfOrNull { installed[it] }
    }

    private fun hasVisibleFiles(dir: String): Boolean {
        if (fs.kind(dir) != EntryKind.DIRECTORY) return false
        return fs.list(dir).orEmpty().any { !it.isDirectory && !it.name.startsWith(".") }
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
                    // 启发式命中不升级为 DETECTED：目录结构对不等于 DuckStation 现在往这写
                    source = RootSource.DEFAULT,
                    capability = RootCapability.UNKNOWN,
                    note = CAVEAT,
                )
            }

    /** Android 版的用户目录固定为 `/storage/emulated/0/duckstation`（路径不可配置）。 */
    private fun rootHints(): List<String> = listOf("$home/$DIR_NAME")

    private fun displayNameOf(pkg: String): String = when (pkg) {
        "com.github.stenzek.duckstation" -> "DuckStation"
        else -> pkg
    }

    companion object {
        const val ID = "duckstation"

        /** `rootKey` 必须与 [locate] 产出一致，否则同一份存档会被绑成两个 ACTIVE 根。 */
        const val ROOT_KEY = "duckstation"

        const val DEFAULT_HOME = "/storage/emulated/0"

        /** 用户目录名（Android 版写死小写 `duckstation`，不是 `DuckStation`）。 */
        const val DIR_NAME = "duckstation"

        /** 引擎认的两个槽位目录名。 */
        const val MEMCARDS_DIR = "memcards"
        const val SAVESTATES_DIR = "savestates"

        const val BATTERY_EXT = ".mcd"
        const val STATE_EXT = ".sav"

        val PACKAGES = listOf("com.github.stenzek.duckstation")

        /** 数据根下真正装存档的两个目录。其余（bios/cache/covers/…）一律不采。 */
        private val SLOT_DIRS = setOf(MEMCARDS_DIR, SAVESTATES_DIR)

        /**
         * 存档位后缀：`_1` … `_8`、`_resume`。去掉后才是游戏键——`SLPM-86023_1.sav` 与
         * `SLPM-86023_resume.sav` 归到同一个游戏；`shared_card_1.mcd` 归到 `shared_card`。
         */
        private val SLOT_SUFFIX = Regex("""_(?:\d+|resume)$""", RegexOption.IGNORE_CASE)

        private const val CAVEAT =
            "记忆卡是每游戏一张（或共享一张），即时存档按游戏与存档位分文件；" +
                "文件都在 /storage/emulated/0/duckstation 下，Android 版没有改路径的设置"

        /**
         * 云端槽位形态白名单（唯一判据源，[writeBack] 与 [restoreBlockerOfSlot] 共用）。
         * 返回槽位目录名（`memcards` / `savestates`）；不是这个形态返回 null。
         */
        internal fun dirOfSlot(slotPath: String): String? {
            val p = slotPath.trim('/')
            val segs = p.split('/')
            if (segs.size != 2) return null
            val dir = segs[0]
            val name = segs[1]
            if (name.isEmpty() || name.startsWith(".") || name.contains('\\')) return null
            return when (dir) {
                MEMCARDS_DIR -> if (name.endsWith(BATTERY_EXT, ignoreCase = true)) dir else null
                SAVESTATES_DIR -> if (name.endsWith(STATE_EXT, ignoreCase = true)) dir else null
                else -> null
            }
        }
    }
}
