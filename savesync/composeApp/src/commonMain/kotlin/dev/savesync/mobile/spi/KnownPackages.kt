package dev.savesync.mobile.spi

/**
 * 全部内置适配器能识别的模拟器包名（**面向包可见性的清单**）。
 *
 * ## 为什么需要这份"第二份清单"
 *
 * Android 11 起 `getInstalledPackages()` 只返回"对本应用可见"的包，可见性由 manifest 的
 * `<queries>` 声明决定。正常情况下 targetSdk < 30 不受这条限制，我们的 `targetSdk 29`
 * 本该直接拿全量——但 **ColorOS 14（OnePlus 9R）用运行时权限
 * `com.android.permission.GET_INSTALLED_APPS` 把 `getInstalledPackages()` 裁成"只返回自己"**
 * （日志原文：`ApplicationPackageManagerExtImpl: … doesn't have GET_INSTALLED_APPS perm, return self!`）。
 * 这个权限 `prot=dangerous`（`dumpsys package permissions` 实测，sourcePackage=oplus），
 * 用户允许后全量即恢复——v1.79 起 manifest 已声明、启动时按机型探测并请求（见 `MainActivity`）。
 * 后果未授权时是所有适配器都以为"模拟器没装"，扫描页对已装的 Azahar / RetroArch 一律报
 * "没有找到"。
 *
 * 绕法就是**不问"装了哪些"，改问"这几个装了没"**：逐个 `getPackageInfo(pkg, 0)`。
 * 这些包已写进 manifest `<queries>`，按 Android 11+ 的正式语义一定可见，
 * 不依赖任何厂商权限——所以**用户拒绝授权时这条路仍然有效**，它就是兜底路径。
 * 代价是这份清单与 manifest、与各适配器的 `packageNames` 三处必须一致——
 * `ArchitectureGuardTest` 有守护用例比对三者，漏一处直接红。
 */
object KnownPackages {

    /** RetroArch（四个渠道包，存档根同一个：`retroarch/saves|states`）。 */
    val RETROARCH = listOf(
        "com.retroarch",
        "com.retroarch.aarch64",
        "com.retroarch.ra32",
        "com.retroarch.aarch64.googleplay",
    )

    val PPSSPP = listOf("org.ppsspp.ppsspp", "org.ppsspp.ppssppgold")

    val DRASTIC = listOf("com.dsemu.drastic")

    val MELONDS = listOf("me.magnum.melonds")

    /** Azahar 是 Citra 的 fork，Lime3DS 是另一个 fork——三者存档格式相同。 */
    val THREE_DS = listOf(
        "org.azahar_emu.azahar",
        "io.github.lime3ds.android",
        "org.citra.citra_emu",
        "org.citra.emu",
    )

    /**
     * PS2 只认 ARMSX2。
     *
     * NetherSX2 / AetherSX2 **刻意不在列**：它们的存档固定在
     * `Android/data/xyz.aethersx2.android/files/`，官方明确不能改（issue #27），
     * 我们也读不到那个位置。列进来只会让扫描页出现一张永远 0 个存档的卡片。
     */
    val PS2 = listOf("com.armsx2")

    /** PS1（DuckStation）：只认官方包名；用户目录固定为 `/storage/emulated/0/duckstation`。 */
    val DUCKSTATION = listOf("com.github.stenzek.duckstation")

    /** PS Vita（Vita3K）：数据目录靠首启向导改到共享存储，默认落 Android/data 读不到。 */
    val VITA3K = listOf("org.vita3k.emulator")

    /** 全部包名，去重且保序。 */
    val ALL: List<String> =
        (RETROARCH + PPSSPP + DRASTIC + MELONDS + THREE_DS + PS2 + DUCKSTATION + VITA3K).distinct()
}
