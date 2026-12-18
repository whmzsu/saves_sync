package dev.savesync.mobile.domain

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * 设备名归一化（v0.3.39）：上传到设备清单的名字、设置页保存的名字、横幅显示的名字
 * 必须走同一套清洗规则——否则「我看到的」与「别人看到的」会对不上。
 */
class DeviceNameTest {

    @Test
    fun `去首尾空白并折叠连续空白与控制字符`() {
        assertEquals("moto razr 2022", DeviceName.normalize("  moto   razr\t2022 \n"))
        assertEquals("我的 手机", DeviceName.normalize("我的\u0000手机"))
        assertEquals("", DeviceName.normalize("   \t\n "))
    }

    @Test
    fun `超过24字符截断且不劈开代理对`() {
        val long = "a".repeat(30)
        assertEquals(24, DeviceName.normalize(long).length)

        // 24 个字符里最后一个位置是 emoji 的高位代理：截到 23 而不是留下半个代理对
        val emoji = "😀" // 2 个 Char
        val raw = "x".repeat(23) + emoji + "tail"
        val got = DeviceName.normalize(raw)
        assertEquals(23, got.length)
        assertEquals("x".repeat(23), got)
    }

    @Test
    fun `自定义名优先 空白时回落到系统机型名`() {
        assertEquals("书桌主机", DeviceName.resolve("书桌主机", "moto razr 2022"))
        assertEquals("moto razr 2022", DeviceName.resolve("", "moto razr 2022"))
        assertEquals("moto razr 2022", DeviceName.resolve("   ", "moto razr 2022"))
        assertEquals("moto razr 2022", DeviceName.resolve(null, "moto razr 2022"))
    }

    @Test
    fun `两者都空时不编造名字`() {
        assertEquals("", DeviceName.resolve("", ""))
        assertEquals("", DeviceName.resolve(null, "   "))
    }

    @Test
    fun `展示时超长截断加省略号 未超长原样`() {
        val long = "一二三四五六七八九十".repeat(3)
        assertEquals("一二三四五六七八九十一二三四五六七八九十一二三四…", DeviceName.display(long))
        assertEquals("moto razr 2022", DeviceName.display(" moto  razr 2022 "))
        assertEquals("", DeviceName.display("  "))
    }
}
