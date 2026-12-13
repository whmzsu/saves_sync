package dev.savesync.mobile.sync

/**
 * 上一次"数云端"的结果（v1.76）。
 *
 * 三个值同一次遍历得来（`DavVersionCounter.stats`），共用 [measuredAt] 当新鲜度。
 * 两个计数都用 **-1 表示"从未量过"**，与"量到 0"严格区分：写成 0 的话，
 * "不知道有没有冲突"会被界面读成"没有冲突"，那条提示就永远不会出现。
 */
data class RemoteMeasurement(
    val versions: Int,
    val conflictSlots: Int,
    val measuredAt: Long,
) {
    companion object {
        /** 从未量过。 */
        val UNKNOWN = RemoteMeasurement(versions = -1, conflictSlots = -1, measuredAt = 0L)
    }
}

/**
 * 云端存档数的读写端口（v1.56）。
 *
 * 主页那一行「已连接 · 云端 N 份存档版本」里的 N 以前只在「测试连接」时量一次，
 * 之后**永远不更新**：同步把云端改了，那个数就成了旧账，只能靠"上次测到"的过去时绕开。
 * 这个端口让同步成功后把真实份数写回去——数出来的就是现在的云端，界面就能用现在时。
 *
 * v1.76 起同一个数还带出「有几个槽位存在两份不同内容」，主页据此提示去恢复页挑一版。
 *
 * 为什么不在协调器里直接调 `WebDavBackend`：协调器在 commonMain，只有端口；
 * 计数要整树 PROPFIND、写回要碰 `app_setting`，两件都是平台侧的事。
 */
interface RemoteCounts {

    /** 上次测量结果；[RemoteMeasurement.UNKNOWN] = 从未量过。 */
    suspend fun measured(): RemoteMeasurement

    /**
     * 重新数一遍云端并写回。
     *
     * 返回 `false` = 没数完 / 没写成功（网络、权限、云端布局怪）。调用方**不要**当成失败上报：
     * 这个数只是主页上的一行字，它的失败不能把一轮成功的同步标成失败。
     */
    suspend fun refresh(now: Long): Boolean
}

/**
 * 什么时候值得重数一遍云端（v1.56）。纯函数，单测直接咬。
 *
 * 计数是**整棵树**的 PROPFIND（13 个游戏实测 34 次请求），不能每轮同步都做——
 * 局域网没感觉，慢速云盘上会明显拖长"同步中"。所以只在这两种时候重数：
 * 1. 这一轮真的动过云端（上传/下载/归档/隔离）：数一定变了，必须重数；
 * 2. 距上次测量已经超过 [STALE_MS]：没人动过时也该偶尔核对一次——
 *    "另一台设备传了档"这种事本机看不见，只能靠定期重数发现。
 */
object RemoteCountPolicy {

    /** 云端没有任何变化时，也至少这么久重数一次。 */
    const val STALE_MS: Long = 6L * 60 * 60 * 1000

    /**
     * @param cloudMoved 这一轮真的动过云端（有上传 / 下载 / 归档 / 隔离）
     * @param measuredAt 上次测量时刻；0 或负数 = 从没量过
     */
    fun shouldRefresh(cloudMoved: Boolean, measuredAt: Long, now: Long): Boolean {
        if (cloudMoved) return true
        if (measuredAt <= 0L) return true
        val age = now - measuredAt
        // 时钟回拨（age < 0）时按到期处理：同一条"永远差一秒"的停摆陷阱，§9.1.1
        return age < 0 || age >= STALE_MS
    }
}
