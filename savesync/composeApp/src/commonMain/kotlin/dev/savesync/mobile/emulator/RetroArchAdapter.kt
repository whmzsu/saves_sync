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
 * RetroArch 适配器（架构 §4.3 的定制点：`locate` 要认两种布局）。
 *
 * 关键事实（v1.11 修正）：`retroarch.cfg` 里 `sort_savefiles_enable = true` 时，
 * 真实布局是 **`saves/<core>/<ROM名>.srm`**，不是 `saves/<ROM名>.srm`。
 * 把 `core` 当成游戏名，RetroArch 下所有游戏的存档身份会整体错位。
 *
 * **只支持 core 分层布局（v1.71，划边界）**：
 * ```
 * saves/snes9x/Super Mario World.srm    ← 支持
 * saves/Super Mario World.srm           ← 不支持：不采集，只在根上说明
 * ```
 * 为什么不再两种都认：扁平路径里**没有核心名**，`gameId` 只能退化成
 * `retroarch:_flat/<rom>`，于是同一个游戏在"开排序/没开排序"两台机器上是两个身份；
 * 更要命的是恢复侧——B 机按上传方的扁平路径写到 `states/` 根下，而排过序的 RetroArch
 * 只读 `states/<core>/`，"恢复完成、进游戏还是旧档"（真机实测）。决定核心的那条信息
 * 在扁平布局里根本不存在，无从补，所以只能划成不支持，让用户把 RA 配置对齐默认值。
 * 目前 RA 的默认就是分层（`DEFAULT_SORT_SAVEFILES_ENABLE` / `_SAVESTATES_ENABLE` 均为 true），
 * 但**新默认不改写旧配置**，所以老机器、掌机固件、手动关过的那批仍是扁平。
 *
 * **两个根（v1.46）**：`saves/` 与 `states/` 是兄弟目录，各绑一条。
 * 只绑 `saves/` 的那一版在真机上漏掉了整批即时存档（斑鸠 4.4 MB、超级马里奥 4 68 KB
 * 都在 `states/` 里，既扫不到也传不上），因为 RA 默认把 `savestate_directory`
 * 指向 `states/`，而不是 `saves/`。代价：有 `states/` 的机器扫描页会给出**两个候选**，
 * 不再走"单根自动确认"那条捷径——两个目录都得让用户看一眼。
 */
