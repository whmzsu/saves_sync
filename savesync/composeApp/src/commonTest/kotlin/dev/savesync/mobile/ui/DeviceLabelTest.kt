package dev.savesync.mobile.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 本机 ID 展示口径的单测。核心是"完整 ID → 短 ID"和云端版本列表用同一套规则，
 * 否则"本机"标记永远标不出来（这正是最容易写错、且肉眼不易发现的地方）。
 */
class DeviceLabelTest {

    private val full = "da1b2c3d4" // d + 8 hex（DeviceId 的真实格式，共 9 字符）
    private val short = "da1b2c3d" // 前 8 位，与云端版本 device8 一致

    @Test
    fun `完整 ID 转成与云端版本一致的 8 位短 ID`() {
        assertEquals(short, DeviceLabel.shortId(full))
    }

    @Test
    fun `空 ID 不产生短 ID 也不标记任何版本`() {
        assertEquals("", DeviceLabel.shortId(""))
        assertFalse(DeviceLabel.isLocal(short, ""))
        assertEquals("来自另一台设备（$short）", DeviceLabel.sourceSuffix(short, ""))
    }

    @Test
    fun `云端短 ID 与本机一致时判为本机版本`() {
        assertTrue(DeviceLabel.isLocal(short, full))
    }

    @Test
    fun `别的设备版本不判为本机`() {
        assertFalse(DeviceLabel.isLocal("bbbbbbbb", full))
        assertFalse(DeviceLabel.isLocal("da1b2c3d4", full), "完整 ID 不该拿去和短 ID 比也能匹配")
    }

    @Test
    fun `本机版本直说本机 其它版本说另一台设备`() {
        // 十六进制认不出"这是不是我这台刚存的"——挑版本时这个判断是硬需求
        assertEquals("来自本机", DeviceLabel.sourceSuffix(short, full))
        assertEquals("来自另一台设备（bbbbbbbb）", DeviceLabel.sourceSuffix("bbbbbbbb", full))
        assertEquals("来自另一台设备", DeviceLabel.sourceSuffix("", full), "没记设备时不要印一对空括号")
    }

    @Test
    fun `带连字符的完整 ID 归一后仍能识别本机`() {
        // 保守场景：若上游传入带分隔符的 device，shortId 会 filter 掉非字母数字
        assertTrue(DeviceLabel.isLocal(short, "d-a1b2c3-d4"))
    }
}
