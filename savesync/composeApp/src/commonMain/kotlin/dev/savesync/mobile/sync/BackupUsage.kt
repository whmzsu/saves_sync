package dev.savesync.mobile.sync

import dev.savesync.mobile.emulator.isCustomRoot
import dev.savesync.mobile.fs.EntryKind
import dev.savesync.mobile.fs.FileOps
import dev.savesync.mobile.fs.SaveBackup

/**
 * 「覆盖前备份」现在占了多少磁盘（v1.40）。
 *
 * 为什么需要它：份数变成可设置之后，设置页上那个数字就成了一个**承诺**——用户调到 10 份，
 * 界面必须能立刻回答"这 10 份实际占了我多少空间"，而不是只说"会占一些空间"。
 * 界面上出现的字节数全部来自这里真实走盘统计，不估算、不按份数×平均大小猜。
 */
enum class BackupPlace {
    /** 落在用户存储里：`<存档根>/savesync-bak/`，文件管理器看得到、能打开、能删。 */
    USER_STORAGE,

    /**
     * 落在应用私有目录：整目录自定义根的备份（写进被同步目录会被当成存档内容上传）。
     *
     * 代价必须写在界面上：文件管理器**看不到**，卸载应用会一起删。
     */
    APP_PRIVATE,
}

/** 一份备份（一个 `.bak-<时间戳>` 条目，可能是文件也可能是目录）。 */
data class BackupFile(
    /** 相对槽位名，如 `SAVEDATA/G1.bak-1700000000000` 里的 `G1.bak-1700…`。 */
    val name: String,
    val path: String,
    val bytes: Long,
    val stamp: Long,
)

/** 一行的口径 = 一个已确认的存档根（不是模拟器）：路径可点、可数，合并成一行就没法指路了。 */
data class BackupRow(
    val emulatorId: String,
    /** 用户看得懂的名字（`EmulatorNames` 口径，与主页/扫描页同一套）。 */
    val displayName: String,
    /** 这个根下的备份目录绝对路径。 */
    val path: String,
    val place: BackupPlace,
    /** 目录里有几份（`<名字>.bak-<时间戳>` 的个数）。 */
    val versions: Int,
    val bytes: Long,
    /** 最新一份的时间戳（毫秒）；没有任何备份时 null。 */
    val newestAt: Long?,
    /** 备份目录是否存在（不存在 = 还没有备份过，路径是"将会落在这里"）。 */
    val exists: Boolean,
    /** 同一模拟器的第几个根；只有 `rootCount > 1` 时 UI 才显示序号。 */
    val rootIndex: Int = 0,
    val rootCount: Int = 1,
    /** 各份备份的明细，最新的在前（界面用它回答"到底备份了哪几份"）。 */
    val files: List<BackupFile> = emptyList(),
)

data class BackupUsage(
    /** 统计时使用的份数设置，和设置页上选中的那个必须是同一个值。 */
    val keep: Int = SettingsStore.DEFAULT_BACKUP_KEEP,
    val rows: List<BackupRow> = emptyList(),
    val totalBytes: Long = 0,
    val totalVersions: Int = 0,
    val measuredAt: Long = 0,
    /** 统计失败的原因（读不到某个目录不该让整页空白）。 */
    val error: String? = null,
    /**
     * 还在统计（v1.56）。
     *
     * 整目录备份的一份就是整棵目录的副本：几万个小文件走一遍要好几秒。以前这几秒里
     * 设置页只有一句"统计中…"，什么都看不到。现在按根逐行往外报，`measuring = true`
     * 表示 [rows] 是**已经量完的那部分**——界面据此把总数写成"统计中…"，
     * 而不是把一个还没加完的小数字当成"当前占用"（那是不折不扣的假话）。
     */
    val measuring: Boolean = false,
) {
    val hasAny: Boolean get() = totalVersions > 0
}

/**
 * 走盘统计备份占用。
 *
 * 只统计**当前已确认（ACTIVE）的根**：移除模拟器只撤绑定、不删备份，那些留在旧目录里的
 * 备份不在这个数字里——设置页对此有一句话说明，不能让"当前占用 0 B"暗示磁盘上什么都没有。
 */
