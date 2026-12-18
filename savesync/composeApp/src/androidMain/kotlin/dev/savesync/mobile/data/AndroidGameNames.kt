package dev.savesync.mobile.data

import android.content.Context
import dev.savesync.mobile.domain.GameNames

/**
 * 从 APK assets 读离线游戏名库（v1.82）。
 *
 * assets 由 `build.gradle.kts` 把 `composeResources/files/names/` 直接挂进来，
 * 与生成脚本的产物是同一份文件——不在源码里复制第二份，避免出现"改了产物忘了改 assets"。
 *
 * 3MB TSV 只在 App 启动时读一次（`SyncEngineFactory` 的属性初始化），不逐行 IO。
 * **任何异常都退化为空表**：名称库是锦上添花，读不到时界面与接入前逐字一致，
 * 绝不能因为一个资源文件把恢复页/待确认页卡死。
 */
object AndroidGameNames {

    fun load(context: Context): GameNames = runCatching {
        val ids = context.assets.open("id-names.tsv").bufferedReader(Charsets.UTF_8).use { it.readText() }
        val names = context.assets.open("name-cn.tsv").bufferedReader(Charsets.UTF_8).use { it.readText() }
        GameNames.parse(ids, names)
    }.getOrElse { GameNames.EMPTY }
}
