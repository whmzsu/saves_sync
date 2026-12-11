package dev.savesync.mobile.data

import dev.savesync.mobile.net.WebDavBackend
import dev.savesync.mobile.sync.RemoteCounts

/**
 * 云端存档数的安卓实现（v1.56）：整树计数走 [WebDavBackend.countVersions]，
 * 写回落在 `app_setting`（`cloud.remoteCount` / `cloud.connectedAt`）。
 *
 * 只改这两个字段、其余原样写回：地址/账号/能力位是配置页的事，
 * 同步回写绝不能顺手把它们改了——那会让"用户在配置页改到一半"的状态被同步覆盖
 * （`save` 是整对象写，读到的旧值原样带回去就行）。
 */
class AndroidRemoteCounts(
    private val backend: WebDavBackend,
    private val store: SqlDelightCloudConfigStore,
) : RemoteCounts {

    override suspend fun measured(): Pair<Int, Long> {
        val c = store.load() ?: return -1 to 0L
        return c.remoteCount to c.connectedAt
    }

    override suspend fun refresh(now: Long): Boolean {
        // 先数再读配置：数不出来就不写，宁可继续显示"上次测到"
        val count = backend.countVersions() ?: return false
        val c = store.load() ?: return false
        store.save(c.copy(remoteCount = count, connectedAt = now))
        return true
    }
}
