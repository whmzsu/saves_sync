package dev.savesync.mobile.emulator

import dev.savesync.mobile.domain.GameIdentity
import dev.savesync.mobile.domain.GameIds
import dev.savesync.mobile.domain.ResourceRef
import dev.savesync.mobile.domain.RootBinding
import dev.savesync.mobile.domain.RootCapability
import dev.savesync.mobile.domain.RootSource
import dev.savesync.mobile.domain.SaveSlot
import dev.savesync.mobile.domain.SlotKind
import dev.savesync.mobile.fs.EntryKind
import dev.savesync.mobile.fs.FileOps
import dev.savesync.mobile.spi.EmulatorAdapter
import dev.savesync.mobile.spi.EmulatorInstance
import dev.savesync.mobile.spi.PackageInventory
import dev.savesync.mobile.spi.RootPath

/**
 * 3DS（Azahar / Citra / Lime3DS）适配器——**X 档第一个"存档在共享存储里、但形状是三层"的模拟器**。
 *
 * ## 形态（两轮真机落盘实测，见 `docs/决策-X档存储接入.md` §5.3 / §5.4）
 *
 * ```
 * <user folder>/                       ← Azahar 首启强制用户用 SAF 选的目录（不能是 Android/data）
 *   sdmc/Nintendo 3DS/
 *     <id0>/<id1>/                     ← 根绑到这一层
 *       title/
 *         00040000/<tid8>/             ← 一个游戏 = 一个槽位（整目录）
 *           data/00000001.metadata     ← 16 B，与下面的目录**成对**，缺一个就认不出存档
 *           data/00000001/<游戏自己定的文件…>
 *         0004000E/…  0004008C/…      ← 更新 / 追加内容，不同步
 * ```
 *
 * ## 三个必须解释清楚的选择
 *
 * **1. 根绑到 `<id0>/<id1>`，不是 user folder。** 引擎拼恢复目标是
 * `binding.path + "/" + slotPath`，写完还要在**那个路径**上逐文件核对。若根停在 user folder，
 * `id0/id1` 就得进 `slotPath`；这两层在真机上可能不同（本机四份样本恰好全 0），
 * 换设备后恢复会写进"对方的"身份目录，模拟器读本机的那个 —— 恢复报成功、进游戏还是旧档。
 * 根放到 id 层之后，`slotPath` 只剩 `title/00040000/<tid8>`，两台机器天然同形。
 *
 * **2. 槽位是 `title/00040000/<tid8>` 整个游戏目录，不是 `data/00000001`。**
 * `.metadata` 在 `00000001/` 的**外面**，按槽位切就得新增 `SlotKind`（要改 10 处 `when`）
 * 或给 `SaveSlot` 挂旁挂字段（漏改不报错——v1.77 的 `converged` 就是这样被 `merge()` 吃掉的）。
 * 整游戏目录方案里 `metadata` 与槽位目录天然同在一棵树里，上传/合并写回/写后核对全部复用现成能力。
 * 代价写清：一个游戏的所有存档是一个整体，改一个槽位也会整份上传，版本历史按**游戏**记
 * （与 PPSSPP 的 `SAVEDATA` 同构）。
 *
 * **3. 槽位里装什么由游戏决定，绝不能按文件名匹配。** 实测两轮：《新马2》是 3 个
 * `pm4_*.bin`，《卡比猎人Z》是 1 个 `savedata.dat`。同一份代码、两种游戏、文件名和数量完全不同。
 * 所以这里只认"`data/` 下有文件"，checksum 交给引擎的目录聚合（排序后逐文件拼接）。
 *
 * ## 只认共享存储
 *
 * Azahar 的用户文件夹可以是 `Android/data` 以外的任何位置，但 `Android/data/<包名>/` 我们
 * 读不到（连 `MANAGE_EXTERNAL_STORAGE` 也读不到，官方文档原文），所以 [candidatePaths]
 * 里**不会列**这类路径——列出来等于骗人。这条与 melonDS 同一策略：不支持、不猜、不绕过。
 */
