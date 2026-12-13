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
 * PPSSPP 适配器（架构 §4.3 的定制点：`locate` 需要按 hintDirs 做启发式）。
 *
 * 为什么必须定制而不能纯 yaml：`memstick_dir.txt` 在 `{privateData}` 下，
 * 免 root 读不到（§6.4.1）。此时只能按 hintDirs 逐个探测**目录骨架**，
 * 而"多个命中该选哪个"必须交给用户，不能由 yaml 的静态顺序决定。
 *
 * 目录结构（实测）：
 * ```
 * ppsspp/PSP/ 或 Documents/PSP/   ← 根（记忆棒），两种落点都要认
 *   SAVEDATA/<gameId>/      ← 一个游戏一个目录，整目录是原子组
 *     PARAM.SFO  ICON0.PNG  DATA.BIN ...
 *   PPSSPP_STATE/<gameId>.ppst
 * ```
 */
class PpssppAdapter(
    private val fs: FileOps,
    private val inventory: PackageInventory,
    private val home: String = DEFAULT_HOME,
) : EmulatorAdapter, SaveVariantResolver {

    override val id: String = ID

    override val packageNames: List<String> = listOf(
        "org.ppsspp.ppsspp",
        "org.ppsspp.ppssppgold",
    )

    private val rootSpec = RootSpec(
        key = ROOT_KEY,
        label = "PPSSPP 记忆棒目录",
        defaultTemplate = "$home/Documents/PSP",
        structure = DirStructure(
            save = listOf(SAVEDATA),
            state = listOf(STATE_DIR),
            marker = listOf("GAME", "SYSTEM", "Cheats", "TEXTURES"),
        ),
        // 顺序即扫描页顺序。`ppsspp/PSP` 放第一：Android 10+ 上 PPSSPP 拿不到存储根写权限时
        // 会落到这里（真机实测 `/storage/emulated/0/ppsspp/PSP`，SAVEDATA 与 PPSSPP_STATE
        // 都在里面），而老版本/手动改过路径的机器才是 Documents/PSP 那几个
        hintDirs = listOf(
            "$home/ppsspp/PSP",
            "$home/Documents/PSP",
            "$home/Download/PSP",
            "$home/PSP",
        ),
    )

    // ------------------------------------------------------------ L1 + L2 + L3

    override suspend fun discover(): List<EmulatorInstance> {
        val installed = inventory.installed()
        // 包名决定"装没装"，与目录在不在无关——没装却扫到目录（残留）不该报"已接入"
        val pkg = packageNames.firstOrNull { installed.containsKey(it) } ?: return emptyList()

        val instance = EmulatorInstance(
            adapterId = id,
            packageName = pkg,
            displayName = "PPSSPP",
            versionName = installed[pkg],
        )

        // L2：PPSSPP 自己记的路径最可信（§6.4.1）。免 root 下这里必然失败，
        // 所以下面 L3 不是"兜底"，而是**主流程**（§4.1.1）
        readMemstickDir(pkg)?.let { return listOf(instance.copy(roots = listOf(it))) }

        // L3：全部命中都返回，由 DiscoveryFlow 让用户确认（§4.1.1「绝不猜」）
        val hits = rootSpec.hintDirs.mapNotNull { dir -> skeletonBinding(dir) }
        return listOf(instance.copy(roots = hits))
    }

    override suspend fun locate(instance: EmulatorInstance): List<RootBinding> {
        // 已有绑定（例如上次用户确认过的 SD 卡目录）优先返回，避免每次启动都退回默认路径
        val existing = instance.roots.filter { it.rootKey == ROOT_KEY }
        if (existing.isNotEmpty()) return existing
        val pkg = instance.packageName ?: return emptyList()
        readMemstickDir(pkg)?.let { return listOf(it) }
        return rootSpec.hintDirs.mapNotNull { skeletonBinding(it) }
    }

    /**
     * 一个根都没找到时告诉用户"我找过哪儿"（v1.52）。
     *
     * 与 [locate] 同源：配置里读到的记忆棒路径在前，hintDirs 在后，同一份常量，
     * 不另编一套——否则界面会说自己找了 A、实际找的是 B。
     * 注意这里**只读不写**（`fs.kind` / 读 `memstick_dir.txt`，绝不 `mkdirs`）：空目录是模拟器自己该建的。
     */
    override suspend fun candidatePaths(instance: EmulatorInstance): List<String> {
        val fromCfg = instance.packageName?.let { readMemstickDir(it) }?.path
        return (listOfNotNull(fromCfg) + rootSpec.hintDirs.map { fs.canonical(it) }).distinct()
    }

    override suspend fun detectedRoot(instance: EmulatorInstance, rootKey: String): RootBinding? {
        if (rootKey != ROOT_KEY) return null
        val pkg = instance.packageName ?: return null
        return readMemstickDir(pkg)
    }

    /** 槽位种类（v1.47）：`PPSSPP_STATE` 下的 `.ppst` 是即时存档，`SAVEDATA/<id>/` 是电池存档。 */
    override fun saveKindOfSlot(slotPath: String): SaveKind =
        if (slotPath.substringAfterLast('/').endsWith(STATE_EXT, ignoreCase = true)) SaveKind.STATE
        else SaveKind.BATTERY

    // ------------------------------------------------------------------ 枚举槽位

    override suspend fun identify(binding: RootBinding): List<SaveSlot> {
        if (binding.rootKey != ROOT_KEY) return emptyList()
        // 只认可写根：只读根（第 3 步失败）同步进去模拟器也读不到，扫了只会制造假象
        if (binding.capability != RootCapability.READ_WRITE) return emptyList()

        val out = ArrayList<SaveSlot>()
        out += savedataSlots(binding)
        out += stateSlots(binding)
        return out
    }

    private fun savedataSlots(root: RootBinding): List<SaveSlot> {
        val dir = "${root.path}/$SAVEDATA"
        // list() 返回 null 表示不可读（不是空目录）——这时**不能**当成"没有存档"，
        // 但适配器层没有别的选择，把空表交给上层，由巡检的 result 字段区分（§6.6）
        val entries = fs.list(dir) ?: return emptyList()
        // 隐藏目录不是存档单元（防止把同步工具自己的备份目录认成游戏）。
        // `savesync-bak` 点名跳过：备份的落点是 `<记忆棒>/savesync-bak/SAVEDATA/<id>.bak-<戳>/`，
        // 万一哪天落点变了（或用户把根改到了 SAVEDATA 上），一个目录就是一个"游戏"，
        // 那会把备份当存档整份传上云——这类事故只发生一次就够毁掉云端目录。
        return entries
            .filter { it.isDirectory && !it.name.startsWith(".") && !SaveBackup.isBackupDir(it.name) }
            .sortedBy { it.name }
            .map { e ->
            val (size, mtime) = AdapterIo.stats(fs, e.path)
            SaveSlot(
                game = GameIdentity(
                    platform = GameIds.PLATFORM_PSP,
                    gameId = GameIds.psp(e.name),
                    displayName = e.name, // identify() 再用 PARAM.SFO 覆盖
                    sourceEmulator = id,
                ),
                // PSP 的 SAVEDATA/<id>/ 是多文件原子组：按目录整体同步，不拆文件（§5.2.2）
                kind = SlotKind.DIRECTORY,
                relativePath = "$SAVEDATA/${e.name}",
                checksum = "", // locate/identify 不算 checksum（§4.1：由上层按需算）
                sizeBytes = size,
                modifiedAt = mtime,
                localRef = ResourceRef.FsPath(e.path),
            )
        }
    }

    private suspend fun stateSlots(root: RootBinding): List<SaveSlot> {
        val dir = "${root.path}/$STATE_DIR"
        val entries = fs.list(dir) ?: return emptyList()
        // 版本段每个槽位都一样，算一次就够（`installed()` 要枚举包，别在循环里调）
        val variant = entries.firstOrNull()?.let { SaveVariant.ppsspp(packageVersion()) }
        return entries
            .filter { !it.isDirectory && it.name.endsWith(STATE_EXT) && !it.name.startsWith(".") }
            .sortedBy { it.name }
            .map { e ->
                // ULJM05440.ppst / ULJM05440_1.ppst 是同一个游戏的不同存档位
                val stem = e.name.removeSuffix(STATE_EXT).replace(STATE_SLOT_SUFFIX, "")
                SaveSlot(
                    game = GameIdentity(
                        platform = GameIds.PLATFORM_PSP,
                        gameId = GameIds.psp(stem),
                        displayName = stem,
                        sourceEmulator = id,
                    ),
                    kind = SlotKind.FILE,
                    relativePath = "$STATE_DIR/${e.name}",
                    checksum = "",
                    sizeBytes = e.size,
                    modifiedAt = e.lastModified,
                    localRef = ResourceRef.FsPath(e.path),
                    // 即时存档跨版本读不出（1.17 → 1.18 就变格式，v1.45）：版本名进标签
                    saveKind = SaveKind.STATE,
                    variant = variant,
                )
            }
    }

    /**
     * PPSSPP 自己的包版本名（`1.17.1` 之类）。拿不到返回 null，标签写成 `pp-unknown`——
     * 不是"兼容"，是"这台机器不知道版本"。
     */
    private suspend fun packageVersion(): String? {
        val installed = inventory.installed()
        return packageNames.firstNotNullOfOrNull { installed[it] }
    }

    // ------------------------------------------------------------- 显示名与图标

    override suspend fun identityOf(slot: SaveSlot): GameIdentity {
        if (slot.kind != SlotKind.DIRECTORY) return slot.game
        val dir = (slot.localRef as? ResourceRef.FsPath)?.path ?: return slot.game
        val title = fs.readBytes("$dir/$PARAM_SFO")?.let { Psf.title(it) } ?: return slot.game
        return slot.game.copy(displayName = title)
    }

    override suspend fun iconPathOf(slot: SaveSlot): String? {
        if (slot.kind != SlotKind.DIRECTORY) return null
        val dir = (slot.localRef as? ResourceRef.FsPath)?.path ?: return null
        val icon = "$dir/$ICON0"
        return icon.takeIf { fs.kind(it) == EntryKind.FILE }
    }

    // ------------------------------------------------------------------ 写回

    /**
     * 写回（§5.4）。调用方已完成：进程校验 / 本地 `.bak` 备份 / 下载后的 checksum 校验。
     *
     * 目录型槽位要求 `source` 是**目录**（远端整目录版本下载后的本地形态）；
     * 文件型要求 `source` 是文件。类型不匹配宁可失败也不猜——写错会让模拟器读到半个存档。
     */
    override suspend fun writeBack(slot: SaveSlot, source: ResourceRef): Result<Unit> {
        val target = (slot.localRef as? ResourceRef.FsPath)?.path
            ?: return Result.failure(IllegalArgumentException("PPSSPP 槽位必须是文件系统路径"))
        val from = (source as? ResourceRef.FsPath)?.path
            ?: return Result.failure(IllegalArgumentException("写回源必须是文件系统路径"))

        return when (slot.kind) {
            SlotKind.FILE -> {
                if (fs.kind(from) != EntryKind.FILE) {
                    return Result.failure(IllegalStateException("槽位是单文件，但写回源不是文件：$from"))
                }
                if (AdapterIo.copyFile(fs, from, target)) Result.success(Unit)
                else Result.failure(IllegalStateException("写入失败：$target"))
            }

            SlotKind.DIRECTORY -> {
                if (fs.kind(from) != EntryKind.DIRECTORY) {
                    return Result.failure(IllegalStateException("槽位是整目录，但写回源不是目录：$from"))
                }
                if (fs.kind(target) == EntryKind.MISSING && !fs.mkdirs(target)) {
                    return Result.failure(IllegalStateException("无法创建存档目录：$target"))
                }
                val failed = ArrayList<String>()
                for (f in AdapterIo.filesUnder(fs, from)) {
                    val dest = "$target/${f.relativePath}"
                    if (!AdapterIo.copyFile(fs, f.absolutePath, dest)) failed += f.relativePath
                }
                if (failed.isEmpty()) Result.success(Unit)
                else Result.failure(IllegalStateException("有 ${failed.size} 个文件写入失败：${failed.take(3)}"))
            }
        }
    }

    // -------------------------------------------------------------------- 内部

    private fun skeletonBinding(dir: String): RootBinding? {
        val match = rootSpec.structure.matchAt(fs, dir) ?: return null
        return RootBinding(
            emulatorId = id,
            rootKey = ROOT_KEY,
            path = fs.canonical(dir),
            displayPath = AdapterIo.displayPath(home, dir),
            // 启发式命中**不升级为 DETECTED**：目录里有 SAVEDATA ≠ PPSSPP 现在往这写（§6.4.3）
            source = RootSource.DEFAULT,
            capability = RootCapability.UNKNOWN,
            note = "按目录骨架推断（命中 ${match.required.joinToString(" + ")}），请确认后启用",
        )
    }

    private fun readMemstickDir(pkg: String): RootBinding? {
        // 必须是内部私有目录；放 Android/data 下完全不生效（M0 实测踩过，§6.4.3）
        val cfg = "/data/data/$pkg/files/$MEMSTICK_FILE"
        val raw = fs.readText(cfg, maxBytes = 4096)?.trim() ?: return null
        if (raw.isEmpty()) return null
        // 内容必须是绝对路径；相对路径在 PPSSPP 里无意义，按"没读到"处理更安全
        if (!raw.startsWith("/")) return null
        val path = fs.canonical(raw)
        val exists = fs.kind(path) == EntryKind.DIRECTORY
        return RootBinding(
            emulatorId = id,
            rootKey = ROOT_KEY,
            path = path,
            displayPath = AdapterIo.displayPath(home, path),
            source = RootSource.DETECTED,
            capability = RootCapability.UNKNOWN,
            note = if (exists) null else "PPSSPP 配置里写的是这个路径，但它当前不存在",
        )
    }

    /**
     * 恢复侧的版本段判据，与 [stateSlots] 同源：只有 `.ppst` 打标签。
     */
    override suspend fun variantFor(gameId: String, slotPath: String): String? =
        if (saveKindOfSlot(slotPath) == SaveKind.STATE) {
            SaveVariant.ppsspp(packageVersion())
        } else {
            null
        }

    companion object {
        const val ID = "ppsspp"
        const val ROOT_KEY = "memstick"
        const val DEFAULT_HOME = "/storage/emulated/0"
        const val SAVEDATA = "SAVEDATA"
        const val STATE_DIR = "PPSSPP_STATE"
        const val STATE_EXT = ".ppst"
        const val MEMSTICK_FILE = "memstick_dir.txt"
        const val PARAM_SFO = "PARAM.SFO"
        const val ICON0 = "ICON0.PNG"

        /** `_1`、`_2` 是同一游戏的额外存档位，归到同一个 gameId。 */
        private val STATE_SLOT_SUFFIX = Regex("_\\d+$")
    }
}
