package dev.savesync.mobile.sync

import dev.savesync.mobile.domain.RootBinding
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

        // 未知适配器（注册表扩展 / 老数据）：至少首字母大写，别把内部 id 原样抛给用户
        else -> emulatorId.replaceFirstChar { it.uppercase() }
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
