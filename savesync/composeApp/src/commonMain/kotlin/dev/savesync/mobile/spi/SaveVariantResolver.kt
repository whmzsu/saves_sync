package dev.savesync.mobile.spi

/**
 * 旁路端口：一个**云端槽位**在本机应写出的版本段（架构 v1.72）。
 *
 * 上传时由适配器给 `SaveSlot.variant`；恢复时引擎需要知道"这台机器若写这个槽位会打什么标签"，
 * 才能判断云端那一版是不是同构的。此前这个判断写在 `CloudPullService.variantOf()` 的
 * `when(adapter.id)` 里——与四个适配器的上传规则各存一份，只靠注释"必须与上传口径一致"维系。
 * 判据已经漂移过一次：RetroArch 上传时只给即时档打 `ra-<core>`，引擎却给电池档也算了一版，
 * 自己的电池档在恢复页被当成"不同核心"。
 *
 * **刻意不写进 [EmulatorAdapter]**：§16.2 冻结了三个 SPI 的方法签名，加方法要走 v2。
 * 沿用 §16.2 v1.19 的旁路端口模式：引擎用 `as?` 探测，未实现的适配器降级为"没有版本段"
 * （等于"不知道是不是同构"，界面照实说，不冒充）。
 *
 * 实现方的硬约束：`variantFor()` 必须与自己 `identify()` 产生 `SaveSlot.variant` 的规则同源，
 * 判据留在适配器内部。这样新增模拟器时引擎零改动，也不会再出现引擎替适配器做决定的分叉。
 */
interface SaveVariantResolver {

    /**
     * @param gameId 云端身份，核心名等信息从这里反解（`retroarch:<core>/<rom>`）。
     * @param slotPath 云端槽位路径；种类判据就按路径末段的文件名。
     * @return 本机在这个槽位上的版本段；null = 这类槽位不打标签（不适用或不知道）。
     */
    suspend fun variantFor(gameId: String, slotPath: String): String?
}
