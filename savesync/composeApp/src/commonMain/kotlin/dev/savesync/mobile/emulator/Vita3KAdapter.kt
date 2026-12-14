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
import dev.savesync.mobile.fs.mkdirsDeep
import dev.savesync.mobile.spi.EmulatorAdapter
import dev.savesync.mobile.spi.EmulatorInstance
import dev.savesync.mobile.spi.PackageInventory
import dev.savesync.mobile.spi.RootPath

/**
 * PS Vita（Vita3K）适配器——X 档第四个"落点外置"的模拟器（与 3DS 同构）。
 *
 * ## 形态（razr 2022 + Vita3K Android 官方 v12 真机实测，见 `docs/设计-Vita3K适配器.md`）
 *
 * ```
 * <数据目录>/                        ← Vita3K 首启向导「Change Emulator Path」经 SAF 选的（不能是 Android/data）
 *   ux0/
 *     user/00/
 *       savedata/
 *         GRZB00002/                 ← 一个游戏 = 一个槽位（整目录），槽位路径就是标题 ID
 *         PCSE00001/
 *       user.xml
 *     app/ data/ patch/ …            ← 一律不采（data 是自制软件用 stdio 写的自定义位置，不是规范存档位）
 *   os0/ vs0/ ur0/ …                 ← 不采
 * ```
 *
 * ## 三个必须解释清楚的选择
 *
 * **1. 根归一化到 `<数据目录>/ux0/user/00/savedata`。** 用户在向导里选的是数据目录
 * （VitaFS 根），引擎拼恢复目标是 `binding.path + "/" + slotPath`，所以根必须落到
 * savedata 这一层，槽位路径才只剩标题 ID——两台机器天然同形，不会把对方的 ux0 路径写死。
 *
 * **2. 槽位是 `saveData/<TITLE_ID>` 整目录（`SlotKind.DIRECTORY`）。** 目录里有什么文件
 * 由游戏决定（`data0001.bin`、`SlotParam_*.bin`、`sce_sys/…`），不能按文件名匹配；
 * checksum 交给引擎的目录聚合。形态与 3DS 完全一致，引擎零改动。
 *
 * **3. 只认用户 00**（2026-12-14 用户拍板）。`ux0/user/01` 等其他用户目录不扫；
 * 若机器上有多个用户，[rootNotice] 会明说"只同步了 00"。Vita3K 没有即时存档，全部是电池档。
 *
 * ## 只认共享存储
 *
 * Vita3K 默认把数据写在 `Android/data/org.vita3k.emulator/files/vita`，那个位置我们读不到
 * （连「所有文件访问」也读不到），所以 [candidatePaths] **不会列**这类路径——列出来等于骗人。
 * 用户必须在 Vita3K 首次向导里把数据目录改到共享存储，一次即可。
 */
