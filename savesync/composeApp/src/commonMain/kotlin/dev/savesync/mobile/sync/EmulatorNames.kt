package dev.savesync.mobile.sync

import dev.savesync.mobile.domain.GameIds
import dev.savesync.mobile.domain.RootBinding
import dev.savesync.mobile.emulator.Ps2Adapter
import dev.savesync.mobile.emulator.RetroArchAdapter
import dev.savesync.mobile.emulator.WholeDirAdapter

/**
 * `emulatorId` → 用户看得懂的名字（v1.37）。
 *
 * 抽出来是因为有三处要在**同一口径**下说这个名字：主页卡片标题、设置页开关、
 * 路径冲突提示。冲突提示里写「PPSSPP 已经用了这个目录」，用户就得能在主页上
 * 找到一张叫 PPSSPP 的卡片；两处各拼一套字符串，迟早说成两个名字。
 */
object EmulatorNames {

    fun of(emulatorId: String): String = when {
        WholeDirAdapter.isCustomEmulatorId(emulatorId) ->
            emulatorId.removePrefix(WholeDirAdapter.EMULATOR_PREFIX).ifBlank { CUSTOM_FALLBACK }

        emulatorId == "ppsspp" -> "PPSSPP"
        emulatorId == "retroarch" -> "RetroArch"
        // v1.60 补齐：DraStic 之前一直靠兜底的"首字母大写"碰巧显示对了（DraStic），
        // 所以没暴露；melonDS 一进去就变成 "Melonds"——品牌名的大小写不是靠兜底能猜对的。
        // 加新适配器时**必须**在这里登记，兜底只负责"别把内部 id 原样抛给用户"。
        emulatorId == "drastic" -> "DraStic"
        emulatorId == "melonds" -> "melonDS"
        // v1.78：3DS 是平台名（三家 fork 共用一份存档格式），卡片标题就写平台
        emulatorId == "3ds" -> "3DS"
        // v1.79：只认 ARMSX2；NetherSX2/AetherSX2 读不到存档，不做
        emulatorId == "ps2" -> "PS2"
        // v1.80：PS1（DuckStation）；Android 版用户目录固定、在共享存储里可直接读写
        emulatorId == "duckstation" -> "DuckStation"
        // v1.81：PS Vita（Vita3K）；数据目录可在首启向导里改到共享存储
        emulatorId == "vita3k" -> "Vita3K"

        // 未知适配器（注册表扩展 / 老数据）：至少首字母大写，别把内部 id 原样抛给用户
        else -> emulatorId.replaceFirstChar { it.uppercase() }
    }

    /**
     * 云端**槽位**的名字（v1.79）：固定槽位的适配器才有这一条。
     *
     * 恢复页的条目名默认取"槽位路径末段"（`SAVEDATA/ULJM05440` 取末段、`.p2s` 去扩展名），
     * 对"一个游戏一个文件名"的模拟器成立。但 PS2 的槽位名是**固定的目录名**
     * （`memcards` / `sstates`），照末段显示就是一排 `memcards` / `sstates`——与自定义目录
     * 当年那排 `root` 是同一个毛病（见 `CloudPullService.displayNameOfSlot` 的 custom 分支）。
     *
     * 名字只在这里写一次，取自适配器常量；引擎只负责问一句，不自己拼。
     * 返回 null = 这个槽位按路径末段取名（现有全部适配器）。
     */
    fun slotLabel(gameId: String): String? = when (gameId) {
        GameIds.ps2(Ps2Adapter.SLOT_MEMCARD) -> Ps2Adapter.LABEL_MEMCARD
        GameIds.ps2(Ps2Adapter.SLOT_SAVESTATE) -> Ps2Adapter.LABEL_SAVESTATE
        else -> null
    }

    fun of(binding: RootBinding): String = when {
        WholeDirAdapter.isCustomEmulatorId(binding.emulatorId) ->
            binding.customLabel?.takeIf { it.isNotBlank() }
                ?: WholeDirAdapter.nameOf(binding).ifBlank { CUSTOM_FALLBACK }

        else -> of(binding.emulatorId)
    }

    /** 自定义目录连名字都没留下时的兜底标题（不许出现空标题的卡片）。 */
    const val CUSTOM_FALLBACK = "自定义目录"
}

/**
 * 一个根的**用途**（v1.46）：`rootKey` 是内部键（`saves` / `states`），不能直接给用户看。
 *
 * 只在"同一个模拟器下有多个根"时才派上用场——RetroArch 有两个根时，主页上会出现两行路径，
 * 只写路径的话用户得自己认出哪个是即时存档；单根时不显示标签，多一行字只是噪音。
 * 没有登记的组合返回 null（例如 PPSSPP 的 `memstick` / `sdcard`：它们都是"存档目录"，
 * 差别只在路径，标签反而会让人以为功能不同）。
 */
object RootLabels {

    fun of(emulatorId: String, rootKey: String): String? = when {
        emulatorId == RetroArchAdapter.ID && rootKey == RetroArchAdapter.ROOT_KEY_STATES -> "即时存档"
        emulatorId == RetroArchAdapter.ID && rootKey == RetroArchAdapter.ROOT_KEY -> "游戏存档"
        else -> null
    }
}
