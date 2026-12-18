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
import dev.savesync.mobile.fs.mkdirsDeep
import dev.savesync.mobile.spi.ArchivedVersion
import dev.savesync.mobile.spi.ArchivedVersionReader
import dev.savesync.mobile.spi.BackendCapabilities
import dev.savesync.mobile.spi.RemoteEnumerator
import dev.savesync.mobile.spi.RemoteSlotRef
import dev.savesync.mobile.spi.StorageBackend
import dev.savesync.mobile.util.Sha256Digest
import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.prepareRequest
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import io.ktor.http.content.OutgoingContent
import io.ktor.util.encodeBase64
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.readAvailable
import io.ktor.utils.io.writeFully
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
) : StorageBackend, RemoteEnumerator, ArchivedVersionReader {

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
        // 反正已经把目录内容取到手里了，顺手把上次留下的上传残骸收掉（见 sweepTemps）
        sweepTemps(entries)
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

    /**
     * 顺手回收服务端的上传残骸（v1.55）。
     *
     * `.tmp-` 是上传时的中转名：传完 `MOVE` 成正式版本，失败时由 `catch` 里的 `DELETE` 收尾。
     * 但**那次 DELETE 恰恰常常发不出去**——断网、超时、进程被杀，补偿请求本身就是下一个失败。
     * 于是残骸留在服务端，而 `list()` 又刻意忽略 `.tmp-`（否则半个文件会被当成版本）：
     * 既不算版本、也不报错，只是一直占空间。实测断一次 100 MB 上传留 1.2 MB。
     *
     * 回收点选在 `list()` 里，因为这里**本来就有**整个槽位目录的 `PROPFIND` 结果（含残骸的
     * `getlastmodified`），零额外请求；而每个槽位每轮同步都会走一次，天然覆盖"谁留下的"。
     *
     * 三条保守规则——宁可继续留垃圾，也绝不能删掉另一台设备**正在上传**的那一份：
     * 1. 只删 mtime 早于 [TMP_TTL_MS] 的（上传耗时以分钟计，6 小时是十几倍余量）；
     * 2. 服务端没给 mtime 就不猜：不删；
     * 3. 时钟没接（`nowMillis` 返回 0，自测/调试装配）时整段跳过。
     *
     * 删失败（权限、服务端不支持对目录 DELETE）只影响这一条，不影响 `list()` 的结果——
     * 回收是**尽力而为**，它的失败不能让用户的同步失败。
     */
    private suspend fun sweepTemps(entries: List<DavEntry>) {
        val now = nowMillis()
        if (now <= 0L) return
        var removed = 0
        for (e in entries) {
            if (removed >= MAX_TMP_SWEEP) return
            if (!e.name.startsWith(DavProtocol.TMP_PREFIX)) continue
            val at = e.lastModified ?: continue
            if (now - at < TMP_TTL_MS) continue
            val ok = runCatching { request("DELETE", e.path) }
                .getOrNull()?.let { it.status.value in 200..299 } ?: false
            if (ok) removed++
        }
    }

    // ------------------------------------------------------------ 回收站

    /**
     * 回收 `_trash/` 里放太久的归档版本（v1.57）。
     *
     * 归档（超出版本数、坏版本隔离）都是 `MOVE` 进 `_trash/`，注释和文档一直说"90 天可回滚"，
     * 但在这一版之前，全仓**只有写进 `_trash/` 的代码，没有任何读它、清它的代码**——
     * 那句 90 天是空话：回收站只进不出，云端空间只增不减，「每个槽位保留 N 版」
     * 在磁盘上根本没兑现，只是把文件换了个目录蹲着。
     *
     * **判据是归档时刻，不是文件 mtime**：`MOVE` 保留原 mtime，一份 100 天前上传、
     * 今天才被版本保留策略挤进回收站的版本，mtime 就是 100 天前——按 mtime 删会当场删掉
     * 用户今天还能回滚的那一份。归档名本来就带 `-<归档时刻毫秒>`（见 [DavProtocol.trashUrl]），
     * 那个数才是"进回收站多久了"。
     *
     * 三条保守规则，与 `.tmp-` 回收（[sweepTemps]）同一套：
     * 1. 名字里读不出归档时刻就不猜（去掉时间戳后必须还是一个合法版本名）；
     * 2. 有子树没读到就**整次不算扫成**（返回 null），不写"扫过了"，下一轮再来；
     * 3. `now` 为 0（自测 / 调试装配）整段跳过。
     *
     * 返回删掉的条数；`null` = 没有可信地扫完。单条 DELETE 失败只丢这一条：
     * 回收是尽力而为，它的失败不能挡住同步。
     */
    suspend fun sweepTrash(now: Long, budget: Int = MAX_TRASH_PROPFIND): Int? {
        if (now <= 0L) return null
        val root = "${DavProtocol.ROOT}/${DavProtocol.TRASH}"
        val head = runCatching { request("PROPFIND", root, PROPFIND_DEPTH1, depth = "1") }
            .getOrNull() ?: return null
        if (head.status.value == 404) return 0 // 从没归档过
        if (head.status.value != 207) return null

        val expired = ArrayList<String>()
        val left = intArrayOf(budget)
        val intact = scanTrash(
            dirPath = root,
            entries = DavXml.parse(head.bodyAsText()),
            depth = 1,
            cutoff = now - TRASH_TTL_MS,
            out = expired,
            left = left,
        )
        if (!intact) return null

        var removed = 0
        for (p in expired) {
            val ok = runCatching { request("DELETE", p) }.getOrNull()
                ?.status?.value?.let { it in 200..299 } == true
            if (ok) removed++
        }
        return removed
    }

    /**
     * 递归找过期的归档版本。返回 `false` = 有子树没读到（这一次不算扫成）。
     *
     * 结构是 `_trash/<游戏>/<槽位路径…>/<版本名>-<归档毫秒>`，槽位路径的层数由模拟器决定，
     * 所以只能按"名字是不是归档版本"决定停不停：是就不往下钻（里面的文件属于同一份存档），
     * 不是目录就跳过，是普通目录才继续。
     */
    private suspend fun scanTrash(
        dirPath: String,
        entries: List<DavEntry>,
        depth: Int,
        cutoff: Long,
        out: MutableList<String>,
        left: IntArray,
    ): Boolean {
        if (depth > MAX_TRASH_DEPTH) return true
        var intact = true
        for (e in entries) {
            if (samePath(e.path, dirPath)) continue
            val archivedAt = archivedAtOf(e.name)
            if (archivedAt != null) {
                if (archivedAt <= cutoff && out.size < MAX_TRASH_SWEEP) out += e.path
                continue
            }
            if (!e.isCollection) continue
            if (left[0] <= 0) return intact // 预算用完：剩下的留给下一轮，不算失败
            left[0] -= 1
            val kids = runCatching { request("PROPFIND", e.path, PROPFIND_DEPTH1, depth = "1") }
                .getOrNull()?.takeIf { it.status.value == 207 }?.let { DavXml.parse(it.bodyAsText()) }
            if (kids == null) {
                intact = false
                continue
            }
            if (!scanTrash(e.path, kids, depth + 1, cutoff, out, left)) intact = false
        }
        return intact
    }

    /**
     * 归档名里的归档时刻（毫秒）；不是归档版本就返回 null。
     *
     * 判据在 [DavProtocol.parseArchivedName]：墓碑收敛（[archivedVersions]）用的是同一份，
     * 两边各写一遍必然出现"清扫认得、收敛不认得"的半瘫状态。
     */
    private fun archivedAtOf(name: String): Long? = DavProtocol.parseArchivedName(name)?.archivedAt

    /**
     * 读回收站里某个槽位归档过哪些版本（v1.77，[ArchivedVersionReader]）。
     *
     * 只发一次 `PROPFIND Depth:1`，打的是**这个槽位自己的回收站目录**
     * （`_trash/<game>/<槽位路径…>`），不是整棵树——只有"云端这个槽位空了、本机快照还在"
     * 的形态才会问，一轮里通常零次或一两次。
     *
     * 404 = 这个槽位从没删过东西，返回空列表（不是错误）；其它非 207 一律失败返回，
     * 由调用方当成"没有墓碑"处理——回收站读不到不能挡住同步。
     */
    override suspend fun archivedVersions(gameId: String, slotPath: String): Result<List<ArchivedVersion>> =
        runCatching {
            val dir = "${DavProtocol.ROOT}/${DavProtocol.TRASH}/${DavProtocol.esc(gameId)}/" +
                DavProtocol.escPath(slotPath)
            val resp = request("PROPFIND", dir, PROPFIND_DEPTH1, depth = "1")
            when (resp.status.value) {
                404 -> return@runCatching emptyList()
                207 -> Unit
                else -> throw DavException(resp.status.value, "PROPFIND", dir, resp.bodyAsText())
            }
            DavXml.parse(resp.bodyAsText())
                .filter { !samePath(it.path, dir) }
                .mapNotNull { e -> DavProtocol.parseArchivedName(e.name) }
                .map { ArchivedVersion(checksum = it.key.checksum8, archivedAt = it.archivedAt) }
        }

    // ------------------------------------------------------------ upload

    override suspend fun upload(slot: SaveSlot, data: ResourceRef): Result<String> = runCatching {
        val checksum: String
        val versionKey: String
        val dir = DavProtocol.slotDir(slot.game.gameId, slot.relativePath)
        ensureDirs(dir)

        if (slot.kind == SlotKind.DIRECTORY) {
            val leaves = collectLocalDirectory(data)
            if (leaves.isEmpty()) throw DavException(0, "PUT", dir, "目录型槽位里没有可上传的文件")
            // 与巡检共用 SlotHasher.aggregateHashes：两边各写一份公式必然漂移，
            // 漂移的后果是每轮都判"改了"、把整库反复重传（v1.17）
            checksum = SlotHasher.aggregateHashes(leaves.map { it.rel to it.sha256 })
            versionKey = DavProtocol.versionKey(nowMillis(), deviceId, checksum, SlotKindTag.DIRECTORY, platformOf(slot))
            uploadDirectory(dir, versionKey, leaves)
            // 原始 mtime 旁路表（v0.3.44）：恢复时靠它把 PPSSPP 等显示的保存时间写回去
            uploadTimes(
                slot.game.gameId, slot.relativePath, versionKey,
                leaves.associate { it.rel to fs.lastModified(it.path) },
            )
        } else {
            val path = (data as? ResourceRef.FsPath)?.path
                ?: throw DavException(0, "PUT", dir, "不支持的本地引用：$data")
            // 一次流式读拿到哈希与大小；改造前这里先 readBytes 再 hash，峰值 = 2 份文件
            val facts = SlotHasher.facts(fs, path)
                ?: throw DavException(0, "PUT", dir, "本地文件读不到：$path")
            checksum = facts.sha256
            versionKey = DavProtocol.versionKey(nowMillis(), deviceId, checksum, SlotKindTag.FILE, platformOf(slot))
            uploadFile(dir, versionKey, path, facts.size)
            uploadTimes(slot.game.gameId, slot.relativePath, versionKey, mapOf(SlotTimes.SINGLE_KEY to fs.lastModified(path)))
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

    private suspend fun uploadFile(dir: String, versionKey: String, localPath: String, size: Long) {
        val finalPath = "$dir/${DavProtocol.esc(versionKey)}"
        if (caps().atomicWrite) {
            val tmp = "$dir/${DavProtocol.TMP_PREFIX}${randomToken()}"
            try {
                putFileOrThrow(tmp, localPath, size)
                moveOrThrow(tmp, finalPath)
            } catch (e: Throwable) {
                // 半成品不留在正式目录里。上传中途超时 / 断网都会走到这里——
                // 改造前只包住了 MOVE，PUT 自己失败时留下的 .tmp- 会一直堆在服务端
                request("DELETE", tmp)
                throw e
            }
        } else {
            // 无 MOVE 的服务端：直接 PUT 到唯一名。因为文件名唯一，不会覆盖已有版本；
            // 最坏是留下一个损坏的新版本，下载时 checksum 校验会丢弃它（§8.6）
            putFileOrThrow(finalPath, localPath, size)
        }
        verifySize(finalPath, size)
    }

    /**
     * 把一个版本的「相对路径 → 原 mtime」表写到槽位旁路目录（v0.3.44）。
     *
     * **尽力而为**：存档本体已经传完并校验过了，时间表只是让恢复后 PPSSPP 等显示的保存时间
     * 不变。这里失败不能让整次上传判失败——否则下一轮会重传同一份内容、云端多出一个
     * 重复版本。没带表的版本恢复时按老行为处理（mtime 为下载时刻）。
     */
    private suspend fun uploadTimes(gameId: String, slotPath: String, versionKey: String, entries: Map<String, Long>) {
        val real = entries.filterValues { it > 0L }
        if (real.isEmpty()) return
        runCatching {
            ensureDirs(DavProtocol.metaDir(gameId, slotPath))
            putOrThrow(DavProtocol.metaUrl(gameId, slotPath, versionKey), SlotTimes.encode(real).encodeToByteArray())
        }
    }

    /**
     * 取某版本的时间表；没有（老版本 / 读失败 / 内容坏）一律返回空表，恢复流程照旧。
     * 时间不能成为恢复的门槛——最坏就是时间显示成下载时刻（v0.3.44 之前一直如此）。
     */
    private suspend fun fetchTimes(gameId: String, slotPath: String, versionKey: String): Map<String, Long> =
        runCatching {
            val resp = request("GET", DavProtocol.metaUrl(gameId, slotPath, versionKey))
            if (resp.status.value !in 200..299) return@runCatching emptyMap()
            SlotTimes.decode(resp.bodyAsText())
        }.getOrDefault(emptyMap())

    private suspend fun uploadDirectory(dir: String, versionKey: String, leaves: List<SlotHasher.Leaf>) {
        val tmpDir = "$dir/${DavProtocol.TMP_PREFIX}${randomToken()}"
        mkcolOrThrow(tmpDir)
        try {
            for (leaf in leaves) {
                val target = tmpDir + "/" + DavProtocol.escLeafPath(leaf.rel)
                ensureDirs(target.substringBeforeLast('/'))
                putFileOrThrow(target, leaf.path, leaf.size)
            }
            val finalDir = "$dir/${DavProtocol.esc(versionKey)}"
            moveOrThrow(tmpDir, finalDir)
        } catch (e: Throwable) {
            // 整目录失败时这里可能已经躺了几百 MB。删不掉也不影响正确性（list 会忽略 .tmp-），
            // 但每次重试都留一份，服务端迟早被垃圾塞满——所以尽力删，且只在失败路径上删
            request("DELETE", tmpDir)
            throw e
        }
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
                // 远端名是 `escLeafPath` 过的（可逆转义），写本地前必须还原：
                // 名字一变，模拟器就找不到档，聚合校验也会当场对不上（v1.79 实测 PS2 的 `.p2s`）
                val rel = DavProtocol.unescLeafPath(
                    DavProtocol.percentDecode(e.path)
                        .removePrefix(DavProtocol.percentDecode(basePath))
                        .trimStart('/'),
                )
                if (rel.isEmpty()) continue
                val dest = "$destRoot/$rel"
                // 逐级建：`fs.mkdirs` 只建最后一级，而云端目录可能是多层新目录
                // （3DS 的 `data/00000001/savedata.dat` 就是两层）——一次 mkdirs 会静默失败，
                // 紧接着落文件才炸出"写入失败：<看着完全正常的路径>"，2026-12-13 实测踩到
                fs.mkdirsDeep(dest.substringBeforeLast('/'))
                // 目录型版本没有逐文件的 checksum 可比（远端只给整目录聚合值），
                // 所以这里只搬字节、不校验；聚合校验由调用方在写回本地之前用
                // SlotHasher.directory（v1.53 起也是流式的）补上
                downloadToFile(e.path, dest)
                fetched += rel
            }
        }
    }

    /**
     * 流式 `GET`：响应体在 [HttpStatement.execute] 的块里被直接落盘并计算哈希。
     *
     * **必须用 `prepareRequest(...).execute { }`，不能先 `request()` 再 `bodyAsChannel()`。**
     * 后者会把整个响应体在后台读进内存（实测 400MB 的存档直接把堆顶到 425MB 后 OOM），
     * 前者才是 Ktor 的流式入口——差别不在读法，而在"响应体归谁管"。
     *
     * @return `(内容 sha256, 字节数)`。哈希在这里顺手算掉，调用方不必再读一遍文件。
     */
    private suspend fun downloadToFile(path: String, dest: String): Pair<String, Long> {
        val digest = Sha256Digest()
        var size = 0L
        // 注意必须过 url()：这里的 path 是站内路径，直接丢给 prepareRequest 会被当成
        // 相对 URL 解析成 localhost:80（实测报 "Failed to connect to localhost/127.0.0.1:80"）
        val statement = http.prepareRequest(url(path)) {
            method = HttpMethod("GET")
            header("Authorization", auth)
        }
        statement.execute { resp ->
            if (resp.status.value !in 200..299) {
                throw DavException(resp.status.value, "GET", path, resp.bodyAsText())
            }
            fs.streamWrite(dest) { sink ->
                val channel = resp.bodyAsChannel()
                val buf = ByteArray(FileOps.CHUNK)
                while (true) {
                    val n = channel.readAvailable(buf, 0, buf.size)
                    if (n < 0) break
                    if (n > 0) {
                        digest.update(buf, 0, n)
                        sink.write(buf, 0, n)
                        size += n
                    }
                }
            }
        }
        return digest.hex() to size
    }


    override suspend fun download(remote: RemoteSlot, target: ResourceRef): Result<ResourceRef> = runCatching {
        val (gameId, slotPath) = slotOf[remote.versionKey]
            ?: throw DavException(0, "GET", remote.versionKey, "先 list 再 download：缺少槽位上下文")
        // 原始 mtime 表（v0.3.44）：下载后按它把每个文件的时间设回原值，写回本地时
        // `copyFile` 会继续带着这个时间搬过去，PPSSPP 等存档列表看到的仍是当年保存的时间。
        // 老版本没表 → 空表 → 行为与改前完全一致。
        val times = fetchTimes(gameId, slotPath, remote.versionKey)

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
            if (times.isNotEmpty()) {
                for (rel in fetched) {
                    val at = times[rel] ?: continue
                    fs.setLastModified("$destRoot/$rel", at) // 尽力而为：设不上不影响内容已下载
                }
            }
            return@runCatching target
        }

        val url = DavProtocol.versionUrl(gameId, slotPath, remote.versionKey)
        val path = (target as ResourceRef.FsPath).path
        // 先写同目录的临时名，校验通过才改名到目标：
        // 与改造前"整块拿到内存里比对、不合格就不写"是同一个保证——
        // 校验失败时目标文件一个字节都不动，但堆里也不再需要整份内容
        val part = "$path.part-${randomToken()}"
        val (actual, _) = try {
            downloadToFile(url, part)
        } catch (e: Throwable) {
            fs.delete(part)
            throw e
        }

        if (!actual.startsWith(remote.checksum)) {
            // 不写本地、不覆盖：这一版的内容不是它声称的那一份（见 CorruptRemoteVersionException）
            fs.delete(part)
            throw CorruptRemoteVersionException(remote.versionKey, remote.checksum, actual.take(8))
        }
        if (!fs.move(part, path)) {
            fs.delete(part)
            throw DavException(0, "GET", url, "写本地失败：$path")
        }
        times[SlotTimes.SINGLE_KEY]?.let { fs.setLastModified(path, it) }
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
        // 版本走了，时间表也跟着删（v0.3.44）；尽力而为，删不掉不影响归档结果。
        runCatching { request("DELETE", DavProtocol.metaUrl(gameId, slotPath, remote.versionKey)) }
        Unit
    }

    // ------------------------------------------------------------ 设备清单（RemoteEnumerator）

    /** 上次成功发布的清单文本：内容没变就不再 PUT（每次同步省一个请求）。 */
    private var publishedManifest: String? = null

    /**
     * 最近一次 enumerateSlots 读到的「设备目录名（短 ID）→ 设备名」（v0.3.39）。
     * 每次枚举开头清空：读失败时返回空表而不是上一次的旧名字。
     */
    private var lastDeviceNames: Map<String, String> = emptyMap()

    override suspend fun enumerateSlots(): Result<List<RemoteSlotRef>> = runCatching {
        lastDeviceNames = emptyMap()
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
        val names = LinkedHashMap<String, String>()
        for (name in deviceDirs) {
            val url = "${root}/${DavProtocol.esc(name)}/${DavProtocol.MANIFEST}"
            val res = request("GET", url)
            // 单台设备的清单坏掉只跳过它：换机下拉少几项，好过整个流程报错
            if (res.status.value !in 200..299) continue
            val decoded = DavManifest.decode(res.bodyAsText()) ?: continue
            // 键必须是清单目录名（8 位短 ID，与版本里的 device8 同口径），不能用清单里的完整 ID
            if (decoded.name.isNotEmpty()) names[name] = decoded.name
            for (slot in decoded.slots) merged.putIfAbsent(slot.key, slot)
        }
        lastDeviceNames = names
        merged.values.toList()
    }

    override suspend fun deviceNames(): Map<String, String> = lastDeviceNames

    override suspend fun publishManifest(
        deviceId: String,
        slots: List<RemoteSlotRef>,
        name: String,
    ): Result<Unit> = runCatching {
        val text = DavManifest.encode(deviceId, slots, name)
        if (text == publishedManifest) return@runCatching Unit
        val dir = DavProtocol.deviceDir(deviceId)
        ensureDirs(dir)
        putOrThrow("$dir/${DavProtocol.MANIFEST}", text.encodeToByteArray())
        publishedManifest = text
    }

    // ------------------------------------------------------------ 云端版本计数

    /**
     * 云端一共有多少份存档版本（v1.56）。
     *
     * 同步成功后主页那一行「云端 N 份存档版本」要变成真话：以前那个数只在「测试连接」时量过，
     * 之后每次同步都不回写，只能靠"上次测到"的过去时回避。回写必须**走整棵树**
     * （[DavVersionCounter]）：按本地槽位去数会漏掉"另一台设备传了、本机没装这个游戏"的存档，
     * 那是个偏小的数——比旧数字更糟。
     *
     * 返回 null = 没数完（有目录没读到）：调用方**不许**把它写成 0。
     */
    suspend fun countVersions(): Int? = countVersionStats()?.versions

    /**
     * 数云端份数，顺便数"有几个槽位存在两份不同内容"（v1.76）。
     *
     * 与 [countVersions] 同一次遍历：`DavVersionCounter.stats` 本来就走到了每个版本文件名。
     */
    suspend fun countVersionStats(): DavVersionCounter.Stats? = DavVersionCounter.stats { path ->
        val resp = request("PROPFIND", path, PROPFIND_DEPTH1, depth = "1")
        when (resp.status.value) {
            207 -> DavXml.parse(resp.bodyAsText())
            404 -> emptyList()
            else -> null
        }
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

    /**
     * 流式 `PUT`：内容从本地文件按块读出直接喂给请求体，堆上只有一块 `CHUNK` 大小的缓冲。
     *
     * 为什么要"先算再传"（本地读两遍）：`versionKey` 里带内容哈希，上传前就必须知道它。
     * 用一次多读本地换掉一份常驻内存是划算的——本地读是内存带宽，网络才是瓶颈。
     */
    private suspend fun putFileOrThrow(path: String, localPath: String, size: Long) {
        val content = object : OutgoingContent.WriteChannelContent() {
            override val contentType = ContentType.Application.OctetStream
            override val contentLength: Long = size

            override suspend fun writeTo(channel: ByteWriteChannel) {
                val ok = fs.streamRead(localPath) { buf, len -> channel.writeFully(buf, 0, len) }
                // 读到一半失败必须让请求中断：否则服务端会收到一个"短一点但返回 200"的版本，
                // 而它的名字里还写着完整内容的哈希
                if (!ok) throw IllegalStateException("读本地失败：$localPath")
            }
        }
        val resp = http.request(url(path)) {
            method = HttpMethod("PUT")
            header("Authorization", auth)
            setBody(content)
        }
        if (resp.status.value !in 200..299) throw DavException(resp.status.value, "PUT", path, resp.bodyAsText())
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

    /** 目录型槽位：递归收集文件事实（相对路径 + 哈希 + 大小），与巡检共用 [SlotHasher.collectLeaves]。 */
    private suspend fun collectLocalDirectory(ref: ResourceRef): List<SlotHasher.Leaf> {
        val root = (ref as? ResourceRef.FsPath)?.path ?: return emptyList()
        return SlotHasher.collectLeaves(fs, root) ?: emptyList()
    }

    private fun randomToken(): String = Random.nextLong().toULong().toString(16)

    private companion object {
        /** 云端版本目录递归下载的深度上限：挡住被改坏的清单把下载带进无底洞。 */
        const val MAX_TREE_DEPTH = 8

        /**
         * `.tmp-` 残骸的保留期：超过它才敢删。
         *
         * 一次上传的耗时以分钟计（400 MB 在 40 MB/s 上是 10 秒，在 1 MB/s 上也才 7 分钟），
         * 6 小时是十几倍余量——留这么久，是为了绝不误删另一台设备**正在传**的那一份；
         * 又不至于拖到"看着像永久的垃圾"。
         */
        const val TMP_TTL_MS = 6L * 60 * 60 * 1000

        /** 单次 `list()` 最多回收几个：一轮同步要列几十个槽位，别让回收把同步拖长。 */
        const val MAX_TMP_SWEEP = 5

        /**
         * 回收站的保留期（v1.57）：归档后 90 天。
         *
         * 这是对用户承诺过的数字（"服务端 90 天可回滚"），所以常量必须与文案一致；
         * 判据用的是归档时刻（名字里的毫秒），不是文件 mtime——原因见 [sweepTrash]。
         */
        const val TRASH_TTL_MS = 90L * 24 * 60 * 60 * 1000

        /** 单次回收最多删几条：一次同步顺手做的家务，删 50 条已经够狠，别让用户等。 */
        const val MAX_TRASH_SWEEP = 50

        /** 回收站的目录层数上限：`_trash/<游戏>/<槽位路径…>`，正常 3–5 层。 */
        const val MAX_TRASH_DEPTH = 6

        /** 回收一次最多发几个 PROPFIND（一天才扫一次，给到 60 够大又不至于卡住慢速云盘）。 */
        const val MAX_TRASH_PROPFIND = 60
    }
}
