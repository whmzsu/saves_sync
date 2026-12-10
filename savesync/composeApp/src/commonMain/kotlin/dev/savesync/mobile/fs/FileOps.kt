package dev.savesync.mobile.fs

/**
 * 文件系统抽象（架构 §9 依赖检查：`sync/` 与 `domain/` 不许出现 `java.io.File`）。
 *
 * 为什么另开一个接口而不是塞进三个 SPI：SPI 签名已冻结（§16.2 第 2 条），
 * 而文件操作不是"模拟器 / 存储 / 平台"三者的能力，是引擎自己要走的路。
 *
 * **所有方法都不抛异常**，用返回值表达失败。原因见 §6.6：安卓上"无权限"经常表现为
 * 静默失败（`list` 返回空、写入丢字节），异常反而不是可靠的信号源。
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

    /** `null` = 目录不可读（**不是**"目录为空"）。这个区分是无权限场景的唯一线索。 */
    fun list(path: String): List<FsEntry>?

    fun readText(path: String, maxBytes: Int = DEFAULT_TEXT_LIMIT): String? {
        val bytes = readBytes(path) ?: return null
        if (bytes.size > maxBytes) return null
        return bytes.decodeToString()
    }

    companion object {
        const val DEFAULT_TEXT_LIMIT: Int = 64 * 1024
    }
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
