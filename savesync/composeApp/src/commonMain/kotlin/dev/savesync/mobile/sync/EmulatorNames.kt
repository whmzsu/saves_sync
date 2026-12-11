package dev.savesync.mobile.sync

import dev.savesync.mobile.domain.RootBinding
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
