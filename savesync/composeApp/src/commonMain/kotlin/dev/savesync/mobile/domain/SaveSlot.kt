package dev.savesync.mobile.domain

/**
 * 存档槽位（架构 §3.2）。
 *
 * 时间一律用 epoch millis（Long）：M1 不需要时区运算，引 `kotlinx-datetime`
 * 会给 KMP 加一个依赖；需要格式化时在 UI 层做。
 */
data class SaveSlot(
    val game: GameIdentity,
    /** 可同步的最小单元类型：单文件 / 整目录（PSP SAVEDATA 多文件原子组，§5.2.2）。 */
    val kind: SlotKind,
    /** 相对存档根目录的路径，分隔符统一 `/`。 */
    val relativePath: String,
    val checksum: String,
    val sizeBytes: Long,
    val modifiedAt: Long,
    val localRef: ResourceRef,
    val saveKind: SaveKind = SaveKind.BATTERY,
)

/** 同步单元形态（§5.2.2）：决定版本记录粒度，不能按文件拆目录存档。 */
enum class SlotKind { FILE, DIRECTORY }

/** 平台无关的资源引用——领域层不许 import `android.net.Uri`（§14）。 */
sealed interface ResourceRef {
    data class AndroidUri(val raw: String) : ResourceRef
    data class FsPath(val path: String) : ResourceRef
}

/**
 * 存档种类。用值对象而不是 enum：DB schema 不能写死只有两种（§3.2 / §14）。
 *
 * [portable] = false 的类型（即时存档）默认不上传：跨设备/跨版本大概率读不出。
 */
data class SaveKind(val code: String, val portable: Boolean) {
    companion object {
        val BATTERY = SaveKind("battery", true)
        val STATE = SaveKind("state", false)
    }
}
