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

/**
 * RetroArch 适配器（架构 §4.3 的定制点：`locate` 要认两种布局）。
 *
 * 关键事实（v1.11 修正）：`retroarch.cfg` 里 `sort_savefiles_enable = true` 时，
 * 真实布局是 **`saves/<core>/<ROM名>.srm`**，不是 `saves/<ROM名>.srm`。
 * 把 `core` 当成游戏名，RetroArch 下所有游戏的存档身份会整体错位。
 *
 * 两种布局都要认，且**可以同时出现**（换过 core 配置的机器上就混着）：
 * ```
 * saves/snes9x/Super Mario World.srm    ← 分层（sort_savefiles_enable = true）
 * saves/Super Mario World.srm           ← 扁平（false）
 * ```
 */
class RetroArchAdapter(
    private val fs: FileOps,
    private val inventory: PackageInventory,
    private val home: String = DEFAULT_HOME,
) : EmulatorAdapter {

    override val id: String = ID

    override val packageNames: List<String> = listOf(
        "com.retroarch",
        "com.retroarch.aarch64",
        "com.retroarch.ra32",
        "com.retroarch.aarch64.googleplay",
    )

    private val rootSpec = RootSpec(
        key = ROOT_KEY,
        label = "RetroArch 存档目录",
        defaultTemplate = "$home/RetroArch/saves",
        // 全新安装的 saves/ 可能就是空的（还没有任何存档），所以没有必验骨架；
        // evidence = 0 时绑定会带"请确认"提示，不静默采用（见 skeletonBinding）
        structure = DirStructure(),
        hintDirs = listOf("$home/RetroArch/saves"),
    )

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
        val existing = instance.roots.filter { it.rootKey == ROOT_KEY }
        if (existing.isNotEmpty()) return existing

        // L2：retroarch.cfg 里的 savefile_directory（在 {androidData} 下，免 root 读不到）
        val pkg = instance.packageName
        if (pkg != null) readCfgRoot(pkg)?.let { return listOf(it) }

        // L3：只认一个候选——RA 的存档目录没有骨架可验，多给几个 hint 只会制造假命中
        return rootSpec.hintDirs.mapNotNull { skeletonBinding(it) }
    }

    override suspend fun detectedRoot(instance: EmulatorInstance, rootKey: String): RootBinding? {
        if (rootKey != ROOT_KEY) return null
        val pkg = instance.packageName ?: return null
        return readCfgRoot(pkg)
    }

    override suspend fun identify(binding: RootBinding): List<SaveSlot> {
        if (binding.rootKey != ROOT_KEY) return emptyList()
        if (binding.capability != RootCapability.READ_WRITE) return emptyList()

        val entries = fs.list(binding.path) ?: return emptyList()
        val out = ArrayList<SaveSlot>()
        // 布局按**条目**判，不按整目录判：分层与扁平可以在同一台机器上共存
        for (entry in entries) {
            if (entry.isDirectory) {
                // 本系统的备份目录不是 core：`savesync-bak/`（覆盖前备份）就落在这里。
                // v1.41 之前它叫 `.savesync-bak`，靠点开头躲过这一层；现在不隐藏了，必须点名跳过，
                // 否则每轮扫描都要进去把备份文件白读一遍（它们扩展名对不上，不会变成槽位，纯浪费）
                if (entry.name.startsWith(".") || SaveBackup.isBackupDir(entry.name)) continue
                val core = entry.name
                for (f in fs.list(entry.path) ?: emptyList()) {
                    if (f.isDirectory || f.name.startsWith(".")) continue
                    slotOf(f, core, f.name, f.size, f.lastModified)?.let { out += it }
                }
            } else {
                if (entry.name.startsWith(".") || SaveBackup.isBackupDir(entry.name)) continue
                slotOf(entry, null, entry.name, entry.size, entry.lastModified)?.let { out += it }
            }
        }
        return out.sortedBy { it.relativePath }
    }

    /**
     * `.srm` 是电池存档，`.state` / `.state.auto` / `.state1` 是即时存档，**扩展名不同即不同槽位**（§5.7）。
     * 其他文件（`.rtc`、缩略图、`.opt`）一律忽略：它们不是存档，传上去只会制造冲突。
     */
    private fun slotOf(
        entry: dev.savesync.mobile.fs.FsEntry,
        core: String?,
        fileName: String,
        size: Long,
        mtime: Long,
    ): SaveSlot? {
        val isBattery = BATTERY_EXTS.any { fileName.endsWith(it, ignoreCase = true) }
        val stateMatch = STATE_RE.find(fileName)
        if (!isBattery && stateMatch == null) return null

        val stem = if (isBattery) {
            fileName.substringBeforeLast('.')
        } else {
            fileName.substring(0, stateMatch!!.range.first)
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
            relativePath = if (core == null) fileName else "$core/$fileName",
            checksum = "",
            sizeBytes = size,
            modifiedAt = mtime,
            localRef = ResourceRef.FsPath(entry.path),
            saveKind = if (isBattery) SaveKind.BATTERY else SaveKind.STATE,
            // 即时存档跨核心一定读不出（v1.45）：把 core 写进版本名，恢复时按它分组。
            // 扁平布局拿不到 core，`SaveVariant.retroArch(null)` 会写 `ra-unknown`——
            // 明说"不知道"，比装作兼容安全
            variant = if (isBattery) null else SaveVariant.retroArch(core),
        )
    }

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

    private fun skeletonBinding(dir: String): RootBinding? {
        val match = rootSpec.structure.matchAt(fs, dir) ?: return null
        return RootBinding(
            emulatorId = id,
            rootKey = ROOT_KEY,
            path = fs.canonical(dir),
            displayPath = AdapterIo.displayPath(home, dir),
            source = RootSource.DEFAULT,
            capability = RootCapability.UNKNOWN,
            note = if (match.evidence == 0) {
                "目录存在，但没有骨架可验证它确实是 RetroArch 的存档目录，请确认"
            } else {
                null
            },
        )
    }

    private fun readCfgRoot(pkg: String): RootBinding? {
        val cfg = "$home/Android/data/$pkg/files/$CFG_FILE"
        val text = fs.readText(cfg, maxBytes = MAX_CFG_BYTES) ?: return null
        val raw = keyValue(text, CFG_KEY) ?: return null
        // RA 用 "default" / ":" 表示"没设，用内置默认值"，此时配置里没有可用信息
        if (raw == "default" || raw == ":" || !raw.startsWith("/")) return null
        val path = fs.canonical(raw)
        val exists = fs.kind(path) == EntryKind.DIRECTORY
        return RootBinding(
            emulatorId = id,
            rootKey = ROOT_KEY,
            path = path,
            displayPath = AdapterIo.displayPath(home, path),
            source = RootSource.DETECTED,
            capability = RootCapability.UNKNOWN,
            note = if (exists) null else "RetroArch 配置里写的是这个路径，但它当前不存在",
        )
    }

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

    companion object {
        const val ID = "retroarch"
        const val ROOT_KEY = "saves"
        const val DEFAULT_HOME = "/storage/emulated/0"
        const val CFG_FILE = "retroarch.cfg"
        const val CFG_KEY = "savefile_directory"

        /** 部分核心用 `.sav` 而不是 `.srm`（两者都是电池存档）。 */
        private val BATTERY_EXTS = listOf(".srm", ".sav")

        /** `.state`、`.state.auto`、`.state1` …；`.state.png` 之类的缩略图不在内。 */
        private val STATE_RE = Regex("\\.state(?:\\d+|\\.auto)?$")

        private const val MAX_CFG_BYTES = 512 * 1024
    }
}
