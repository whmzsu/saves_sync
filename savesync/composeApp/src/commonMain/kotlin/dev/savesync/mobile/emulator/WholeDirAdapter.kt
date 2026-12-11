package dev.savesync.mobile.emulator

import dev.savesync.mobile.domain.GameIdentity
import dev.savesync.mobile.domain.GameIds
import dev.savesync.mobile.domain.ResourceRef
import dev.savesync.mobile.domain.RootBinding
import dev.savesync.mobile.domain.RootCapability
import dev.savesync.mobile.domain.SaveSlot
import dev.savesync.mobile.domain.SlotKind
import dev.savesync.mobile.fs.EntryKind
import dev.savesync.mobile.fs.FileOps
import dev.savesync.mobile.fs.SaveBackup
import dev.savesync.mobile.spi.EmulatorAdapter
import dev.savesync.mobile.spi.EmulatorInstance

/**
 * 自定义目录（v1.35）：**整个目录就是一份存档**。
 *
 * 用户添加自定义目录时只填两件事——给它起个名字、指定目录——不再选"这是 PPSSPP 还是 RetroArch"。
 * 因此这里不做任何模拟器规则解析，也不参与扫描发现：这条根只可能由用户手动添加。
 *
 * 与内置适配器的两点关键差异：
 * 1. **槽位粒度**：`identify()` 恒返回一个整目录槽位（[SlotKind.DIRECTORY]），
 *    目录内的游戏各自没有独立版本——这是"整个目录同步和恢复"的直接含义。
 * 2. **多个目录互不干扰**：`emulatorId` 就是 `custom:<名字>`（v1.35 定稿，早先按路径 hash），
 *    所以主页上是"一个目录一张卡片"，而不是所有自定义目录挤成一张。
 *
 * 写回语义：云端整目录按**文件相对路径**覆盖到本地（同名覆盖、本地多出来的文件保留），
 * 与内置适配器的目录槽位一致。**不会删掉本地独有的文件**——那样等于替用户执行删除。
 */
