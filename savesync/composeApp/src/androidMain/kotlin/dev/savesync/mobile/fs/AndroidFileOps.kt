package dev.savesync.mobile.fs

import java.io.File
import java.io.FileInputStream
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

    override fun removeTree(path: String): Boolean = try {
        File(path).deleteRecursively()
    } catch (_: Throwable) {
        false
    }

    /** 流式复制：一次只在内存里放一块缓冲区，与文件大小无关。 */
    override fun copyFile(from: String, to: String): Boolean {
        val src = File(from)
        if (!src.isFile) return false
        var ok = false
        try {
            FileInputStream(src).use { input ->
                FileOutputStream(File(to)).use { out ->
                    val buf = ByteArray(FileOps.CHUNK)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        if (n > 0) out.write(buf, 0, n)
                    }
                    out.flush()
                    out.fd.sync()
                }
            }
            ok = true
        } catch (_: Throwable) {
            ok = false
        }
        if (!ok) {
            delete(to)
            return false
        }
        // 保留源文件的修改时间（v0.3.44）：恢复写回的是"那一份存档"，不是新文件。
        // 失败（平台/文件系统拒绝）不影响内容已复制成功。
        val t = src.lastModified()
        if (t > 0) File(to).setLastModified(t)
        return true
    }

    override fun lastModified(path: String): Long = try {
        File(path).lastModified()
    } catch (_: Throwable) {
        0L
    }

    /**
     * 改文件 mtime。**Android 7.x 的共享存储（旧 FUSE/sdcardfs）会拒绝 utimes**：
     * MI MAX（7.0）实测 `File.setLastModified` 返回 false，mtime 停在写入时刻；
     * Android 14（razr）实测允许。失败只返回 false，由调用方"尽力而为"，不影响内容。
     */
    override fun setLastModified(path: String, millis: Long): Boolean = try {
        millis > 0L && File(path).setLastModified(millis)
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

    // ── 流式（v1.53）──────────────────────────────────────────────────────────

    override suspend fun streamRead(
        path: String,
        chunkSize: Int,
        onChunk: suspend (ByteArray, Int) -> Unit,
    ): Boolean {
        val input = try {
            FileInputStream(File(path))
        } catch (_: Throwable) {
            return false
        }
        try {
            // 缓冲区复用：整目录校验时它会被几百个文件共用，每文件新申请一次等于把
            // "省下来的峰值"又还回去一部分
            val buf = ByteArray(chunkSize)
            while (true) {
                val n = try {
                    input.read(buf)
                } catch (_: Throwable) {
                    return false
                }
                if (n < 0) return true
                if (n > 0) onChunk(buf, n) // 不 catch：上游（网络）的失败必须原样抛
            }
        } finally {
            try {
                input.close()
            } catch (_: Throwable) {
                // 关闭失败不影响已经读到的内容
            }
        }
    }

    override suspend fun streamWrite(path: String, onWrite: suspend (ChunkSink) -> Unit) {
        val out = try {
            FileOutputStream(File(path))
        } catch (e: Throwable) {
            throw IllegalStateException("写入失败：$path", e)
        }
        var done = false
        try {
            onWrite(object : ChunkSink {
                override suspend fun write(bytes: ByteArray, offset: Int, length: Int) {
                    // 这里写失败就是磁盘的事（满 / 只读 / 路径没了），抛出去由上层归类
                    out.write(bytes, offset, length)
                }
            })
            out.flush()
            // 与 writeBytes 一样强制落盘：恢复流程紧接着就要读回本地做二次校验，
            // 只留在页缓存里的话，"读回来的"其实还是内存里那份，校验就失去了意义
            out.fd.sync()
            done = true
        } finally {
            try {
                out.close()
            } catch (_: Throwable) {
                // 已经 sync 过，close 失败不影响数据的完整性
            }
            if (!done) delete(path)
        }
    }

    /**
     * 同目录下优先用 `renameTo`：原子，不会出现"目标存在但只有半截"。
     * 跨文件系统（极少数，例如临时目录被放到另一个挂载点）时退回复制 + 删除；
     * 源不是文件（例如目录）时直接失败——目录移动不是本方法要做的事。
     */
    override fun move(from: String, to: String): Boolean = try {
        val src = File(from)
        val dst = File(to)
        if (!src.isFile) {
            false
        } else {
            val parent = dst.parentFile
            if (parent != null && !parent.isDirectory && !mkdirs(to.substringBeforeLast('/'))) {
                false
            } else {
                if (dst.exists()) dst.delete()
                if (src.renameTo(dst)) {
                    true
                } else {
                    val t = src.lastModified()
                    val bytes = src.readBytes()
                    if (writeBytes(to, bytes)) {
                        if (t > 0) dst.setLastModified(t)
                        src.delete()
                        true
                    } else {
                        false
                    }
                }
            }
        }
    } catch (_: Throwable) {
        false
    }
}
