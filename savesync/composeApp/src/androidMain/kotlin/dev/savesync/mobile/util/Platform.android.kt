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

actual fun sha256Hex(bytes: ByteArray): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
    val sb = StringBuilder(digest.size * 2)
    for (b in digest) {
        val v = b.toInt() and 0xFF
        sb.append("0123456789abcdef"[v shr 4])
        sb.append("0123456789abcdef"[v and 0x0F])
    }
    return sb.toString()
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
