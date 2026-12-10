package dev.savesync.mobile.data

import dev.savesync.mobile.db.AppSettingQueries
import kotlin.random.Random

/**
 * `device.id` 的持久化（架构 §9.1.3 第 121 行）。
 *
 * 必须存下来、不能每次启动随机生成：它进 `SaveVersion.deviceId` 参与因果排序，
 * 每次变就分不清"哪台设备先改的"，多设备分叉时会选错方向。
 */
object DeviceId {

    private const val KEY = "device.id"

    fun getOrCreate(queries: AppSettingQueries): String {
        queries.select(KEY).executeAsOneOrNull()?.takeIf { it.isNotBlank() }?.let { return it }
        val id = "d" + buildString {
            repeat(8) { append(HEX[Random.nextInt(16)]) }
        }
        queries.put(KEY, id)
        return id
    }

    private const val HEX = "0123456789abcdef"
}
