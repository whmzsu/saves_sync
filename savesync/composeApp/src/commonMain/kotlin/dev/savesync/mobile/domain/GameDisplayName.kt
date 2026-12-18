package dev.savesync.mobile.domain

/**
 * 游戏显示名（v1.83 / 0.3.35）：把离线多语言名称库接进 UI 的**唯一判据源**。
 *
 * 名字必须有两个字段，不能合并成一行字符串：
 * - [title]：主标题，按界面语言选名字（见 [GameNames]）；
 * - [original]：原 ID / 文件名，**只在 [title] 被库换掉时非空**，UI 用灰色小字显示——
 *   用户还要靠它对上模拟器目录里的存档；名字换了但身份没换。
 *
 * **查不到 ≠ 没这个名字**：一律回落原名，不编造"未知游戏"。
 * **库加载失败 = 空表**：所有查询回落原名，不抛异常、不阻塞扫描。
 */
data class GameDisplayName(
    val title: String,
    val original: String? = null,
)

/** 一行名称库的三种写法。空串 = 原始数据源没给这个语言的名字，运行时跳过。 */
data class LocalizedNames(
    val zh: String,
    val en: String,
    val ja: String,
)

/**
 * 离线名称库（commonMain 纯逻辑，TSV 文本由平台侧读进来）。
 *
 * 优先级链（与 `docs/设计-游戏显示名接入.md` 一致，改这里必须改那份表）：
 * 1. 调用方给的**本地真名**（PPSSPP 的 PARAM.SFO TITLE）非空 → 直接用，库不覆盖；
 * 2. `gameId` 精确命中 `id-names.tsv`，否则归一化"槽位末段"命中 `name-localized.tsv`；
 * 3. 命中行里按界面语言取值：**当前语言 → 英文 → 中文 → 日文 → 原名**，取第一个非空；
 * 4. 都没命中 → 原样返回，UI 保持今天的名字。
 *
 * 界面语言由平台侧传 BCP-47 tag（如 `zh-CN` / `ja-JP` / `en-US`），[languageOf] 归一化成四类：
 * - `zh*` → 中文优先；`ja*` → 日文优先；`en*` 和其他语言 → 英文优先。
 * 其他语言没有对应译名时按英文→中文→日文兜底，不是机器翻译。
 *
 * 归一化规则与 Python `build_name_db.py` 同源：
 * `NFKC → 小写 → 去 ()/[] → 只留 [0-9a-z中文]`。
 * 生成侧先做 NFKC 再 lower，这里顺序必须一致，否则兼容字符 join 不上。
 */
