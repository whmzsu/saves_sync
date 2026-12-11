package dev.savesync.mobile.sync

import dev.savesync.mobile.domain.RootBinding
import dev.savesync.mobile.emulator.WholeDirAdapter
import dev.savesync.mobile.emulator.isCustomRoot
import dev.savesync.mobile.fs.EntryKind
import dev.savesync.mobile.fs.FileOps
import dev.savesync.mobile.fs.SaveBackup

/**
 * 本地还原的结果（v1.44）。
 *
 * 为什么不返一个 `Boolean`：失败的原因决定用户下一步做什么——"模拟器还开着"要他去退出，
 * "覆盖前备份失败"说明一个字节都没动（可以放心重试），"写了一半"则必须去文件管理器看。
 * 混成一句"还原失败"，三种情况都得用户自己猜。
 */
sealed interface BackupRestoreResult {

    /**
     * 已经写回去了。
     *
     * @param target 写回的位置（存档槽位的绝对路径）。
     * @param safetyBackup 覆盖前给"当前存档"留的那一份；目标本来不存在时为 null。
     */
    data class Done(val target: String, val safetyBackup: String?) : BackupRestoreResult

    data class Refused(val cause: RestoreRefusal, val detail: String? = null) : BackupRestoreResult
}

enum class RestoreRefusal {
    /** 模拟器还开着：现在写进去，它退出时会把刚还原的存档再覆盖回去。 */
    RUNNING,

    /** 这份备份已经不在了（被清理、被用户删了、或路径已经变了）。 */
    NOT_FOUND,

    /** 找不到对应的存档根（模拟器被移除、或改过目录）。 */
    NO_BINDING,

    /** 路径不像这个根下的备份，或者目标会跑到根目录外面——宁可不做。 */
    UNSAFE,

    /** 覆盖前给当前存档做备份失败：**目标一个字节没动**，可以放心重试。 */
    SAFETY_BACKUP_FAILED,

    /** 写回失败：可能只写了一半，需要用户去目录里看一眼。 */
    WRITE_FAILED,
}

/**
 * 本地还原（v1.44）：把 `savesync-bak/` 里的某一份 `.bak-<戳>` 写回它对应的存档位置。
 *
 * 为什么要有这个服务：备份生成、统计、路径都做了，但"退回上一份"只能靠用户自己去文件管理器
 * 拷——一条腿走到这里断了。云端恢复走的是 `CloudPullService`（对账 + 下载 + 写回），
 * 与本地还原是两条路，所以不能复用；能复用的只有 [SaveBackup] 的落点规则。
 *
 * **写回之前先备份当前存档**，与两个覆盖入口同一条规矩：还原本身也是一次覆盖。
 * 备份失败就中止——没有任何理由为了"退回旧档"而丢掉现在的档。
 *
 * 目标路径**从备份路径反推**，不查数据库里的槽位表：备份名就是
 * `<相对路径>.bak-<戳>`，反推是这个命名空间的逆运算，两边同源就不会对不上。
 * 反推结果再做一次前缀校验（canonical 之后仍须在根之下），防止 `..` 之类跑出根外。
 */
