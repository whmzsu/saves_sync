package dev.savesync.mobile.net

import dev.savesync.mobile.spi.BackendCapabilities
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.header
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpMethod
import io.ktor.util.encodeBase64
import kotlin.random.Random

/**
 * 配置页「测试连接」的六项预检（UI 文档 §4.5 / 架构 §8.4）。
 *
 * 与 [WebDavBackend] 分开，因为预检是"这个地址/账号到底能不能用"的一次性体检，
 * 而后端是长期运行的存储通道。两者共享协议常量与 XML 解析，但请求封装各自独立：
 * 预检要发 StorageBackend 永远不发的 `If-None-Match`，不该为此改动已冻结的 SPI。
 *
 * 六项分两类：
 * - **阻断项**（前 3 项）：根目录可读、可建目录、可读写探针。任一失败 `canSave=false`——
 *   存了也同步不了，只会让用户以为在同步。
 * - **降级项**（后 3 项）：条件写 / 原子写 / HTTPS。失败只记能力位与提示，不拦保存。
 *   依据架构 §8.4：同一台 Apache 两次 `OPTIONS` 的 `Allow` 都可能不同，
 *   所以能力位只用来选降级路径，正确性不依赖探测结果。
 */
class DavPreflight(
    private val http: HttpClient,
    private val config: DavConfig,
) {
    private val auth: String =
        "Basic " + "${config.username}:${config.password}".encodeToByteArray().encodeBase64()

    private fun url(path: String): String = config.baseUrl.trimEnd('/') + path

    private suspend fun call(
        method: String,
        path: String,
        depth: String? = null,
        destination: String? = null,
        ifNoneMatch: String? = null,
        body: ByteArray? = null,
    ): HttpResponse = http.request(url(path)) {
        this.method = HttpMethod(method)
        header("Authorization", auth)
        depth?.let { header("Depth", it) }
        destination?.let { header("Destination", it) }
        ifNoneMatch?.let { header("If-None-Match", it) }
        if (body != null) {
            header("Content-Type", "application/octet-stream")
            setBody(body)
        }
    }

    private suspend fun exists(path: String): Boolean =
        call("PROPFIND", path, depth = "0").status.value == 207

    suspend fun run(): PreflightReport {
        val checks = mutableListOf<PreflightCheck>()
        var fatal: PreflightFatal? = null
        var capabilities = BackendCapabilities()
        var conditionalWrite = false
        var atomicWrite = false
        var serverLock = false
        var remoteCount = -1

        val token = Random.nextLong().toULong().toString(16)
        val dir = "${DavProtocol.ROOT}/.preflight-$token"
        val probe = "$dir/probe.sav"
        val moved = "$dir/moved.sav"
        val payload = "savesync-preflight-$token".encodeToByteArray()

        try {
            // ── 1. 根目录可读 ────────────────────────────────────────────
            val readable = call("PROPFIND", DavProtocol.ROOT, depth = "0").status.value
            when (readable) {
                207 -> checks += ok(KEY_ROOT, "根目录可读", "根目录可读")
                401 -> {
                    fatal = PreflightFatal.BAD_CREDENTIALS
                    checks += fail(KEY_ROOT, "根目录可读", "账号或密码不对", blocking = true)
                }
                403 -> {
                    fatal = PreflightFatal.FORBIDDEN
                    checks += fail(KEY_ROOT, "根目录可读", "没有访问权限", blocking = true)
                }
                404 -> {
                    fatal = PreflightFatal.NOT_FOUND
                    checks += fail(KEY_ROOT, "根目录可读", "路径不存在", blocking = true)
                }
                else -> {
                    fatal = PreflightFatal.UNREACHABLE
                    checks += fail(KEY_ROOT, "根目录可读", "连不上", blocking = true)
                }
            }

            if (fatal == null) {
                // ── 2. 能建目录 ──────────────────────────────────────────
                // 405 不能直接当"已存在"：Alist 对挂载点外的路径也返回 405（§8.6 补记 1）。
                val mk = call("MKCOL", dir).status.value
                val dirOk = mk in 200..299 || (mk == 405 && exists(dir))
                if (dirOk) {
                    checks += ok(KEY_MKCOL, "可创建目录", "可创建目录")
                } else {
                    checks += fail(KEY_MKCOL, "可创建目录", "无法创建目录，检查写入权限或挂载点", blocking = true)
                }

                // ── 3. PUT 探针 + GET 读回 + DELETE ───────────────────────
                var rwOk = false
                var rwDetail = "能读不能写，换一个可写目录"
                runCatching {
                    val put = call("PUT", probe, body = payload).status.value
                    if (put !in 200..299) return@runCatching
                    val got = call("GET", probe).body<ByteArray>()
                    if (!got.contentEquals(payload)) return@runCatching
                    val del = call("DELETE", probe).status.value
                    rwOk = del in 200..299 || del == 207
                    if (rwOk) rwDetail = "读写正常"
                }
                // 读回后立即补一次 PUT，保证第 4/5 步的源文件存在
                runCatching { call("PUT", probe, body = payload) }
                checks += if (rwOk) ok(KEY_RW, "读写探针", rwDetail)
                else fail(KEY_RW, "读写探针", rwDetail, blocking = true)

                // ── 4. If-None-Match 条件写 ───────────────────────────────
                // 对已存在的 probe 发 `If-None-Match: *`：
                //   412 = 服务端真的实现了条件写；2xx = 静默覆盖（rclone / Alist，§8.6 第 1 条）
                val conditionalStatus = runCatching {
                    call("PUT", probe, ifNoneMatch = "*", body = payload).status.value
                }.getOrDefault(0)
                conditionalWrite = conditionalStatus == 412
                checks += if (conditionalWrite) {
                    ok(KEY_CONDITIONAL, "条件写入", "支持条件写入")
                } else {
                    ok(KEY_CONDITIONAL, "条件写入", "服务端不支持条件写入，已改用先删后写（不影响使用）")
                }

                // ── 5. MOVE 原子写 ───────────────────────────────────────
                // 发真实 MOVE，不靠飘忽的 OPTIONS Allow（§8.4 补记 3）。
                // 目标必然不存在，且不发 Overwrite（Alist 对该头语义是反的，§8.6 第 3 条）。
                val moveStatus = runCatching {
                    call("MOVE", probe, destination = url(moved)).status.value
                }.getOrDefault(0)
                atomicWrite = moveStatus in 200..299 || moveStatus == 207
                checks += if (atomicWrite) {
                    ok(KEY_MOVE, "原子写入", "支持原子写入")
                } else {
                    ok(KEY_MOVE, "原子写入", "服务端不支持原子写入，已自动降级（并发时更容易冲突）")
                }

                // LOCK 只探测记录、从不调用（v1.11 决策，架构 §8.6）
                runCatching {
                    val allow = call("OPTIONS", DavProtocol.ROOT).headers["Allow"].orEmpty().lowercase()
                    serverLock = allow.contains("lock")
                }

                // ── 6. HTTPS ─────────────────────────────────────────────
                val https = config.baseUrl.trimStart().startsWith("https://", ignoreCase = true)
                checks += if (https) {
                    ok(KEY_HTTPS, "传输加密", "HTTPS")
                } else {
                    // 警告项：ok=false 但 blocking=false —— UI 显示为提醒，不拦保存
                    fail(KEY_HTTPS, "传输加密", "建议改用 HTTPS：HTTP 会让密码明文传输", blocking = false)
                }

                // ── 云端存档计数（尽力而为，失败不影响可保存） ────────────
                remoteCount = countRemoteSaves()
            }
        } catch (e: Throwable) {
            // 连接类异常（超时 / DNS / TLS）统一归为"连不上"
            if (fatal == null) {
                fatal = PreflightFatal.UNREACHABLE
                checks += fail(KEY_ROOT, "根目录可读", "连不上", blocking = true)
            }
        } finally {
            // 探针目录尽力清理；删不掉也不影响正确性（list 只认 save-sync 正式结构）
            runCatching { call("DELETE", dir) }
        }

        capabilities = BackendCapabilities(
            versionHistory = false,
            atomicWrite = atomicWrite,
            serverMerge = false,
            offlineQueue = false,
            serverLock = serverLock,
        )
        return PreflightReport(
            checks = checks,
            canSave = checks.none { it.blocking && !it.ok },
            capabilities = capabilities,
            conditionalWrite = conditionalWrite,
            remoteCount = remoteCount,
            fatal = fatal,
            statusText = statusText(fatal, checks, remoteCount),
        )
    }

    /**
     * 数云端存档版本数。
     *
     * 云端目录**不是固定层数**——这是上一版的错：按 `games/<游戏>/<槽位>/v*.sav` 写死钻两层，
     * 而 PSP 的实际结构是 `games/<游戏>/SAVEDATA/<游戏ID>/v<key>/`，钻到 `SAVEDATA` 就停了，
     * 于是真机上 13 个游戏目录显示成「0 个云端存档」。
     *
     * 两种形态并存：
     * - PSP：版本是**目录** `…/<游戏ID>/v<key>/<DATA.BIN…>`
     * - RetroArch flat：版本是**文件** `…/<槽位>.sav/v<key>.sav`（槽位目录名里就带 `.sav`）
     *
     * 所以判据只有一条：名字能否解析成 versionKey（[DavProtocol.parseVersionKey] 允许 `.sav` 后缀），
     * 与它是目录还是文件无关。命中即计数且不再往下钻——版本内部的文件属于同一个存档，不是新存档。
     */
    private suspend fun countRemoteSaves(): Int {
        val gamesRoot = "${DavProtocol.ROOT}/${DavProtocol.GAMES}"
        val resp = call("PROPFIND", gamesRoot, depth = "1")
        if (resp.status.value != 207) return 0
        val games = DavXml.parse(resp.bodyAsText())
            .filter { it.isCollection && !samePath(it.path, gamesRoot) }
            .take(MAX_GAMES)
        // 预算按请求数算：每个槽位层都要一次 PROPFIND，云端大起来不能无限钻
        val budget = intArrayOf(MAX_PROPFIND)
        var total = 0
        for (game in games) {
            if (budget[0] <= 0) break
            total += countVersionsUnder(game.path, depth = 1, budget = budget)
            if (total >= MAX_COUNT) return MAX_COUNT
        }
        return total
    }

    /** 递归数 [path] 下的版本条目；[depth] 从 1 起算，防止异常结构（自引用式的深目录）打转。 */
    private suspend fun countVersionsUnder(path: String, depth: Int, budget: IntArray): Int {
        if (depth > MAX_SLOT_DEPTH || budget[0] <= 0) return 0
        budget[0] -= 1
        val r = runCatching { call("PROPFIND", path, depth = "1") }.getOrNull() ?: return 0
        if (r.status.value != 207) return 0
        var n = 0
        for (e in DavXml.parse(r.bodyAsText())) {
            if (samePath(e.path, path)) continue
            n += when {
                DavProtocol.parseVersionKey(e.name) != null -> 1
                e.isCollection -> countVersionsUnder(e.path, depth + 1, budget)
                else -> 0
            }
        }
        return n
    }

    private fun samePath(a: String, b: String): Boolean =
        DavProtocol.percentDecode(a).trimEnd('/') == DavProtocol.percentDecode(b).trimEnd('/')

    private fun ok(key: String, label: String, detail: String) =
        PreflightCheck(key, label, ok = true, blocking = false, detail = detail)

    private fun fail(key: String, label: String, detail: String, blocking: Boolean) =
        PreflightCheck(key, label, ok = false, blocking = blocking, detail = detail)

    private fun statusText(
        fatal: PreflightFatal?,
        checks: List<PreflightCheck>,
        remoteCount: Int,
    ): String = when (fatal) {
        PreflightFatal.BAD_CREDENTIALS -> "账号或密码不对。坚果云/部分服务需要用「应用密码」"
        PreflightFatal.NOT_FOUND -> "路径不存在，请检查地址里的目录名和末尾斜杠"
        PreflightFatal.FORBIDDEN -> "这个账号没有写入权限，换一个有写权限的目录"
        PreflightFatal.UNREACHABLE -> "连不上。检查网络，或确认这个地址能从外网访问"
        null -> {
            val blockingFail = checks.firstOrNull { it.blocking && !it.ok }
            if (blockingFail != null) {
                blockingFail.detail
            } else {
                val count = if (remoteCount >= 0) " · 已发现 $remoteCount 份云端存档版本" else ""
                "连接成功$count"
            }
        }
    }

    private companion object {
        const val KEY_ROOT = "root"
        const val KEY_MKCOL = "mkcol"
        const val KEY_RW = "rw"
        const val KEY_CONDITIONAL = "conditional"
        const val KEY_MOVE = "move"
        const val KEY_HTTPS = "https"
        const val MAX_GAMES = 50
        const val MAX_COUNT = 999

        /** 槽位相对路径可以多级（`SAVEDATA/<游戏ID>`），留 5 层余量，同时挡住异常的自引用结构。 */
        const val MAX_SLOT_DEPTH = 5

        /** 计数的总请求预算：13 个游戏目录实测 34 次；给到 200 足够，又不会让预检卡太久。 */
        const val MAX_PROPFIND = 200
    }
}

data class PreflightCheck(
    val key: String,
    val label: String,
    val ok: Boolean,
    /** 前 3 项为 true：失败就不许保存。 */
    val blocking: Boolean,
    val detail: String,
)

enum class PreflightFatal { BAD_CREDENTIALS, NOT_FOUND, FORBIDDEN, UNREACHABLE }

data class PreflightReport(
    val checks: List<PreflightCheck>,
    val canSave: Boolean,
    val capabilities: BackendCapabilities,
    val conditionalWrite: Boolean,
    /** -1 = 统计失败（不显示具体数字）；>=0 = 云端版本文件数。 */
    val remoteCount: Int,
    val fatal: PreflightFatal?,
    val statusText: String,
)
