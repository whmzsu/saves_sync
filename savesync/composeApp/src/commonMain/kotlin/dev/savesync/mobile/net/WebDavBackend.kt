package dev.savesync.mobile.net

import dev.savesync.mobile.domain.DeviceProfile
import dev.savesync.mobile.domain.RemoteSlot
import dev.savesync.mobile.domain.ResourceRef
import dev.savesync.mobile.domain.SaveKind
import dev.savesync.mobile.domain.SaveSlot
import dev.savesync.mobile.domain.SlotKind
import dev.savesync.mobile.domain.VersionState
import dev.savesync.mobile.fs.FileOps
import dev.savesync.mobile.fs.SlotHasher
import dev.savesync.mobile.spi.BackendCapabilities
import dev.savesync.mobile.spi.RemoteEnumerator
import dev.savesync.mobile.spi.RemoteSlotRef
import dev.savesync.mobile.spi.StorageBackend
import dev.savesync.mobile.util.sha256Hex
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

data class DavConfig(
    /** 如 `http://192.168.1.68:8080`；尾部斜杠可有可无。 */
    val baseUrl: String,
    val username: String,
    val password: String,
)

class DavException(
    val status: Int,
    val method: String,
    val path: String,
    val serverMessage: String? = null,
) : Exception("$method $path → HTTP $status" + (serverMessage?.take(200)?.let { " ($it)" } ?: ""))

/**
 * 云端版本的**内容**与它自己的文件名对不上（v1.50）。
 *
 * `versionKey` 里带着上传时算出的 checksum 前 8 位，下载后重算不一致，只有三种可能：
 * 上传时断了半截、服务端存坏了、或者有人手工动过这个文件。**三种情况下这一版都不是
 * 用户当初那个存档**——它不构成"云端有更新"，也不可能被写回成一个能读的档。
 *
 * 所以这是一个**独立的异常类型**，而不是一句 `DavException` 文案：调用方需要认出它、
 * 把这一版隔离掉，而不是每轮重试同一份垃圾、让那个存档永久卡在"同步失败"。
 */
class CorruptRemoteVersionException(
    val versionKey: String,
    /** 文件名里写的（8 位）。 */
    val expectedShort: String,
    /** 下载后重算的（8 位）。 */
    val actualShort: String,
) : Exception(
    "云端版本校验失败（checksum 与内容不符）：文件名记的是 $expectedShort…，实际内容是 $actualShort…" +
        "（$versionKey）。这一版可能在上传时损坏，不是你的存档"
)

/**
 * WebDAV 实现（架构 §8.4 + §8.6 四条硬约束）。
 *
 * 三条必须写死在代码里、不能做成"配置"的东西：
 * 1. **只用 `versionKey` 做唯一性**，不发 `If-None-Match`（rclone / Alist 会静默覆盖并返回 201）；
 * 2. **`MOVE` 的目标必须必然不存在**（Alist 忽略 `Overwrite: F`，`Overwrite: T` 反而 500——语义是反的）；
 * 3. **不发 `LOCK`**（rclone 的锁不自动过期，进程被杀一次就把文件锁到服务端重启）。
 *
 * `download()` / `archive()` 需要 `(gameId, slotPath)`，但 SPI 签名里 `RemoteSlot` 不带它们
 * （§8.3：由调用方带上）。SPI 已冻结，所以这里用 `list()` 时记下的上下文解析——
 * **引擎必须对同一个槽位先 `list()` 再 `download()`**，这条约束写在类文档里而不是藏在实现里。
 */
