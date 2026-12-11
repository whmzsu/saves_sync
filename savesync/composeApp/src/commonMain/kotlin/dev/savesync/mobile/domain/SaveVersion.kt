package dev.savesync.mobile.domain

/**
 * 一条云端版本记录（架构 §3.4）。
 *
 * [versionKey] 是权威键：`v<UTC yyyyMMdd'T'HHmmss'Z'>-<deviceIdShort>-<checksum8>`，
 * 无中心分配器、天然唯一，也是「防覆盖」的唯一保障（§8.6 第 1 条）。
 */
data class SaveVersion(
    val versionKey: String,
    val gameId: String,
    val slotPath: String,
    val checksum: String,
    val uploadedAt: Long,
    val deviceId: String,
    val conflictGroup: String? = null,
    val state: VersionState = VersionState.PRESENT,
    val deletedAt: Long? = null,
    val slotKind: SlotKind = SlotKind.FILE,
)

enum class VersionState { PRESENT, DELETED }

/** `StorageBackend.list()` 解析出的远端条目（不含 gameId/slotPath，由调用方带上）。 */
data class RemoteSlot(
    val versionKey: String,
    val checksum: String,
    val modifiedAt: Long,
    val deviceId: String,
    val sizeBytes: Long,
    val state: VersionState = VersionState.PRESENT,
    /** 目录 slot 的文件清单（`slotKind == DIRECTORY` 时非空），用于原子组校验。 */
    val members: List<String> = emptyList(),
    /**
     * 上传时的运行环境（v1.45）。null = 老客户端传的、或电池存档（不带这段）。
     *
     * 恢复页据此决定"默认给谁看 / 默认勾谁"，**不是**兼容性保证——
     * 见 [PlatformTag] 的说明。
     */
    val platform: PlatformTag? = null,
)

data class DeviceInfo(
    val id: String,
    val name: String,
    val platform: String,
    val lastSeen: Long,
)