class GameNames private constructor(
    private val idNames: Map<String, LocalizedNames>,
    private val nameByKey: Map<String, LocalizedNames>,
    private val language: Language,
) {
    enum class Language { ZH, EN, JA, OTHER }

    /**
     * @param gameId 形如 `psp:ULJM05440`；前缀大小写敏感，必须与产物表一致。
     * @param rawName 调用方原本要显示的名字（槽位路径末段 / 文件名），查不到时原样返回。
     * @param localTitle 本地身份自带的真名，非 null 且非空时优先——本地真名比离线表更贴近这份存档。
     */
    fun of(gameId: String, rawName: String, localTitle: String? = null): GameDisplayName {
        if (!localTitle.isNullOrBlank()) return GameDisplayName(localTitle, null)
        val names = idNames[gameId] ?: run {
            val key = normalize(rawName)
            if (key.isEmpty()) null else nameByKey[key]
        } ?: return GameDisplayName(rawName, null)
        val title = pick(names)
        return if (title.isBlank() || title == rawName) {
            GameDisplayName(rawName, null)
        } else {
            GameDisplayName(title, rawName)
        }
    }

    /** 当前语言列优先，其余按英文→中文→日文兜底；同名列去重不影响结果。 */
    private fun pick(n: LocalizedNames): String {
        val ordered = when (language) {
            Language.ZH -> listOf(n.zh, n.en, n.ja)
            Language.JA -> listOf(n.ja, n.en, n.zh)
            Language.EN, Language.OTHER -> listOf(n.en, n.zh, n.ja)
        }
        return ordered.firstOrNull { it.isNotBlank() }.orEmpty()
    }

    companion object {
        /** 空库：加载失败时全局兜底，界面与没接入时逐字一致。 */
        val EMPTY = GameNames(emptyMap(), emptyMap(), Language.ZH)

        /**
         * 由两份 TSV 文本构造。调用方用 `runCatching { GameNames.parse(...) }.getOrDefault(GameNames.EMPTY)`
         * 兜住解析异常，绝不让名称库把 App 起不来。
         *
         * 产物字段转义与 `build_name_db.py` 的 `write_tsv` 相反：`\\`→`\`，`\t`→tab，`\n`→换行。
         */
        fun parse(
            idTsv: String,
            nameTsv: String,
            language: Language = Language.ZH,
        ): GameNames {
            val ids = LinkedHashMap<String, LocalizedNames>()
            idTsv.lineSequence().forEachIndexed { index, line ->
                if (line.isEmpty()) return@forEachIndexed
                val c = line.split('\t').map { it.unescape() }
                if (index == 0 && c.firstOrNull() == "gameId") return@forEachIndexed
                if (c.size < 4 || c[0].isBlank()) return@forEachIndexed
                ids[c[0]] = LocalizedNames(c[1], c[2], c[3])
            }
            val names = LinkedHashMap<String, LocalizedNames>()
            nameTsv.lineSequence().forEachIndexed { index, line ->
                if (line.isEmpty()) return@forEachIndexed
                val c = line.split('\t').map { it.unescape() }
                if (index == 0 && c.firstOrNull() == "nameKey") return@forEachIndexed
                if (c.size < 4 || c[0].isBlank()) return@forEachIndexed
                names[c[0]] = LocalizedNames(c[1], c[2], c[3])
            }
            return GameNames(ids, names, language)
        }

        /** BCP-47 tag → 显示语言四类；`zh-Hant` 也归 ZH（当前产物只有简中一种中文写法）。 */
        fun languageOf(tag: String?): Language {
            val t = tag?.trim().orEmpty()
            return when {
                t.startsWith("zh", ignoreCase = true) -> Language.ZH
                t.equals("ja", ignoreCase = true) || t.startsWith("ja-", ignoreCase = true) -> Language.JA
                t.equals("en", ignoreCase = true) || t.startsWith("en-", ignoreCase = true) -> Language.EN
                else -> Language.OTHER
            }
        }

        /**
         * 与 Python `norm()` 同源的 NFKC 轻量实现：全角 ASCII / 全角空格折叠。
         * 名称库键以 ASCII + 中文为主，完整 NFKC（如组合音标）由 1000 条样本单测守住；
         * 若将来出现兼容字符 join 不上的样本，在这里补折叠，不要改 Python 侧产物格式。
         */
        internal fun normalize(raw: String): String {
            val folded = buildString {
                for (ch in raw) {
                    val code = ch.code
                    val mapped = when {
                        code in 0xFF01..0xFF5E -> code - 0xFEE0
                        code == 0x3000 -> 0x20
                        else -> code
                    }
                    append(mapped.toChar())
                }
            }.lowercase()
            val noBrackets = folded.replace(Regex("\\([^)]*\\)|\\[[^\\]]*\\]"), "")
            return noBrackets.filter { it in '0'..'9' || it in 'a'..'z' || it in '\u4e00'..'\u9fff' }
        }

        private fun String.unescape(): String {
            val out = StringBuilder(length)
            var i = 0
            while (i < length) {
                val c = this[i]
                if (c == '\\' && i + 1 < length) {
                    when (this[i + 1]) {
                        '\\' -> { out.append('\\'); i += 2; continue }
                        't' -> { out.append('\t'); i += 2; continue }
                        'n' -> { out.append('\n'); i += 2; continue }
                    }
                }
                out.append(c)
                i++
            }
            return out.toString()
        }
    }
}
