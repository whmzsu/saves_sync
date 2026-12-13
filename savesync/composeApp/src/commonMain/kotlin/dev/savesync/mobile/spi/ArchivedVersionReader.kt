package dev.savesync.mobile.spi

/**
 * 云端回收站里的一条归档版本（v1.77）。
 *
 * 只带两个事实：**是哪一版的内容**（`checksum` 8 位，与 `versionKey` 里那一段同源）和
 * **什么时候进回收站的**。其余字段对判断没有用处，取出来只会多一份要维护的语义。
 */
data class ArchivedVersion(
    val checksum: String,
    val archivedAt: Long,
)

/**
 * 旁路端口：云端回收站（`_trash/`）里某个槽位归档过哪些版本（v1.77）。
 *
 * **刻意不写进 [StorageBackend]**：§16.2 第 2 条冻结了那三个 SPI 的方法签名，
 * 往里加方法等于要求所有后端实现跟着改、老后端再也编不过。做成独立接口后引擎用
 * `as?` 探测，后端起不了这个能力就退回"看不见墓碑"的老行为（保守重传），
 * 与 [RemoteEnumerator] 同一套路。
 *
 * 存在的理由：v1.74 的"删除云端版本"只是把文件 `MOVE` 进 `_trash/`，不写墓碑，
 * 于是别的设备（以及删完之后的这台机器自己）本地还留着同一份时，下一轮同步看到
 * "云端这个槽位空了"就按保守策略重传——删除被当场撤销。回收站里那条归档是唯一物证，
 * 有这个端口，同步链才能问一句"回收站里那份和本机是不是同一份"。
 *
 * 语义边界：本端口**只读**——不删、不改回收站；它也不是"云端现状"的另一个来源，
 * 版本是否存在仍然只看 [StorageBackend.list]。回收站到期（90 天）被清扫后，
 * 收敛也随之失效，这一点是刻意的（见 `DavRemoteReconciler.cloudDeletedThisVersion`）。
 */
interface ArchivedVersionReader {

    /**
     * 这个槽位在回收站里的归档版本；空 = 没有归档（或这个槽位从没删过东西）。
     *
     * 读不到（断网 / 权限 / 服务端不认 `_trash`）返回 `failure`：调用方**必须**当成
     * "没有墓碑"处理，绝不能因为回收站抽风就假设用户的存档被删了。
     */
    suspend fun archivedVersions(gameId: String, slotPath: String): Result<List<ArchivedVersion>>
}
