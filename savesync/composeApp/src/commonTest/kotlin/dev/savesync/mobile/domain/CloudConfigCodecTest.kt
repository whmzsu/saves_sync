package dev.savesync.mobile.domain

import dev.savesync.mobile.spi.BackendCapabilities
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CloudConfigCodecTest {

    private val config = CloudConfig(
        presetId = "nextcloud",
        baseUrl = "https://cloud.example.com/remote.php/dav/files/alice/",
        username = "alice",
        capabilities = BackendCapabilities(
            atomicWrite = true,
            serverLock = false,
            versionHistory = false,
            serverMerge = false,
            offlineQueue = false,
        ),
        conditionalWrite = true,
        remoteCount = 37,
        connectedAt = 1_797_000_000_000L,
        trashSweptAt = 1_797_000_123_456L,
    )

    @Test
    fun `roundtrip 全部字段无损`() {
        val restored = CloudConfigCodec.fromMap(CloudConfigCodec.toMap(config))
        assertEquals(config, restored)
    }

    @Test
    fun `未配置时返回 null`() {
        assertNull(CloudConfigCodec.fromMap(emptyMap()))
        assertNull(CloudConfigCodec.fromMap(mapOf("other" to "x")))
    }

    @Test
    fun `configured 打开但地址为空 视为无效`() {
        assertNull(CloudConfigCodec.fromMap(mapOf(CloudConfigCodec.KEY_CONFIGURED to "1")))
    }

    @Test
    fun `缺能力字段时回落为不支持 不崩溃`() {
        val map = mapOf(
            CloudConfigCodec.KEY_CONFIGURED to "1",
            "cloud.baseUrl" to "https://x/dav/",
        )
        val c = CloudConfigCodec.fromMap(map)!!
        assertEquals(false, c.capabilities.atomicWrite)
        assertEquals(false, c.capabilities.serverLock)
        assertEquals(false, c.conditionalWrite)
        assertEquals(-1, c.remoteCount)
        assertEquals("other", c.presetId)
    }

    @Test
    fun `编码结果不含密码 也不含明文凭据`() {
        val map = CloudConfigCodec.toMap(config)
        assertTrue(map.values.none { it.contains("password", ignoreCase = true) })
        assertEquals(13, map.size)
    }

    @Test
    fun `缺清扫时间时回落为 0 而不是拖垮配置`() {
        // 老版本装过 App 的用户，库里没有这个键：必须当成"从没扫过"，而不是解析失败丢掉整份配置
        val map = CloudConfigCodec.toMap(config).toMutableMap()
        map.remove("cloud.trashSweptAt")
        assertEquals(0L, CloudConfigCodec.fromMap(map)!!.trashSweptAt)
    }

    @Test
    fun `ALL_KEYS 覆盖 toMap 的全部字段`() {
        assertTrue(CloudConfigCodec.ALL_KEYS.containsAll(CloudConfigCodec.toMap(config).keys))
    }
}
