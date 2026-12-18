package dev.savesync.mobile.net

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SlotTimesTest {

    @Test
    fun `往返保留相对路径与毫秒时间`() {
        val entries = mapOf(
            "PARAM.SFO" to 1_600_000_000_000L,
            "sub/存档~1.sav" to 1_500_000_000_123L,
        )
        assertEquals(entries, SlotTimes.decode(SlotTimes.encode(entries)))
    }

    @Test
    fun `单文件槽位用空键表示`() {
        val entries = mapOf(SlotTimes.SINGLE_KEY to 1_700_000_000_000L)
        val text = SlotTimes.encode(entries)
        assertTrue(text.contains("1700000000000\t\n"), "单文件行必须是 <毫秒> + 制表符：$text")
        assertEquals(entries, SlotTimes.decode(text))
    }

    @Test
    fun `排序后输出 同样内容逐字节一致`() {
        val expected = "${SlotTimes.HEADER}\n1\ta\n2\tb\n"
        assertEquals(expected, SlotTimes.encode(mapOf("b" to 2L, "a" to 1L)))
        assertEquals(expected, SlotTimes.encode(mapOf("a" to 1L, "b" to 2L)))
    }

    @Test
    fun `缺失或坏掉的时间表当作空表 不抛异常`() {
        assertTrue(SlotTimes.decode("").isEmpty())
        assertTrue(SlotTimes.decode("not a table\n1\ta").isEmpty())
        assertTrue(SlotTimes.decode("${SlotTimes.HEADER}\nabc\tx\n-5\tx\n\tfoo\n").isEmpty())
    }
}
