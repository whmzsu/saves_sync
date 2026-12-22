package dev.savesync.mobile.sync

import kotlinx.coroutines.CancellationException

/**
 * 阶段边界取消信号（v0.3.49 / 0.3.49）。
 *
 * 口径：点「取消」不是 kill 协程，而是置位 [requested]；同步在**下一次发起传输前**、
 * 恢复在**下一份开始前**检查它，当前份/当前传输完整跑完才停。
 *
 * 为什么不用 `CancellationException` 直接中断：
 * - 恢复中可能正卡在 `adapter.writeBack` 写本地档，中途打断会留下半截档（虽有 `.bak` 但要用户手工还原）；
 * - 传输中途打断会把云端 `.tmp-` 残骸留到 6 小时回收，且 `CloudPullService.pull` 的 `runCatching`
 *   与 `SyncCoordinator.drainLoop` 的 `catch (Throwable)` 都会吞掉 `CancellationException`，
 *   把它伪装成"失败"甚至继续跑下一份。
 *
 * 本信号只加在引擎的循环/传输边界，不改任何冻结 SPI，也不改游戏 ID、槽位路径与云端协议。
 */
class CancelSignal {
    @Volatile
    private var flag = false

    val isRequested: Boolean get() = flag

    fun request() {
        flag = true
    }
}

/**
 * 同步对账在传输边界触发的受控中止（v0.3.49）。
 *
 * 继承 [CancellationException] 以便被协程体系识别，但绝不作为失败处理：
 * `DavRemoteReconciler` 的 `runCatching` 显式重抛它，`SyncCoordinator.execute` 捕获后
 * 正常返回 `RunResult(cancelled = true)`，不写 `markFailure`、也不谎报 `markSuccess`。
 */
class SyncCancelledException : CancellationException("已请求停止同步")
