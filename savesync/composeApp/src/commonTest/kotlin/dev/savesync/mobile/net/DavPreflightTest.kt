package dev.savesync.mobile.net

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 六项预检的契约测试。
 *
 * FakeDav 按请求方法/头返回不同结果，逐一模拟四家实测行为（§8.6）：
 * 全通过、401、404、MKCOL 405、PUT 只读、无 If-None-Match、无 MOVE、HTTP。
 */
class DavPreflightTest {

    private val base = "https://cloud.example.com/dav"

    private class FakeDav {
        var propfindRoot = HttpStatusCode.MultiStatus
        var mkcol = HttpStatusCode.Created
        var dirExists = false
        var put = HttpStatusCode.Created
        var getBody: ByteArray? = null // 设了就返回这个内容，否则回显最后一次 PUT
        var delete = HttpStatusCode.NoContent
        var conditional = HttpStatusCode.PreconditionFailed
        var move = HttpStatusCode.Created
        var optionsAllow = "OPTIONS, GET, PUT, PROPFIND, MKCOL, DELETE, MOVE, LOCK"
        var exactPayload: ByteArray? = null
        var lastPut: ByteArray? = null
        var conditionalHeaderSeen = false
        var moveOverwriteHeaderSeen = false

        /**
         * 可选的目录树：`路径(不含尾斜杠) → 子项 (路径, 是否目录)`。
         *
         * 只给计数相关的测试用——默认空，PROPFIND 仍只回自身一条，
         * 与真实服务器「空目录返回自己」的行为一致。
         */
        var tree: Map<String, List<Pair<String, Boolean>>> = emptyMap()

        fun engine() = MockEngine { req ->
            val path = req.url.encodedPath
            when (req.method.value) {
                "PROPFIND" -> if (path.endsWith(DavProtocol.ROOT)) {
                    respond(multistatus(path), propfindRoot, xmlHeaders())
                } else {
                    respond(multistatus(path), HttpStatusCode.MultiStatus, xmlHeaders())
                }

                "MKCOL" -> respond("", mkcol)

                "PUT" -> {
                    val body = req.body.toByteArray()
                    lastPut = body
                    if (req.headers["If-None-Match"] != null) {
                        conditionalHeaderSeen = true
                        respond("", conditional)
                    } else {
                        respond("", put)
                    }
                }

                "GET" -> {
                    val bytes = getBody ?: lastPut ?: ByteArray(0)
                    respond(
                        ByteReadChannel(bytes), HttpStatusCode.OK,
                        headersOf(HttpHeaders.ContentType, "application/octet-stream"),
                    )
                }

                "DELETE" -> respond("", delete)

                "MOVE" -> {
                    if (req.headers["Overwrite"] != null) moveOverwriteHeaderSeen = true
                    respond("", move)
                }

                "OPTIONS" -> respond(
                    ByteArray(0), HttpStatusCode.OK,
                    headersOf("Allow" to listOf(optionsAllow)),
                )

                else -> respondError(HttpStatusCode.MethodNotAllowed)
            }
        }

        private fun xmlHeaders() =
            headersOf(HttpHeaders.ContentType, "application/xml; charset=utf-8")

        private fun multistatus(path: String): String {
            val self = entry(path, isCollection = true)
            val children = tree[path.trimEnd('/')].orEmpty()
                .joinToString("") { (p, isCol) -> entry(p, isCol) }
            return """<?xml version="1.0"?><D:multistatus xmlns:D="DAV:">$self$children</D:multistatus>"""
        }

        private fun entry(path: String, isCollection: Boolean): String {
            val type = if (isCollection) "<D:resourcetype><D:collection/></D:resourcetype>" else "<D:resourcetype/>"
            val href = if (isCollection) "$path/" else path
            return """<D:response><D:href>$href</D:href><D:propstat><D:prop>$type</D:prop>""" +
                """<D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>"""
        }
    }

    private fun preflight(dav: FakeDav, baseUrl: String = base) = DavPreflight(
        http = HttpClient(dav.engine()),
        config = DavConfig(baseUrl, "admin", "pw"),
    )

    private fun check(report: PreflightReport, key: String) = report.checks.first { it.key == key }

    @Test
    fun `全通过时允许保存 能力位记录 MOVE 与 LOCK`() = runTest {
        val dav = FakeDav()
        val r = preflight(dav).run()

        assertTrue(r.canSave)
        assertTrue(r.capabilities.atomicWrite)
        assertTrue(r.capabilities.serverLock)
        assertTrue(r.conditionalWrite)
        assertTrue(r.statusText.startsWith("连接成功"))
        assertEquals(6, r.checks.size)
    }

    @Test
    fun `401 报凭据错误且不许保存`() = runTest {
        val r = preflight(FakeDav().apply { propfindRoot = HttpStatusCode.Unauthorized }).run()

        assertFalse(r.canSave)
        assertEquals(PreflightFatal.BAD_CREDENTIALS, r.fatal)
        assertTrue(r.statusText.contains("应用密码"))
    }

    @Test
    fun `404 报路径错误`() = runTest {
        val r = preflight(FakeDav().apply { propfindRoot = HttpStatusCode.NotFound }).run()

        assertFalse(r.canSave)
        assertEquals(PreflightFatal.NOT_FOUND, r.fatal)
        assertTrue(r.statusText.contains("路径不存在"))
    }

    @Test
    fun `MKCOL 405 但目录已存在时视为可建`() = runTest {
        val dav = FakeDav().apply { mkcol = HttpStatusCode.MethodNotAllowed; dirExists = true }
        // exists() 走 PROPFIND，FakeDav 对非根路径始终回 207 → 视为存在
        val r = preflight(dav).run()

        assertTrue(check(r, "mkcol").ok)
        assertTrue(r.canSave)
    }

