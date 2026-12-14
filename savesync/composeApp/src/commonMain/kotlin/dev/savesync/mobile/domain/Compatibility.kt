package dev.savesync.mobile.domain

/**
 * 上传时的运行环境（v1.45）。
 *
 * 即时存档（`.state` / `.ppst`）是核心的内存镜像，能不能被另一台设备读出来取决于
 * 三件事：**架构、系统、模拟器/核心版本**。云端原本只存时间戳，换机时用户面对一排
 * 版本无从判断，所以把这三件事写进版本名（[PlatformTag]），恢复时据此决定默认给谁。
 *
 * **这不是兼容性承诺。** 同架构同系统同版本的 state 也可能读不出——核心编译选项、
 * 字节序、JIT 代码缓存都可能掺在里面（Flycast / PPSSPP 尤其明显）。标签只用来
 * "默认给最像的那几个"，界面上该说"能不能用不保证"的地方仍然照实说。
 */
data class DeviceProfile(
    /** 完整 ABI 名，如 `arm64-v8a`；空 = 拿不到。 */
    val abi: String = "",
    /** `Build.VERSION.SDK_INT`；0 = 拿不到。 */
    val osSdk: Int = 0,
) {

    /**
     * 本机在这个槽位上的标识；缺任一项就是 null。
     *
     * 宁可返回 null（"不知道"），也不写半截标签：`a64-o0` 这种会让人以为"系统版本是 0"，
     * 而缺失的标签在恢复页会被归到"没记录"那一档，说的是实话。
     */
    fun tag(variant: String? = null): PlatformTag? {
        val code = SaveVariant.abiCode(abi) ?: return null
        if (osSdk <= 0) return null
        return PlatformTag(code, osSdk, variant)
    }
}

/**
 * 版本名里的平台段：`<abi>-o<sdk>[-<variant>]`，如 `a64-o34-ra-snes9x`。
 *
 * 为什么塞进文件名而不是另挂一份元数据：云端只有 `versionKey` 能做唯一键（`DavProtocol`
 * 的硬约束）。旁挂 `.json` 会让"一个版本 = 一个文件/一个目录"这个假设到处漏风，
 * 还要额外处理元数据丢失、上传中断只写了半截的情况——那才是最坏的形态：
 * 存档在、说明没了，用户以为能用。
 */
data class PlatformTag(
    /** 短码：`a64` / `a32` / `x64` / `x86` / `r64`。 */
    val abi: String,
    val osSdk: Int,
    /** 模拟器/核心版本段，如 `ra-snes9x`、`pp-1.17.1`；null = 不适用或不知道。 */
    val variant: String? = null,
) {

    val encoded: String get() = "$abi-o$osSdk" + (variant?.let { "-$it" } ?: "")

    /**
     * 同一个架构 + 同一个系统版本。**这是"默认可见"与"默认勾选"的底线判据**。
     *
     * 默认可见：核心版本不同的版本也留在默认列表（用户要能选）；
     * 默认勾选（v1.61）：`PullItem.defaultSelectable` 用它挡住异架构/异系统的档——
     * 那种档就算"本地没有"也不该悄悄写进本机目录。
     */
    fun samePlatformAs(local: PlatformTag?): Boolean =
        local != null && local.abi == abi && local.osSdk == osSdk

    /**
     * 连模拟器/核心版本都一样。**这是"优先默认选哪一版"的判据**（不是"要不要勾"）。
     *
     * `PullItem.defaultVersionKey` 先找完全同构的，没有再退到 [samePlatformAs]，
     * 最后才兜到最新一版。"要不要默认勾这一项"由 `defaultSelectable` 定，底线是同架构同系统。
     * 任一边没有版本段就判 false——"不知道是不是同一个核心"不能当"是"。
     */
    fun sameVariantAs(local: PlatformTag?): Boolean =
        samePlatformAs(local) && variant != null && variant == local?.variant

    fun label(): String {
        val parts = mutableListOf(SaveVariant.abiLabel(abi), "API $osSdk")
        variant?.let { parts += SaveVariant.variantLabel(it) }
        return parts.joinToString(" · ")
    }

    companion object {

        /** 平台段全串；`variant` 里只允许安全字符（含 `-` 会被当成新段落，所以只留 `._`）。 */
        private val RE = Regex("""^([a-z][0-9]{2})-o(\d{1,3})(?:-([a-z0-9._-]{1,24}))?$""")

        fun parse(raw: String): PlatformTag? {
            val m = RE.matchEntire(raw) ?: return null
            val sdk = m.groupValues[2].toIntOrNull() ?: return null
            if (sdk <= 0) return null
            return PlatformTag(
                abi = m.groupValues[1],
                osSdk = sdk,
                variant = m.groupValues[3].takeIf { it.isNotEmpty() },
            )
        }
    }
}

