package dev.savesync.mobile.spi

import dev.savesync.mobile.domain.SlotKind

/**
 * 远端「有哪些槽位」的一条记录（只有位置，不含版本）。
 *
 * 存在的唯一理由：`esc(gameId)` 加了 8 位 hash 后缀后**不可逆**，
 * 换机时无法从远端目录名反推 `gameId`。所以远端得有一份"目录名 → gameId"的索引。
 */
data class RemoteSlotRef(
    val gameId: String,
    val slotPath: String,
    val slotKind: SlotKind,
) {
    val key: String get() = "$gameId\n$slotPath"
}

/**
 * 旁路端口：远端枚举 + 清单发布。
 *
 * **刻意不写进 [StorageBackend]**：§16.2 第 2 条冻结了三个 SPI 的方法签名，
 * 加方法 = 走 v2 协议。做成独立接口后：
 * - `StorageBackend` 的实现不需要改（老后端照样能跑本地驱动的双向同步）；
 * - 引擎用 `as?` 探测，后端起不了枚举能力时**降级**成"不能换机下拉"，而不是编译不过。
 *
 * 清单按**设备分文件**（`devices/<deviceId8>/manifest.txt`），每台设备只写自己那份——
 * 共享可写的索引文件会变成新的写冲突点（§8.3 不设共享清单的理由）。
 */
interface RemoteEnumerator {

    /** 读所有设备的清单并合并（同一槽位多份记录时按 `gameId+slotPath` 去重）。 */
    suspend fun enumerateSlots(): Result<List<RemoteSlotRef>>

    /**
     * 发布本机清单（幂等覆盖）。内容与上次发布的一致时实现方应直接返回，不必真的 PUT。
     *
     * 清单是**索引不是事实**：它只回答"这个 gameId 在远端哪个目录"，版本与 checksum
     * 一律以 `list()` 的实时结果为准。所以清单损坏/缺失最多导致"换机下拉看不到旧数据"，
     * 不会导致拉错文件。
     *
     * @param name 本机设备名（v0.3.39，可空/空串 = 不写名字行，输出与老版本逐字节一致）。
     */
    suspend fun publishManifest(deviceId: String, slots: List<RemoteSlotRef>, name: String = ""): Result<Unit>

    /**
     * 最近一次 [enumerateSlots] 顺手读到的「设备目录名（8 位短 ID）→ 设备名」映射（v0.3.39）。
     *
     * 键是 `devices/` 下的目录名（与版本里的 `deviceId` 短 ID 同一口径），不是清单里的完整 ID。
     * 名字行缺失 / 为空 / 清单读不到 / 还没枚举过 → 该设备不在表里（调用方退回旧文案）。
     * 不额外发请求；默认实现返回空表（老后端 / 单测假实现等价于未升级）。
     */
    suspend fun deviceNames(): Map<String, String> = emptyMap()
}