class WholeDirAdapter(
    private val fs: FileOps,
    private val home: String = DEFAULT_HOME,
) : EmulatorAdapter {

    override val id: String = ID

    /** 没有包名：自定义目录与"装了什么 App"无关。 */
    override val packageNames: List<String> = emptyList()

    // ---------------------------------------------------------------- 发现（不参与）

    override suspend fun discover(): List<EmulatorInstance> = emptyList()

    override suspend fun locate(instance: EmulatorInstance): List<RootBinding> = emptyList()

    // ------------------------------------------------------------------ 枚举槽位

    override suspend fun identify(binding: RootBinding): List<SaveSlot> {
        if (!binding.isCustomRoot) return emptyList()
        // 与内置适配器同一条规矩：只读根同步进去也读不到，扫了只会制造假象
        if (binding.capability != RootCapability.READ_WRITE) return emptyList()
        val dir = binding.path
        if (fs.kind(dir) != EntryKind.DIRECTORY) return emptyList()

        // 空目录（或只剩隐藏文件）不算一个存档：上传侧会以"没有可上传的文件"失败，
        // 与其让它在同步时变成一条错误，不如这里就说"0 个存档"
        // 备份目录不算"这个目录里有东西"：否则一个只剩 savesync-bak/ 的空目录
        // 会被当成一份有效存档，上传侧却报"没有可上传的文件"
        val visible = fs.list(dir)
            ?.filter { !it.name.startsWith(".") && !SaveBackup.isBackupDir(it.name) }
            .orEmpty()
        if (visible.isEmpty()) return emptyList()

        val label = binding.customLabel?.takeIf { it.isNotBlank() } ?: dirNameOf(dir)
        val (size, mtime) = AdapterIo.stats(fs, dir)
        return listOf(
            SaveSlot(
                game = GameIdentity(
                    platform = GameIds.PLATFORM_CUSTOM,
                    // 身份 = 名字（跨设备稳定）；不是路径——换机后目录多半换了落点
                    gameId = GameIds.custom(label),
                    displayName = label,
                    sourceEmulator = id,
                ),
                kind = SlotKind.DIRECTORY,
                // 整目录 = 槽位本身。名字固定 `root`，**不随目录名变**：
                // 换目录是这台机器的事，云端槽位应保持不变，否则同一个自定义存档
                // 会因为"目录改叫别的名字"在云端裂成两条互不认识的槽位。
                // 也不能为空：空串会让云端拼出空路径段，同步层还会当成"选宽了根"直接跳过（§5.2.1）
                relativePath = ROOT_SLOT,
                checksum = "", // 与内置适配器一致：识别阶段不算 checksum
                sizeBytes = size,
                modifiedAt = mtime,
                localRef = ResourceRef.FsPath(dir),
            ),
        )
    }

    // ------------------------------------------------------------------ 写回

    override suspend fun writeBack(slot: SaveSlot, source: ResourceRef): Result<Unit> {
        val target = (slot.localRef as? ResourceRef.FsPath)?.path
            ?: return Result.failure(IllegalArgumentException("自定义目录槽位必须是文件系统路径"))
        val from = (source as? ResourceRef.FsPath)?.path
            ?: return Result.failure(IllegalArgumentException("写回源必须是文件系统路径"))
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
        return if (failed.isEmpty()) Result.success(Unit)
        else Result.failure(IllegalStateException("有 ${failed.size} 个文件写入失败：${failed.take(3)}"))
    }

    // -------------------------------------------------------------------- 内部

    private fun dirNameOf(path: String): String =
        path.trimEnd('/').substringAfterLast('/').ifBlank { ROOT_SLOT }

    companion object {
        const val ID = "custom"
        const val DEFAULT_HOME = "/storage/emulated/0"

        /** 槽位名兜底：目录是 `/` 时没有名字，用它撑起云端路径段。 */
        const val ROOT_SLOT = "root"

        /** 自定义根的 `emulatorId` 前缀；后缀是**用户起的名字**，与云端 `gameId` 同源。 */
        const val EMULATOR_PREFIX = "custom:"

        /** 一个目录一张卡片：`emulatorId` 与 `gameId` 同值，名字即身份。 */
        fun emulatorIdOf(name: String): String = GameIds.custom(name)

        fun isCustomEmulatorId(emulatorId: String): Boolean = emulatorId.startsWith(EMULATOR_PREFIX)

        /**
         * 名字判重的**唯一口径**：去掉首尾空白后逐字相等。
         *
         * 不折叠大小写是刻意的：身份是 `custom:<名字>` 原文，`GBA` 与 `gba` 在云端就是
         * 两个目录。这里若按"看起来一样"判重，用户改个大小写就会被判成重名，
         * 而真去改大小写又等于换了一份存档——两处口径必须一致，宁可放过大小写、
         * 也不要在"看起来同名"和"其实是同一个身份"之间说谎。
         */
        fun sameName(a: String, b: String): Boolean = a.trim() == b.trim()

        /** 绑定的名字：优先 `customLabel`，早期没写 label 的行退回 `emulatorId` 后缀。 */
        fun nameOf(binding: RootBinding): String =
            binding.customLabel?.takeIf { it.isNotBlank() }
                ?: binding.emulatorId.removePrefix(EMULATOR_PREFIX)

        /** 名字即身份：一个名字只能绑一个目录（同名再加会挤掉上一个，界面会显示"已启用"）。 */
        const val ROOT_KEY = "dir"

        fun displayPathOf(home: String, path: String): String = AdapterIo.displayPath(home, path)
    }
}

/** 只认自定义根的适配器不该处理内置模拟器的绑定（反之亦然）。 */
internal val RootBinding.isCustomRoot: Boolean
    get() = emulatorId.startsWith(WholeDirAdapter.EMULATOR_PREFIX)
