package dev.savesync.mobile.data

import android.content.Context
import dev.savesync.mobile.domain.GameNames
import java.util.Locale

/**
 * 从 APK assets 读离线游戏名库（v1.82 / 0.3.36；0.3.37 起进程级缓存 + 延迟加载）。
 *
 * 0.3.38 起 assets 直接来自标准 Android 目录 `src/androidMain/assets/game-names.tsv`
 * （由 `build_name_db.py` 生成到该处，与生成脚本是同一份文件；不再经 composeResources，
 * 避免 APK 里被挂载 + Compose 复制成两份）。
 * 0.3.36 起只读单文件 `game-names.tsv`（platform / id / nameKey / 三语言名）。
 *
 * 界面语言取 `configuration.locales[0]`：它同时反映**系统语言**和 Android 13+ 用户在
 * 系统设置里给本 App 单独选的**应用语言**，不需要 App 自己再做一套语言开关。
 * 若以后在 App 内加语言设置，把选中的 BCP-47 tag 传给 [appLanguageTag] 即可覆盖。
 *
 * 性能与缓存（`docs/设计-名称库加载性能.md`）：
 * - 约 4.8MB / 60,283 行 TSV 整表解析一次约数百毫秒、常驻约 23MB；
 * - 进程内按归一化后的语言类别缓存，**只保留最近一种语言**（切语言时重解析替换旧实例），
 *   同一语言重复 `load()` 不再读盘；
 * - 读取/解析异常也按空表缓存，后续不重复重试，界面照旧回落原名；
 * - `load()` 是同步读盘解析，**首次调用必须在 IO 上下文**（目前由 `MainActivity` 的
 *   `buildPullService` / `buildPendingService` 包 `Dispatchers.IO`，`SyncEngineFactory` 延迟触发）。
 */
object AndroidGameNames {

    private const val TSV_ASSET = "game-names.tsv"

    private val cache = GameNamesCache()

    /**
     * 取当前语言的名称库。失败（资源缺失/解析异常）返回空表并缓存，绝不抛出。
     *
     * 首次解析会阻塞调用线程数百毫秒，调用方负责放到 IO 线程。
     */
    fun load(context: Context, appLanguageTag: String? = null): GameNames {
        val tag = appLanguageTag?.takeIf { it.isNotBlank() } ?: systemLanguageTag(context)
        val language = GameNames.languageOf(tag)
        return cache.get(language) {
            context.assets.open(TSV_ASSET).bufferedReader(Charsets.UTF_8).use { it.readText() }
        }
    }

    private fun systemLanguageTag(context: Context): String = runCatching {
        val locales = context.resources.configuration.locales
        if (locales.isEmpty) Locale.getDefault().toLanguageTag() else locales[0].toLanguageTag()
    }.getOrElse { Locale.getDefault().language }
}

/**
 * 名称库单实例缓存（按语言类别键控，只保留最近一种）。
 *
 * 首次读取/解析串行化：并发同语言请求只解析一次；解析结果只读，线程间安全发布。
 * 读取/解析异常按 [GameNames.EMPTY] 缓存，后续不重试、不抛出。
 */
internal class GameNamesCache {

    private data class Cached(
        val language: GameNames.Language,
        val names: GameNames,
    )

    private var cache: Cached? = null

    @Synchronized
    fun get(language: GameNames.Language, readTsv: () -> String): GameNames {
        cache?.let { if (it.language == language) return it.names }
        val loaded = runCatching { GameNames.parse(readTsv(), language) }
            .getOrElse { GameNames.EMPTY }
        cache = Cached(language, loaded)
        return loaded
    }
}
