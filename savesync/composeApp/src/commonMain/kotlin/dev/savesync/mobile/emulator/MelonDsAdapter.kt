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
import dev.savesync.mobile.fs.FsEntry
import dev.savesync.mobile.spi.EmulatorAdapter
import dev.savesync.mobile.spi.EmulatorInstance
import dev.savesync.mobile.spi.PackageInventory
import dev.savesync.mobile.spi.SaveVariantResolver

/**
 * melonDS（NDS）适配器——**第一个"根目录里躺着 ROM"的模拟器**。
 *
 * ## 形态与前三家的根本差异
 *
 * PPSSPP / RetroArch / DraStic 的根都是**纯存档目录**，目录里除了存档没有别的东西。
 * melonDS 不是：源码 `SharedPreferencesSettingsRepository.getSaveFileDirectory(rom)` 的三条分支是
 *
 * 1. 关掉 "Save next to ROM file" 且设了自定义存档目录 → 用那个目录；
 * 2. 否则 ROM 有父目录（`parentTreeUri`） → **ROM 所在目录**；
 * 3. 否则（不知道 ROM 在哪） → `Android/data/me.magnum.melonds/files/saves`。
 *
 * 而 `use_rom_dir`（"Save next to ROM file"）**默认 true**，ROM 又是从用户选的目录树里扫出来的
 * （`FileSystemRomsRepository` 用 `directory.uri` 当 `parentTreeUri`），所以默认配置下：
 *
 * ```
 * Roms/NDS/                     ← 根（同时也是 ROM 目录）
 *   Pokemon.nds                 ← ROM，不同步
 *   Pokemon.sav                 ← 电池存档（SRAM）
 *   Pokemon.ml0 ~ .ml8          ← 即时存档（9 个槽，.ml0 是 quicksave）
 *   Zelda.nds                   ← 同一个目录里还可能有别的游戏
 *   Zelda.sav
 * ```
 *
 * **所以这个适配器最危险的地方不是"读不到"，而是"读到不该动的文件"。** 写回时目标名
 * 不在 `.sav` / `.ml0`-`.ml8` 白名单里就直接失败——ROM 目录里写错一个名字，毁的是 ROM。
 *
 * ## "两份存档哪份是活的"：不是比较，是设置
 *
 * 调研阶段记的说法是"ROM 旁边那份优先，空文件也优先"。翻源码后要更正：melonDS
 * **不做运行时比较**，每次只按设置算出一个落点。所谓"空文件也优先"的真实含义是——
 * 用户以前把存档放在别处，后来打开了 "Save next to ROM file"，melonDS 会在 ROM 旁新建
 * 一个空 `.sav` 并从此只读它，旧档不会被读。
 *
 * 对同步的含义（v1.88 起覆盖两种配置）：
 * - **ROM 旁模式**（开关打开，默认）：只认"ROM 旁有 .sav 且同名 ROM 也在"的档；
 * - **独立存档目录模式**（开关关掉 + `sram_dir` 指向共享存储）：目录下没有任何 ROM，
 *   全部 `.sav`/`.mlN` 都认。这条路的存在前提是用户把存档落点设到我们能访问的目录；
 *   `Android/data/me.magnum.melonds/files/saves` 那种默认落点仍按策略拒绝。
 *
 * 两种模式靠"扫描到的 ROM 数"区分（有 ROM → 配对，无 ROM → 独立目录），**不读** melonDS
 * 的 SharedPreferences（`/data/data/me.magnum.melonds/`，免 root 读不到），也不维护模式状态。
 * 因此界面不声称"melonDS 的存档全在这"，只按当前目录形态说清同步了哪一份；用户改了
 * melonDS 设置后需要重新确认绑定。
 *
 * ## 识别规则：靠"同名配对"，不靠目录名
 *
 * 一个 `.sav` 只有在**同目录存在同名 ROM**（`.nds`/`.dsi`/`.ids`/`.zip`/`.7z`）时才算数。
 * 这条规则同时解决两件事：
 *
 * - 用户在同一个 `Roms/` 下混放各平台 ROM 时，GBA 的 `Game.gba` + `Game.sav` 因为
 *   `.gba` 不在白名单里而不会被误认成 NDS 存档；
 * - 只留下 `.sav` 却删了 ROM 的孤儿档不参与同步——melonDS 也不会去读它。
 *
 * 已知不完美：`.zip` 里的 GBA ROM 与 melonDS 的 zip ROM 从文件名上分不出来，这种情况下
 * 会把一个 GBA 存档当成 NDS 游戏（gameId 前缀不同，不会覆盖别的东西，只是列表里多一项）。
 * 这条写进了 `docs/模拟器支持清单.md` 的待核实项。
 *
 * ## 身份
 *
 * `gameId` 用独立的 `melonds:<ROM 名去扩展名>`，**不复用 DraStic 的 `nds:`**：
 * 两家存档格式不同（DraStic `.dsv` / melonDS `.sav`），共用键会让恢复页把 melonDS 的档
 * 交给 DraStic 适配器写回——v1.59 刚修过同一类"认错主人"的问题。代价是同一个游戏在两家
 * 模拟器下是两个条目，不能互相迁移，这符合事实（格式确实不通用）。
 */
