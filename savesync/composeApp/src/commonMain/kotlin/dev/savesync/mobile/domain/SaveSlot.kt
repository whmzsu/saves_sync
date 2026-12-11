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
    /**
     * 这个槽位依赖的**模拟器/核心版本段**（v1.45），如 `ra-snes9x`、`pp-1.17.1`。
     *
     * 只有即时存档需要：同一个 `.state` 在 snes9x 与 bsnes 之间、PPSSPP 1.17 与 1.18
     * 之间都读不出。上传时写进版本名，恢复时用来判断"这是不是本机这一套"。
     * 电池存档恒为 null——它不依赖任何版本，写上去只会让恢复页多一层筛选。
     */
    val variant: String? = null,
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
 * [portable] = false 的类型（即时存档）**不是不能同步**，而是不能无条件用：
 * v1.45 起它们照常上传，但版本名里带上架构/系统/模拟器版本（见 [PlatformTag]），
 * 恢复时默认只给出与本机同构的那几份，其余折叠并注明"能不能用不保证"。
 */
data class SaveKind(val code: String, val portable: Boolean) {
    companion object {
        val BATTERY = SaveKind("battery", true)
        val STATE = SaveKind("state", false)
    }
}
