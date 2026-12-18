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
 * - 3DS：`3ds:<16 位标题 ID>`，如 `3ds:00040000001a0000`
 * - PS2：`ps2:<槽位>`，只有 `ps2:memcard` / `ps2:savestate` 两个值（整卡与整快照目录）
 * - PS1（DuckStation）：`ps1:<游戏键>`，记忆卡取游戏标题、即时存档取序列号（一文件一槽位）
 * - PS Vita（Vita3K）：`vita:<9 位标题 ID>`，如 `vita:PCSE00001`（整目录槽位）
 *
 * `platform` 只有 `psp` / `retroarch` / `nds` / `melonds` / `3ds` / `ps2` / `ps1` / `vita` / `custom` 九种值，**core 不进 platform**。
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

    /**
     * NDS（melonDS）：**与 DraStic 分开**。
     *
     * 两家的存档格式不同（`.dsv` vs `.sav`），共用 `nds:` 会让恢复页把 melonDS 的档
     * 交给 DraStic 适配器写回——v1.59 修过同一类"认错主人"的问题。分开的代价是
     * 同一个游戏在两个模拟器下是两个条目、不能互相迁移，这符合事实。
     */
    const val PLATFORM_MELONDS = "melonds"

    /** 自定义目录（v1.35）：不解析任何模拟器规则，整个目录就是一个存档。 */
    const val PLATFORM_CUSTOM = "custom"

    /**
     * 3DS（Azahar / Citra / Lime3DS）：身份是**标题 ID**，不是文件名。
     *
     * 与 `nds` / `melonds` 都不共用：那两家的键是"文件名去扩展名"，3DS 的键是
     * 16 位十六进制的 title id（存档目录名就是它）。共用前缀会让恢复页把 3DS 的
     * 目录型槽位交给单文件适配器写回——v1.59 那类"认错主人"。
     *
     * 键里**不含路径**：`<id0>/<id1>` 两层在真机上可能不同（本机样本恰好全 0），
     * 进了键就会让同一份存档在换机后变成两个身份，云端旧版本再也对不上。
     */
    const val PLATFORM_3DS = "3ds"

    /**
     * PS2（ARMSX2）：身份是**槽位**不是游戏，见 [GameIds.ps2]。
     *
     * 只认 ARMSX2 一家。NetherSX2 / AetherSX2 的存档固定在 `Android/data/xyz.aethersx2.android/`
     * 且官方明确不能改（issue #27 “Not with how it's currently designed”），
     * 我们读不到那个位置，所以不给它们留前缀——留了就会让恢复页把槽位交给一个
     * 永远写不进正确位置的适配器。
     */
    const val PLATFORM_PS2 = "ps2"

    /**
     * PS1（DuckStation）：身份是文件名去掉存档位后缀后的**游戏键**。
     *
     * - 记忆卡 `<游戏标题>_<卡槽>.mcd` / `shared_card_<卡槽>.mcd` → 键 = 标题（或 `shared_card`）
     * - 即时存档 `<序列号>_<槽位>.sav` / `<序列号>_resume.sav` → 键 = 序列号
     *
     * 卡片用游戏标题、快照用序列号，两者同名不了，所以同一游戏的两类存档是**两个独立条目**
     * （各自可独立回滚，像 PS2 的 memcard / savestate 那样）；不强行拼接成同一个键。
     * 只认共享存储里的 `/storage/emulated/0/duckstation`（Android 版的固定路径）。
     */
    const val PLATFORM_PS1 = "ps1"

    /**
     * PS Vita（Vita3K）：身份是**9 位标题 ID**（`ux0/user/00/savedata/<TITLE_ID>/` 的目录名）。
     *
     * 与 3DS 同构：槽位是整个游戏存档目录，`gameId = vita:<TITLE_ID>`（统一大写）。
     * 键里不含数据目录路径——换机后用户选的数据目录可能不同，路径进了键云端旧版本就对不上。
     * 只认 Vita3K（Android 官方包名）；其余 Vita 模拟器没有可用的公开版本。
     */
    const val PLATFORM_VITA = "vita"

    /** 扁平布局（`sort_savefiles_enable = false`）下没有 core 段，用这个占位保持键结构一致。 */
    const val FLAT_CORE = "_flat"

    fun psp(saveDirName: String): String = "$PLATFORM_PSP:$saveDirName"

    /** PSP 标题 ID 前缀：4 位字母 + 5 位数字（如 `NPHG00092` / `ULJM05800`）。 */
    private val PSP_TITLE_ID_PREFIX = Regex("^([A-Za-z]{4}[0-9]{5})")

    /**
     * 从 PSP 标准存档目录名 / 即时存档名里取**基准标题 ID**（仅名字库匹配用，不改身份）。
     *
     * 真机实测的目录名常在 9 位标题 ID 后带槽位/版本后缀：
     * - SAVEDATA：`NPHG00092DATA00`、`NPHG00092PROFILE00`、`ULJM05798SYSDATA`、`UCJS100900000`
     * - PPSSPP_STATE：`NPHG00092_1.00_0`、`ULJM05800_1.02`、`NPHG00092_1.00_4.undo`
     *
     * 名称库只有 9 位标题 ID 的条目，原样拿去查必然不中。这里只抽出开头 9 位并转大写；
     * 不像标题 ID 的串返回 null，由调用方保持原名兜底——不猜、不改 [psp] 的 gameId。
     */
    fun pspBaseTitleId(raw: String): String? =
        PSP_TITLE_ID_PREFIX.find(raw.trim())?.groupValues?.get(1)?.uppercase()

    /**
     * DraStic 的 `gameId`：`nds:<文件名去扩展名>`。
     *
     * 电池存档 `.dsv` 与即时存档 `.dss` 同名，所以**同一个游戏的两类存档天然归到同一个键**，
     * 不需要额外对齐。代价是改名等于换游戏——但 DraStic 本来就用文件名当游戏名，
     * 用户在模拟器里改名的同时存档文件也跟着改名，两边一致。
     */
    fun nds(stem: String): String = "$PLATFORM_NDS:$stem"

    /**
     * melonDS 的 `gameId`：`melonds:<ROM 名去扩展名>`。
     *
     * 存档名就是 ROM 名换扩展名（`.nds` → `.sav`），`.ml0`-`.ml8` 同前缀，
     * 所以一个游戏的三类文件天然归到同一个键。**改名等于换游戏**——melonDS 本身
     * 也是按文件名找存档，用户改 ROM 名时模拟器同样会读不到旧档，两边一致。
     */
    fun melonds(stem: String): String = "$PLATFORM_MELONDS:$stem"

    /**
     * 3DS 的 `gameId`：`3ds:<tid16>`，如 `3ds:00040000001a0000`。
     *
     * 入参统一折叠成小写：3DS 自己的目录名是小写，但用户可能从别处粘贴大写；
     * 大小写不同的两个键在云端就是两个游戏。
     */
    fun threeDs(titleId: String): String = "$PLATFORM_3DS:${titleId.lowercase()}"

    /**
     * PS2（ARMSX2）的 `gameId`：`ps2:<槽位名>`，只有 `memcard` / `savestate` 两个值。
     *
     * 与其余平台最大的不同：**键不是"游戏"，是"槽位"**。PS2 的记忆卡是整卡共享
     * （`Mcd001.ps2` 里装着所有游戏的进度），即时存档平铺在 `sstates/` 里靠文件名区分，
     * 两者都没有"一个游戏一个目录"的形态。硬按游戏切会让恢复时"快照与卡片不一致"
     * ——恢复 A 游戏的快照，卡片里 B 游戏的存档跟着被换掉。
     *
     * 所以这里如实承认粒度：两个身份各代表一整类存档，跨设备也只认这两条。
     */
    fun ps2(slot: String): String = "$PLATFORM_PS2:$slot"

    /** PS1（DuckStation）的 `gameId`：`ps1:<游戏键>`（记忆卡 = 标题，快照 = 序列号）。 */
    fun ps1(gameKey: String): String = "$PLATFORM_PS1:$gameKey"

    /**
     * PS Vita（Vita3K）的 `gameId`：`vita:<9 位标题 ID>`，统一折叠成大写。
     *
     * 大小写不同的两个键在云端就是两个游戏；标题 ID 的规范写法是大写（`PCSE00001`）。
     */
    fun vita(titleId: String): String = "$PLATFORM_VITA:${titleId.uppercase()}"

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
