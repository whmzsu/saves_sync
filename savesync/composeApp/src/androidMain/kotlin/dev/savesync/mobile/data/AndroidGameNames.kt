package dev.savesync.mobile.data

import android.content.Context
import dev.savesync.mobile.domain.GameNames
import java.util.Locale

/**
 * 从 APK assets 读离线游戏名库（v1.83 / 0.3.35）。
 *
 * assets 由 `build.gradle.kts` 把 `composeResources/files/names/` 直接挂进来，
 * 与生成脚本的产物是同一份文件——不在源码里复制第二份，避免出现"改了产物忘了改 assets"。
 *
 * 界面语言取 `configuration.locales[0]`：它同时反映**系统语言**和 Android 13+ 用户在
 * 系统设置里给本 App 单独选的**应用语言**，不需要 App 自己再做一套语言开关。
 * 若以后在 App 内加语言设置，把选中的 BCP-47 tag 传给 [appLanguageTag] 即可覆盖。
 *
 * 3MB TSV 只在 App 启动时读一次（`SyncEngineFactory` 的属性初始化），不逐行 IO。
 * **任何异常都退化为空表**：名称库是锦上添花，读不到时界面与接入前逐字一致，
 * 绝不能因为一个资源文件把恢复页/待确认页卡死。
 */
object AndroidGameNames {

    fun load(context: Context, appLanguageTag: String? = null): GameNames = runCatching {
        val ids = context.assets.open("id-names.tsv").bufferedReader(Charsets.UTF_8).use { it.readText() }
        val names = context.assets.open("name-localized.tsv").bufferedReader(Charsets.UTF_8).use { it.readText() }
        val tag = appLanguageTag?.takeIf { it.isNotBlank() } ?: systemLanguageTag(context)
        GameNames.parse(ids, names, GameNames.languageOf(tag))
    }.getOrElse { GameNames.EMPTY }

    private fun systemLanguageTag(context: Context): String = runCatching {
        val locales = context.resources.configuration.locales
        if (locales.isEmpty) Locale.getDefault().toLanguageTag() else locales[0].toLanguageTag()
    }.getOrElse { Locale.getDefault().language }
}
