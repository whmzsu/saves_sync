package dev.savesync.mobile.util

/**
 * 少量平台相关的基础能力。commonMain 里不许出现 `java.*`（架构 §9），所以走 expect/actual。
 */

/** SHA-256 十六进制小写。**唯一**允许的 checksum 算法（§16.2 第 6 条）。 */
expect fun sha256Hex(bytes: ByteArray): String

/**
 * 增量 SHA-256（v1.53）。
 *
 * 存在的唯一理由：checksum 必须能在**不把文件读成一整块**的前提下算出。
 * 改造前 `sha256Hex(bytes)` 要求调用方先 `readBytes()`，于是"校验一个 200MB 目录"
 * 等价于"把 200MB 驻留进堆"——`largeHeap` 只是把天花板抬高，没有改变峰值与数据量成正比这件事。
 *
 * 用法固定为 `update(...)` 若干次 + 一次 [hex]。**只允许调一次 [hex]**：
 * 现行实现收尾时会重置摘要状态，第二次调用拿到的是空串的哈希。
 */
expect class Sha256Digest() {
    fun update(bytes: ByteArray, offset: Int, length: Int)
    fun hex(): String
}

/** `yyyyMMdd'T'HHmmss'Z'`（UTC），`versionKey` 的时间段。 */
expect fun utcCompact(millis: Long): String

/** [utcCompact] 的逆运算；非法输入返回 0（调用方用 versionKey 解析出来的时间只作排序参考）。 */
expect fun utcParseCompact(compact: String): Long

/** HTTP 日期（`Tue, 10 Dec 2026 05:03:01 GMT`）→ epoch millis；解析不了返回 null。 */
expect fun parseHttpDate(raw: String): Long?
