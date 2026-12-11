package dev.savesync.mobile.sync

/**
 * `sync_state` 的读写抽象（§9.1.1）。
 *
 * 引擎只依赖这个接口，不直接碰 SQLDelight——既能纯 JVM 单测，也保证
 * "事实表只存事实"这条约束只有一处实现。Android 侧由 `SqlDelightSyncStateStore` 落地。
 *
 * 所有写方法的时间戳由调用方（引擎）传入，便于测试用假时钟咬住
 * "周期从检查结束算" "lastSuccessAt 只记成功" 两条不变量。
 */
interface SyncStateStore {

    suspend fun get(emulatorId: String): SyncStateSnapshot

    suspend fun allEmulatorIds(): List<String>

    /** 本地巡检完成（不联网）。`'*'` 与 per-emulator 行都要写。 */
    suspend fun markLocalCheck(emulatorId: String, at: Long)

    /** 云端对账完成。只写 `'*'` 行——对账是全局行为，不是"某个模拟器检查了"。 */
    suspend fun markRemoteCheck(at: Long)

    /** 只记成功。失败绝不更新 `lastSuccessAt`，否则节奏带会撒谎。 */
    suspend fun markSuccess(emulatorId: String, at: Long, attemptAt: Long)

    suspend fun markFailure(
        emulatorId: String,
        attemptAt: Long,
        code: String,
        message: String,
        at: Long,
    )

    /** 自动检查被手动抢占：只落 SKIPPED，不写 success。 */
    suspend fun markSkipped(at: Long)

    /** 时钟回拨（elapsed 为负）——不是异常，但必须落码，否则同步会静默停摆。 */
    suspend fun markClockSkew(at: Long, code: String)

    suspend fun setPending(emulatorId: String, count: Int, at: Long)

    /**
     * 移除模拟器时清掉它的同步状态（v1.37）。
     *
     * 不清的话，重新添加同一个模拟器会**带着上一份的历史**回来：卡片上挂着"上次失败"的红点、
     * 或者一个早已不成立的"3 个待上传"。历史说的是那个已经不存在的目录，留着就是假话。
     * 默认空实现：单测里的假存储不需要为它存在。
     */
    suspend fun forget(emulatorId: String) {}
}

/** 从 `sync_state` 一行读出的、判定所需的最小投影。 */
data class SyncStateSnapshot(
    val emulatorId: String = "*",
    val lastLocalCheckAt: Long? = null,
    val lastRemoteCheckAt: Long? = null,
    val lastAttemptAt: Long? = null,
    val lastSuccessAt: Long? = null,
    val lastResult: String = "NEVER",
    val pendingCount: Int = 0,
    val lastErrorCode: String? = null,
    val lastErrorMessage: String? = null,
    val consecutiveFailures: Int = 0,
    val updatedAt: Long = 0L,
)
