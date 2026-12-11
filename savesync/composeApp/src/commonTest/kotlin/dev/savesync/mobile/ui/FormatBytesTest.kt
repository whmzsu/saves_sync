package dev.savesync.mobile.ui

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * 占用数字的呈现（v1.40）。
 *
 * 规则写死在这里：同一个字节数在设置页两处显示成 `1.2 MB` 和 `1.18 MB`，
 * 用户会以为其中一个是错的。
 */
class FormatBytesTest {

    @Test
    fun `小于 1KB 显示字节`() {
        assertEquals("0 B", formatBytes(0))
        assertEquals("0 B", formatBytes(-5))
        assertEquals("7 B", formatBytes(7))
        assertEquals("1023 B", formatBytes(1023))
    }

    @Test
    fun `按 1024 进位 且只有一位小数`() {
        assertEquals("1.0 KB", formatBytes(1024))
        assertEquals("1.2 KB", formatBytes(1234))
        assertEquals("1.0 MB", formatBytes(1024L * 1024))
        assertEquals("2.5 MB", formatBytes((2.5 * 1024 * 1024).toLong()))
        assertEquals("1.0 GB", formatBytes(1024L * 1024 * 1024))
    }

    @Test
    fun `三位数不带小数 免得像精确值`() {
        assertEquals("999 KB", formatBytes(999L * 1024))
        assertEquals("100 MB", formatBytes(100L * 1024 * 1024))
    }

    @Test
    fun `备份时间戳翻成人话 且标出 UTC`() {
        // 2023-11-14 22:13:20 UTC = 1700000000000
        assertEquals("2023-11-14 22:13 UTC", formatBackupStamp(1_700_000_000_000))
        // 1970-01-01 00:00 = 0 → 不能显示成 1970 年，那是"时间未知"的伪装
        assertEquals("时间未知", formatBackupStamp(0))
        assertEquals("2026-12-11 14:40 UTC", formatBackupStamp(1_797_000_000_000))
    }
}