/**
 * 平台段的编解码**唯一口径**。
 *
 * 上传（适配器给 `SaveSlot.variant`）和恢复（判断"这是不是同构的"）必须用同一套规则，
 * 否则一旦漂移，就会出现"自己传上去的版本，自己恢复时认不出来"——这种 bug 只在
 * 真机上换机时暴露，代价极高。所以宁可多一个 object，也不要两处各拼一次字符串。
 */
object SaveVariant {

    fun abiCode(abi: String): String? = when (abi) {
        "arm64-v8a" -> "a64"
        "armeabi-v7a", "armeabi" -> "a32"
        "x86_64" -> "x64"
        "x86" -> "x86"
        "riscv64" -> "r64"
        else -> null
    }

    fun abiLabel(code: String): String = when (code) {
        "a64" -> "arm64-v8a"
        "a32" -> "armeabi-v7a"
        "x64" -> "x86_64"
        "x86" -> "x86"
        "r64" -> "riscv64"
        else -> code
    }

    /**
     * RetroArch：核心名进标签。
     *
     * 扁平布局（`sort_savefiles_enable = false`）下 `core` 拿不到，写 `ra-unknown`——
     * 和"没有标签"是两回事：它明说了"这台机器不知道核心是什么"，恢复页照此提示。
     */
    fun retroArch(core: String?): String = "ra-" + sanitize(core ?: "unknown")

    /** PPSSPP：包版本名进标签（1.17 的 `.ppst` 到 1.18 一样读不出）。 */
    fun ppsspp(versionName: String?): String = "pp-" + sanitize(versionName ?: "unknown")

    /**
     * DraStic：包版本名进标签。
     *
     * 2.2.1.2 改过实时时钟算法，之前之后生成的 `.dss` 互不兼容（官方更新说明明确要求
     * 升级时删掉旧即时存档）。电池存档 `.dsv` 不依赖版本，因此不打这个标签。
     */
    fun drastic(versionName: String?): String = "dr-" + sanitize(versionName ?: "unknown")

    /**
     * melonDS：包版本名进标签。
     *
     * `.ml0`-`.ml8` 是核心序列化的整机状态，melonDS 不保证跨版本可读（2.0 前后格式变动过）。
     * 电池存档 `.sav` 是裸 SRAM，不依赖版本，因此不打这个标签。
     */
    fun melonds(versionName: String?): String = "ml-" + sanitize(versionName ?: "unknown")

    /**
     * PS2（ARMSX2）：包版本名进标签。
     *
     * 即时存档是 PCSX2 核心的整机内存快照，跨版本格式会变（与 melonDS 的 `.mlN` 同理），
     * 拿错版本恢复出来是坏档而不是"旧一点"。记忆卡 `Mcd001.ps2` 是 PS2 的文件系统镜像，
     * 二进制定型二十年，与模拟器版本无关，因此不打这个标签。
     */
    fun armsx2(versionName: String?): String = "ps2-" + sanitize(versionName ?: "unknown")

    /**
     * DuckStation（PS1）：包版本名进标签。
     *
     * `.sav` 即时存档是整机内存镜像，跨 DuckStation 版本格式不保证可读（DuckStation 自己
     * 也有"不同版本可能读不出"的口径），因此打标签；128 KB 的 `.mcd` 记忆卡是 PS1 的
     * 标准卡镜像，与模拟器版本无关，不打。
     */
    fun duckStation(versionName: String?): String = "duck-" + sanitize(versionName ?: "unknown")

    /** 只留小写字母、数字、`.`、`_`；其余一律变 `_`。这是版本名里能放的安全字符集。 */
    fun sanitize(raw: String): String {
        val s = buildString(raw.length) {
            for (ch in raw.lowercase()) {
                append(if (ch in 'a'..'z' || ch in '0'..'9' || ch == '.' || ch == '_') ch else '_')
            }
        }
        return s.take(20).ifEmpty { "unknown" }
    }

    /** 给人看的版本段：`ra-snes9x` → `snes9x`，`pp-1.17.1` → `PPSSPP 1.17.1`。 */
    fun variantLabel(variant: String): String = when {
        variant.startsWith("ra-") ->
            variant.removePrefix("ra-").let { if (it == "unknown") "核心未知" else it }
        variant.startsWith("pp-") ->
            variant.removePrefix("pp-").let { if (it == "unknown") "PPSSPP 版本未知" else "PPSSPP $it" }
        variant.startsWith("dr-") ->
            variant.removePrefix("dr-").let { if (it == "unknown") "DraStic 版本未知" else "DraStic $it" }
        variant.startsWith("ml-") ->
            variant.removePrefix("ml-").let { if (it == "unknown") "melonDS 版本未知" else "melonDS $it" }
        variant.startsWith("ps2-") ->
            variant.removePrefix("ps2-").let { if (it == "unknown") "ARMSX2 版本未知" else "ARMSX2 $it" }
        variant.startsWith("duck-") ->
            variant.removePrefix("duck-").let { if (it == "unknown") "DuckStation 版本未知" else "DuckStation $it" }
        else -> variant
    }
}
