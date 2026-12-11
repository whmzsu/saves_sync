package dev.savesync.mobile.util

import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

private val COMPACT = SimpleDateFormat("yyyyMMdd'T'HHmmss'Z'", Locale.US).apply {
    timeZone = TimeZone.getTimeZone("UTC")
}

private val HTTP_DATE = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US).apply {
    timeZone = TimeZone.getTimeZone("UTC")
}

private fun bytesToHex(digest: ByteArray): String {
    val sb = StringBuilder(digest.size * 2)
    for (b in digest) {
        val v = b.toInt() and 0xFF
        sb.append("0123456789abcdef"[v shr 4])
        sb.append("0123456789abcdef"[v and 0x0F])
    }
    return sb.toString()
}

actual fun sha256Hex(bytes: ByteArray): String =
    bytesToHex(MessageDigest.getInstance("SHA-256").digest(bytes))

/**
 * 增量摘要。`MessageDigest` 本身是线程安全边界之外的对象，**每次 new 一个**，
 * 不要做成单例——两个槽位并行校验时共用实例会算出两者的混合哈希，且不报错。
 */
actual class Sha256Digest actual constructor() {
    private val md: MessageDigest = MessageDigest.getInstance("SHA-256")

    actual fun update(bytes: ByteArray, offset: Int, length: Int) = md.update(bytes, offset, length)

    actual fun hex(): String = bytesToHex(md.digest())
}

actual fun utcCompact(millis: Long): String = synchronized(COMPACT) { COMPACT.format(Date(millis)) }

actual fun utcParseCompact(compact: String): Long = try {
    synchronized(COMPACT) { COMPACT.parse(compact)?.time ?: 0L }
} catch (_: Throwable) {
    0L
}

actual fun parseHttpDate(raw: String): Long? = try {
    synchronized(HTTP_DATE) { HTTP_DATE.parse(raw.trim())?.time }
} catch (_: Throwable) {
    null
}
