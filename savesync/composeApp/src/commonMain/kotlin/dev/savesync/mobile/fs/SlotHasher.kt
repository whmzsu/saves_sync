package dev.savesync.mobile.fs

import dev.savesync.mobile.domain.ResourceRef
import dev.savesync.mobile.domain.SaveSlot
import dev.savesync.mobile.domain.SlotKind
import dev.savesync.mobile.util.Sha256Digest
import dev.savesync.mobile.util.sha256Hex

/**
 * 槽位 checksum（架构 §3.2 / §8.3）——**本地与远端必须用同一套公式**，否则
 * `local8 != remote8` 会永远成立，每一轮都判定"改了"，把整库反复重传。
 *
 * 远端能提供的只有 `versionKey` 里的 checksum 前 8 位（文件名就是唯一键），
 * 所以三向合并一律用 [short] 归一化后比较；完整 64 位只用于本地"变没变"的精确判定
 * 与下载后的完整性校验。
 *
 * 目录槽位的聚合公式与 `WebDavBackend` 上传时**逐字节一致**：
 * `sha256( sorted(relPath + ":" + sha256(fileBytes)) 的连接 )`。
 * 抽到这里是为了让"算"和"传"共用一份实现——两边各写一份必然会漂移。
 *
 * **v1.53 起全部改成边读边算（流式）**：原实现要求每个文件先 `readBytes()`，
 * 于是"校验一个目录"的峰值 = 该目录**总大小**。公式一字未改（见 [aggregateHashes] 的注释），
 * 改的只是搬运方式，所以云端已有的版本名仍然对得上，不需要迁移。
 */
object SlotHasher {

    /** 远端可比较的 checksum 长度：`versionKey` 里只放得下 8 位（§3.4）。 */
    const val SHORT = 8

    /**
     * 目录递归深度上限。PSP SAVEDATA 最深三层、RetroArch 两层，留足余量；
     * 与下载侧 `WebDavBackend.MAX_TREE_DEPTH`（8）取同一个数——两边不一致时，
     * "能传上去但下不来"和"下得来但传不全"都会变成没人查得清的问题。
     */
    private const val MAX_DEPTH = 8

    /** 单个文件的两项事实：内容哈希与字节数，都是流式过一遍得到的。 */
    data class Facts(val sha256: String, val size: Long)

    /**
     * 目录里的一个文件：相对路径 + 绝对路径 + 大小 + 内容哈希。**不含内容**。
     * 上传需要它，是为了"算完再读第二遍上传"——用两遍本地读换掉一份常驻内存。
     */
    data class Leaf(val rel: String, val path: String, val size: Long, val sha256: String)

    fun short(checksum: String): String = checksum.take(SHORT).lowercase()

    // ── 单文件 ────────────────────────────────────────────────────────────────

    /** 单文件完整 checksum；`null` = 读不到（不存在或无权限）。 */
    suspend fun file(fs: FileOps, path: String): String? = facts(fs, path)?.sha256

    /** 单文件哈希 + 大小，只读一遍；`null` = 读不到。 */
    suspend fun facts(fs: FileOps, path: String): Facts? {
        val digest = Sha256Digest()
        var size = 0L
        val ok = fs.streamRead(path) { buf, len ->
            digest.update(buf, 0, len)
            size += len
        }
        if (!ok) return null
        return Facts(digest.hex(), size)
    }

    /** 按槽位形态算完整 checksum；`null` = 读不到（绝不能当成"空内容"）。 */
    suspend fun checksumOf(fs: FileOps, slot: SaveSlot): String? = when (slot.kind) {
        SlotKind.FILE -> (slot.localRef as? ResourceRef.FsPath)?.path?.let { file(fs, it) }
        SlotKind.DIRECTORY -> (slot.localRef as? ResourceRef.FsPath)?.path?.let { directory(fs, it) }
    }

    // ── 目录 ──────────────────────────────────────────────────────────────────