class Vita3KAdapter(
    private val fs: FileOps,
    private val inventory: PackageInventory,
    private val home: String = DEFAULT_HOME,
    /** `/storage` 一级卷的枚举上限（数据目录可以放 SD 卡）。 */
    private val maxVolumes: Int = 8,
) : EmulatorAdapter {

    override val id: String = ID

    override val packageNames: List<String> = PACKAGES

    // ------------------------------------------------------------------ 归一

    /**
     * 用户可选的目录 → 引擎要的根。**唯一判据源**：[locate]、[candidatePaths]、
     * [normalizeRootPath] 全部经这一条。
     *
     * 从输入路径逐层上跳：数据目录（`…/Vita3K`）、`ux0`、`ux0/user`、`ux0/user/00`、
     * `savedata` 甚至某个游戏目录都能归到 `…/ux0/user/00/savedata`。
     * 认不出返回 `null` ——**不猜、不建**。
     */
    internal fun resolveRoot(path: String): String? {
        var cur = fs.canonical(path).trimEnd('/')
        repeat(MAX_WALK_UP + 1) {
            savedataRootAt(cur)?.let { return it }
            val parent = cur.substringBeforeLast('/', "")
            if (parent.isEmpty() || parent == cur) return null
            cur = parent
        }
        return null
    }

    override fun normalizeRootPath(path: String): RootPath {
        val p = fs.canonical(path).trimEnd('/')
        resolveRoot(p)?.let { return RootPath.Resolved(it) }
        // 认不出时给可执行的下一步，而不是一句"目录不对"——这是用户唯一能自救的地方
        val ux0 = findUx0(p)
        return RootPath.Refused(
            when {
                ux0 == null ->
                    "这个目录下没有 $UX0。Vita3K 的存档在数据目录里的 $REL_SAVEDATA，" +
                        "请填 Vita3K 首启「Change Emulator Path」选的那个目录（例如 ${hintOf(home)}）"
                else ->
                    "$ux0/$USER_DIR/$USER_SLOT/$SAVEDATA_DIR 还没有建立。先在 Vita3K 里创建用户并进游戏存一次档，再回来添加"
            },
        )
    }

    // ------------------------------------------------------------------ 发现

    override suspend fun discover(): List<EmulatorInstance> {
        val installed = inventory.installed()
        // 装没装由包名决定：只剩一个数据目录但模拟器已卸载，不该报"已接入"
        val pkg = packageNames.firstOrNull { installed.containsKey(it) } ?: return emptyList()
        val instance = EmulatorInstance(
            adapterId = id,
            packageName = pkg,
            displayName = DISPLAY_NAME,
            versionName = installed[pkg],
        )
        return listOf(instance.copy(roots = locateRoots()))
    }

    override suspend fun locate(instance: EmulatorInstance): List<RootBinding> {
        // 用户确认过的绑定优先（SD 卡、改了名的数据目录都可能在这里）；
        // 否则每次启动都会退回默认路径，等于把用户的「改目录」悄悄撤掉
        val existing = instance.roots.filter { it.rootKey == ROOT_KEY }
        if (existing.isNotEmpty()) return existing
        return locateRoots()
    }

    /**
     * 一个都没找到时告诉用户"找过哪儿"（与 [resolveRoot] 同一份候选，不另编一套）。
     *
     * `Android/data/<包名>/files/vita` **不在其中**：那里即使真有存档我们也读不到。
     */
    override suspend fun candidatePaths(instance: EmulatorInstance): List<String> =
        dataDirHints().map { fs.canonical(it) }.distinct()

    // ------------------------------------------------------------------ 枚举槽位

    override suspend fun identify(binding: RootBinding): List<SaveSlot> {
        if (binding.rootKey != ROOT_KEY) return emptyList()
        // 只认可写根：只读根同步进去模拟器也读不到，扫了只会制造假象
        if (binding.capability != RootCapability.READ_WRITE) return emptyList()

        val root = binding.path.trimEnd('/')
        // 根必须是 `…/ux0/user/00/savedata`。不是的话说明绑定被手工改过或来自更早的形态，
        // 宁可 0 个存档，也不能把标题 ID 拼到一个没人读的层级上
        if (!isSavedataRoot(root)) return emptyList()

        val out = ArrayList<SaveSlot>()
        for (dirName in gameDirsWithSaves(root)) {
            val tid = dirName.uppercase()
            val dir = "$root/$dirName"
            val (size, mtime) = AdapterIo.stats(fs, dir)
            out += SaveSlot(
                game = GameIdentity(
                    platform = GameIds.PLATFORM_VITA,
                    gameId = GameIds.vita(tid),
                    // 存档里没有可读的游戏名；v1 诚实显示标题 ID
                    displayName = tid,
                    sourceEmulator = id,
                ),
                kind = SlotKind.DIRECTORY,
                relativePath = tid,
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
            return Result.failure(IllegalStateException("Vita3K 槽位是整目录：${slot.relativePath}"))
        }
        // 形态白名单：云端记录的路径不可信（历史数据、手工改过的服务端）
        val tid = titleIdOf(slot.relativePath)
            ?: return Result.failure(
                IllegalStateException(
                    "这一版的路径不是 Vita3K 游戏存档目录（应为 9 位标题 ID），" +
                        "恢复后模拟器也读不到：${slot.relativePath}",
                ),
            )
        val target = (slot.localRef as? ResourceRef.FsPath)?.path?.trimEnd('/')
            ?: return Result.failure(IllegalArgumentException("Vita3K 槽位必须是文件系统路径"))
        val from = (source as? ResourceRef.FsPath)?.path
            ?: return Result.failure(IllegalArgumentException("写回源必须是文件系统路径"))

        // 目标必须是 `<…>/ux0/user/00/savedata/<标题 ID>`：绑定的根若不是 savedata 层
        // （例如有人把数据目录存成了根），拼出来的路径能通过后缀检查却没人读
        val root = target.substringBeforeLast('/', "")
        val leaf = target.substringAfterLast('/')
        if (!isSavedataRoot(root) || leaf.uppercase() != tid) {
            return Result.failure(
                IllegalStateException(
                    "写入目标不在 Vita3K 存档根下（根应是 …/$REL_SAVEDATA）：$target",
                ),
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
            if (!ensureDirs(dest.substringBeforeLast('/', "")) || !AdapterIo.copyFile(fs, f.absolutePath, dest)) {
                failed += f.relativePath
            }
        }
        return if (failed.isEmpty()) Result.success(Unit)
        else Result.failure(IllegalStateException("有 ${failed.size} 个文件写入失败：${failed.take(3)}"))
    }

    /**
     * 恢复前的形态闸门（与 3DS 同款）：`slotPath` 不是 9 位标题 ID 就不许勾。
     *
     * 历史数据里可能躺着"带 ux0 层级"（根选错时的形态）的槽位——写得进去，
     * 但 Vita3K 按标题 ID 读，属于"恢复成功、进游戏还是旧档"，必须在勾选前就说清楚。
     */
    override fun restoreBlockerOfSlot(slotPath: String): String? =
        if (titleIdOf(slotPath) != null) null
        else "这一版的路径不是 Vita3K 游戏存档目录（应为 9 位标题 ID），恢复后模拟器也读不到"

    /**
     * 根级说明（独立通道，不许塞 `note`——那个字段会被探针 warning 顶掉）。
     *
     * 两种需要单独说清的局面：① 还没存过档（去玩一次就行）；
     * ② 这台机器上有多个 Vita3K 用户目录，按用户拍板只同步 `00`。
     */
    override suspend fun rootNotice(binding: RootBinding): String? {
        val root = binding.path.trimEnd('/')
        if (!isSavedataRoot(root)) return null

        val notices = ArrayList<String>()
        if (gameDirsWithSaves(root).isEmpty()) {
            notices += "这个目录里还没有游戏存档——在 Vita3K 里进游戏存过一次档后才会出现"
        }
        val ux0 = root.removeSuffix("/$USER_DIR/$USER_SLOT/$SAVEDATA_DIR")
        val others = fs.list("$ux0/$USER_DIR").orEmpty()
            .filter { it.isDirectory && USER_NAME.matches(it.name) && it.name != USER_SLOT }
            .map { it.name }
            .sorted()
        if (others.isNotEmpty()) {
            notices += "这台机器上还有其它 Vita3K 用户目录（${others.joinToString(" / ")}），只同步 $USER_SLOT"
        }
        return notices.joinToString("；").ifEmpty { null }
    }

    // -------------------------------------------------------------------- 内部

    /** 某层路径本身是 savedata 根，或往下正好是 `ux0/user/00/savedata`。 */
    private fun savedataRootAt(path: String): String? {
        if (isSavedataRoot(path)) return path.takeIf { fs.kind(it) == EntryKind.DIRECTORY }
        val direct = "$path/$REL_SAVEDATA"
        return direct.takeIf { fs.kind(it) == EntryKind.DIRECTORY }
    }

    /** 从任意层往上/往下找一次 `ux0`；找不到返回 null。只用于把拒绝理由说具体。 */
    private fun findUx0(path: String): String? {
        var cur = path.trimEnd('/')
        repeat(MAX_WALK_UP + 1) {
            if (cur.substringAfterLast('/') == UX0 && fs.kind(cur) == EntryKind.DIRECTORY) return cur
            val down = "$cur/$UX0"
            if (fs.kind(down) == EntryKind.DIRECTORY) return down
            val parent = cur.substringBeforeLast('/', "")
            if (parent.isEmpty() || parent == cur) return null
            cur = parent
        }
        return null
    }

    /** `savedata/` 下 9 位标题 ID 目录里**有文件**的那些（空目录是没存过档，不算槽位），返回目录原名。 */
    private fun gameDirsWithSaves(root: String): List<String> =
        fs.list(root).orEmpty()
            .filter { it.isDirectory && TITLE_ID.matches(it.name) && hasFiles(it.path) }
            .map { it.name }
            .sortedBy { it.uppercase() }

    private fun hasFiles(dir: String): Boolean {
        if (fs.kind(dir) != EntryKind.DIRECTORY) return false
        return AdapterIo.filesUnder(fs, dir).isNotEmpty()
    }

    /** 根 = `…/ux0/user/00/savedata`。四段都要认，少一段就会把别处目录当成根。 */
    private fun isSavedataRoot(path: String): Boolean =
        path.trimEnd('/').endsWith("/$REL_SAVEDATA")

    private fun ensureDirs(path: String): Boolean = fs.mkdirsDeep(path)

    private fun locateRoots(): List<RootBinding> =
        dataDirHints()
            .mapNotNull { resolveRoot(it) }
            .distinct()
            .map { root ->
                RootBinding(
                    emulatorId = id,
                    rootKey = ROOT_KEY,
                    path = root,
                    displayPath = AdapterIo.displayPath(home, root),
                    // 启发式命中不升级为 DETECTED：目录结构对不等于 Vita3K 现在往这写
                    source = RootSource.DEFAULT,
                    capability = RootCapability.UNKNOWN,
                    note = CAVEAT,
                )
            }

    /** 候选数据目录：主存储与各外置卷上的常见名字。顺序即展示顺序。 */
    private fun dataDirHints(): List<String> {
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

    companion object {
        const val ID = "vita3k"

        /** `rootKey` 必须与 [locate] 产出一致，否则同一份存档会被绑成两个 ACTIVE 根。 */
        const val ROOT_KEY = "savedata"

        const val DEFAULT_HOME = "/storage/emulated/0"

        const val DISPLAY_NAME = "Vita3K"

        const val UX0 = "ux0"
        const val USER_DIR = "user"

        /** 只同步默认用户 00（2026-12-14 用户拍板）。 */
        const val USER_SLOT = "00"
        const val SAVEDATA_DIR = "savedata"

        /** 数据目录 → 根 的相对路径（`<数据目录>/ux0/user/00/savedata`）。 */
        const val REL_SAVEDATA = "$UX0/$USER_DIR/$USER_SLOT/$SAVEDATA_DIR"

        /** PS Vita 标题 ID：9 位字母数字（如 `PCSE00001`、自制 `GRZB00002`）。 */
        private val TITLE_ID = Regex("[A-Za-z0-9]{9}")

        /** 用户目录名：两位数字（`00` / `01`…）。 */
        private val USER_NAME = Regex("\\d{2}")

        /** 云端槽位形态白名单（唯一判据源，[writeBack] 与 [restoreBlockerOfSlot] 共用）。 */
        internal fun titleIdOf(slotPath: String): String? =
            slotPath.trim('/').takeIf { TITLE_ID.matches(it) }?.uppercase()

        private val PACKAGES = listOf("org.vita3k.emulator")

        /** 用户数据目录的常见名字（向导里自己新建的名字不在这里，只能靠「手动指定目录」）。 */
        private val DIR_NAMES = listOf("Vita3K", "vita3k")

        private val VOLUME_SKIP = setOf("emulated", "self")

        private const val MAX_WALK_UP = 6

        private const val CAVEAT =
            "只同步用户 $USER_SLOT 的游戏存档（$REL_SAVEDATA）；ux0/data 与系统数据都不同步。" +
                "前提：Vita3K 的数据目录在共享存储里（不能是 Android/data，首启向导里可改）"
    }
}