class WebDavBackend(
    private val http: HttpClient,
    private val config: DavConfig,
    private val deviceId: String,
    private val fs: FileOps,
    /**
     * 本机运行环境（v1.45）：即时存档上传时把架构/系统写进版本名。
     * 默认空值 = 拿不到，此时**不写**平台段（而不是写个假的 `a64-o0`）。
     */
    private val profile: DeviceProfile = DeviceProfile(),
    private val nowMillis: () -> Long = { 0L },
) : StorageBackend, RemoteEnumerator {

    private var probed: BackendCapabilities? = null
    override val capabilities: BackendCapabilities
        get() = probed ?: BackendCapabilities()

    /**
     * 操作前确保探测过。**不能指望调用方先 `probe()`**：忘了探就会把 `atomicWrite` 当 false，
     * 于是 archive 静默降级成 DELETE——用户以为进了回收站，其实文件已经没了。
     */
    private suspend fun caps(): BackendCapabilities = probed ?: probe()

    /** versionKey → 所属槽位。由 `list()` 填充，供 `download()` / `archive()` 用。 */
    private val slotOf = mutableMapOf<String, Pair<String, String>>()

    /** 本实例已确认存在的目录，省掉重复 `MKCOL` + `PROPFIND`。 */
    private val knownDirs = mutableSetOf<String>()

    private val auth: String = "Basic " + "${config.username}:${config.password}".encodeToByteArray().encodeBase64()

    // ------------------------------------------------------------ 能力探测

    /** 配置页「测试连接」调它：`OPTIONS` 看 `Allow`，只看 `MOVE`（原子写）与 `LOCK`（仅记录）。 */
    suspend fun probe(): BackendCapabilities {
        val resp = request("OPTIONS", DavProtocol.ROOT)
        if (resp.status.value == 401 || resp.status.value == 403) {
            throw DavException(resp.status.value, "OPTIONS", DavProtocol.ROOT, "用户名或密码不对")
        }
        val allow = resp.headers["Allow"].orEmpty().lowercase()
        val dav = resp.headers["DAV"].orEmpty().lowercase()
        val caps = BackendCapabilities(
            versionHistory = false,
            // 不探测就不敢用原子写：宁可慢一点直传，也不要在不支持 MOVE 的服务端上留下孤儿临时文件
            atomicWrite = allow.contains("move"),
            serverMerge = false,
            offlineQueue = false,
            serverLock = allow.contains("lock") || dav.contains("2"),
        )
        probed = caps
        return caps
    }

    // ------------------------------------------------------------ list

    override suspend fun list(gameId: String, slotPath: String): Result<List<RemoteSlot>> = runCatching {
        val dir = DavProtocol.slotDir(gameId, slotPath)
        val resp = request("PROPFIND", dir, PROPFIND_DEPTH1, depth = "1")
        when (resp.status.value) {
            404 -> return@runCatching emptyList()
            207 -> Unit
            else -> throw DavException(resp.status.value, "PROPFIND", dir, resp.bodyAsText())
        }
        val entries = DavXml.parse(resp.bodyAsText())
        entries
            .filter { !samePath(it.path, dir) && !it.name.startsWith(DavProtocol.TMP_PREFIX) }
            .mapNotNull { entry ->
                val key = DavProtocol.parseVersionKey(entry.name) ?: return@mapNotNull null
                slotOf[key.versionKey] = gameId to slotPath
                RemoteSlot(
                    versionKey = key.versionKey,
                    // 文件名里只有 checksum 前 8 位，够做"是不是同一个文件"的判断，不够做全量校验
                    checksum = key.checksum8,
                    modifiedAt = entry.lastModified ?: key.uploadedAt,
                    deviceId = key.deviceId,
                    sizeBytes = entry.size,
                    state = VersionState.PRESENT,
                    members = if (entry.isCollection) membersOf(dir + "/" + DavProtocol.esc(entry.name)) else emptyList(),
                    platform = key.platform,
                )
            }
            .sortedByDescending { it.modifiedAt }
    }

    private suspend fun membersOf(dirPath: String): List<String> {
        val resp = request("PROPFIND", dirPath, PROPFIND_DEPTH1, depth = "1")
        if (resp.status.value != 207) return emptyList()
        return DavXml.parse(resp.bodyAsText())
            .filter { !samePath(it.path, dirPath) }
            .map { DavProtocol.percentDecode(it.name) }
    }

    // ------------------------------------------------------------ upload

    override suspend fun upload(slot: SaveSlot, data: ResourceRef): Result<String> = runCatching {
        val checksum: String
        val versionKey: String
        val dir = DavProtocol.slotDir(slot.game.gameId, slot.relativePath)
        ensureDirs(dir)

        if (slot.kind == SlotKind.DIRECTORY) {
            val files = collectLocalDirectory(data)
            if (files.isEmpty()) throw DavException(0, "PUT", dir, "目录型槽位里没有可上传的文件")
            // 与巡检共用 SlotHasher.aggregate：两边各写一份公式必然漂移，
            // 漂移的后果是每轮都判"改了"、把整库反复重传（v1.17）
            checksum = SlotHasher.aggregate(files)
            versionKey = DavProtocol.versionKey(nowMillis(), deviceId, checksum, SlotKindTag.DIRECTORY, platformOf(slot))
            uploadDirectory(dir, versionKey, files)
        } else {
            val bytes = readLocal(data) ?: throw DavException(0, "PUT", dir, "不支持的本地引用：$data")
            checksum = sha256Hex(bytes)
            versionKey = DavProtocol.versionKey(nowMillis(), deviceId, checksum, SlotKindTag.FILE, platformOf(slot))
            uploadFile(dir, versionKey, bytes)
        }

        slotOf[versionKey] = slot.game.gameId to slot.relativePath
        checksum
    }

    /**
     * 版本名里的平台段（v1.45）。
     *
     * **只有即时存档带**：电池存档谁都能用，标上只会让恢复页多一层没意义的筛选。
     * 拿不到架构/系统时返回 null（不写半截标签），恢复页会把这类版本归到"没记录"。
     */
    private fun platformOf(slot: SaveSlot): String? =
        if (slot.saveKind == SaveKind.STATE) profile.tag(slot.variant)?.encoded else null

    private suspend fun uploadFile(dir: String, versionKey: String, bytes: ByteArray) {
        val finalPath = "$dir/${DavProtocol.esc(versionKey)}"
        if (caps().atomicWrite) {
            val tmp = "$dir/${DavProtocol.TMP_PREFIX}${randomToken()}"
            putOrThrow(tmp, bytes)
            try {
                moveOrThrow(tmp, finalPath)
            } catch (e: Throwable) {
                // 半成品不留在正式目录里；删不掉也不影响正确性（list 会忽略 .tmp-）
                request("DELETE", tmp)
                throw e
            }
        } else {
            // 无 MOVE 的服务端：直接 PUT 到唯一名。因为文件名唯一，不会覆盖已有版本；
            // 最坏是留下一个损坏的新版本，下载时 checksum 校验会丢弃它（§8.6）
            putOrThrow(finalPath, bytes)
        }
        verifySize(finalPath, bytes.size.toLong())
    }

    private suspend fun uploadDirectory(dir: String, versionKey: String, files: List<Pair<String, ByteArray>>) {
        val tmpDir = "$dir/${DavProtocol.TMP_PREFIX}${randomToken()}"
        mkcolOrThrow(tmpDir)
        for ((rel, bytes) in files) {
            val target = tmpDir + "/" + DavProtocol.escPath(rel)
            ensureDirs(target.substringBeforeLast('/'))
            putOrThrow(target, bytes)
        }
        val finalDir = "$dir/${DavProtocol.esc(versionKey)}"
        moveOrThrow(tmpDir, finalDir)
    }

    // ------------------------------------------------------------ download
    /**
     * 递归把一个云端版本目录下载到本地目录，保留相对结构（v1.35）。
     *
     * 用 [DavEntry.path]（保留百分号编码原文）直接拼 URL：远端文件名是我们上传时 `esc()` 过的，
     * 再编码一次或解码一次都可能与真实路径不符。相对路径只在写本地时用，走 decode。
     * 深度上限防的是被改坏的清单把下载带进无限的目录里。
     */
    private suspend fun downloadTree(
        dirPath: String,
        basePath: String,
        destRoot: String,
        depth: Int,
        fetched: MutableList<String>,
    ) {
        if (depth > MAX_TREE_DEPTH) {
            throw DavException(0, "PROPFIND", dirPath, "目录层级超过 $MAX_TREE_DEPTH 层，已停止下载")
        }
        val resp = request("PROPFIND", dirPath, PROPFIND_DEPTH1, depth = "1")
        if (resp.status.value != 207) {
            throw DavException(resp.status.value, "PROPFIND", dirPath, resp.bodyAsText())
        }
        for (e in DavXml.parse(resp.bodyAsText())) {
            if (samePath(e.path, dirPath)) continue
            if (e.isCollection) {
                downloadTree(e.path, basePath, destRoot, depth + 1, fetched)
            } else {
                val rel = DavProtocol.percentDecode(e.path)
                    .removePrefix(DavProtocol.percentDecode(basePath))
                    .trimStart('/')
                if (rel.isEmpty()) continue
                val bytes = getOrThrow(e.path).body<ByteArray>()
                val dest = "$destRoot/$rel"
                fs.mkdirs(dest.substringBeforeLast('/'))
                if (!fs.writeBytes(dest, bytes)) throw DavException(0, "GET", e.path, "写本地失败：$dest")
                fetched += rel
            }
        }
    }


    override suspend fun download(remote: RemoteSlot, target: ResourceRef): Result<ResourceRef> = runCatching {
        val (gameId, slotPath) = slotOf[remote.versionKey]
            ?: throw DavException(0, "GET", remote.versionKey, "先 list 再 download：缺少槽位上下文")

        if (remote.members.isNotEmpty()) {
            // 目录型版本：**递归**下载。
            //
            // 以前这里只按 `members` 逐条 GET，而 members 只是版本目录下的一级名字。
            // PSP 的存档目录是扁平的（DATA.BIN / PARAM.SFS ...），所以一直没暴露；
            // 自定义目录（v1.35）整目录上传后，一级成员可能是 `game1/`、`game2/` 这种子目录，
            // GET 一个目录拿到的是 HTML/403——恢复会整条失败。
            val destRoot = (target as ResourceRef.FsPath).path.trimEnd('/')
            val base = DavProtocol.versionUrl(gameId, slotPath, remote.versionKey)
            val fetched = ArrayList<String>()
            downloadTree(base, base, destRoot, 0, fetched)
            if (fetched.isEmpty()) throw DavException(0, "GET", base, "云端版本目录里没有文件")
            return@runCatching target
        }

        val url = DavProtocol.versionUrl(gameId, slotPath, remote.versionKey)
        val bytes = getOrThrow(url).body<ByteArray>()
        val actual = sha256Hex(bytes)
        if (!actual.startsWith(remote.checksum)) {
            // 不写本地、不覆盖：这一版的内容不是它声称的那一份（见 CorruptRemoteVersionException）
            throw CorruptRemoteVersionException(remote.versionKey, remote.checksum, actual.take(8))
        }
        val path = (target as ResourceRef.FsPath).path
        if (!fs.writeBytes(path, bytes)) throw DavException(0, "GET", url, "写本地失败：$path")
        target
    }

    // ------------------------------------------------------------ archive

    override suspend fun archive(remote: RemoteSlot): Result<Unit> = runCatching {
        val (gameId, slotPath) = slotOf[remote.versionKey]
            ?: throw DavException(0, "MOVE", remote.versionKey, "先 list 再 archive：缺少槽位上下文")
        val src = DavProtocol.versionUrl(gameId, slotPath, remote.versionKey)
        // 归档名带时间戳：MOVE 的目标必须必然不存在（§8.6 第 3 条）
        val dest = DavProtocol.trashUrl(gameId, slotPath, "${remote.versionKey}-${nowMillis()}")

        if (caps().atomicWrite) {
            // Nextcloud 的 MOVE 不会顺带建目标父目录，缺了就 409 Conflict（实测）
            ensureDirs(dest.substringBeforeLast('/'))
            val resp = request("MOVE", src, destination = url(dest))
            if (resp.status.value == 404) return@runCatching Unit
            if (resp.status.value !in 200..299) {
                throw DavException(resp.status.value, "MOVE", src, resp.bodyAsText())
            }
            Unit
        } else {
            val resp = request("DELETE", src)
            if (resp.status.value == 404) return@runCatching Unit
            if (resp.status.value !in 200..299 && resp.status.value != 207) {
                throw DavException(resp.status.value, "DELETE", src, resp.bodyAsText())
            }
            Unit
        }
    }

    // ------------------------------------------------------------ 设备清单（RemoteEnumerator）

    /** 上次成功发布的清单文本：内容没变就不再 PUT（每次同步省一个请求）。 */
    private var publishedManifest: String? = null

    override suspend fun enumerateSlots(): Result<List<RemoteSlotRef>> = runCatching {
        val root = DavProtocol.devicesDir()
        val resp = request("PROPFIND", root, PROPFIND_DEPTH1, depth = "1")
        when (resp.status.value) {
            404 -> return@runCatching emptyList() // 还没有任何设备发布过清单
            207 -> Unit
            else -> throw DavException(resp.status.value, "PROPFIND", root, resp.bodyAsText())
        }
        val deviceDirs = DavXml.parse(resp.bodyAsText())
            .filter { !samePath(it.path, root) && it.isCollection }
            .map { it.name }

        val merged = LinkedHashMap<String, RemoteSlotRef>()
        for (name in deviceDirs) {
            val url = "${root}/${DavProtocol.esc(name)}/${DavProtocol.MANIFEST}"
            val res = request("GET", url)
            // 单台设备的清单坏掉只跳过它：换机下拉少几项，好过整个流程报错
            if (res.status.value !in 200..299) continue
            val decoded = DavManifest.decode(res.bodyAsText()) ?: continue
            for (slot in decoded.slots) merged.putIfAbsent(slot.key, slot)
        }
        merged.values.toList()
    }

    override suspend fun publishManifest(deviceId: String, slots: List<RemoteSlotRef>): Result<Unit> = runCatching {
        val text = DavManifest.encode(deviceId, slots)
        if (text == publishedManifest) return@runCatching Unit
        val dir = DavProtocol.deviceDir(deviceId)
        ensureDirs(dir)
        putOrThrow("$dir/${DavProtocol.MANIFEST}", text.encodeToByteArray())
        publishedManifest = text
    }

    // ------------------------------------------------------------ 内部

    private fun url(path: String): String = config.baseUrl.trimEnd('/') + path

    /** 服务端返回的 `href` 可能已解码，而我们的路径是编码形态——比较前统一解码。 */
    private fun samePath(a: String, b: String): Boolean =
        DavProtocol.percentDecode(a).trimEnd('/') == DavProtocol.percentDecode(b).trimEnd('/')

    private suspend fun request(
        method: String,
        path: String,
        body: String? = null,
        depth: String? = null,
        destination: String? = null,
    ): HttpResponse = http.request(url(path)) {
        this.method = HttpMethod(method)
        header("Authorization", auth)
        depth?.let { header("Depth", it) }
        destination?.let { header("Destination", it) }
        if (body != null) {
            header("Content-Type", "application/xml; charset=utf-8")
            setBody(body.encodeToByteArray())
        }
    }

    private suspend fun putOrThrow(path: String, bytes: ByteArray) {
        val resp = http.request(url(path)) {
            method = HttpMethod("PUT")
            header("Authorization", auth)
            header("Content-Type", "application/octet-stream")
            setBody(bytes)
        }
        if (resp.status.value !in 200..299) throw DavException(resp.status.value, "PUT", path, resp.bodyAsText())
    }

    private suspend fun getOrThrow(path: String): HttpResponse {
        val resp = http.request(url(path)) {
            method = HttpMethod("GET")
            header("Authorization", auth)
        }
        if (resp.status.value !in 200..299) throw DavException(resp.status.value, "GET", path, resp.bodyAsText())
        return resp
    }

    /** `MOVE`：只发 `Destination`，**不发 `Overwrite`**——Alist 对这个头的语义是反的（§8.6 第 3 条）。 */
    private suspend fun moveOrThrow(src: String, dest: String) {
        val resp = request("MOVE", src, destination = url(dest))
        if (resp.status.value !in 200..299) throw DavException(resp.status.value, "MOVE", src, resp.bodyAsText())
    }

    /**
     * RFC 里 `MKCOL` 的 405 = "已存在"，但**实测 Alist 对不在任何挂载点内的路径也返回 405**
     * （`/dav/save-sync` 在根上没有挂载 → 405，随后 PUT 404）。所以 405 之后必须再确认一次存在性，
     * 否则会一路"建目录成功"到 `PUT` 才 404，错误信息看起来像网络问题。
     */
    private suspend fun mkcolOrThrow(path: String) {
        val resp = request("MKCOL", path)
        if (resp.status.value in 200..299) return
        if (resp.status.value == 405 || resp.status.value == 301) {
            if (exists(path)) return
            throw DavException(
                resp.status.value, "MKCOL", path,
                "服务端拒绝创建目录，且该目录并不存在：地址可能不在可写挂载点内（如 Alist 必须写到 /dav/<挂载名>/ 下）",
            )
        }
        throw DavException(resp.status.value, "MKCOL", path, resp.bodyAsText())
    }

    private suspend fun exists(path: String): Boolean =
        request("PROPFIND", path, PROPFIND_DEPTH1, depth = "0").status.value == 207

    /** 逐级建目录；`/save-sync/v1/games/a/b/c` 要按顺序建，一次建到底会被多数服务端拒。 */
    private suspend fun ensureDirs(path: String) {
        val segments = path.trim('/').split('/')
        var cur = ""
        for (seg in segments) {
            cur += "/$seg"
            if (knownDirs.contains(cur)) continue
            mkcolOrThrow(cur)
            knownDirs += cur
        }
    }

    private suspend fun verifySize(path: String, expected: Long) {
        val resp = request("PROPFIND", path, PROPFIND_DEPTH1, depth = "0")
        if (resp.status.value != 207) return // 校验不了就不拦，checksum 在下载侧还有一道
        val entries = DavXml.parse(resp.bodyAsText())
        val entry = entries.firstOrNull { samePath(it.path, path) } ?: entries.firstOrNull() ?: return
        if (entry.size > 0 && entry.size != expected) {
            request("DELETE", path)
            throw DavException(0, "PUT", path, "上传后大小不一致：期望 $expected 实际 ${entry.size}")
        }
    }

    private fun readLocal(ref: ResourceRef): ByteArray? = when (ref) {
        is ResourceRef.FsPath -> fs.readBytes(ref.path)
        is ResourceRef.AndroidUri -> null
    }

    /** 目录型槽位：递归收集 `(相对路径, 内容)`，与巡检共用 [SlotHasher.collect]。 */
    private fun collectLocalDirectory(ref: ResourceRef): List<Pair<String, ByteArray>> {
        val root = (ref as? ResourceRef.FsPath)?.path ?: return emptyList()
        return SlotHasher.collect(fs, root) ?: emptyList()
    }

    private fun randomToken(): String = Random.nextLong().toULong().toString(16)

    private companion object {
        /** 云端版本目录递归下载的深度上限：挡住被改坏的清单把下载带进无底洞。 */
        const val MAX_TREE_DEPTH = 8
    }
}
