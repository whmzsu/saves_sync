package dev.savesync.mobile.testing

import dev.savesync.mobile.fs.EntryKind
import dev.savesync.mobile.fs.FileOps
import dev.savesync.mobile.fs.FsEntry

/**
 * 内存文件系统：适配器测试的夹具。
 *
 * 与 `RootValidatorTest` 里那个 `FakeFs` 的区别：那个只关心"写失败 / 读回不一致"这类**探针路径**，
 * 这个要能建任意深度的目录树、算目录大小与最新 mtime，因为适配器的 `identify` 就是靠这两项。
 */
class MemoryFs : FileOps {

    val dirs = linkedSetOf<String>()
    val files = mutableMapOf<String, ByteArray>()

    init {
        dirs += "/"
    }

    fun mkdir(path: String): MemoryFs {
        var cur = ""
        for (seg in path.trim('/').split('/')) {
            cur = "$cur/$seg"
            dirs += cur
        }
        return this
    }

    fun write(path: String, bytes: ByteArray, mtime: Long = 0L): MemoryFs {
        mkdir(path.substringBeforeLast('/', ""))
        files[path] = bytes
        mtimes[path] = mtime
        return this
    }

    fun writeText(path: String, text: String, mtime: Long = 0L): MemoryFs =
        write(path, text.encodeToByteArray(), mtime)

    private val mtimes = mutableMapOf<String, Long>()

    override fun canonical(path: String): String {
        val segs = ArrayDeque<String>()
        for (s in path.replace(Regex("/+"), "/").split('/')) {
            when (s) {
                "", "." -> Unit
                ".." -> if (segs.isNotEmpty()) segs.removeLast()
                else -> segs.addLast(s)
            }
        }
        return "/" + segs.joinToString("/")
    }

    override fun kind(path: String): EntryKind = when {
        files.containsKey(path) -> EntryKind.FILE
        dirs.contains(path) -> EntryKind.DIRECTORY
        else -> EntryKind.MISSING
    }

    override fun mkdirs(path: String): Boolean {
        val parent = path.substringBeforeLast('/', "")
        if (!dirs.contains(parent)) return false
        dirs += path
        return true
    }

    override fun writeBytes(path: String, bytes: ByteArray): Boolean {
        if (!dirs.contains(path.substringBeforeLast('/', ""))) return false
        files[path] = bytes.copyOf()
        mtimes[path] = 0
        return true
    }

    override fun readBytes(path: String): ByteArray? = files[path]

    /**
     * 与安卓一致：**非空目录删不掉**（`File.delete()` 不是 `rm -rf`）。
     * 之前这里只要目录在集合里就移除，等于让假文件系统比真机宽容——
     * `SaveBackup` 的"旧备份清理"就是这样被测试放过的。
     */
    override fun delete(path: String): Boolean {
        files.remove(path)?.let { return true }
        if (!dirs.contains(path)) return false
        val prefix = "$path/"
        val nonEmpty = files.keys.any { it.startsWith(prefix) } || dirs.any { it != path && it.startsWith(prefix) }
        if (nonEmpty) return false
        return dirs.remove(path)
    }

    override fun list(path: String): List<FsEntry>? {
        if (!dirs.contains(path)) return null
        val prefix = if (path == "/") "/" else "$path/"
        return (files.keys + dirs).asSequence()
            .filter { it != path && it.startsWith(prefix) }
            // 只列直接子项：适配器按一层一层扫，递归由它自己控制
            .filter { it.removePrefix(prefix).contains('/').not() }
            .map { p ->
                FsEntry(
                    path = p,
                    name = p.removePrefix(prefix),
                    isDirectory = dirs.contains(p),
                    size = files[p]?.size?.toLong() ?: 0L,
                    lastModified = mtimes[p] ?: 0L,
                )
            }
            .toList()
    }

    override fun lastModified(path: String): Long = mtimes[path] ?: 0L

    override fun setLastModified(path: String, millis: Long): Boolean {
        if (!files.containsKey(path) && !dirs.contains(path)) return false
        mtimes[path] = millis
        return true
    }
}