    @Test
    fun `PUT 只读时不许保存 文案提示换可写目录`() = runTest {
        val r = preflight(FakeDav().apply { put = HttpStatusCode.Forbidden }).run()

        assertFalse(r.canSave)
        assertFalse(check(r, "rw").ok)
        assertTrue(check(r, "rw").detail.contains("可写"))
    }

    @Test
    fun `GET 读回内容不一致时不许保存`() = runTest {
        val r = preflight(FakeDav().apply { getBody = "不一样".encodeToByteArray() }).run()

        assertFalse(r.canSave)
        assertFalse(check(r, "rw").ok)
    }

    @Test
    fun `无 If-None-Match 时只降级不拦保存`() = runTest {
        val dav = FakeDav().apply { conditional = HttpStatusCode.Created }
        val r = preflight(dav).run()

        assertTrue(r.canSave)
        assertFalse(r.conditionalWrite)
        assertTrue(dav.conditionalHeaderSeen, "必须真的发出 If-None-Match 头去探")
        assertTrue(check(r, "conditional").detail.contains("先删后写"))
    }

    @Test
    fun `无 MOVE 时只降级不拦保存 且不发 Overwrite 头`() = runTest {
        val dav = FakeDav().apply { move = HttpStatusCode.MethodNotAllowed }
        val r = preflight(dav).run()

        assertTrue(r.canSave)
        assertFalse(r.capabilities.atomicWrite)
        assertFalse(dav.moveOverwriteHeaderSeen, "MOVE 不许发 Overwrite（Alist 语义相反）")
        assertTrue(check(r, "move").detail.contains("降级"))
    }

    @Test
    fun `HTTP 地址给警告但仍可保存`() = runTest {
        val r = preflight(FakeDav(), baseUrl = "http://192.168.1.68:8080").run()

        assertTrue(r.canSave)
        assertFalse(check(r, "https").ok, "HTTPS 项应标为警告")
        assertFalse(check(r, "https").blocking, "警告不能拦保存")
        assertTrue(check(r, "https").detail.contains("HTTPS"))
    }

    @Test
    fun `403 报没有写入权限`() = runTest {
        val r = preflight(FakeDav().apply { propfindRoot = HttpStatusCode.Forbidden }).run()

        assertFalse(r.canSave)
        assertEquals(PreflightFatal.FORBIDDEN, r.fatal)
        assertTrue(r.statusText.contains("写入权限"))
    }

    @Test
    fun `连接异常统一归为连不上`() = runTest {
        val client = HttpClient(MockEngine { throw IllegalStateException("boom") })
        val r = DavPreflight(client, DavConfig(base, "admin", "pw")).run()

        assertFalse(r.canSave)
        assertEquals(PreflightFatal.UNREACHABLE, r.fatal)
        assertTrue(r.statusText.contains("连不上"))
    }

    // ---- 云端存档计数（v1.31）----
    // 回归点：旧实现写死「游戏目录下就是版本」，而 PSP 的真实结构是
    // games/<游戏>/SAVEDATA/<游戏ID>/v<key>/，钻到 SAVEDATA 就停 → 真机 13 个游戏显示 0 个存档。

    private val root = "/save-sync/v1"
    private val gamesDir = "$root/games"

    /** 树里塞两个游戏：PSP 目录型（三层）+ RetroArch 文件型（版本名带 .sav）。 */
    private fun treeWithTwoShapes(): Map<String, List<Pair<String, Boolean>>> {
        val pspGame = "$gamesDir/psp_ULJM05440-9bb4ac36"
        val slot = "$pspGame/SAVEDATA/ULJM05440"
        val raGame = "$gamesDir/retroarch__flat_034-54286525"
        val raSlot = "$raGame/034.sav"
        return mapOf(
            gamesDir to listOf(pspGame to true, raGame to true),
            pspGame to listOf("$pspGame/SAVEDATA" to true),
            "$pspGame/SAVEDATA" to listOf(slot to true),
            // 版本是目录，内部还有文件——内部文件不能重复计数
            slot to listOf(
                "$slot/v20261210T090008Z-d34612c0-8fc91f89" to true,
                "$slot/v20261209T090008Z-d34612c0-11111111" to true,
            ),
            "$slot/v20261210T090008Z-d34612c0-8fc91f89" to listOf(
                "$slot/v20261210T090008Z-d34612c0-8fc91f89/DATA.BIN" to false,
                "$slot/v20261210T090008Z-d34612c0-8fc91f89/PARAM.SFS" to false,
            ),
            raGame to listOf(raSlot to true),
            // 版本是文件，名字带 .sav 后缀（parseVersionKey 允许）
            raSlot to listOf("$raSlot/v20261210T124912Z-d34612c0-42ffb80e.sav" to false),
        )
    }

    @Test
    fun `云端计数认得 PSP 的目录型版本与 RetroArch 的文件型版本`() = runTest {
        val dav = FakeDav().apply { tree = treeWithTwoShapes() }
        val r = preflight(dav, baseUrl = "https://cloud.example.com").run()

        // 2 个 PSP 版本 + 1 个 RetroArch 版本；版本目录里的 DATA.BIN/PARAM.SFS 不算新存档
        assertEquals(3, r.remoteCount)
        assertTrue(r.statusText.contains("已发现 3 份云端存档版本"), r.statusText)
    }

    @Test
    fun `云端没有游戏目录时计数为零 不报连不上`() = runTest {
        val r = preflight(FakeDav(), baseUrl = "https://cloud.example.com").run()

        assertEquals(0, r.remoteCount)
        assertTrue(r.canSave, "空云端是新装的正常状态，不是故障")
    }
}
