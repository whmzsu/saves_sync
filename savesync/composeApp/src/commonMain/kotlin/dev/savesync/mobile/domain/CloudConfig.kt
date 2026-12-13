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
    /**
     * 上次数云端时，有**两份以上不同内容**的槽位数（v1.76）；**-1 = 从未量过**。
     *
     * 与 [remoteCount] 同一时刻、同一次遍历得到（`DavVersionCounter.stats`），所以
     * `connectedAt` 同时是这两个数的新鲜度。**-1 与 0 必须分开**：-1 是"不知道"，
     * 0 是"量过，没有冲突"——把不知道写成 0，主页就永远不会提示这件事。
     */
    val conflictSlots: Int = -1,
    /**
     * 上次成功清扫 `_trash/` 的时刻（v1.57）；0 = 从没扫过。
     *
     * 放在云配置里而不是另开一张表：它描述的是"这个云盘上的家务进度"，
     * 断开/换服务器时跟着配置一起清掉才是对的——换了云端还沿用旧时间戳，
     * 新云盘的回收站会白等一天。代价是配置页每保存一次都会归零、下一轮同步多扫一次，
     * 这个方向的错法（多扫一次）可以接受，反方向（换服务器后 24 小时不扫）不行。
     */
    val trashSweptAt: Long = 0L,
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
        "${PREFIX}conflictSlots", "${PREFIX}trashSweptAt",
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
        put("${PREFIX}conflictSlots", c.conflictSlots.toString())
        put("${PREFIX}trashSweptAt", c.trashSweptAt.toString())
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
            conflictSlots = map["${PREFIX}conflictSlots"]?.toIntOrNull() ?: -1,
            trashSweptAt = map["${PREFIX}trashSweptAt"]?.toLongOrNull() ?: 0L,
        )
    }

    private fun bool(b: Boolean) = if (b) "1" else "0"
    private fun String.toBool() = this == "1" || equals("true", ignoreCase = true)
}
