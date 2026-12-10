package dev.savesync.mobile.sync

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * 周期归一化：旧版本/手改数据库写进的非法值不能让整个引擎卡死或静默关闭同步。
 * `0` 是"关"的合法值，不能被当成非法值回落到 10。
 */
class SettingsStoreTest {

    @Test
    fun `合法周期原样保留`() {
        listOf(0, 5, 10, 30, 60).forEach {
            assertEquals(it, SettingsStore.normalizePeriod(it))
        }
    }

    @Test
    fun `非法周期回落默认 10`() {
        listOf(-1, 1, 3, 15, 999, Int.MAX_VALUE).forEach {
            assertEquals(SettingsStore.DEFAULT_PERIOD_MINUTES, SettingsStore.normalizePeriod(it))
        }
    }

    @Test
    fun `零是关不是非法值`() {
        assertEquals(0, SettingsStore.normalizePeriod(0))
        assertEquals(0, SettingsStore.ALLOWED_PERIODS.first())
    }
}