    /**
     * 收集目录叶子并确认非空；`null` = 读不到、某层太深，或目录为空。
     *
     * 抽出来的原因（v1.73）：下载侧两处都要"同一套叶子 + 同一个非空判据"——
     * 同步链只要聚合值，恢复链还要拿叶子清单做写回后的逐文件核对。
     * 以前两处各写一遍 `collectLeaves + isEmpty`，公式虽同、入口有两个，改一处就会漂移。
     */
    suspend fun verifiedLeaves(fs: FileOps, root: String): List<Leaf>? {
        val leaves = collectLeaves(fs, root) ?: return null
        return leaves.takeIf { it.isNotEmpty() }
    }

    /** 目录槽位完整 checksum；`null` = 目录读不到、其中某个文件读不到，或目录为空。 */
    suspend fun directory(fs: FileOps, root: String): String? {
        val leaves = verifiedLeaves(fs, root) ?: return null
        return aggregateHashes(leaves.map { it.rel to it.sha256 })
    }

    /**
     * 目录聚合：**上传与巡检共用**。`pairs` 是 `(相对路径, 内容哈希)`。
     *
     * 排序 + 拼接的写法与初版（v1.13）完全一致，**连分隔符都不能加**：
     * 加了就与云端所有历史版本名对不上，会触发一次全库重传。要改公式必须配一次迁移。
     */
    fun aggregateHashes(pairs: List<Pair<String, String>>): String {
        val joined = pairs.sortedBy { it.first }.joinToString("") { it.first + ":" + it.second }
        return sha256Hex(joined.encodeToByteArray())
    }

    /**
     * 带内容的聚合，**只为测试与小样例保留**：生产路径一律走 [aggregateHashes]。
     * 留着它是因为测试构造期望值时手上有字节，比先造一批叶子更直观。
     */
    fun aggregate(files: List<Pair<String, ByteArray>>): String =
        aggregateHashes(files.map { it.first to sha256Hex(it.second) })

    /**
     * 递归收集目录下的文件事实（不含内容）；`null` = 某层读不到**或目录太深**（都不可当成空目录）。
     *
     * 早先这里超深时返回 `emptyList()`：那一支的文件既不进 checksum、也不进上传清单，
     * 于是"传了一半"会显示成"已同步"——界面说假话。返回 `null` 后整槽位判为"读不到"，
     * 本轮不传、下轮再试，用户看到的是待上传，而不是一个漂亮的错误结论。
     */
    suspend fun collectLeaves(
        fs: FileOps,
        root: String,
        prefix: String = "",
        depth: Int = 0,
    ): List<Leaf>? {
        if (depth > MAX_DEPTH) return null
        val entries = fs.list(root) ?: return null
        val out = mutableListOf<Leaf>()
        for (e in entries) {
            // 备份目录不参与 hash 也不上传。整目录自定义根本不该出现它（备份写在应用私有目录），
            // 但用户完全可能把一个普通根目录同时当成自定义根——那时 `savesync-bak/` 就在里面。
            // 把它算进 hash 的后果不是"多传几个字节"：每覆盖一次内容就变一次，
            // 于是每一轮都判成"改了"，云端版本无限膨胀
            if (SaveBackup.isBackupDir(e.name)) continue
            val rel = if (prefix.isEmpty()) e.name else "$prefix/${e.name}"
            if (e.isDirectory) {
                out += collectLeaves(fs, e.path, rel, depth + 1) ?: return null
            } else {
                val facts = facts(fs, e.path) ?: return null
                out += Leaf(rel, e.path, facts.size, facts.sha256)
            }
        }
        return out
    }

    /**
     * 递归收集 `(相对路径, 内容)`。**仅供测试替身**——它同时在内存里握着所有文件，
     * 正是 v1.53 要从生产路径上拿掉的那种形态。生产代码请用 [collectLeaves]。
     */
    fun collect(fs: FileOps, root: String, prefix: String = "", depth: Int = 0): List<Pair<String, ByteArray>>? {
        if (depth > MAX_DEPTH) return null
        val entries = fs.list(root) ?: return null
        val out = mutableListOf<Pair<String, ByteArray>>()
        for (e in entries) {
            if (SaveBackup.isBackupDir(e.name)) continue
            val rel = if (prefix.isEmpty()) e.name else "$prefix/${e.name}"
            if (e.isDirectory) {
                out += collect(fs, e.path, rel, depth + 1) ?: return null
            } else {
                val bytes = fs.readBytes(e.path) ?: return null
                out += rel to bytes
            }
        }
        return out
    }
}
