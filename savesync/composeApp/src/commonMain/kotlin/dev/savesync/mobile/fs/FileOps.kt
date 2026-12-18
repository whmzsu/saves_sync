package dev.savesync.mobile.fs

/**
 * 文件系统抽象（架构 §9 依赖检查：`sync/` 与 `domain/` 不许出现 `java.io.File`）。
 *
 * 为什么另开一个接口而不是塞进三个 SPI：SPI 签名已冻结（§16.2 第 2 条），
 * 而文件操作不是"模拟器 / 存储 / 平台"三者的能力，是引擎自己要走的路。
 *
 * **除 `streamRead` / `streamWrite` 外所有方法都不抛异常**，用返回值表达失败。原因见 §6.6：
 * 安卓上"无权限"经常表现为静默失败（`list` 返回空、写入丢字节），异常反而不是可靠的信号源。
 * 那两个流式方法例外，因为它们的失败可能来自**上游**（网络），压成布尔会丢掉"到底哪一步坏了"。
 */
interface FileOps {

    /** 归一化路径：解析 `..`、重复斜杠、符号链接（`/sdcard` → `/storage/emulated/0`）。 */
    fun canonical(path: String): String

    fun kind(path: String): EntryKind

    fun mkdirs(path: String): Boolean

    /** 整文件覆盖写。**不做**临时名 + 改名——原子写是上层 `Writeback` 的职责（§5.4）。 */
    fun writeBytes(path: String, bytes: ByteArray): Boolean

    /** `null` = 读失败（不存在或无权限）。空数组是合法结果（0 字节文件）。 */
    fun readBytes(path: String): ByteArray?

    fun delete(path: String): Boolean

    /**
     * 递归删除（文件或整棵目录）。`true` = 目标已不存在。
     *
     * 和 [delete] 分开是因为后者在安卓上**删不掉非空目录**（`File.delete()` 不是 `rm -rf`）。
     * 下载临时区、坏版本清理要的正是"整棵删掉"，各调用方自己写递归既容易漏（
     * 漏一层就把残留留下），也没法在真机上走一次系统级删除。
     */
    fun removeTree(path: String): Boolean = when (kind(path)) {
        EntryKind.MISSING -> true
        EntryKind.FILE, EntryKind.UNREADABLE -> delete(path)
        EntryKind.DIRECTORY -> {
            val entries = list(path) ?: return false
            var ok = true
            for (e in entries) {
                // 不能用 `&&` 短路：一个子项删不掉不代表后面的不用删
                if (!removeTree(e.path)) ok = false
            }
            ok && delete(path)
        }
    }

    /**
     * 单文件复制（保留源）。父目录由调用方负责建。
     *
     * 放在这里而不是各处 `readBytes` + `writeBytes`，是因为"备份/写回"要做的是
     * **搬运**而不是**读内容**：后者要求整份文件先驻留内存，一个 200MB 的即时存档
     * 会让备份这一步直接 OOM（而备份失败就等于不能覆盖）。平台实现应为流式。
     *
     * **保留源的修改时间**（v0.3.44）：写回不是"新写一份文件"，而是把那一份原样放回去。
     * PPSSPP 等模拟器的存档列表日期读的就是文件 mtime（PPSSPP 读 `PARAM.SFO`），
     * 不保留的话每恢复一次，游戏里看到的保存时间就变成恢复时刻。备份 `.bak` 也走这里，
     * 所以回滚同样保时间。[setLastModified] 失败不影响复制结果（时间戳是尽力而为）。
     *
     * 失败时删除写了一半的目标文件并返回 `false`。
     */
    fun copyFile(from: String, to: String): Boolean {
        val bytes = readBytes(from) ?: return false
        if (writeBytes(to, bytes)) {
            val t = lastModified(from)
            if (t > 0) setLastModified(to, t)
            return true
        }
        delete(to)
        return false
    }

    /**
     * 文件/目录的最后修改时间（epoch millis）；拿不到（不存在 / 无权限 / 平台不支持）返回 0，
     * 与 [FsEntry.lastModified] 同义。默认 0 让只读替身不用逐个实现。
     */
    fun lastModified(path: String): Long = 0L

    /**
     * 设置最后修改时间（epoch millis）；`true` = 平台接受。默认不支持返回 `false`。
     *
     * 改造前安卓实现里只有调试自测用 `java.io.File.setLastModified`；现在恢复链要靠它
     * 把 `PARAM.SFO` 等文件的原始时间写回去（v0.3.44）。
     */
    fun setLastModified(path: String, millis: Long): Boolean = false

    /** `null` = 目录不可读（**不是**"目录为空"）。这个区分是无权限场景的唯一线索。 */
    fun list(path: String): List<FsEntry>?

