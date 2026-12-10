package dev.savesync.mobile.util

/**
 * 少量平台相关的基础能力。commonMain 里不许出现 `java.*`（架构 §9），所以走 expect/actual。
 */

/** SHA-256 十六进制小写。**唯一**允许的 checksum 算法（§16.2 第 6 条）。 */
expect fun sha256Hex(bytes: ByteArray): String

/** `yyyyMMdd'T'HHmmss'Z'`（UTC），`versionKey` 的时间段。 */
expect fun utcCompact(millis: Long): String

/** [utcCompact] 的逆运算；非法输入返回 0（调用方用 versionKey 解析出来的时间只作排序参考）。 */
expect fun utcParseCompact(compact: String): Long

/** HTTP 日期（`Tue, 10 Dec 2026 05:03:01 GMT`）→ epoch millis；解析不了返回 null。 */
expect fun parseHttpDate(raw: String): Long?