class ThreeDsAdapter(
    private val fs: FileOps,
    private val inventory: PackageInventory,
    private val home: String = DEFAULT_HOME,
    /** `/storage` 一级卷的枚举上限（SD 卡放 user folder 是官方 wiki 明确支持的）。 */
    private val maxVolumes: Int = 8,
) : EmulatorAdapter {

    override val id: String = ID

    /** 同一份存档格式的四个壳：Azahar 是 Citra 的 fork，Lime3DS 是另一个 fork。 */
    override val packageNames: List<String> = PACKAGES

    // ------------------------------------------------------------------ 归一

    /**
     * 用户可选的目录 → 引擎要的根。**唯一的判据源**：[locate]、[candidatePaths]、
     * [normalizeRootPath] 全部经这一条，不许各写一份（否则界面说找过 A、实际扫的是 B）。
     *
     * 接受三种输入：user folder、`<user folder>/sdmc/Nintendo 3DS`、身份目录本身。
     * 认不出返回 `null` ——**不猜、不建**。
     */
    internal fun resolveRoot(path: String): String? {
        val p = fs.canonical(path).trimEnd('/')
        if (isIdentityDir(p)) return p.takeIf { hasTitle(it) }
        val nintendo = nintendoRootOf(p) ?: return null
        return autoPick(identityDirs(nintendo))
    }

    override fun normalizeRootPath(path: String): RootPath {
        val p = fs.canonical(path).trimEnd('/')
        resolveRoot(p)?.let { return RootPath.Resolved(it) }
        // 认不出时给可执行的下一步，而不是一句"目录不对"——这是用户唯一能自救的地方
        val nintendo = nintendoRootOf(p) ?: "$p/$SDMC_DIR/$NINTENDO_DIR".takeIf {
            fs.kind(it) == EntryKind.DIRECTORY
        }
        return RootPath.Refused(
            when {
                nintendo == null ->
                    "这个目录下没有 $SDMC_DIR/$NINTENDO_DIR。3DS 的存档在 user folder 里面，" +
                        "请填 Azahar 首启时选的那个用户文件夹（例如 ${hintOf(home)}）"
                identityDirs(nintendo).isEmpty() ->
                    "$nintendo 下还没有身份目录。先在 Azahar 里进游戏存一次档，再回来添加"
                else ->
                    "$nintendo 下的身份目录里都还没有 title/…。先在 Azahar 里进游戏存一次档，再回来添加"
            },
        )
    }

    // ------------------------------------------------------------------ 发现

    override suspend fun discover(): List<EmulatorInstance> {
        val installed = inventory.installed()
        // 装没装由包名决定：只剩一个 user folder 但模拟器已卸载，不该报"已接入"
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
        // 用户确认过的绑定优先（SD 卡、改过名的 user folder 都可能在这里）；
        // 否则每次启动都会退回默认路径，等于把用户的「改目录」悄悄撤掉
        val existing = instance.roots.filter { it.rootKey == ROOT_KEY }
        if (existing.isNotEmpty()) return existing
        return locateRoots()
    }

    /**
     * 一个都没找到时告诉用户"找过哪儿"（与 [resolveRoot] 同一份候选，不另编一套）。
     *
     * `Android/data/<包名>/files` **不在其中**：那里即使真有存档我们也读不到，
     * 列出来只会让用户以为我们没认真找。
     */
    override suspend fun candidatePaths(instance: EmulatorInstance): List<String> =
        userFolderHints().map { fs.canonical(it) }.distinct()

    // ------------------------------------------------------------------ 枚举槽位

    override suspend fun identify(binding: RootBinding): List<SaveSlot> {
        if (binding.rootKey != ROOT_KEY) return emptyList()
        // 只认可写根：只读根同步进去模拟器也读不到，扫了只会制造假象
        if (binding.capability != RootCapability.READ_WRITE) return emptyList()

        val root = binding.path.trimEnd('/')
        // 根必须是身份目录（`<id0>/<id1>`）。不是的话说明绑定被手工改过或来自更早的形态，
        // 这时候**宁可 0 个存档**，也不能把 `title/…` 拼到一个没人读的层级上
        if (!isIdentityDir(root)) return emptyList()

        val out = ArrayList<SaveSlot>()
        for (tid8 in gameDirs(root)) {
            // `data/` 空或没有 = 还没存过档。0 个存档是事实，不是错误
            if (!hasFiles("$root/$GAMES_SLOT_PREFIX/$tid8/data")) continue
            val dir = "$root/$GAMES_SLOT_PREFIX/$tid8"
            val (size, mtime) = AdapterIo.stats(fs, dir)
            out += SaveSlot(
                game = GameIdentity(
                    platform = GameIds.PLATFORM_3DS,
                    gameId = GameIds.threeDs(TITLE_GAMES + tid8),
                    // 存档里没有可读的游戏名（.metadata 只有 16 B 尺寸/标志位），
                    // Azahar 的游戏库在它自己的私有库里也读不到。v1 诚实显示标题 ID
                    displayName = tid8.uppercase(),
                    sourceEmulator = id,
                ),
                kind = SlotKind.DIRECTORY,
                relativePath = "$GAMES_SLOT_PREFIX/$tid8",
                checksum = "", // 与其余适配器一致：识别阶段不算 checksum
                sizeBytes = size,
                modifiedAt = mtime,
                localRef = ResourceRef.FsPath(dir),
            )
        }
        return out.sortedBy { it.game.gameId }
    }

    // ------------------------------------------------------------------ 写回

    override suspend fun writeBack(slot: SaveSlot, source: ResourceRef): Result<Unit> {
        if (slot.kind != SlotKind.DIRECTORY) {
            return Result.failure(IllegalStateException("3DS 槽位是整目录：${slot.relativePath}"))
        }
        // 形态白名单：云端记录的路径不可信（历史数据、手工改过的服务端）。
        // 写错一层就是往 sysdata / 0004000E 里写，坏的是系统数据
        val tid8 = titleIdOf(slot.relativePath)
            ?: return Result.failure(
                IllegalStateException(
                    "这一版的路径不是 3DS 游戏存档目录（应为 $GAMES_SLOT_PREFIX/<8 位 ID>），" +
                        "恢复后模拟器也读不到：${slot.relativePath}",
                ),
            )
        val target = (slot.localRef as? ResourceRef.FsPath)?.path?.trimEnd('/')
            ?: return Result.failure(IllegalArgumentException("3DS 槽位必须是文件系统路径"))
        val from = (source as? ResourceRef.FsPath)?.path
            ?: return Result.failure(IllegalArgumentException("写回源必须是文件系统路径"))

        // 目标必须是 `<身份目录>/title/00040000/<tid8>`：绑定的根若不是 id 层
        // （例如有人把 user folder 存成了根），拼出来的路径能通过后缀检查却没人读
        val root = target.removeSuffix("/$GAMES_SLOT_PREFIX/$tid8")
        if (root == target || !isIdentityDir(root)) {
            return Result.failure(
                IllegalStateException("写入目标不在 3DS 存档根下（根应是 …/sdmc/Nintendo 3DS/<id0>/<id1>）：$target"),
            )
        }
        if (fs.kind(from) != EntryKind.DIRECTORY) {
            return Result.failure(IllegalStateException("槽位是整目录，但写回源不是目录：$from"))
        }
        if (fs.kind(target) != EntryKind.DIRECTORY && !ensureDirs(target)) {
            return Result.failure(IllegalStateException("无法创建存档目录：$target"))
        }

        // 合并语义：按相对路径覆盖，**本地多出来的文件保留**——删文件等于替用户执行删除
        val failed = ArrayList<String>()
        for (f in AdapterIo.filesUnder(fs, from)) {
            val dest = "$target/${f.relativePath}"
            // `.metadata` 与 `00000001/` 是成对的，两者都在源目录里，按相对路径逐个落即可
            if (!ensureDirs(dest.substringBeforeLast('/', "")) || !AdapterIo.copyFile(fs, f.absolutePath, dest)) {
                failed += f.relativePath
            }
        }
        return if (failed.isEmpty()) Result.success(Unit)
        else Result.failure(IllegalStateException("有 ${failed.size} 个文件写入失败：${failed.take(3)}"))
    }

    /**
     * 恢复前的形态闸门（v1.78）：`slotPath` 不是 `title/00040000/<8 位 ID>` 就不许勾。
     *
     * 历史数据里可能躺着"带 id 层"（根选错时的形态）或 `data/` 层级的槽位——写得进去，
     * 但 Azahar 按 title id 读，属于"恢复成功、进游戏还是旧档"，必须在勾选前就说清楚。
     */
    override fun restoreBlockerOfSlot(slotPath: String): String? =
        if (titleIdOf(slotPath) != null) null
        else "这一版的路径不是 3DS 游戏存档目录（应为 $GAMES_SLOT_PREFIX/<8 位 ID>），恢复后模拟器也读不到"

    /**
     * 根级说明（独立通道，不许塞 `note`——那个字段会被探针 warning 顶掉）。
     *
     * 三种"有根但看着没东西"的局面必须分开说，否则用户只会以为自己的档丢了：
     * ① 真的还没存过档（去玩一次就行）②只发现更新/追加内容（这两类本来不同步）
     * ③ 这台机器上有多个身份目录（只同步了其中一个）。
     */
    override suspend fun rootNotice(binding: RootBinding): String? {
        val root = binding.path.trimEnd('/')
        if (!isIdentityDir(root)) return null

        val notices = ArrayList<String>()
        if (gameDirsWithSaves(root).isEmpty()) {
            val side = sideTitleDirs(root)
            notices += if (side.isNotEmpty()) {
                "只发现更新与追加内容（$TITLE_UPDATE / $TITLE_DLC），游戏本体存档不在；这两类不同步"
            } else {
                "这个目录里还没有游戏存档——在 Azahar 里进游戏存过一次档后才会出现"
            }
        }

        val nintendo = nintendoRootOf(root)
        if (nintendo != null) {
            val all = identityDirs(nintendo)
            // 只在"当前这个根是自动挑出来的"时说这句话：用户手动绑的那个本来就是他选的，
            // 再劝他"其余请单独添加"只会让人以为选错了
            if (all.size > 1 && autoPick(all) == root) {
                notices += "这台机器上有 ${all.size} 个 Nintendo 3DS 身份目录，只同步了存档最多的那个；" +
                    "其余请用「手动指定目录」单独添加"
            }
        }
        return notices.joinToString("；").ifEmpty { null }
    }

    // -------------------------------------------------------------------- 内部

    /** 一台机器上的身份目录：`Nintendo 3DS/<32 位 hex>/<32 位 hex>`（`Private/` 自然被排除）。 */
    private fun identityDirs(nintendoRoot: String): List<String> {
        val out = ArrayList<String>()
        for (id0 in fs.list(nintendoRoot).orEmpty()) {
            if (!id0.isDirectory || !IDENTITY_NAME.matches(id0.name)) continue
            for (id1 in fs.list(id0.path).orEmpty()) {
                if (id1.isDirectory && IDENTITY_NAME.matches(id1.name)) out += id1.path
            }
        }
        return out.sorted()
    }

    /**
     * 自动挑一个身份目录：`title/00040000` 下子目录最多的那个。
     *
     * 四份真机样本里都只有一个（全 0），但换机/双开空间可能有多个；此时按"存档最多"挑，
     * 并在 [rootNotice] 里明说"只同步了其中一个"，不假装全都同步了。
     */
    private fun autoPick(dirs: List<String>): String? =
        dirs.filter { hasTitle(it) }
            .sortedWith(compareByDescending<String> { gameDirs(it).size }.thenBy { it })
            .firstOrNull()

    /** `title/00040000/` 下有内容（`data/` 里有文件）的游戏目录名，小写。 */
    private fun gameDirsWithSaves(root: String): List<String> =
        gameDirs(root).filter { hasFiles("$root/$GAMES_SLOT_PREFIX/$it/data") }

    /** `title/00040000/` 下所有 8 位标题 ID 目录名，小写、已排序。 */
    private fun gameDirs(root: String): List<String> =
        fs.list("$root/$GAMES_SLOT_PREFIX").orEmpty()
            .filter { it.isDirectory && TITLE_ID8.matches(it.name) }
            .map { it.name.lowercase() }
            .sorted()

    /** 更新（`0004000E`）/ 追加内容（`0004008C`）——只用来解释"为什么一个存档都没有"。 */
    private fun sideTitleDirs(root: String): List<String> =
        listOf(TITLE_UPDATE, TITLE_DLC).filter { fs.kind("$root/title/$it") == EntryKind.DIRECTORY }

    private fun hasTitle(identityDir: String): Boolean =
        fs.kind("$identityDir/title") == EntryKind.DIRECTORY

    private fun hasFiles(dir: String): Boolean {
        if (fs.kind(dir) != EntryKind.DIRECTORY) return false
        return AdapterIo.filesUnder(fs, dir).isNotEmpty()
    }

    /** 根 = `<…>/sdmc/Nintendo 3DS/<id0>/<id1>`：三段都要认，少一段就会把别处目录当成根。 */
    private fun isIdentityDir(path: String): Boolean {
        val p = path.trimEnd('/')
        if (!IDENTITY_NAME.matches(p.substringAfterLast('/'))) return false
        val id0Dir = p.substringBeforeLast('/', "")
        if (!IDENTITY_NAME.matches(id0Dir.substringAfterLast('/'))) return false
        val nintendo = id0Dir.substringBeforeLast('/', "")
        if (nintendo.substringAfterLast('/') != NINTENDO_DIR) return false
        return nintendo.substringBeforeLast('/', "").substringAfterLast('/') == SDMC_DIR
    }

    /** 从任意层往上/往下找一次 `sdmc/Nintendo 3DS`；找不到返回 null。 */
    private fun nintendoRootOf(path: String): String? {
        val p = path.trimEnd('/')
        // 往下：user folder → <user>/sdmc/Nintendo 3DS
        val down = "$p/$SDMC_DIR/$NINTENDO_DIR"
        if (fs.kind(down) == EntryKind.DIRECTORY) return down
        // 往上：身份目录 / Nintendo 3DS / sdmc 都在下面
        var cur = p
        repeat(MAX_WALK_UP) {
            if (cur.endsWith("/$SDMC_DIR/$NINTENDO_DIR") && fs.kind(cur) == EntryKind.DIRECTORY) return cur
            val parent = cur.substringBeforeLast('/', "")
            if (parent.isEmpty() || parent == cur) return null
            cur = parent
        }
        return null
    }

    /** 逐级建目录：安卓 `mkdirs` 建全部层级，但假文件系统与部分设备只建最后一级。 */
    private fun ensureDirs(path: String): Boolean {
        val p = path.trimEnd('/')
        if (p.isEmpty() || fs.kind(p) == EntryKind.DIRECTORY) return true
        val parent = p.substringBeforeLast('/', "")
        if (parent.isNotEmpty() && !ensureDirs(parent)) return false
        return fs.mkdirs(p)
    }

    private fun locateRoots(): List<RootBinding> =
        userFolderHints()
            .mapNotNull { resolveRoot(it) }
            .distinct()
            .map { root ->
                RootBinding(
                    emulatorId = id,
                    rootKey = ROOT_KEY,
                    path = root,
                    displayPath = AdapterIo.displayPath(home, root),
                    // 启发式命中不升级为 DETECTED：目录结构对不等于 Azahar 现在往这写
                    source = RootSource.DEFAULT,
                    capability = RootCapability.UNKNOWN,
                    note = CAVEAT,
                )
            }

    /** 候选 user folder：主存储与各外置卷上的常见名字。顺序即展示顺序。 */
    private fun userFolderHints(): List<String> {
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

    private fun hintOf(base: String): String = "$base/${DIR_NAMES.first()}"

    private fun displayNameOf(pkg: String): String = when (pkg) {
        "org.azahar_emu.azahar" -> "Azahar"
        "io.github.lime3ds.android" -> "Lime3DS"
        "org.citra.emu" -> "Citra MMJ"
        else -> "Citra"
    }

    companion object {
        const val ID = "3ds"

        /** `rootKey` 必须与 [locate] 产出一致，否则同一份存档会被绑成两个 ACTIVE 根。 */
        const val ROOT_KEY = "sdmc"

        const val DEFAULT_HOME = "/storage/emulated/0"

        const val SDMC_DIR = "sdmc"
        const val NINTENDO_DIR = "Nintendo 3DS"

        /** 本体 / 更新 / 追加内容。只有第一个是游戏存档。 */
        const val TITLE_GAMES = "00040000"
        const val TITLE_UPDATE = "0004000E"
        const val TITLE_DLC = "0004008C"

        /** 槽位在本机与云端共用的相对路径前缀（`slotPath = <前缀>/<tid8>`）。 */
        const val GAMES_SLOT_PREFIX = "title/$TITLE_GAMES"

        /** 身份目录名：16 字节十六进制（真机上是 32 个 0）。 */
        private val IDENTITY_NAME = Regex("[0-9a-fA-F]{32}")

        /** `title/00040000/` 下的一级目录名：8 位十六进制标题 ID 低位。 */
        private val TITLE_ID8 = Regex("[0-9a-fA-F]{8}")

        /** 云端槽位形态白名单（唯一判据源，[writeBack] 与 [restoreBlockerOfSlot] 共用）。 */
        private val SLOT_PATH = Regex("^title/00040000/([0-9a-fA-F]{8})$")

        private val PACKAGES = listOf(
            "org.azahar_emu.azahar",
            "io.github.lime3ds.android",
            "org.citra.citra_emu",
            "org.citra.emu",
        )

        /** user folder 的常见名字（Azahar / Citra / Lime3DS 各自建过什么就认什么）。 */
        private val DIR_NAMES = listOf("Azahar", "citra-emu", "Citra", "Lime3DS", "lime3ds")

        private val VOLUME_SKIP = setOf("emulated", "self")

        private const val MAX_WALK_UP = 4

        private const val CAVEAT =
            "只同步游戏本体（00040000）的存档；nand（含 extdata / sysdata）、着色器、config 都不同步。" +
                "前提：Azahar 的用户文件夹在共享存储里（不能是 Android/data）"

        /** `title/00040000/<tid8>` → `<tid8>`（小写）；不是这个形态返回 null。 */
        internal fun titleIdOf(slotPath: String): String? =
            SLOT_PATH.matchEntire(slotPath.trim('/'))?.groupValues?.get(1)?.lowercase()
    }
}