    fun readText(path: String, maxBytes: Int = DEFAULT_TEXT_LIMIT): String? {
        val bytes = readBytes(path) ?: return null
        if (bytes.size > maxBytes) return null
        return bytes.decodeToString()
    }

    // ── 流式（v1.53）──────────────────────────────────────────────────────────
    //
    // 加这两个方法的原因只有一条：`readBytes` / `writeBytes` 的峰值与文件大小成正比。
    // 校验和上传下载都不需要"看见整份内容"，只需要按序过一遍，所以不该为此申请一块
    // 与文件同样大的堆。androidMain 的实现是真流式；下面两个默认实现退化成整块读写，
    // 只给测试替身用（它们的数据量在 KB 级，不值得为此各写一份）。

    /**
     * 分块读。返回 `false` = 打不开或读失败（与 `readBytes` 的 `null` 同义）。
     *
     * **这是本接口唯一会把异常抛出去的方法**，而且来自 [onChunk] 而不是文件本身：
     * 上传时 `onChunk` 是往网络通道写，那里的失败必须原样上抛（否则断网会被当成
     * "文件读不出来"，错误提示指错方向）。文件侧的失败仍然只用 `false` 表达。
     *
     * 调用方不得持有 [bytes]：同一块缓冲区会被反复复用。
     */
    suspend fun streamRead(
        path: String,
        chunkSize: Int = CHUNK,
        onChunk: suspend (ByteArray, Int) -> Unit,
    ): Boolean {
        val bytes = readBytes(path) ?: return false
        var off = 0
        while (off < bytes.size) {
            val n = minOf(chunkSize, bytes.size - off)
            // 回调约定是"从下标 0 起的 n 个字节"，所以这里要切一段出来
            onChunk(bytes.copyOfRange(off, off + n), n)
            off += n
        }
        return true
    }

    /**
     * 分块写：**覆盖**目标文件，[onWrite] 正常返回即代表写完（内部 flush + sync）。
     *
     * 失败**抛异常**，返回前删除半成品——半成品留在盘上比没有更糟，下一轮巡检会把它
     * 当成一份合法的、只是"内容变少了"的存档。不用布尔表达失败也是为了保真：
     * 下载时 [onWrite] 会从网络通道取数据，"磁盘写不进"和"网络断了"必须是两种错误，
     * 压成一个 `false` 就只能给用户一句含糊的"写入失败"。
     */
    suspend fun streamWrite(path: String, onWrite: suspend (ChunkSink) -> Unit) {
        val parts = ArrayList<ByteArray>()
        try {
            onWrite(object : ChunkSink {
                override suspend fun write(bytes: ByteArray, offset: Int, length: Int) {
                    parts += bytes.copyOfRange(offset, offset + length)
                }
            })
        } catch (e: Throwable) {
            delete(path)
            throw e
        }
        if (!writeBytes(path, join(parts))) {
            delete(path)
            throw IllegalStateException("写入失败：$path")
        }
    }

    /**
     * 改名/移动。**目标存在时覆盖**（下载先写临时名、校验通过再改名到这里）。
     * 默认实现是"读-写-删"，平台实现应优先用原子改名（同目录下 `rename` 不会出现半截文件）。
     */
    fun move(from: String, to: String): Boolean {
        if (from == to) return kind(from) == EntryKind.FILE
        val t = lastModified(from)
        val bytes = readBytes(from) ?: return false
        if (!writeBytes(to, bytes)) return false
        if (t > 0) setLastModified(to, t)
        delete(from)
        return true
    }

    companion object {
        const val DEFAULT_TEXT_LIMIT: Int = 64 * 1024

        /** 流式读的块大小。定在 64 KiB：太小则系统调用占比高，太大则单块就吃掉可观堆。 */
        const val CHUNK: Int = 64 * 1024
    }
}

/** [FileOps.streamWrite] 的写入端。只在这一个回调里有效，不要缓存。 */
interface ChunkSink {
    suspend fun write(bytes: ByteArray, offset: Int, length: Int)
}

/** 默认 [FileOps.streamWrite] 用：把分块拼回一整块（仅测试替身会走到这里）。 */
private fun join(parts: List<ByteArray>): ByteArray {
    val all = ByteArray(parts.sumOf { it.size })
    var at = 0
    for (p in parts) {
        p.copyInto(all, at)
        at += p.size
    }
    return all
}

enum class EntryKind {
    FILE,
    DIRECTORY,

    /** 路径不存在（可能是父目录不存在，也可能是不可见）。 */
    MISSING,

    /** 存在但当前身份读不到（权限不足 / 被 SELinux 挡住）。 */
    UNREADABLE,
}

data class FsEntry(
    val path: String,
    val name: String,
    val isDirectory: Boolean,
    val size: Long,
    /** epoch millis；平台拿不到时为 0（本地巡检会退化成"每次都比 checksum"）。 */
    val lastModified: Long,
)
