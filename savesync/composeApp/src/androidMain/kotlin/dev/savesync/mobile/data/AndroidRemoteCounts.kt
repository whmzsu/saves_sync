package dev.savesync.mobile.data

import dev.savesync.mobile.net.WebDavBackend
import dev.savesync.mobile.sync.RemoteCounts
import dev.savesync.mobile.sync.RemoteMeasurement

/**
 * 云端存档数的安卓实现（v1.56 / v1.76）：整树计数走 [WebDavBackend.countVersionStats]，
 * 写回落在 `app_setting`（`cloud.remoteCount` / `cloud.conflictSlots` / `cloud.connectedAt`）。
 *
 * 一次遍历同时得到「份数」和「有几个槽位存在两份不同内容」——后者是主页那条
 * "N 个存档在云端有两份不同内容"的来源，不多花一次 PROPFIND。
 *
 * 只改这三个字段、其余原样写回：地址/账号/能力位是配置页的事，
 * 同步回写绝不能顺手把它们改了——那会让"用户在配置页改到一半"的状态被同步覆盖
 * （`save` 是整对象写，读到的旧值原样带回去就行）。
 */
class AndroidRemoteCounts(
    private val backend: WebDavBackend,
    private val store: SqlDelightCloudConfigStore,
) : RemoteCounts {

    override suspend fun measured(): RemoteMeasurement {
        val c = store.load() ?: return RemoteMeasurement.UNKNOWN
        return RemoteMeasurement(c.remoteCount, c.conflictSlots, c.connectedAt)
    }

    override suspend fun refresh(now: Long): Boolean {
        // 先数再读配置：数不出来就不写，宁可继续显示"上次测到"
        val stats = backend.countVersionStats() ?: return false
        val c = store.load() ?: return false
        store.save(
            c.copy(
                remoteCount = stats.versions,
                conflictSlots = stats.conflictingSlots,
                connectedAt = now,
            ),
        )
        return true
    }
}
