package dev.savesync.mobile.spi

/**
 * 用户手输路径的归一结果（v1.78）。
 *
 * 为什么要有这个类型：有些模拟器的"用户可选目录"和"引擎需要的存档根"不是同一层。
 * 3DS 就是如此——Azahar 首启让用户选一个 user folder，而存档实际长在
 * `<user folder>/sdmc/Nintendo 3DS/<id0>/<id1>/title/…`。引擎拼恢复目标是
 * `binding.path + "/" + slotPath`，若把 user folder 当根，`title/…` 就会被拼到
 * **不存在的层级**上，写回"成功"而模拟器读不到。
 *
 * 归一必须发生在**绑定落库之前**（写后核对盯的是 `binding.path` 拼出来的那个路径，
 * 事后再改写目标必然报"写回后内容不符"）。所以由适配器在扫描期给出真正的根，
 * 而不是让引擎认识某一家模拟器的目录结构。
 *
 * 用**三态**而不是 `String?`：`null` 说不清"我没有下钻这回事"和"我认不出这个目录"，
 * 前者应原样使用、后者应明确拒绝——两者的界面文案完全不同。
 */
sealed interface RootPath {

    /** 没有下钻这回事：用户输入的路径就是根（所有老适配器都是这一种）。 */
    object Unchanged : RootPath

    /** 真正的根。必须是一个**已存在**的目录，且是 `canonical` 之后的路径。 */
    data class Resolved(val path: String) : RootPath

    /** 认不出来（层级不对、必需的子目录还没生成）。原文作为拒绝理由展示给用户。 */
    data class Refused(val reason: String) : RootPath
}