class MelonDsAdapter(
    private val fs: FileOps,
    private val inventory: PackageInventory,
    private val home: String = DEFAULT_HOME,
) : EmulatorAdapter, SaveVariantResolver {

    override val id: String = ID

    override val packageNames: List<String> = listOf(PACKAGE)

    /**
     * 候选位置。melonDS 没有"存档目录"可探，能探的只有用户的 ROM 目录，
     * 而这个位置**没有约定**（用户在 melonDS 里用系统选择器自己挑）。
     *
     * 所以这里列的是安卓上最常见的 ROM 收纳位置，命中条件是"里面有 .sav 与同名 ROM"。
     * 一个都没命中是正常的：界面会请用户手动指定 ROM 目录（[candidatePaths] 会把这份清单
     * 原样报给用户看，让他知道我们找过哪儿）。
     */
    private val hintDirs: List<String> = listOf(
        "$home/Roms/NDS",
        "$home/ROMs/NDS",
        "$home/roms/NDS",
        "$home/Roms",
        "$home/ROMs",
        "$home/roms",
        "$home/melonDS/roms",
        "$home/Download/NDS",
    )

    // ------------------------------------------------------------------ 发现

    override suspend fun discover(): List<EmulatorInstance> {
        val installed = inventory.installed()
        // 装没装由包名决定：只留 ROM 目录但卸载了 melonDS 的情况不该报"已接入"
        val pkg = packageNames.firstOrNull { installed.containsKey(it) } ?: return emptyList()

        val instance = EmulatorInstance(
            adapterId = id,
            packageName = pkg,
            displayName = "melonDS",
            versionName = installed[pkg],
        )
        // 不像 PPSSPP 那样有 memstick_dir.txt 可回读：melonDS 的 ROM 目录是 SAF tree URI，
        // 存在 SharedPreferences 里，免 root 拿不到。直接按内容配对探测。
        return listOf(instance.copy(roots = locateRoots()))
    }

    override suspend fun locate(instance: EmulatorInstance): List<RootBinding> {
        // 用户确认过的绑定优先（可能是 SD 卡、或一个不在 hintDirs 里的自定义目录）
        val existing = instance.roots.filter { it.rootKey == ROOT_KEY }
        if (existing.isNotEmpty()) return existing
        return locateRoots()
    }

    /**
     * 一批候选去重：`/Roms` 与 `/Roms/NDS` 会同时命中（父目录递归包含了子目录），
     * 而父目录的配对存档**全部来自**那个子目录时，它只是同一份证据的放大版。
     *
     * 剔除这种"祖先重复项"，只把更精确的那条交给用户：两个都列出来，用户看到的是
     * 两个几乎一样的路径，还得自己猜哪个才对；而它们绑哪一个效果相同，纯属干扰。
     * 只有当父目录里还有别处的存档（更深候选包不住）时才保留它。
     */
    private fun locateRoots(): List<RootBinding> {
        val hits = hintDirs.mapNotNull { probe(it) }
        return hits
            .filter { a ->
                hits.none { b ->
                    b !== a &&
                        a.paired.isNotEmpty() &&
                        b.binding.path.startsWith(a.binding.path + "/") &&
                        b.paired.containsAll(a.paired)
                }
            }
            .map { it.binding }
    }

    override suspend fun candidatePaths(instance: EmulatorInstance): List<String> =
        hintDirs.map { fs.canonical(it) }.distinct()

    override suspend fun noRootsHint(instance: EmulatorInstance): String? =
        "melonDS 的 ROM 目录和存档目录都是你在它自己的设置里选的，没有固定位置：" +
            "开着「Save next to ROM file」（默认）就指定 ROM 所在目录；" +
            "关掉开关、并在设置里选了共享存储里的存档目录，就指定那个存档目录。"

    /**
     * 主页卡片上说明当前按哪种模式同步（v1.88；v1.89 补全对称口径）。
     * 判据与 [identify] 同源：扫一遍根，有 ROM 就是 ROM 旁模式、一个 ROM 都没有就是独立存档目录模式。
     *
     * 走 `rootNotice` 独立通道而不是 `note`：note 会被探针的 message/warning 顶掉
     * （`ScanService.caveat` 那次教训），而"请确认 Save next to ROM file 开关 / sram_dir"这句
     * 恰恰要在能力未知时也可见。两种模式都要有这句：
     * - 手动指定的根没有探针 note（自动探测命中时才带"按默认设置推断"那句），
     *   若 ROM 旁模式返回 null，卡片上就一个字都不说，与独立模式不对称；
     * - 空目录（无 ROM 也无存档）也按独立存档目录模式说明——用户刚手动绑一个空目录时，
     *   最需要知道它会被当成哪种目录。
     */
    override suspend fun rootNotice(binding: RootBinding): String? {
        if (binding.rootKey != ROOT_KEY) return null
        if (fs.kind(binding.path) != EntryKind.DIRECTORY) return null
        val found = scan(binding.path, IDENTIFY_DEPTH, IDENTIFY_BUDGET)
        if (found.romStems.isNotEmpty()) {
            return "按 melonDS 的 ROM 旁模式同步（这个目录下有 ROM，只认同名的 .sav / .ml0-.ml8）；" +
                "请确认 melonDS 的 \"Save next to ROM file\" 是打开的（关掉后不支持同步）；" +
                "改了设置后需重新确认目录"
        }
        return "按 melonDS 的独立存档目录同步（这个目录下没有 ROM，收全部 .sav / .ml0-.ml8）；" +
            "SaveSync 读不到 melonDS 的设置，请确认 \"Save next to ROM file\" 已关闭、" +
            "且存档目录（sram_dir）指向这里。改了设置后需重新确认目录"
    }

    /** `.ml0`-`.ml8` 是即时存档，其余（`.sav`）是电池存档。 */
    override fun saveKindOfSlot(slotPath: String): SaveKind {
        val name = slotPath.substringAfterLast('/')
        return if (STATE_NAME.matches(name)) SaveKind.STATE else SaveKind.BATTERY
    }

    // ------------------------------------------------------------------ 枚举槽位

    override suspend fun identify(binding: RootBinding): List<SaveSlot> {
        if (binding.rootKey != ROOT_KEY) return emptyList()
        // 只认可写根：只读根同步进去 melonDS 也读不到
        if (binding.capability != RootCapability.READ_WRITE) return emptyList()

        val found = scan(binding.path, IDENTIFY_DEPTH, IDENTIFY_BUDGET)
        // 两种模式共用这一次 scan 的 romStems（唯一判据源，v1.88）：
        // - 子树里有任何 ROM → ROM 旁模式，只认同名配对的 .sav/.mlN；
        // - 子树里一个 ROM 都没有 → 独立存档目录模式（关掉 Save next to ROM file + sram_dir
        //   指向共享存储），目录下全部 .sav/.mlN 都算，不再要求同名 ROM。
        // 不再看 source：能进 identify 且不合法配对、又无 ROM 的根，只可能是用户手选的
        // 独立存档目录——自动探测的 probe() 只认同名 ROM + .sav，不会把纯存档目录列为候选。
        val standalone = found.romStems.isEmpty()
        val stems = found.romStems
        val version = packageVersion()
        val out = ArrayList<SaveSlot>()

        for (f in found.saves) {
            val stem = stemOf(f.entry.name)
            if (!standalone && stem !in stems) continue
            out += slotOf(binding, f, stem, SaveKind.BATTERY, variant = null)
        }
        val stateVariant = SaveVariant.melonds(version ?: "unknown")
        for (f in found.states) {
            val stem = stemOf(f.entry.name)
            if (!standalone && stem !in stems) continue
            out += slotOf(binding, f, stem, SaveKind.STATE, variant = stateVariant)
        }
        return out.sortedWith(compareBy({ it.game.gameId }, { it.relativePath }))
    }

    private fun slotOf(
        root: RootBinding,
        file: Found,
        stem: String,
        kind: SaveKind,
        variant: String?,
    ): SaveSlot = SaveSlot(
        game = GameIdentity(
            platform = GameIds.PLATFORM_MELONDS,
            gameId = GameIds.melonds(stem),
            // NDS 存档是裸 SRAM，没有内嵌标题；melonDS 用 ROM 文件名当游戏名
            displayName = stem,
            sourceEmulator = id,
        ),
        kind = SlotKind.FILE,
        relativePath = file.relativePath,
        checksum = "",
        sizeBytes = file.entry.size,
        modifiedAt = file.entry.lastModified,
        localRef = ResourceRef.FsPath(file.entry.path),
        saveKind = kind,
        variant = variant,
    )

    private suspend fun packageVersion(): String? {
        val installed = inventory.installed()
        return packageNames.firstNotNullOfOrNull { installed[it] }
    }

    // ------------------------------------------------------------------ 写回

    override suspend fun writeBack(slot: SaveSlot, source: ResourceRef): Result<Unit> {
        if (slot.kind != SlotKind.FILE) {
            return Result.failure(IllegalStateException("melonDS 槽位只支持单文件：${slot.relativePath}"))
        }
        val target = (slot.localRef as? ResourceRef.FsPath)?.path
            ?: return Result.failure(IllegalArgumentException("melonDS 槽位必须是文件系统路径"))
        val from = (source as? ResourceRef.FsPath)?.path
            ?: return Result.failure(IllegalArgumentException("写回源必须是文件系统路径"))

        // 最后一道闸：根目录里全是 ROM，写错一个名字毁的不是存档而是游戏本体。
        // 云端来的 relativePath 不可信（历史数据、手工改过的服务端），所以按目标名再验一次。
        val name = target.substringAfterLast('/')
        if (!isSaveName(name)) {
            return Result.failure(
                IllegalStateException("melonDS 只允许写 .sav 与 .ml0-.ml8，拒绝写入 $name（目录里有 ROM，宁可不写）"),
            )
        }
        if (fs.kind(from) != EntryKind.FILE) {
            return Result.failure(IllegalStateException("槽位是单文件，但写回源不是文件：$from"))
        }
        return if (AdapterIo.copyFile(fs, from, target)) Result.success(Unit)
        else Result.failure(IllegalStateException("写入失败：$target"))
    }

    /**
     * 恢复前的闸门（v1.62；v1.88 增独立存档目录分支）：按目标存档所在目录的形态放行或拦下。
     *
     * 为什么单独做这一步：上传侧 `identify()` 认档要么靠同名 ROM、要么靠"整个目录无 ROM
     * 的独立存档目录"，恢复侧必须同样验证目标目录确实符合其中一种，否则"写进去却没人读"。
     * 写回白名单只管扩展名，不管目录形态，用户看到"已恢复"却进游戏没档就是这么来的。
     *
     * 三分支（判据是目标父目录里的 ROM 文件，与 [identify] 的 romStems 同源）：
     * 1. 有同名 ROM → ROM 旁模式，放行；
     * 2. 目录下**任何** ROM 都没有 → 独立存档目录（关掉开关 + sram_dir），放行；
     * 3. 有 ROM 但没有同名 → 孤儿档/层级错位，拦下。
     *
     * 这里没有 binding.source 可用（SPI 签名冻结，只有 targetPath），所以**不能**靠
     * source 区分两种模式——只能用"目录里有没有 ROM"这个纯目录事实。这也正好自洽：
     * 独立存档目录的特点就是整个目录没有 ROM，用户手选它、我们据此放行；ROM 目录里
     * 缺同名 ROM 的档才是要拦的（第 3 分支）。
     *
     * 口径比识别侧严一档：只看目标存档**自己的父目录**探 5 个扩展名（`A/` 的 ROM 救不了
     * `C/` 的档）。个人多设备的目录树应当一致，严一档正好拦下层级错位。
     *
     * 只探存在，不读内容——0 字节 `.sav` 是 melonDS 加载 ROM 时就创建的合法空 SRAM。
     */
    override fun restoreBlocker(targetPath: String): String? {
        val dir = targetPath.substringBeforeLast('/')
        val stem = targetPath.substringAfterLast('/').substringBeforeLast('.')
        if (stem.isEmpty()) return null
        val hasSameNameRom = ROM_EXTENSIONS.any { ext -> fs.kind("$dir/$stem$ext") == EntryKind.FILE }
        if (hasSameNameRom) return null
        // 独立存档目录：这个目录下连一个 ROM 都没有 → 是关掉开关后由 sram_dir 指向的纯存档目录
        val hasAnyRom = ROM_EXTENSIONS.any { ext ->
            fs.list(dir).orEmpty().any { e -> !e.isDirectory && e.name.endsWith(ext, ignoreCase = true) }
        }
        if (!hasAnyRom) return null
        return "本机 $dir 下有 ROM，但没有《$stem》的同名 ROM，恢复后 melonDS 也读不到；" +
            "请确认 ROM 已拷到这台设备、且目录层级与上传时一致"
    }

    // -------------------------------------------------------------------- 探测

    /**
     * 目录像不像 melonDS 的 ROM 目录：**至少一对 `.sav` 与同名 ROM**。
     *
     * 只列强命中，不列"只有 ROM 没有存档"的目录。后者在真机上就是每一个 ROM 收藏目录，
     * 把他们全列出来会让用户面对一堆"绑了也没用"的候选；而一个还没玩过任何游戏的用户，
     * 本来也没有存档可同步。绑定说明里写清了判据，用户看得见依据。
     */
    private fun probe(dir: String): ProbeHit? {
        val path = fs.canonical(dir)
        if (fs.kind(path) != EntryKind.DIRECTORY) return null

        val found = scan(path, PROBE_DEPTH, PROBE_BUDGET)
        val pairedFiles = found.saves.filter { stemOf(it.entry.name) in found.romStems }
        val paired = pairedFiles.map { it.entry.path }.toSet()
        if (paired.isEmpty()) return null

        // 有 .mlN 就是铁证（这个扩展名只有 melonDS 用），没有的话只是"很像"
        val strong = found.states.isNotEmpty()
        // 尾句不是客套：关掉"Save next to ROM file"后档会写到别处（或死档），本适配器只支持默认配置。
        // 支持范围写在 docs/模拟器支持清单.md §4.3 / §8.2c，这里给用户一句可执行的确认动作。
        val constraint = "；请确认 melonDS 的 \"Save next to ROM file\" 是打开的（关掉后不支持同步）"
        val note = if (strong) {
            "在 ${paired.size} 个 .sav 旁找到同名 ROM，并发现 .ml 即时存档；按 melonDS 默认设置（存档放 ROM 旁边）推断" + constraint
        } else {
            "在 ${paired.size} 个 .sav 旁找到同名 ROM；按 melonDS 默认设置（存档放 ROM 旁边）推断" + constraint
        }
        return ProbeHit(
            binding = RootBinding(
                emulatorId = id,
                rootKey = ROOT_KEY,
                path = path,
                displayPath = AdapterIo.displayPath(home, path),
                // 启发式命中不升级为 DETECTED：目录里有配对文件不等于 melonDS 现在往这写
                source = RootSource.DEFAULT,
                capability = RootCapability.UNKNOWN,
                note = note,
            ),
            paired = paired,
        )
    }

    /**
     * 一遍走盘，同时收集 ROM 名、`.sav`、`.mlN`。
     *
     * 深度与条目数都有上限：用户可能把整个 `/sdcard/Roms` 当根（几千个文件），
     * 无上限的递归会让扫描页卡住。超限时返回已收集的部分——**不做"没扫完就说没有"**，
     * 上层看到的是"这些是扫到的"，不是"只有这些"。
     */
    private fun scan(root: String, maxDepth: Int, budget: Int): ScanResult {
        val result = ScanResult()
        var visited = 0
        val stack = ArrayDeque<Node>()
        stack.addLast(Node(root, "", 0))
        while (stack.isNotEmpty() && visited < budget) {
            val node = stack.removeLast()
            val entries = fs.list(node.path) ?: continue
            for (e in entries) {
                visited++
                if (visited > budget) break
                val rel = if (node.relative.isEmpty()) e.name else "${node.relative}/${e.name}"
                if (e.isDirectory) {
                    // 隐藏目录与 Android/ 整棵跳过：系统目录，不会有 ROM
                    if (e.name.startsWith(".") || e.name == "Android") continue
                    if (node.depth + 1 <= maxDepth) stack.addLast(Node(e.path, rel, node.depth + 1))
                    continue
                }
                val lower = e.name.lowercase()
                when {
                    lower.endsWith(".sav") -> result.saves += Found(e, rel)
                    STATE_NAME.matches(e.name) -> result.states += Found(e, rel)
                    ROM_EXTENSIONS.any { lower.endsWith(it) } -> result.romStems += stemOf(e.name)
                }
            }
        }
        return result
    }

    private class Node(val path: String, val relative: String, val depth: Int)

    /** 一次探测的结果：绑定本身 + 参与判定的 .sav 绝对路径（去重时判断"证据是否全来自子目录"）。 */
    private class ProbeHit(val binding: RootBinding, val paired: Set<String>)

    private class Found(val entry: FsEntry, val relativePath: String)

    private class ScanResult {
        val romStems = HashSet<String>()
        val saves = ArrayList<Found>()
        val states = ArrayList<Found>()
    }

    /**
     * 恢复侧的版本段判据，与 [identify] 的 `stateVariant` 同源：
     * 只有 `.ml0`-`.ml8` 打标签，`.sav` 是裸 SRAM。
     */
    override suspend fun variantFor(gameId: String, slotPath: String): String? =
        if (saveKindOfSlot(slotPath) == SaveKind.STATE) {
            SaveVariant.melonds(packageVersion() ?: "unknown")
        } else {
            null
        }

    companion object {
        const val ID = "melonds"
        const val ROOT_KEY = "nds-roms"
        const val DEFAULT_HOME = "/storage/emulated/0"

        /** Play Store 与 GitHub 发行版共用这个包名（melonDS 安卓移植版）。 */
        const val PACKAGE = "me.magnum.melonds"

        /** ROM 扩展名白名单；`zip`/`7z` 是 melonDS 支持的压缩 ROM（存档名同样按去扩展名取）。 */
        private val ROM_EXTENSIONS = listOf(".nds", ".dsi", ".ids", ".zip", ".7z")

        /** 即时存档：`<ROM 名>.ml0` 到 `.ml8`（9 个槽，`.ml0` 是 quicksave）。 */
        private val STATE_NAME = Regex(""".+\.ml[0-8]""", RegexOption.IGNORE_CASE)

        /** 探测只看浅层：ROM 目录通常一到三层（`Roms/NDS/Pokemon/x.nds`）。 */
        private const val PROBE_DEPTH = 3
        private const val PROBE_BUDGET = 4000

        /** 列槽位要比探测更深一些，但仍有上限：一台掌机上万文件的目录不是没有。 */
        private const val IDENTIFY_DEPTH = 6
        private const val IDENTIFY_BUDGET = 20000

        /** `Game.nds` 与 `Game.sav` 的公共部分。melonDS 用 ROM 名换扩展名当存档名。 */
        private fun stemOf(name: String): String =
            if ('.' in name) name.substringBeforeLast('.') else name

        /** 写回白名单：只允许 `.sav` 与 `.ml0`-`.ml8`。 */
        private fun isSaveName(name: String): Boolean =
            name.endsWith(".sav", ignoreCase = true) || STATE_NAME.matches(name)
    }
}
