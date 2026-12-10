package dev.savesync.mobile.sync

import dev.savesync.mobile.domain.SyncScope

/**
 * `SyncScope` → 要扫的 root（架构 §5.1.6："scope 唯一影响的就是扫哪些 root"）。
 *
 * 从 `root_binding` 事实表读 ACTIVE 行——这是"这台设备实际确认过的路径"，
 * 不是 yaml 模板、也不是猜出来的候选（那两种在绑定表里还是 UNKNOWN）。
 *
 * `Game` 维度（单版本回滚）需要 "gameId → 所属 root" 的映射，M2 还没有这份映射
 * （要遍历所有 root 的 identify 才能反查，成本高且回滚 UI 未做）。这里返回全部 ACTIVE，
 * 由调用方在合并阶段按 `(gameId, slot)` 精确匹配——**不会误伤别的存档**，
 * 只是多扫了几个 root。等 M3 做冲突页时再引入反向索引。
 */
class BindingRootResolver(
    private val store: RootBindingStore,
) : RootResolver {

    override suspend fun resolve(scope: SyncScope): List<dev.savesync.mobile.domain.RootBinding> = when (scope) {
        SyncScope.All -> store.activeAll()
        is SyncScope.Emulator -> store.activeByEmulator(scope.emulatorId)
        is SyncScope.Game -> store.activeAll()
    }
}
