package dev.savesync.mobile.domain

import dev.savesync.mobile.util.sha256Hex

/**
 * 游戏身份（架构 §3.1）。
 *
 * 主匹配键是 [gameId]——从存档路径/文件名提取的稳定 ID，**不是完整路径**。
 *
 * 生成规则（v1.11 定稿，见 `GameIds`）：
 * - PSP：`psp:<SAVEDATA 目录名>`，如 `psp:ULJM05440`
 * - RetroArch：`retroarch:<core>/<ROM名去扩展名>`，如 `retroarch:snes9x/Super Mario World`
 * - NDS：`nds:<存档文件名去扩展名>`，如 `nds:Pokemon White`
 *
 * `platform` 只有 `psp` / `retroarch` / `nds` / `custom` 四个值，**core 不进 platform**。
 */
data class GameIdentity(
    val platform: String,
    val gameId: String,
    val contentHash: String? = null,
    val displayName: String,
    val sourceEmulator: String,
    val aliases: List<String> = emptyList(),
)

/** `gameId` 的构造器——把命名规则集中在一处，避免每个适配器各写一份正则。 */
object GameIds {

    const val PLATFORM_PSP = "psp"
    const val PLATFORM_RETROARCH = "retroarch"

    /** NDS（DraStic）：身份取自存档文件名，`.dsv` 与 `.dss` 同名即同一个游戏。 */
    const val PLATFORM_NDS = "nds"

    /** 自定义目录（v1.35）：不解析任何模拟器规则，整个目录就是一个存档。 */
    const val PLATFORM_CUSTOM = "custom"

    /** 扁平布局（`sort_savefiles_enable = false`）下没有 core 段，用这个占位保持键结构一致。 */
    const val FLAT_CORE = "_flat"

    fun psp(saveDirName: String): String = "$PLATFORM_PSP:$saveDirName"

    /**
     * DraStic 的 `gameId`：`nds:<文件名去扩展名>`。
     *
     * 电池存档 `.dsv` 与即时存档 `.dss` 同名，所以**同一个游戏的两类存档天然归到同一个键**，
     * 不需要额外对齐。代价是改名等于换游戏——但 DraStic 本来就用文件名当游戏名，
     * 用户在模拟器里改名的同时存档文件也跟着改名，两边一致。
     */
    fun nds(stem: String): String = "$PLATFORM_NDS:$stem"

    /**
     * 自定义目录的 `gameId`：`custom:<名称>`。
     *
     * 键必须与**本机路径**无关，否则换机就废了：新机器上同一个存档集多半挂在
     * 另一个路径下（`/sdcard/GBA` vs `/storage/emulated/0/GBA`），按路径 hash 当键，
     * 云端旧版本会对不上任何东西。所以身份就是用户起的名字——这也是"自定义模拟器名称"
     * 真正的语义：名字是身份，路径只是这台机器的落点。
     *
     * 代价：**改名等于换一个游戏**，云端旧版本留在旧名字下（界面上要写清楚）。
     */
    fun custom(name: String): String = "$PLATFORM_CUSTOM:$name"

    fun retroArch(core: String?, romFileNameWithoutExt: String): String {
        val safeCore = core?.takeIf { it.isNotBlank() } ?: FLAT_CORE
        return "$PLATFORM_RETROARCH:$safeCore/$romFileNameWithoutExt"
    }

    /** 从 `gameId` 解析出 core（仅 RetroArch 有效），供 UI 显示 `RetroArch · snes9x`。 */
    fun coreOf(gameId: String): String? {
        val rest = gameId.removePrefix("$PLATFORM_RETROARCH:")
        if (rest == gameId) return null
        val idx = rest.indexOf('/')
        if (idx <= 0) return null
        return rest.substring(0, idx).takeIf { it != FLAT_CORE }
    }
}

/** 身份解析入口（§3.1）：适配器只管给出候选，规范化与别名合并在这里。 */
interface IdentityResolver {
    suspend fun resolve(raw: GameIdentity, aliases: Map<String, String>): GameIdentity
}
