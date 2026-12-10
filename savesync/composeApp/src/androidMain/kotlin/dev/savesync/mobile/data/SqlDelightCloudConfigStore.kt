package dev.savesync.mobile.data

import dev.savesync.mobile.db.AppSettingQueries
import dev.savesync.mobile.domain.CloudConfig
import dev.savesync.mobile.domain.CloudConfigCodec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 云盘配置持久化：逐字段写 app_setting 表（架构 §9.1）。
 *
 * 密码**不进这里**——由 [dev.savesync.mobile.spi.CredentialStore] 管理。
 * 编解码是 commonMain 的纯函数，单测直接覆盖；这里只做表 I/O。
 * SQLDelight 的读写放到 IO 线程，避免卡首帧（M1 骨架报告 §5 的遗留项）。
 */
class SqlDelightCloudConfigStore(
    private val queries: AppSettingQueries,
) {
    suspend fun load(): CloudConfig? = withContext(Dispatchers.IO) {
        val rows = queries.selectAll().executeAsList()
        CloudConfigCodec.fromMap(rows.associate { it.key to it.value_ })
    }

    suspend fun save(config: CloudConfig) = withContext(Dispatchers.IO) {
        queries.transaction {
            CloudConfigCodec.toMap(config).forEach { (k, v) -> queries.put(k, v) }
        }
    }

    suspend fun clear() = withContext(Dispatchers.IO) {
        queries.transaction {
            CloudConfigCodec.ALL_KEYS.forEach { queries.delete(it) }
        }
    }
}
