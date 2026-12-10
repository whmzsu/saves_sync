package dev.savesync.mobile.net

import dev.savesync.mobile.util.parseHttpDate

/** PROPFIND 响应里的一条记录。 */
data class DavEntry(
    /** 解码后的路径（去掉 scheme/host），如 `/save-sync/v1/games/psp%3AULJS00001/`。 */
    val path: String,
    val name: String,
    val isCollection: Boolean,
    val size: Long,
    val lastModified: Long?,
)

/**
 * `multistatus` 解析。
 *
 * 没有引 XML 库：KMP 侧没有标准 XML 解析器，而 PROPFIND 的响应结构固定得可怜
 * （每家的区别只有命名空间前缀 `D:` / `d:` / `lp1:` / 无前缀）。为这点结构引一个
 * 多平台 XML 依赖不划算，但**必须按标签名解析，不能按字面 `<D:` 匹配**——否则换一家服务器就全空。
 */
object DavXml {

    private val RESPONSE = Regex("""<(?:\w+:)?response\b[^>]*>(.*?)</(?:\w+:)?response>""", RegexOption.DOT_MATCHES_ALL)
    private val HREF = Regex("""<(?:\w+:)?href[^>]*>(.*?)</(?:\w+:)?href>""", RegexOption.DOT_MATCHES_ALL)
    private val LENGTH = Regex("""<(?:\w+:)?getcontentlength[^>]*>\s*(\d+)\s*<""")
    private val MODIFIED = Regex("""<(?:\w+:)?getlastmodified[^>]*>(.*?)</(?:\w+:)?getlastmodified>""", RegexOption.DOT_MATCHES_ALL)
    private val IS_COLLECTION = Regex("""<(?:\w+:)?collection\s*/?>""")

    fun parse(xml: String): List<DavEntry> = RESPONSE.findAll(xml).mapNotNull { m ->
        val body = m.groupValues[1]
        val href = HREF.find(body)?.groupValues?.get(1)?.trim()?.let(::xmlUnescape) ?: return@mapNotNull null
        val path = pathOf(href).trimEnd('/').ifEmpty { "/" }
        DavEntry(
            path = path,
            name = path.substringAfterLast('/'),
            isCollection = IS_COLLECTION.containsMatchIn(body),
            size = LENGTH.find(body)?.groupValues?.get(1)?.toLongOrNull() ?: 0L,
            lastModified = MODIFIED.find(body)?.groupValues?.get(1)?.let { parseHttpDate(it) },
        )
    }.toList()

    /** 把 `https://host:8080/a/b/`、`/a/b/` 统一成 `/a/b`（保留百分号编码原文，用前再解码）。 */
    fun pathOf(href: String): String {
        val noScheme = when {
            href.startsWith("http://") || href.startsWith("https://") -> {
                val afterScheme = href.substringAfter("://")
                val slash = afterScheme.indexOf('/')
                if (slash < 0) "/" else afterScheme.substring(slash)
            }
            else -> href
        }
        return noScheme
    }

    private fun xmlUnescape(s: String): String = s
        .replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&apos;", "'")
}

/** `Depth: 1` 的请求体：只要最少的属性，属性名一律用 `D:`。 */
val PROPFIND_DEPTH1 = """<?xml version="1.0" encoding="utf-8"?>
<D:propfind xmlns:D="DAV:">
  <D:prop>
    <D:resourcetype/>
    <D:getcontentlength/>
    <D:getlastmodified/>
    <D:getetag/>
  </D:prop>
</D:propfind>""".trimIndent()
