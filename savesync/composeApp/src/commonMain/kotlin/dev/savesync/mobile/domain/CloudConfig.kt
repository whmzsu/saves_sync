package dev.savesync.mobile.domain

import dev.savesync.mobile.spi.BackendCapabilities

/**
 * 云盘连接配置（意愿表 app_setting 的一部分，架构 §9.1）。
 *
 * **不含密码**：密码只以密文形式存 Keystore 加密后的存储（[dev.savesync.mobile.spi.CredentialStore]），
 * 明文既不进这张表，也不进日志。这里只存"连哪个地址、用什么账号、探到什么能力"。
 */
data class CloudConfig(
    val presetId: String,
    val baseUrl: String,
    val username: String,
    val capabilities: BackendCapabilities,
    /** 条件写是否被服务端支持；首版不发送条件请求，仅用于排障与文案。 */
    val conditionalWrite: Boolean,
    /** 上次测试连接时数到的云端存档数；-1 = 未统计。 */
    val remoteCount: Int,
    val connectedAt: Long,
)

/**
 * 配置与 app_setting 键值之间的纯编解码。
 *
 * 逐字段存成独立行，而不是把整个对象塞进一个 JSON —— 后者要给 KMP 引入序列化依赖，
 * 且改字段就要处理旧 JSON 兼容。这里每个字段一个 key，缺字段回落默认值，天然向前兼容。
 *
 * 单测在 commonTest 直接验证，Android 端 store 只负责把这些键值写进表。
 */
object CloudConfigCodec {

    const val KEY_CONFIGURED = "cloud.configured"
    private const val PREFIX = "cloud."

    /** 所有可能写过的 key，用于清空配置时逐行删除（避免残留旧字段误判已配置）。 */
    val ALL_KEYS: List<String> = listOf(
        KEY_CONFIGURED, "${PREFIX}presetId", "${PREFIX}baseUrl", "${PREFIX}username",
        "${PREFIX}cap.atomicWrite", "${PREFIX}cap.serverLock", "${PREFIX}cap.versionHistory",
        "${PREFIX}cap.serverMerge", "${PREFIX}cap.offlineQueue",
        "${PREFIX}conditionalWrite", "${PREFIX}remoteCount", "${PREFIX}connectedAt",
    )

    fun toMap(c: CloudConfig): Map<String, String> = buildMap {
        put(KEY_CONFIGURED, "1")
        put("${PREFIX}presetId", c.presetId)
        put("${PREFIX}baseUrl", c.baseUrl)
        put("${PREFIX}username", c.username)
        put("${PREFIX}cap.atomicWrite", bool(c.capabilities.atomicWrite))
        put("${PREFIX}cap.serverLock", bool(c.capabilities.serverLock))
        put("${PREFIX}cap.versionHistory", bool(c.capabilities.versionHistory))
        put("${PREFIX}cap.serverMerge", bool(c.capabilities.serverMerge))
        put("${PREFIX}cap.offlineQueue", bool(c.capabilities.offlineQueue))
        put("${PREFIX}conditionalWrite", bool(c.conditionalWrite))
        put("${PREFIX}remoteCount", c.remoteCount.toString())
        put("${PREFIX}connectedAt", c.connectedAt.toString())
    }

    fun fromMap(map: Map<String, String>): CloudConfig? {
        if (map[KEY_CONFIGURED] != "1") return null
        val baseUrl = map["${PREFIX}baseUrl"] ?: return null
        if (baseUrl.isBlank()) return null
        return CloudConfig(
            presetId = map["${PREFIX}presetId"] ?: "other",
            baseUrl = baseUrl,
            username = map["${PREFIX}username"] ?: "",
            capabilities = dev.savesync.mobile.spi.BackendCapabilities(
                atomicWrite = map["${PREFIX}cap.atomicWrite"]?.toBool() ?: false,
                serverLock = map["${PREFIX}cap.serverLock"]?.toBool() ?: false,
                versionHistory = map["${PREFIX}cap.versionHistory"]?.toBool() ?: false,
                serverMerge = map["${PREFIX}cap.serverMerge"]?.toBool() ?: false,
                offlineQueue = map["${PREFIX}cap.offlineQueue"]?.toBool() ?: false,
            ),
            conditionalWrite = map["${PREFIX}conditionalWrite"]?.toBool() ?: false,
            remoteCount = map["${PREFIX}remoteCount"]?.toIntOrNull() ?: -1,
            connectedAt = map["${PREFIX}connectedAt"]?.toLongOrNull() ?: 0L,
        )
    }

    private fun bool(b: Boolean) = if (b) "1" else "0"
    private fun String.toBool() = this == "1" || equals("true", ignoreCase = true)
}
