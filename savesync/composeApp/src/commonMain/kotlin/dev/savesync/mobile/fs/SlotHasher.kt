package dev.savesync.mobile.fs

import dev.savesync.mobile.domain.ResourceRef
import dev.savesync.mobile.domain.SaveSlot
import dev.savesync.mobile.domain.SlotKind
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

    fun short(checksum: String): String = checksum.take(SHORT).lowercase()

    /** 单文件完整 checksum；`null` = 读不到（不存在或无权限）。 */
    fun file(fs: FileOps, path: String): String? = fs.readBytes(path)?.let { sha256Hex(it) }

    /** 按槽位形态算完整 checksum；`null` = 读不到（绝不能当成"空内容"）。 */
    fun checksumOf(fs: FileOps, slot: SaveSlot): String? = when (slot.kind) {
        SlotKind.FILE -> (slot.localRef as? ResourceRef.FsPath)?.path?.let { file(fs, it) }
        SlotKind.DIRECTORY -> (slot.localRef as? ResourceRef.FsPath)?.path?.let { directory(fs, it) }
    }

    /** 目录槽位完整 checksum；`null` = 目录读不到或其中有文件读不到。 */
    fun directory(fs: FileOps, root: String): String? {
        val files = collect(fs, root) ?: return null
        if (files.isEmpty()) return null
        return aggregate(files)
    }

    /**
     * 目录聚合：**上传与巡检共用**。`files` 是 `(相对路径, 内容)`，相对路径以 `/` 分隔。
     * 排序 + 拼接的写法与 `WebDavBackend.upload` 原实现保持完全一致（v1.13 起）。
     */
    fun aggregate(files: List<Pair<String, ByteArray>>): String {
        val joined = files.sortedBy { it.first }.joinToString("") { it.first + ":" + sha256Hex(it.second) }
        return sha256Hex(joined.encodeToByteArray())
    }

    /**
     * 递归收集目录下 `(相对路径, 内容)`；`null` = 某层读不到**或目录太深**（都不可当成空目录）。
     *
     * 早先这里超深时返回 `emptyList()`：那一支的文件既不进 checksum、也不进上传清单，
     * 于是"传了一半"会显示成"已同步"——界面说假话。返回 `null` 后整槽位判为"读不到"，
     * 本轮不传、下轮再试，用户看到的是待上传，而不是一个漂亮的错误结论。
     */
    fun collect(fs: FileOps, root: String, prefix: String = "", depth: Int = 0): List<Pair<String, ByteArray>>? {
        if (depth > MAX_DEPTH) return null
        val entries = fs.list(root) ?: return null
        val out = mutableListOf<Pair<String, ByteArray>>()
        for (e in entries) {
            // 备份目录不参与 hash 也不上传。整目录自定义根本不该出现它（备份写在应用私有目录），
            // 但用户完全可能把一个普通根目录同时当成自定义根——那时 `savesync-bak/` 就在里面。
            // 把它算进 hash 的后果不是"多传几个字节"：每覆盖一次内容就变一次，
            // 于是每一轮都判成"改了"，云端版本无限膨胀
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