class RetroArchAdapter(
    private val fs: FileOps,
    private val inventory: PackageInventory,
    private val home: String = DEFAULT_HOME,
) : EmulatorAdapter, SaveVariantResolver {

    override val id: String = ID

    override val packageNames: List<String> = listOf(
        "com.retroarch",
        "com.retroarch.aarch64",
        "com.retroarch.ra32",
        "com.retroarch.aarch64.googleplay",
    )

    private val savesSpec = RootSpec(
        key = ROOT_KEY,
        label = "RetroArch 存档目录",
        defaultTemplate = "$home/RetroArch/saves",
        // 全新安装的 saves/ 可能就是空的（还没有任何存档），所以没有必验骨架；
        // evidence = 0 时绑定会带"请确认"提示，不静默采用（见 skeletonBinding）
        structure = DirStructure(),
        hintDirs = listOf("$home/RetroArch/saves"),
    )

    /**
     * 即时存档目录（v1.46）。
     *
     * RA 的 `savestate_directory` 默认就是 `states/`，与 `saves/` 平级；
     * 不绑它，`.state` / `.state.auto` 根本进不了扫描，即时存档就永远同步不到。
     */
    private val statesSpec = RootSpec(
        key = ROOT_KEY_STATES,
        label = "RetroArch 即时存档目录",
        defaultTemplate = "$home/RetroArch/states",
        structure = DirStructure(),
        hintDirs = listOf("$home/RetroArch/states"),
    )

    /** 两个根 + 各自在 `retroarch.cfg` 里的键。顺序即扫描页顺序：存档在前，即时存档在后。 */
    private val plans = listOf(
        RootPlan(savesSpec, CFG_KEY),
        RootPlan(statesSpec, CFG_KEY_STATES),
    )

    private data class RootPlan(val spec: RootSpec, val cfgKey: String)

    override suspend fun discover(): List<EmulatorInstance> {
        val installed = inventory.installed()
        val pkg = packageNames.firstOrNull { installed.containsKey(it) } ?: return emptyList()
        val instance = EmulatorInstance(
            adapterId = id,
            packageName = pkg,
            displayName = "RetroArch",
            versionName = installed[pkg],
        )
        return listOf(instance.copy(roots = locate(instance)))
    }

    override suspend fun locate(instance: EmulatorInstance): List<RootBinding> {
        val existing = instance.roots.filter { p -> plans.any { it.spec.key == p.rootKey } }
        if (existing.isNotEmpty()) return existing

        // `retroarch.cfg` 只读一次，两个根各取自己那个键（L2：在 {androidData} 下，免 root 读不到）
        val cfgText = instance.packageName?.let { fs.readText(cfgPath(it), MAX_CFG_BYTES) }
        // L3：每个根各自找候选——saves 找不到不代表 states 不在（反过来也一样）。
        // 每个根只认一个 hint：RA 的目录没有骨架可验，多给几个 hint 只会制造假命中
        return plans.mapNotNull { plan ->
            val fromCfg = cfgText?.let { keyValue(it, plan.cfgKey) }?.let { bindingFromCfg(plan, it) }
            fromCfg ?: plan.spec.hintDirs.firstNotNullOfOrNull { skeletonBinding(plan.spec, it) }
        }
    }

    /**
     * 一个根都没找到时告诉用户"我找过哪儿"（v1.52）。
     *
     * 与 [locate] 同源：每个根先报配置里写的路径（`savefile_directory` / `savestate_directory`），
     * 再报 hint 目录。判据与 [bindingFromCfg] 保持一致——`default` / `:` / 相对路径都不算"位置"，
     * 那是 RA 自己在用它内置默认值，写出来只会误导。
     *
     * 只读不建：这些目录该由 RA 第一次存档时自己建出来。
     */
    override suspend fun candidatePaths(instance: EmulatorInstance): List<String> {
        val cfgText = instance.packageName?.let { fs.readText(cfgPath(it), MAX_CFG_BYTES) }
        return plans.flatMap { plan ->
            val fromCfg = cfgText?.let { keyValue(it, plan.cfgKey) }
                ?.takeIf { it.startsWith("/") }
                ?.let { fs.canonical(it) }
            listOfNotNull(fromCfg) + plan.spec.hintDirs.map { fs.canonical(it) }
        }.distinct()
    }

    override suspend fun detectedRoot(instance: EmulatorInstance, rootKey: String): RootBinding? {
        val plan = plans.firstOrNull { it.spec.key == rootKey } ?: return null
        val pkg = instance.packageName ?: return null
        val text = fs.readText(cfgPath(pkg), MAX_CFG_BYTES) ?: return null
        val raw = keyValue(text, plan.cfgKey) ?: return null
        return bindingFromCfg(plan, raw)
    }

    override suspend fun identify(binding: RootBinding): List<SaveSlot> = scan(binding)?.slots.orEmpty()

    override suspend fun rootNotice(binding: RootBinding): String? {
        val scan = scan(binding) ?: return null
        val parts = mutableListOf<String>()
        if (scan.flatFiles > 0) parts += "根下 ${scan.flatFiles} 个存档平铺"
        if (scan.nestedFiles > 0) parts += "${scan.nestedFiles} 个文件压在两层子目录里"
        if (parts.isEmpty()) return null
        return parts.joinToString("、") +
            "，未采集——要开「按核心名称分文件夹排序」（存档与即时存档都开），旧档需手动挪进核心目录"
    }

    /**
     * 这个云端槽位还支持吗（v1.71）。
     *
     * 判据就是"路径里有没有核心层"，与 [identify] 同口径：`<core>/<文件>` 才认。
     * 扁平槽位（`EBOOT.state1` 这种）是在"没开排序"的机器上传的，`gameId` 里 core 段是
     * `_flat` 占位符，**核心名从来没有被记录过**——不知道往哪个核心目录放，就没法恢复。
     * 猜一个 `snes9x/` 出来只会重演"恢复成功、进游戏还是旧档"。
     */
    override fun restoreBlockerOfSlot(slotPath: String): String? =
        if (slotPath.contains('/')) {
            null
        } else {
            "这一版是在 RetroArch 没开「按核心名称排序」时传的，没记录核心，放不进核心子目录；" +
                "把 RetroArch 的排序设置改成默认后再重新同步一次"
        }

    /**
     * 扫一个根（v1.71 起**只认 core 分层**）。
     *
     * 为什么收紧：扁平布局下核心名不在路径里，`gameId` 退化成 `retroarch:_flat/<rom>`，
     * 于是同一个游戏在"开排序/没开排序"两台机器上是两个身份——B 机恢复 A 机的档时
     * 只能按上传方的布局写到 `states/` 根下，而排过序的 RetroArch 只读 `states/<core>/`，
     * 结果是"恢复完成、进游戏还是旧档"。真正的判据（哪个核心）在扁平布局里根本不存在，
     * 只能划成不支持，把选择权交给用户的配置。
     *
     * 边界（只有第一条是支持的）：
     * - `states/snes9x/x.state` —— 采集
     * - `states/x.state`        —— 平铺：计数，不采集（`sort_savestates_enable = false`）
     * - `states/snes9x/GBA/x.state` —— 两层：计数，不采集（`sort_savestates_by_content_enable = true`）
     */
    private suspend fun scan(binding: RootBinding): RootScan? {
        // states 根只认即时存档：万一里面混进 `.srm`，它会和 saves 根下同名的电池存档
        // 抢同一个 (gameId, slotPath)——两条绑定各说各的"已同步"，云端却只有一份
        val statesOnly = when (binding.rootKey) {
            ROOT_KEY -> false
            ROOT_KEY_STATES -> true
            else -> return null
        }
        if (binding.capability != RootCapability.READ_WRITE) return null

        val entries = fs.list(binding.path) ?: return null
        val out = ArrayList<SaveSlot>()
        var flat = 0
        var nested = 0
        for (entry in entries) {
            // 本系统的备份目录不是 core：`savesync-bak/`（覆盖前备份）就落在这里。
            // v1.41 之前它叫 `.savesync-bak`，靠点开头躲过这一层；现在不隐藏了，必须点名跳过，
            // 否则每轮扫描都要进去把备份文件白读一遍（它们扩展名对不上，不会变成槽位，纯浪费）
            if (entry.name.startsWith(".") || SaveBackup.isBackupDir(entry.name)) continue
            if (!entry.isDirectory) {
                // 平铺：认得出是存档，但布局不支持。计数而不是静默丢弃——"0 个存档"
                // 和"有 44 个但没采集"对用户是两件完全不同的事
                if (kindOf(entry.name, statesOnly) != null) flat++
                continue
            }
            val core = entry.name
            for (f in fs.list(entry.path) ?: emptyList()) {
                if (f.name.startsWith(".")) continue
                if (f.isDirectory) {
                    nested += countIn(f.path, statesOnly)
                    continue
                }
                slotOf(f, core, f.name, f.size, f.lastModified, statesOnly)?.let { out += it }
            }
        }
        return RootScan(out.sortedBy { it.relativePath }, flat, nested)
    }

    /** 只数不采：`by_content` 打开后多出来的那一层，报个数让用户知道有多少档没进来。 */
    private suspend fun countIn(path: String, statesOnly: Boolean): Int =
        (fs.list(path) ?: emptyList()).count { !it.isDirectory && kindOf(it.name, statesOnly) != null }

    private data class RootScan(
        val slots: List<SaveSlot>,
        /** 根下平铺的存档文件数（未采集）。 */
        val flatFiles: Int,
        /** 两层子目录里的存档文件数（未采集）。 */
        val nestedFiles: Int,
    )

    /**
     * `.srm` 是电池存档，`.state` / `.state.auto` / `.state1` 是即时存档，**扩展名不同即不同槽位**（§5.7）。
     * 其他文件（`.rtc`、缩略图、`.opt`）一律忽略：它们不是存档，传上去只会制造冲突。
     */
    private fun slotOf(
        entry: dev.savesync.mobile.fs.FsEntry,
        core: String,
        fileName: String,
        size: Long,
        mtime: Long,
        /** true = 这个槽位在 `states/` 根下，电池存档一律不认（见 [scan]）。 */
        statesOnly: Boolean = false,
    ): SaveSlot? {
        val kind = kindOf(fileName, statesOnly) ?: return null
        val stem = if (kind == SaveKind.BATTERY) {
            fileName.substringBeforeLast('.')
        } else {
            fileName.substring(0, STATE_RE.find(fileName)!!.range.first)
        }
        if (stem.isEmpty()) return null

        // core 进键：不进去的话，换 core（snes9x → bsnes）会被判成同一个游戏而互相覆盖
        val gameId = GameIds.retroArch(core, stem)
        return SaveSlot(
            game = GameIdentity(
                platform = GameIds.PLATFORM_RETROARCH,
                gameId = gameId,
                // 显示名零成本：文件名去掉扩展名（§5.7 不做降级链）
                displayName = stem,
                sourceEmulator = id,
            ),
            kind = SlotKind.FILE,
            relativePath = "$core/$fileName",
            checksum = "",
            sizeBytes = size,
            modifiedAt = mtime,
            localRef = ResourceRef.FsPath(entry.path),
            saveKind = kind,
            // 即时存档跨核心一定读不出（v1.45）：把 core 写进版本名，恢复时按它分组
            variant = if (kind == SaveKind.BATTERY) null else SaveVariant.retroArch(core),
        )
    }

    /**
     * 这个文件名算不算一个存档，算的话是哪种。
     *
     * 单一口径：采集（[slotOf]）与"平铺/深层计数"（[scan]）都调它。分开写两份的话，
     * 会出现"说明里说 44 个没采集、实际扫走 3 个"这种自相矛盾的数字。
     */
    private fun kindOf(fileName: String, statesOnly: Boolean): SaveKind? {
        val isBattery = BATTERY_EXTS.any { fileName.endsWith(it, ignoreCase = true) }
        val isState = STATE_RE.containsMatchIn(fileName)
        if (!isBattery && !isState) return null
        if (isBattery && statesOnly) return null
        return if (isBattery) SaveKind.BATTERY else SaveKind.STATE
    }

    /**
     * 槽位属于哪个根（v1.46）：即时存档在 `states/`，其余在 `saves/`。
     *
     * 恢复时靠它挑写回目录。只按扩展名判：云端槽位路径里没有根的信息，
     * 而 `.state` / `.state.auto` / `.state1` 本来就只可能来自 `states/`
     * （配置成"与存档同目录"的机器上，saves 根照样能识别它们，不会丢槽位）。
     */
    override fun rootKeyOfSlot(slotPath: String): String? {
        val name = slotPath.substringAfterLast('/')
        return if (STATE_RE.containsMatchIn(name)) ROOT_KEY_STATES else ROOT_KEY
    }

    /**
     * 槽位种类（v1.47）：判据与 [slotOf] 完全一致，只看扩展名。
     *
     * 必须同口径：`saves/` 配成"即时存档也放这里"的机器上，`.state` 照样是即时存档；
     * 反过来 `states/` 里混进的 `.srm` 仍然算电池存档（那种文件本来就不会进槽位）。
     */
    override fun saveKindOfSlot(slotPath: String): SaveKind =
        if (STATE_RE.containsMatchIn(slotPath.substringAfterLast('/'))) SaveKind.STATE else SaveKind.BATTERY

    override suspend fun writeBack(slot: SaveSlot, source: ResourceRef): Result<Unit> {
        val target = (slot.localRef as? ResourceRef.FsPath)?.path
            ?: return Result.failure(IllegalArgumentException("RetroArch 槽位必须是文件系统路径"))
        val from = (source as? ResourceRef.FsPath)?.path
            ?: return Result.failure(IllegalArgumentException("写回源必须是文件系统路径"))
        if (fs.kind(from) != EntryKind.FILE) {
            return Result.failure(IllegalStateException("RetroArch 槽位是单文件，写回源不是文件：$from"))
        }
        return if (AdapterIo.copyFile(fs, from, target)) Result.success(Unit)
        else Result.failure(IllegalStateException("写入失败：$target"))
    }

    // -------------------------------------------------------------------- 内部

    private fun skeletonBinding(spec: RootSpec, dir: String): RootBinding? {
        val match = spec.structure.matchAt(fs, dir) ?: return null
        return RootBinding(
            emulatorId = id,
            rootKey = spec.key,
            path = fs.canonical(dir),
            displayPath = AdapterIo.displayPath(home, dir),
            source = RootSource.DEFAULT,
            capability = RootCapability.UNKNOWN,
            note = if (match.evidence == 0) {
                "目录存在，但没有骨架可验证它确实是「${spec.label}」，请确认"
            } else {
                null
            },
        )
    }

    /** 从 `retroarch.cfg` 的一个路径键还原绑定；值不是绝对路径时返回 null（交给 hint 兜底）。 */
    private fun bindingFromCfg(plan: RootPlan, raw: String): RootBinding? {
        // RA 用 "default" / ":" 表示"没设，用内置默认值"，此时配置里没有可用信息
        if (raw == "default" || raw == ":" || !raw.startsWith("/")) return null
        val path = fs.canonical(raw)
        val exists = fs.kind(path) == EntryKind.DIRECTORY
        return RootBinding(
            emulatorId = id,
            rootKey = plan.spec.key,
            path = path,
            displayPath = AdapterIo.displayPath(home, path),
            source = RootSource.DETECTED,
            capability = RootCapability.UNKNOWN,
            note = if (exists) null else "RetroArch 配置里写的是这个路径，但它当前不存在",
        )
    }

    private fun cfgPath(pkg: String) = "$home/Android/data/$pkg/files/$CFG_FILE"

    /** `retroarch.cfg` 是 `key = "value"`，值带引号；解析保持最小，不做完整 INI。 */
    private fun keyValue(text: String, key: String): String? {
        for (line in text.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
            val eq = trimmed.indexOf('=')
            if (eq <= 0) continue
            if (trimmed.substring(0, eq).trim() != key) continue
            var value = trimmed.substring(eq + 1).trim()
            if (value.length >= 2 && value.startsWith('"') && value.endsWith('"')) {
                value = value.substring(1, value.length - 1)
            }
            return value.trim()
        }
        return null
    }

    /**
     * 恢复侧的版本段判据，与 [slotOf] 同源：**只有即时档打标签**。
     *
     * 此前引擎侧无条件给每个 RetroArch 槽位算 `ra-<core>`，电池档因此被当成"不同核心"——
     * 那是判据双写漂移的实锤。现在核心名从 gameId 反解，与上传时从路径取的是同一个值。
     */
    override suspend fun variantFor(gameId: String, slotPath: String): String? =
        if (saveKindOfSlot(slotPath) == SaveKind.STATE) {
            SaveVariant.retroArch(GameIds.coreOf(gameId))
        } else {
            null
        }

    companion object {
        const val ID = "retroarch"
        const val ROOT_KEY = "saves"

        /** 即时存档根（v1.46）：`states/`，`saves/` 的兄弟目录。 */
        const val ROOT_KEY_STATES = "states"

        const val DEFAULT_HOME = "/storage/emulated/0"
        const val CFG_FILE = "retroarch.cfg"
        const val CFG_KEY = "savefile_directory"
        const val CFG_KEY_STATES = "savestate_directory"

        /** 部分核心用 `.sav` 而不是 `.srm`（两者都是电池存档）。 */
        private val BATTERY_EXTS = listOf(".srm", ".sav")

        /** `.state`、`.state.auto`、`.state1` …；`.state.png` 之类的缩略图不在内。 */
        private val STATE_RE = Regex("\\.state(?:\\d+|\\.auto)?$")

        private const val MAX_CFG_BYTES = 512 * 1024
    }
}
