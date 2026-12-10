package dev.savesync.mobile.fs

import java.io.File
import java.io.FileOutputStream

/**
 * `FileOps` 的安卓实现。整个工程里**只有这里**出现 `java.io.File`（架构 §9 依赖检查）。
 */
class AndroidFileOps : FileOps {

    override fun canonical(path: String): String = try {
        File(path).canonicalPath
    } catch (_: Throwable) {
        File(path).absolutePath
    }

    /**
     * 注意 `exists()` 在无权限时返回 `false`（`stat` 被拒），所以 `MISSING` 同时包含
     * "真不存在"和"看不见"两种。这个歧义只能靠上层"写探针"消解，不能在这里猜。
     */
    override fun kind(path: String): EntryKind {
        val f = File(path)
        return when {
            !f.exists() -> EntryKind.MISSING
            !f.canRead() -> EntryKind.UNREADABLE
            f.isDirectory -> EntryKind.DIRECTORY
            else -> EntryKind.FILE
        }
    }

    /**
     * 只允许"父目录已存在时建最后一级"（§6.4.2 第 1 步）。
     * 不用 `File.mkdirs()`：它会把整条路径都建出来，用户少打一个字符就会凭空造出一串目录，
     * 然后同步 0 条、界面一切正常——正是这轮要防的那种失败。
     */
    override fun mkdirs(path: String): Boolean = try {
        val f = File(path)
        when {
            f.isDirectory -> true
            else -> {
                val parent = f.parentFile
                parent != null && parent.isDirectory && (f.mkdir() || f.isDirectory)
            }
        }
    } catch (_: Throwable) {
        false
    }

    override fun writeBytes(path: String, bytes: ByteArray): Boolean = try {
        FileOutputStream(File(path)).use { out ->
            out.write(bytes)
            out.flush()
            // 探针要证明"真的落到盘上"，所以强制 sync；不 sync 时读回走的是页缓存，
            // 会把"只读文件系统上的假成功"判成成功
            out.fd.sync()
        }
        true
    } catch (_: Throwable) {
        false
    }

    override fun readBytes(path: String): ByteArray? = try {
        File(path).readBytes()
    } catch (_: Throwable) {
        null
    }

    override fun delete(path: String): Boolean = try {
        File(path).delete()
    } catch (_: Throwable) {
        false
    }

    override fun list(path: String): List<FsEntry>? {
        val f = File(path)
        val children = try {
            f.listFiles()
        } catch (_: Throwable) {
            null
        } ?: return null
        return children.map {
            FsEntry(
                path = it.absolutePath,
                name = it.name,
                isDirectory = it.isDirectory,
                size = it.length(),
                lastModified = it.lastModified(),
            )
        }
    }
}