class BackupRestoreService(
    private val bindings: RootBindingStore,
    private val fs: FileOps,
    /** 整目录自定义根的备份根（`filesDir/savesync-backup`，与两个覆盖入口必须一致）。 */
    private val appBackupRoot: String,
    private val clock: Clock,
    private val adapters: AdapterRegistry,
    /**
     * 模拟器是否在运行：`true` = 确认在跑，`false` = 确认没跑，`null` = 这台系统上判断不了。
     *
     * 安卓 10+ 起第三方应用拿不到别人的进程列表，`null` 是常态、不是错误。
     * 那种情况下由确认框要求用户自己先退出——不拿"没检测到"冒充"已经退出"。
     */
    private val running: suspend (packageName: String) -> Boolean? = { null },
) {

    suspend fun restore(emulatorId: String, backupPath: String, keep: Int): BackupRestoreResult {
        when (fs.kind(backupPath)) {
            EntryKind.FILE, EntryKind.DIRECTORY -> Unit
            EntryKind.MISSING, EntryKind.UNREADABLE -> return BackupRestoreResult.Refused(RestoreRefusal.NOT_FOUND)
        }

        val plan = bindings.activeAll()
            .asSequence()
            .filter { it.emulatorId == emulatorId }
            .mapNotNull { planFor(it, backupPath) }
            .firstOrNull()
            ?: return BackupRestoreResult.Refused(RestoreRefusal.NO_BINDING)

        val packages = adapters.byEmulatorId(emulatorId)?.packageNames.orEmpty()
        for (pkg in packages) {
            if (running(pkg) == true) return BackupRestoreResult.Refused(RestoreRefusal.RUNNING, pkg)
        }

        // 覆盖前备份当前存档。protect 保住用户选中的那一份：keep 很小、它恰好最旧时，
        // 清理会先把它删掉，紧接着的写回就没了源。
        val safety = if (fs.kind(plan.target) != EntryKind.MISSING) {
            SaveBackup.of(
                fs = fs,
                source = plan.target,
                root = plan.backupRoot,
                relative = plan.relative,
                stamp = clock.nowMillis(),
                keep = keep,
                protect = backupPath,
            ) ?: return BackupRestoreResult.Refused(RestoreRefusal.SAFETY_BACKUP_FAILED)
        } else {
            null
        }

        return if (SaveBackup.restoreTo(fs, backupPath, plan.target)) {
            BackupRestoreResult.Done(plan.target, safety)
        } else {
            BackupRestoreResult.Refused(RestoreRefusal.WRITE_FAILED, plan.target)
        }
    }

    /** 一份备份该写回哪里：目标路径 + 再备份时用的根与相对路径。 */
    private class Plan(val target: String, val backupRoot: String, val relative: String)

    /**
     * 从备份路径反推还原目标。
     *
     * 普通根：`<root>/savesync-bak/SAVEDATA/G1.bak-123` → `<root>/SAVEDATA/G1`
     * 整目录根：`<app>/savesync-bak/<段>/root.bak-123` → `<binding.path>`（整目录本身）
     */
    private fun planFor(binding: RootBinding, backupPath: String): Plan? =
        if (binding.isCustomRoot) planCustom(binding, backupPath) else planNormal(binding, backupPath)

    private fun planCustom(binding: RootBinding, backupPath: String): Plan? {
        val prefix = "${appBackupRoot.trimEnd('/')}/${SaveBackup.DIR}/${SaveBackup.segment(binding.emulatorId)}/"
        if (!backupPath.startsWith(prefix)) return null
        val rel = backupPath.removePrefix(prefix)
        val slot = slotOf(rel) ?: return null
        // 整目录根的槽位就是目录本身：只认 `…/root.bak-<戳>`，
        // 别的相对路径不是它的备份（那多半是旧布局留下的，宁可不碰）
        if (slot.substringAfterLast('/') != WholeDirAdapter.ROOT_SLOT) return null
        if (fs.kind(backupPath) != EntryKind.DIRECTORY) return null
        return Plan(target = binding.path, backupRoot = appBackupRoot, relative = slot)
    }

    private fun planNormal(binding: RootBinding, backupPath: String): Plan? {
        val base = binding.path.trimEnd('/')
        val prefix = "$base/${SaveBackup.DIR}/"
        if (!backupPath.startsWith(prefix)) return null
        val slot = slotOf(backupPath.removePrefix(prefix)) ?: return null
        val target = "$base/$slot"
        // 字符串前缀不算数：canonical 之后仍必须落在根之下，否则 `..` 就能写到根外
        if (!fs.canonical(target).startsWith("$base/")) return null
        return Plan(target = target, backupRoot = base, relative = slot)
    }

    /**
     * `SAVEDATA/G1.bak-123` → `SAVEDATA/G1`；不是备份名、或路径里有可疑段时返回 null。
     *
     * 可疑段包括空段、`.`、`..`，以及备份目录自己（嵌套的 `savesync-bak/` 一旦被还原，
     * 就等于让 App 去覆盖自己的备份）。
     */
    private fun slotOf(rel: String): String? {
        val i = rel.lastIndexOf(".bak-")
        if (i <= 0) return null
        if (rel.substring(i + ".bak-".length).toLongOrNull() == null) return null
        val slot = rel.substring(0, i).trim('/')
        if (slot.isEmpty()) return null
        val parts = slot.split('/')
        if (parts.any { it.isEmpty() || it == "." || it == ".." }) return null
        if (parts.any { SaveBackup.isBackupDir(it) }) return null
        return slot
    }
}
