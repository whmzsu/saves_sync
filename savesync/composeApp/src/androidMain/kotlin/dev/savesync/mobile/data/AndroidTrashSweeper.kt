package dev.savesync.mobile.data

import dev.savesync.mobile.net.WebDavBackend
import dev.savesync.mobile.sync.TrashSweeper

/**
 * 回收站清扫的安卓实现（v1.57）：扫 `_trash/` 走 [WebDavBackend.sweepTrash]，
 * "上次扫过"记在 `app_setting` 的 `cloud.trashSweptAt`。
 *
 * 时间戳只在**真的扫完**之后才写：有子树没读到（[WebDavBackend.sweepTrash] 返回 null）时
 * 什么都不记，下一轮同步再试。反过来（先记时间再扫）会让一次失败的清扫把回收站
 * 冻住 24 小时——正是"看起来做了、其实没做"的那种状态。
 */
class AndroidTrashSweeper(
    private val backend: WebDavBackend,
    private val store: SqlDelightCloudConfigStore,
) : TrashSweeper {

    override suspend fun lastSweptAt(): Long = store.load()?.trashSweptAt ?: 0L

    override suspend fun sweep(now: Long): Boolean {
        val removed = backend.sweepTrash(now)
        if (removed == null) {
            // 有子树没读到：这次不算扫过，下一轮再来。不写时间戳是这条日志唯一要说明的事
            println("SAVESYNC_TRASH 没扫完，不记时间戳（下一轮重试）")
            return false
        }
        println("SAVESYNC_TRASH 回收 $removed 条（归档满 90 天的）")
        // 扫完再读配置：扫的这几秒里用户可能在配置页改了地址，读新的那版原样写回
        val c = store.load() ?: return false
        store.save(c.copy(trashSweptAt = now))
        return true
    }
}