class BackupUsageService(
    private val bindings: RootBindingStore,
    private val fs: FileOps,
    /** 整目录自定义根的备份根（`filesDir/savesync-backup`，与两个覆盖入口必须一致）。 */
    private val appBackupRoot: String,
    private val clock: Clock,
) {

    /**
     * @param onProgress 每量完一个根回调一次（[BackupUsage.measuring] = true）。可以是 null——
     *   单测与"只想要最终结果"的调用方不必关心进度。
     */
    suspend fun measure(keep: Int, onProgress: (suspend (BackupUsage) -> Unit)? = null): BackupUsage {
        val startedAt = clock.nowMillis()
        val active = bindings.activeAll()
        val byEmulator = active.groupBy { it.emulatorId }
        val rows = ArrayList<BackupRow>(active.size)
        var totalBytes = 0L
        var totalVersions = 0
        var failure: String? = null

        for ((emulatorId, roots) in byEmulator) {
            roots.forEachIndexed { index, binding ->
                val private = binding.isCustomRoot
                val base = if (private) appBackupRoot else binding.path
                // 进设置页时顺手把旧版隐藏目录搬过来。不搬的话那部分备份既不在下面的统计里、
                // 用户也看不见（点开头），"当前占用"就成了半句真话。
                if (!SaveBackup.migrateLegacy(fs, base)) {
                    failure = "旧版备份目录没能搬过来：${base.trimEnd('/')}/${SaveBackup.LEGACY_DIR}"
                }
                val dir = if (private) {
                    "${base.trimEnd('/')}/${SaveBackup.DIR}/${SaveBackup.segment(emulatorId)}"
                } else {
                    "${base.trimEnd('/')}/${SaveBackup.DIR}"
                }
                val exists = fs.kind(dir) == EntryKind.DIRECTORY
                if (!exists && fs.kind(dir) == EntryKind.UNREADABLE) {
                    failure = "有目录读不到：$dir"
                }
                // v1.56：一遍走完（子树体积由递归自己返回），不再给每个目录型版本再走一次
                val stat = if (exists) Stat().also { it.bytes = walk(dir, 0, it) } else Stat()
                totalBytes += stat.bytes
                totalVersions += stat.versions
                rows += BackupRow(
                    emulatorId = emulatorId,
                    displayName = EmulatorNames.of(binding),
                    path = dir,
                    place = if (private) BackupPlace.APP_PRIVATE else BackupPlace.USER_STORAGE,
                    versions = stat.versions,
                    bytes = stat.bytes,
                    newestAt = stat.newest?.takeIf { it > 0 },
                    exists = exists,
                    rootIndex = index,
                    rootCount = roots.size,
                    files = stat.files.sortedByDescending { it.stamp },
                )
                // 每量完一个根就报一次：整目录备份的一个根就可能要几秒，
                // 全量结果要等所有根都走完，界面在这期间不该是一片空白
                onProgress?.invoke(
                    usage(
                        keep = keep,
                        rows = rows,
                        totalBytes = totalBytes,
                        totalVersions = totalVersions,
                        failure = failure,
                        measuredAt = 0L,
                        measuring = true,
                    )
                )
            }
        }

        val usage = usage(keep, sortedRows(rows), totalBytes, totalVersions, failure, clock.nowMillis(), measuring = false)
        // 走盘量是用户等的那件事：慢的时候打一行（与 SAVESYNC_T2 同样的用法），
        // 真机上"到底卡了多久"才有据可依
        val elapsed = clock.nowMillis() - startedAt
        if (elapsed >= SLOW_WARN_MS) {
            println("SAVESYNC_BACKUP slow: ${rows.size} 根 / $totalVersions 份 / $totalBytes B in ${elapsed}ms")
        }
        return usage
    }

    /** 中途与最终用的是同一套排序与口径，只有 [BackupUsage.measuring] 与时间戳不同。 */
    private fun usage(
        keep: Int,
        rows: List<BackupRow>,
        totalBytes: Long,
        totalVersions: Int,
        failure: String?,
        measuredAt: Long,
        measuring: Boolean,
    ) = BackupUsage(
        keep = keep,
        rows = if (measuring) sortedRows(rows) else rows,
        totalBytes = totalBytes,
        totalVersions = totalVersions,
        measuredAt = measuredAt,
        error = failure,
        measuring = measuring,
    )

    /** 有备份的排前面（按占用降序），没有备份的按名字——用户打开这页十有八九是来找"谁最占地方"。 */
    private fun sortedRows(rows: List<BackupRow>): List<BackupRow> = rows.sortedWith(
        compareByDescending<BackupRow> { it.bytes }
            .thenByDescending { it.versions }
            .thenBy { it.displayName }
            .thenBy { it.rootIndex },
    )

    private class Stat {
        var versions: Int = 0
        var bytes: Long = 0
        var newest: Long? = null
        val files = ArrayList<BackupFile>()
    }

    /**
     * 递归统计一份备份树，**返回这棵子树的字节数**。
     *
     * v1.56 之前这里是这样：`walk` 先递归把每个文件的字节加进总量，遇到目录型版本再调
     * `sizeOf` 把同一棵树**再走一遍**——整目录备份的一份就是整棵目录的副本，3 份 3 万文件
     * 就是 18 万次 stat，设置页要干等好几秒。子树体积本来就是递归的返回值，带上就没有第二遍。
     *
     * 深度上限是防御而不是精度：`savesync-bak/<槽位路径>.bak-<戳>` 里嵌的是用户目录，
     * 真出环（符号链接）时宁可少算几个字节，也不要让设置页卡死在这里。
     */
    private fun walk(path: String, depth: Int, acc: Stat): Long {
        if (depth > MAX_DEPTH) return 0L
        val entries = fs.list(path) ?: return 0L
        var total = 0L
        for (e in entries) {
            val bytes = if (e.isDirectory) walk(e.path, depth + 1, acc) else e.size
            total += bytes
            val stamp = versionStamp(e.name) ?: continue
            acc.versions += 1
            if (stamp > (acc.newest ?: 0L)) acc.newest = stamp
            // 这一份的体积就是它自己那棵子树——不必再走第二遍
            acc.files += BackupFile(name = e.name, path = e.path, bytes = bytes, stamp = stamp)
        }
        return total
    }

    companion object {
        const val MAX_DEPTH = 16

        /** 一次统计超过这个耗时就打一行日志（真机上"卡了多久"要能对账）。 */
        const val SLOW_WARN_MS = 300L

        /**
         * 从 `<名字>.bak-<毫秒戳>` 里取出时间戳；不是备份名返回 null。
         *
         * 与 [SaveBackup] 的清理规则同一个命名空间：统计的份数必须等于清理时认的份数，
         * 否则设置页会显示"5 份"而实际只清到 3 份，用户永远对不上账。
         */
        fun versionStamp(name: String): Long? {
            val i = name.lastIndexOf(".bak-")
            if (i < 0) return null
            return name.substring(i + ".bak-".length).toLongOrNull()
        }
    }
}
