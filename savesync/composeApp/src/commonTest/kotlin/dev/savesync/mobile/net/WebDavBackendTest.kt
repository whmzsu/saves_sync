package dev.savesync.mobile.net

import dev.savesync.mobile.domain.GameIdentity
import dev.savesync.mobile.domain.ResourceRef
import dev.savesync.mobile.domain.SaveSlot
import dev.savesync.mobile.domain.SlotKind
import dev.savesync.mobile.fs.EntryKind
import dev.savesync.mobile.fs.FileOps
import dev.savesync.mobile.fs.FsEntry
import dev.savesync.mobile.spi.RemoteSlotRef
import dev.savesync.mobile.testing.MemoryFs
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.test.runTest
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * WebDAV 后端的协议契约测试。
 *
 * 用手写的 [FakeDav] 当服务端，**刻意按四家实测行为建模**（§8.6 / `WebDAV服务端兼容性实测.md`）：
 * Alist 忽略 `If-None-Match`、`MOVE` 会覆盖目标、`HEAD` 没有 ETag。这些不是假想，
 * 是四家容器上真的复现过的行为——所以测试要能在这些行为下仍然正确。
 */
class WebDavBackendTest {

    private val base = "http://192.168.1.68:8080"
    private val device = "testdev1"
    private val gameId = "psp:ULJS00001"
    private val slotPath = "SAVEDATA/ULJS00001"

    /**
     * 服务端看到的路径。用生产侧同一个 `slotDir` 构造，避免测试自己拼一份——
     * 编码规则一改，测试跟着改就会失去"契约"意义（M3 的 `%2F` 事故正是测试硬编码掩盖的）。
     */
    private val dirDecoded = DavProtocol.slotDir(gameId, slotPath)

    private fun slot(bytes: ByteArray, kind: SlotKind = SlotKind.FILE) = SaveSlot(
        game = GameIdentity(
            platform = "psp",
            gameId = gameId,
            displayName = "テスト",
            sourceEmulator = "ppsspp",
        ),
        kind = kind,
        relativePath = slotPath,
        checksum = sha256(bytes),
        sizeBytes = bytes.size.toLong(),
        modifiedAt = 0L,
        localRef = ResourceRef.FsPath("/local/$slotPath"),
    )

    private fun sha256(b: ByteArray) = DavProtocol.checksumOf(b)

    private fun fsWith(path: String, bytes: ByteArray) = FakeFs().apply { files[path] = bytes }

    private fun backend(dav: FakeDav, fs: FileOps = FakeFs()) =
        WebDavBackend(
            http = HttpClient(dav.engine()),
            config = DavConfig(base, "admin", "test-pass"),
            deviceId = device,
            fs = fs,
            nowMillis = { 1_797_000_000_000L },
        )

    // ---------------------------------------------------------------- list

    @Test
    fun `list 目录不存在时返回空清单而不是报错`() = runTest {
        val dav = FakeDav()
        val r = backend(dav).list(gameId, slotPath)
        assertEquals(emptyList(), r.getOrThrow())
    }

    @Test
    fun `list 解析 D 前缀命名空间 并忽略临时文件`() = runTest {
        val dav = FakeDav()
        val dir = dirDecoded
        dav.putFile("$dir/v20261210T110301Z-abcdef12-9f8e7d6c.sav", "AAA".toByteArray())
        dav.putFile("$dir/.tmp-deadbeef", "半个文件".toByteArray())
        dav.putFile("$dir/notes.txt", "不该被当成版本".toByteArray())

        val list = backend(dav).list(gameId, slotPath).getOrThrow()

        assertEquals(1, list.size)
        assertEquals("v20261210T110301Z-abcdef12-9f8e7d6c.sav", list[0].versionKey)
        assertEquals("9f8e7d6c", list[0].checksum)
        assertEquals("abcdef12", list[0].deviceId)
        assertEquals(3L, list[0].sizeBytes)
    }

    @Test
    fun `list 能解析无命名空间前缀的响应`() = runTest {
        val dav = FakeDav(prefix = "")
        val dir = dirDecoded
        dav.putFile("$dir/v20261210T110301Z-abcdef12-9f8e7d6c.sav", "AAA".toByteArray())

        assertEquals(1, backend(dav).list(gameId, slotPath).getOrThrow().size)
    }

    @Test
    fun `list 能解析小写 d 前缀的响应`() = runTest {
        val dav = FakeDav(prefix = "d:")
        val dir = dirDecoded
        dav.putFile("$dir/v20261210T110301Z-abcdef12-9f8e7d6c.sav", "AAA".toByteArray())

        assertEquals(1, backend(dav).list(gameId, slotPath).getOrThrow().size)
    }

    // -------------------------------------------------- list 顺手回收上传残骸（v1.55）
    //
    // 测试时钟固定 2026-12-11 14:40 UTC；FakeDav 默认 mtime 是 2026-12-10 11:03（≈27 小时前，
    // 已过期），所以默认场景就是"该被收掉的残骸"。保留期是 6 小时。

    @Test
    fun `list 顺手删掉过期的上传残骸 且不影响版本清单`() = runTest {
        val dav = FakeDav()
        val dir = dirDecoded
        dav.putFile("$dir/v20261210T110301Z-abcdef12-9f8e7d6c.sav", "AAA".toByteArray())
        dav.putFile("$dir/.tmp-deadbeef", "断网时留下的半个文件".toByteArray())

        val list = backend(dav).list(gameId, slotPath).getOrThrow()

        assertEquals(1, list.size, "残骸不能被当成版本")
        assertTrue(dav.log.contains("DELETE $dir/.tmp-deadbeef"), "过期的残骸要删：${dav.log}")
        assertFalse(dav.files.containsKey("$dir/.tmp-deadbeef"), "删掉之后服务端不该再有它")
        assertTrue(dav.files.containsKey("$dir/v20261210T110301Z-abcdef12-9f8e7d6c.sav"), "版本一个都不许动")
    }

    @Test
    fun `list 收得掉整目录形态的残骸`() = runTest {
        // 目录型版本上传失败时留的是 `.tmp-xxx/` 整个目录（可能几百 MB）
        val dav = FakeDav()
        val dir = dirDecoded
        dav.putFile("$dir/v20261210T110301Z-abcdef12-9f8e7d6c/x/DATA.BIN", "AAA".toByteArray())
        dav.putFile("$dir/.tmp-12345678/DATA.BIN", "半截".toByteArray())
        dav.putFile("$dir/.tmp-12345678/ICON0.PNG", "半截".toByteArray())

        backend(dav).list(gameId, slotPath).getOrThrow()

        assertTrue(dav.dirs.none { it.startsWith("$dir/.tmp-12345678") }, "目录本身要删：${dav.dirs}")
        assertTrue(dav.files.keys.none { it.contains("/.tmp-12345678/") }, "里面的文件也要一起删")
        assertTrue(dav.files.containsKey("$dir/v20261210T110301Z-abcdef12-9f8e7d6c/x/DATA.BIN"))
    }

    @Test
    fun `list 不动刚创建的残骸 它可能是别的设备正在传`() = runTest {
        val dav = FakeDav()
        val dir = dirDecoded
        // 测试时钟 2026-12-11 14:40 UTC 的 1 分钟前
        dav.modified = "Fri, 11 Dec 2026 14:39:00 GMT"
        dav.putFile("$dir/.tmp-freshone", "正在传".toByteArray())

        backend(dav).list(gameId, slotPath).getOrThrow()

        assertTrue(dav.files.containsKey("$dir/.tmp-freshone"), "保留期内的残骸不许删：${dav.log}")
        assertTrue(dav.log.none { it.startsWith("DELETE ") })
    }

    @Test
    fun `服务端不给 getlastmodified 时不动残骸`() = runTest {
        val dav = FakeDav().apply { modified = null }
        val dir = dirDecoded
        dav.putFile("$dir/.tmp-nodate", "不知道多旧".toByteArray())

        backend(dav).list(gameId, slotPath).getOrThrow()

        assertTrue(dav.files.containsKey("$dir/.tmp-nodate"), "没有时间就不猜，宁可留着")
    }

    @Test
    fun `时钟没接时不猜时间 也不删残骸`() = runTest {
        val dav = FakeDav()
        val dir = dirDecoded
        dav.putFile("$dir/.tmp-stale", "很旧".toByteArray())
        // 自测/调试装配里 nowMillis 可能是 0：此时任何 mtime 都"更晚"，判断会全部反过来
        val b = WebDavBackend(
            http = HttpClient(dav.engine()),
            config = DavConfig(base, "admin", "test-pass"),
            deviceId = device,
            fs = FakeFs(),
            nowMillis = { 0L },
        )

        b.list(gameId, slotPath).getOrThrow()

        assertTrue(dav.files.containsKey("$dir/.tmp-stale"), "不知道现在是几点就不该删任何东西")
    }

    @Test
    fun `回收失败不影响 list 结果`() = runTest {
        // 只读挂载点 / 不支持对目录 DELETE 的服务端：回收失败只能放弃，不能让同步跟着失败
        val dav = FakeDav().apply { deleteStatus = HttpStatusCode.Forbidden }
        val dir = dirDecoded
        dav.putFile("$dir/v20261210T110301Z-abcdef12-9f8e7d6c.sav", "AAA".toByteArray())
        dav.putFile("$dir/.tmp-deadbeef", "旧残骸".toByteArray())

        val list = backend(dav).list(gameId, slotPath).getOrThrow()

        assertEquals(1, list.size)
        assertTrue(dav.files.containsKey("$dir/.tmp-deadbeef"), "删不掉就留着")
    }

    @Test
    fun `单次 list 最多回收 5 个残骸 免得把同步拖长`() = runTest {
        val dav = FakeDav()
        val dir = dirDecoded
        repeat(7) { dav.putFile("$dir/.tmp-garbage$it", "x".toByteArray()) }

        backend(dav).list(gameId, slotPath).getOrThrow()

        val deletes = dav.log.count { it.startsWith("DELETE ") }
        assertEquals(5, deletes, "一轮只收 5 个：${dav.log}")
        assertEquals(2, dav.files.keys.count { it.contains("/.tmp-") }, "剩下的留给下一轮")
    }

    // ---------------------------------------------------------------- upload

    @Test
    fun `upload 支持 MOVE 时走临时名再改名`() = runTest {
        val dav = FakeDav()
        val b = backend(dav, fsWith("/local/x", "hello".toByteArray()))
        assertTrue(b.probe().atomicWrite)

        val checksum = b.upload(slot("hello".toByteArray()), ResourceRef.FsPath("/local/x")).getOrThrow()

        val dir = dirDecoded
        val puts = dav.log.filter { it.startsWith("PUT ") }
        val moves = dav.log.filter { it.startsWith("MOVE ") }
        assertEquals(1, puts.size)
        assertTrue(puts[0].contains("/${DavProtocol.TMP_PREFIX}"), "先写临时名：${puts[0]}")
        assertEquals(1, moves.size)
        val final = dav.files.keys.single { it.endsWith(DavProtocol.VERSION_SUFFIX) }
        assertTrue(final.startsWith("$dir/v"), "最终名必须是 versionKey：$final")
        assertTrue(dav.files.values.single().contentEquals("hello".toByteArray()))
        assertEquals(checksum, sha256("hello".toByteArray()))
    }

    @Test
    fun `upload 不支持 MOVE 时直接写最终名 且不发 MOVE`() = runTest {
        val dav = FakeDav().apply { allow = "OPTIONS, GET, PUT, PROPFIND, MKCOL, DELETE" }
        val b = backend(dav, fsWith("/local/x", "hello".toByteArray()))
        assertFalse(b.probe().atomicWrite)

        b.upload(slot("hello".toByteArray()), ResourceRef.FsPath("/local/x")).getOrThrow()

        assertTrue(dav.log.none { it.startsWith("MOVE ") }, "无 MOVE 能力时不许发 MOVE")
        assertTrue(dav.files.keys.single().endsWith(DavProtocol.VERSION_SUFFIX))
    }

    @Test
    fun `upload 校验大小不一致时删除并失败`() = runTest {
        val dav = FakeDav().apply { truncatePut = true }
        val b = backend(dav, fsWith("/local/x", "hello world".toByteArray()))

        val r = b.upload(slot("hello world".toByteArray()), ResourceRef.FsPath("/local/x"))

        assertTrue(r.isFailure, "大小不符必须报错，不能留个坏版本")
        assertTrue(dav.files.keys.none { it.endsWith(DavProtocol.VERSION_SUFFIX) }, "坏文件要删掉")
    }

    @Test
    fun `upload 大文件时 checksum 覆盖全部字节 不只看第一块`() = runTest {
        // v1.53：上传改成"边读边发"，分块边界一旦处理错，checksum 只会算进第一块，
        // 而服务端收到的字节数是对的——这种组合不会报错，只会让下一轮判成"云端有更新"，
        // 所以必须同时断言"哈希是整个内容的"和"服务端收到的字节数一致"
        val big = Random(99).nextBytes(FileOps.CHUNK * 2 + 333)
        val dav = FakeDav()
        val b = backend(dav, fsWith("/local/big", big))

        val checksum = b.upload(slot(big), ResourceRef.FsPath("/local/big")).getOrThrow()

        assertEquals(sha256(big), checksum)
        val stored = dav.files.keys.single { it.endsWith(DavProtocol.VERSION_SUFFIX) }
        assertTrue(stored.contains(checksum.take(8)), "版本名里要带完整内容的 8 位：$stored")
        assertTrue(dav.files.getValue(stored).contentEquals(big))
    }

    // ---------------------------------------------------------------- download

    @Test
    fun `download checksum 不匹配时不落盘`() = runTest {
        val dav = FakeDav()
        val dir = dirDecoded
        dav.putFile("$dir/v20261210T110301Z-abcdef12-deadbeef.sav", "corrupted".toByteArray())
        val fs = FakeFs().apply { dirs += "/local" }
        val b = backend(dav, fs)

        val remote = b.list(gameId, slotPath).getOrThrow().single()
        val r = b.download(remote, ResourceRef.FsPath("/local/$slotPath"))

        assertTrue(r.isFailure)
        // v1.50：必须是这个类型——上层靠它区分"这一版坏了"（隔离掉）和"网络出错"（下轮重试）
        assertTrue(r.exceptionOrNull() is CorruptRemoteVersionException, "应抛 CorruptRemoteVersionException")
        assertTrue(fs.files.isEmpty(), "校验不过就不许写本地")
    }

    @Test
    fun `download 成功时校验通过并写入本地`() = runTest {
        val dav = FakeDav()
        val dir = dirDecoded
        val content = "save-data".toByteArray()
        val ck = sha256(content)
        dav.putFile("$dir/v20261210T110301Z-abcdef12-${ck.take(8)}.sav", content)
        val fs = FakeFs().apply { dirs += "/local" }
        val b = backend(dav, fs)

        val remote = b.list(gameId, slotPath).getOrThrow().single()
        b.download(remote, ResourceRef.FsPath("/local/$slotPath")).getOrThrow()

        assertTrue(fs.files.getValue("/local/$slotPath").contentEquals(content))
        // v1.53 先写 `<目标>.part-xxx` 再改名，成功路径上不能留下它
        assertTrue(fs.files.keys.none { it.contains(".part-") }, "临时文件必须已经改名：${fs.files.keys}")
        // 流式 GET 走的是 prepareRequest，它不会自动补基地址——用错就把请求发到 localhost:80
        assertEquals(setOf("192.168.1.68"), dav.hosts.toSet(), "下载请求必须打到配置里的主机")
    }

    @Test
    fun `download 缺上下文时报错 而不是瞎猜路径`() = runTest {
        val dav = FakeDav()
        val b = backend(dav)
        val remote = dev.savesync.mobile.domain.RemoteSlot(
            versionKey = "v20261210T110301Z-abcdef12-9f8e7d6c.sav",
            checksum = "9f8e7d6c",
            modifiedAt = 0,
            deviceId = "abcdef12",
            sizeBytes = 1,
        )
        val r = b.download(remote, ResourceRef.FsPath("/local/x"))
        assertTrue(r.isFailure)
    }

    // ---------------------------------------------- 原始 mtime 旁路表（v0.3.44 方案 A）

    private fun dirSlot() = SaveSlot(
        game = GameIdentity(
            platform = "psp",
            gameId = gameId,
            displayName = "テスト",
            sourceEmulator = "ppsspp",
        ),
        kind = SlotKind.DIRECTORY,
        relativePath = slotPath,
        checksum = "",
        sizeBytes = 0,
        modifiedAt = 0,
        localRef = ResourceRef.FsPath("/local/slot"),
    )

    @Test
    fun `upload 单文件槽位写旁路时间表 下载时把 mtime 设回原值`() = runTest {
        val dav = FakeDav()
        val t0 = 1_600_000_000_000L
        val src = MemoryFs().mkdir("/local").write("/local/x", "hello".toByteArray(), t0)
        val checksum = backend(dav, src).upload(slot("hello".toByteArray()), ResourceRef.FsPath("/local/x")).getOrThrow()
        val versionName = dav.files.keys.single { it.startsWith("$dirDecoded/v") }.substringAfterLast('/')
        val metaPath = DavProtocol.metaUrl(gameId, slotPath, versionName)
        assertEquals(
            mapOf(SlotTimes.SINGLE_KEY to t0),
            SlotTimes.decode(dav.files.getValue(metaPath).decodeToString()),
            "时间表必须记录上传前的本地 mtime：${dav.files.keys}",
        )

        val dst = MemoryFs().mkdir("/dl")
        val b2 = backend(dav, dst)
        val remote = b2.list(gameId, slotPath).getOrThrow().single()
        b2.download(remote, ResourceRef.FsPath("/dl/out.sav")).getOrThrow()

        assertEquals("hello", dst.readBytes("/dl/out.sav")!!.decodeToString())
        assertEquals(t0, dst.lastModified("/dl/out.sav"), "恢复出来的文件 mtime 必须是原值，不是下载时刻")
        assertEquals(checksum.take(8), versionName.removeSuffix(".sav").split('-')[2], "旁路表不能改变版本名里的 checksum 段")
    }

    @Test
    fun `download 没有时间表的旧版本照常恢复 不改时间`() = runTest {
        val dav = FakeDav()
        val content = "old-save".toByteArray()
        val ck = sha256(content)
        dav.putFile("$dirDecoded/v20261210T110301Z-abcdef12-${ck.take(8)}.sav", content)
        val dst = MemoryFs().mkdir("/dl")
        val b = backend(dav, dst)
        val remote = b.list(gameId, slotPath).getOrThrow().single()

        b.download(remote, ResourceRef.FsPath("/dl/out.sav")).getOrThrow()

        assertEquals("old-save", dst.readBytes("/dl/out.sav")!!.decodeToString())
        assertEquals(0L, dst.lastModified("/dl/out.sav"), "没表就什么都不设（生产上就是下载时刻，与改前一致）")
    }

    @Test
    fun `upload 目录槽位记录每个文件的时间 下载恢复各自 mtime`() = runTest {
        val dav = FakeDav()
        val t1 = 1_600_000_000_000L
        val t2 = 1_500_000_000_123L
        val src = MemoryFs().mkdir("/local/slot").mkdir("/local/slot/sub")
            .write("/local/slot/PARAM.SFO", "SFO".toByteArray(), t1)
            .write("/local/slot/sub/DATA.BIN", "BIN".toByteArray(), t2)
        val b = backend(dav, src)
        b.upload(dirSlot(), ResourceRef.FsPath("/local/slot")).getOrThrow()

        val versionName = dav.files.keys
            .filter { it.startsWith("$dirDecoded/v") }
            .map { it.removePrefix("$dirDecoded/").substringBefore('/') }
            .distinct().single()
        val meta = SlotTimes.decode(
            dav.files.getValue(DavProtocol.metaUrl(gameId, slotPath, versionName)).decodeToString(),
        )
        assertEquals(mapOf("PARAM.SFO" to t1, "sub/DATA.BIN" to t2), meta)

        val dst = MemoryFs().mkdir("/dl")
        val b2 = backend(dav, dst)
        val remote = b2.list(gameId, slotPath).getOrThrow().single()
        b2.download(remote, ResourceRef.FsPath("/dl/target")).getOrThrow()

        assertEquals("SFO", dst.readBytes("/dl/target/PARAM.SFO")!!.decodeToString())
        assertEquals(t1, dst.lastModified("/dl/target/PARAM.SFO"))
        assertEquals("BIN", dst.readBytes("/dl/target/sub/DATA.BIN")!!.decodeToString())
        assertEquals(t2, dst.lastModified("/dl/target/sub/DATA.BIN"))
    }

    @Test
    fun `archive 同时删掉该版本的时间表`() = runTest {
        val dav = FakeDav()
        val t0 = 1_600_000_000_000L
        val src = MemoryFs().mkdir("/local").write("/local/x", "hello".toByteArray(), t0)
        val b = backend(dav, src)
        b.upload(slot("hello".toByteArray()), ResourceRef.FsPath("/local/x")).getOrThrow()
        val versionName = dav.files.keys.single { it.startsWith("$dirDecoded/v") }.substringAfterLast('/')
        val metaPath = DavProtocol.metaUrl(gameId, slotPath, versionName)
        assertTrue(dav.files.containsKey(metaPath), "前提：时间表已写入")

        val remote = b.list(gameId, slotPath).getOrThrow().single()
        b.archive(remote).getOrThrow()

        assertFalse(dav.files.containsKey(metaPath), "版本归档/删除后时间表不能留成孤儿：${dav.files.keys}")
    }

    // ---------------------------------------------------------------- archive

    @Test
    fun `archive 用 MOVE 移到 trash 且目标名唯一`() = runTest {
        val dav = FakeDav()
        val dir = dirDecoded
        dav.putFile("$dir/v20261210T110301Z-abcdef12-9f8e7d6c.sav", "AAA".toByteArray())
        val b = backend(dav)

        val remote = b.list(gameId, slotPath).getOrThrow().single()
        b.archive(remote).getOrThrow()

        assertTrue(dav.log.any { it.startsWith("MOVE ") }, "有 MOVE 能力就该走回收站而不是真删")
        assertTrue(dav.files.keys.any { it.contains("/${DavProtocol.TRASH}/") }, "必须落到回收站：${dav.files.keys}")
        assertTrue(dav.files.keys.none { it.startsWith("$dir/v") }, "原位置必须清空")
    }

    @Test
    fun `archive 在无 MOVE 服务端降级为 DELETE`() = runTest {
        val dav = FakeDav().apply { allow = "OPTIONS, GET, PUT, PROPFIND, MKCOL, DELETE" }
        val dir = dirDecoded
        dav.putFile("$dir/v20261210T110301Z-abcdef12-9f8e7d6c.sav", "AAA".toByteArray())
        val b = backend(dav)
        b.probe()

        val remote = b.list(gameId, slotPath).getOrThrow().single()
        b.archive(remote).getOrThrow()

        assertTrue(dav.log.none { it.startsWith("MOVE ") })
        assertTrue(dav.files.keys.none { it.startsWith("$dir/v") })
    }

    // ---------------------------------------------------------------- 回收站清扫（v1.57）

    /** 归档满 90 天（2023 年归档）。 */
    private val trashOld = "${DavProtocol.ROOT}/${DavProtocol.TRASH}/$gameId/$slotPath/" +
        "v20261210T110301Z-abcdef12-9f8e7d6c.sav-1700000000000"

    /** 一小时前刚归档：mtime 再老也不许动。 */
    private val trashFresh = "${DavProtocol.ROOT}/${DavProtocol.TRASH}/$gameId/$slotPath/" +
        "v20261211T090000Z-abcdef12-11223344.sav-${1_797_000_000_000L - 3_600_000L}"

    @Test
    fun `sweepTrash 删掉归档满 90 天的 保留刚归档的`() = runTest {
        val dav = FakeDav()
        dav.putFile(trashOld, "OLD".toByteArray())
        dav.putFile(trashFresh, "NEW".toByteArray())

        val removed = backend(dav).sweepTrash(1_797_000_000_000L)

        assertEquals(1, removed)
        assertFalse(dav.files.containsKey(trashOld), "90 天前归档的那一版该回收了")
        assertTrue(dav.files.containsKey(trashFresh), "刚归档的必须能回滚")
    }

    @Test
    fun `sweepTrash 按归档时刻判断 不看文件 mtime`() = runTest {
        // MOVE 会保留原 mtime：一份 100 天前上传、今天才被版本保留挤进回收站的版本，
        // mtime 就是 100 天前。按 mtime 删会当场删掉用户今天还能回滚的那一份。
        val dav = FakeDav().apply { modified = "Mon, 01 Jan 2024 00:00:00 GMT" }
        dav.putFile(trashFresh, "NEW".toByteArray())

        assertEquals(0, backend(dav).sweepTrash(1_797_000_000_000L))
        assertTrue(dav.files.containsKey(trashFresh), "判据必须是归档时刻，不是文件 mtime")
    }

    @Test
    fun `sweepTrash 名字里读不出归档时刻就不猜`() = runTest {
        val dav = FakeDav()
        val handmade = "${DavProtocol.ROOT}/${DavProtocol.TRASH}/$gameId/$slotPath/hand-made.sav"
        dav.putFile(handmade, "X".toByteArray())

        assertEquals(0, backend(dav).sweepTrash(1_797_000_000_000L))
        assertTrue(dav.files.containsKey(handmade), "认不出来的名字只能留着——删错就是删掉用户唯一的备份")
    }

    @Test
    fun `sweepTrash 目录型归档整份删掉`() = runTest {
        val dav = FakeDav()
        val dir = "${DavProtocol.ROOT}/${DavProtocol.TRASH}/$gameId/$slotPath/" +
            "v20261210T110301Z-abcdef12-9f8e7d6c-1700000000000"
        dav.putFile("$dir/DATA.BIN", "AAA".toByteArray())
        dav.putFile("$dir/ICON0.PNG", "BBB".toByteArray())

        assertEquals(1, backend(dav).sweepTrash(1_797_000_000_000L))
        assertTrue(dav.files.keys.none { it.startsWith("$dir/") }, "目录型版本是一整份存档，要连内容一起删")
    }

    @Test
    fun `sweepTrash 没有回收站时返回 0`() = runTest {
        assertEquals(0, backend(FakeDav()).sweepTrash(1_797_000_000_000L))
    }

    @Test
    fun `sweepTrash 时钟没接就不扫`() = runTest {
        val dav = FakeDav()
        dav.putFile(trashOld, "OLD".toByteArray())

        assertTrue(backend(dav).sweepTrash(0L) == null, "时钟为 0 时整段跳过（自测/调试装配）")
        assertTrue(dav.files.containsKey(trashOld))
    }

    // ------------------------------------------------- 墓碑收敛（v1.77，ArchivedVersionReader）

    /** 请求里真正会打到的槽位回收站目录（走生产的同一套转义，不自己拼一份）。 */
    private val slotTrashDir = "${DavProtocol.ROOT}/${DavProtocol.TRASH}/" +
        DavProtocol.esc(gameId) + "/" + DavProtocol.escPath(slotPath)

    @Test
    fun `archivedVersions 读出归档过的版本 带 checksum 与归档时刻`() = runTest {
        val dav = FakeDav()
        dav.putFile("$slotTrashDir/v20261210T110301Z-abcdef12-9f8e7d6c.sav-1700000000000", "OLD".toByteArray())
        // 目录型版本：归档名没有 .sav 后缀，同一个解析器也要认得
        dav.putFile(
            "$slotTrashDir/v20261211T090000Z-abcdef12-11223344-1700000001234/DATA.BIN",
            "A".toByteArray(),
        )
        // 人手塞进去的名字：读不出是哪一版，不许进结果（拿它当判据等于瞎猜）
        dav.putFile("$slotTrashDir/hand-made.sav", "X".toByteArray())

        val list = backend(dav).archivedVersions(gameId, slotPath).getOrThrow()

        assertEquals(
            listOf("9f8e7d6c" to 1_700_000_000_000L, "11223344" to 1_700_000_001_234L),
            list.map { it.checksum to it.archivedAt }.sortedBy { it.second },
            "只认得出名字的归档版本，时刻取名字尾巴上的那个数",
        )
    }

    @Test
    fun `archivedVersions 空回收站返回空列表而不是报错`() = runTest {
        val list = backend(FakeDav()).archivedVersions(gameId, slotPath).getOrThrow()
        assertTrue(list.isEmpty(), "从没删过东西的槽位：空，不是错误")
    }

    // ---------------------------------------------------------------- probe

    @Test
    fun `probe 401 直接报凭据错误`() = runTest {
        val dav = FakeDav().apply { unauthorized = true }
        assertFailsWith<DavException> { backend(dav).probe() }
    }

    @Test
    fun `probe 记录 LOCK 但从不发送 LOCK 请求`() = runTest {
        val dav = FakeDav()
        val b = backend(dav, fsWith("/local/x", "hello".toByteArray()))
        assertTrue(b.probe().serverLock)

        b.upload(slot("hello".toByteArray()), ResourceRef.FsPath("/local/x")).getOrThrow()

        assertTrue(dav.log.none { it.startsWith("LOCK") || it.startsWith("UNLOCK") }, "首版不引入 LOCK（§16.2 第 16 条）")
    }

    // ---------------------------------------------------------------- 设备清单（RemoteEnumerator）

    @Test
    fun `publishManifest 写到本机设备目录`() = runTest {
        val dav = FakeDav()
        val b = backend(dav)
        val slots = listOf(
            RemoteSlotRef("psp:ULJS00001", "SAVEDATA/ULJS00001", SlotKind.DIRECTORY),
        )
        b.publishManifest(device, slots).getOrThrow()

        val expected = DavProtocol.manifestUrl(device)
        assertTrue(dav.files.containsKey(expected), "清单必须落在 $expected，实际 ${dav.files.keys}")
        val decoded = DavManifest.decode(dav.files.getValue(expected).decodeToString())!!
        assertEquals(slots.map { it.key }, decoded.slots.map { it.key })
    }

    @Test
    fun `publishManifest 内容没变不重复上传`() = runTest {
        val dav = FakeDav()
        val b = backend(dav)
        val slots = listOf(RemoteSlotRef("psp:A", "SAVEDATA/A", SlotKind.DIRECTORY))

        b.publishManifest(device, slots).getOrThrow()
        val putsAfterFirst = dav.log.count { it.startsWith("PUT ") && it.endsWith(DavProtocol.MANIFEST) }
        b.publishManifest(device, slots).getOrThrow()
        val putsAfterSecond = dav.log.count { it.startsWith("PUT ") && it.endsWith(DavProtocol.MANIFEST) }

        assertEquals(1, putsAfterFirst)
        assertEquals(putsAfterFirst, putsAfterSecond, "同样的清单不该再传一次")
    }

    @Test
    fun `publishManifest 把设备名写进清单 改名后会重新上传`() = runTest {
        val dav = FakeDav()
        val b = backend(dav)
        val slots = listOf(RemoteSlotRef("psp:A", "SAVEDATA/A", SlotKind.DIRECTORY))
        val expected = DavProtocol.manifestUrl(device)

        b.publishManifest(device, slots, "书桌主机").getOrThrow()
        assertEquals("书桌主机", DavManifest.decode(dav.files.getValue(expected).decodeToString())!!.name)

        // 名字变了 = 清单内容变了，必须重传；还是同名的第二次则跳过
        val putsBefore = dav.log.count { it.startsWith("PUT ") && it.endsWith(DavProtocol.MANIFEST) }
        b.publishManifest(device, slots, "掌机").getOrThrow()
        val putsAfter = dav.log.count { it.startsWith("PUT ") && it.endsWith(DavProtocol.MANIFEST) }
        assertEquals(putsBefore + 1, putsAfter)
        assertEquals("掌机", DavManifest.decode(dav.files.getValue(expected).decodeToString())!!.name)
    }

    @Test
    fun `enumerateSlots 合并多台设备的清单`() = runTest {
        val dav = FakeDav()
        val a = "device-aaaa-1111"
        val c = "device-cccc-3333"
        dav.putFile(
            DavProtocol.manifestUrl(a),
            DavManifest.encode(
                a,
                listOf(
                    RemoteSlotRef("psp:ULJS00001", "SAVEDATA/ULJS00001", SlotKind.DIRECTORY),
                    RemoteSlotRef("retroarch:snes9x/Mario", "snes9x/Mario.srm", SlotKind.FILE),
                ),
            ).encodeToByteArray(),
        )
        dav.putFile(
            DavProtocol.manifestUrl(c),
            DavManifest.encode(c, listOf(RemoteSlotRef("psp:ULJS00002", "SAVEDATA/ULJS00002", SlotKind.DIRECTORY)))
                .encodeToByteArray(),
        )

        val refs = backend(dav).enumerateSlots().getOrThrow()

        assertEquals(3, refs.size, "两台设备的清单都要读到：$refs")
        assertEquals(setOf("psp:ULJS00001", "retroarch:snes9x/Mario", "psp:ULJS00002"), refs.map { it.gameId }.toSet())
    }

    @Test
    fun `enumerateSlots 同一槽位多份记录只留一份`() = runTest {
        val dav = FakeDav()
        val a = "device-aaaa-1111"
        val c = "device-cccc-3333"
        val same = RemoteSlotRef("psp:ULJS00001", "SAVEDATA/ULJS00001", SlotKind.DIRECTORY)
        dav.putFile(DavProtocol.manifestUrl(a), DavManifest.encode(a, listOf(same)).encodeToByteArray())
        dav.putFile(DavProtocol.manifestUrl(c), DavManifest.encode(c, listOf(same)).encodeToByteArray())

        assertEquals(1, backend(dav).enumerateSlots().getOrThrow().size)
    }

    @Test
    fun `enumerateSlots 没有任何清单时返回空`() = runTest {
        val dav = FakeDav()
        assertEquals(0, backend(dav).enumerateSlots().getOrThrow().size)
    }

    @Test
    fun `enumerateSlots 忽略坏掉的单台清单`() = runTest {
        val dav = FakeDav()
        val good = "device-aaaa-1111"
        val broken = "device-bbbb-2222"
        dav.putFile(
            DavProtocol.manifestUrl(good),
            DavManifest.encode(good, listOf(RemoteSlotRef("psp:A", "SAVEDATA/A", SlotKind.DIRECTORY))).encodeToByteArray(),
        )
        dav.putFile(DavProtocol.manifestUrl(broken), "<<<not a manifest>>>".encodeToByteArray())

        val refs = backend(dav).enumerateSlots().getOrThrow()

        assertEquals(1, refs.size, "坏清单只跳过它自己，不能拖垮整个枚举")
        assertEquals("psp:A", refs.single().gameId)
    }

    @Test
    fun `enumerateSlots 顺手记录设备目录名到设备名的映射`() = runTest {
        val dav = FakeDav()
        val a = "d11111111" // 短 ID（devices/ 目录名）就是名单里的 8 位
        val c = "d22222222"
        val shortA = DavProtocol.deviceShort(a)
        val shortC = DavProtocol.deviceShort(c)
        dav.putFile(
            DavProtocol.manifestUrl(a),
            DavManifest.encode(a, listOf(RemoteSlotRef("psp:A", "SAVEDATA/A", SlotKind.DIRECTORY)), "书桌主机").encodeToByteArray(),
        )
        dav.putFile(
            DavProtocol.manifestUrl(c),
            // 老客户端：没有 name 行
            DavManifest.encode(c, listOf(RemoteSlotRef("psp:C", "SAVEDATA/C", SlotKind.DIRECTORY))).encodeToByteArray(),
        )

        val b = backend(dav)
        b.enumerateSlots().getOrThrow()

        val names = b.deviceNames()
        assertEquals(mapOf(shortA to "书桌主机"), names, "键必须是 8 位短 ID；没写名字的设备不入表")
        assertFalse(shortC in names)
    }

    @Test
    fun `枚举读失败时设备名映射清空 不保留上一次的旧名字`() = runTest {
        val dav = FakeDav()
        val a = "d11111111"
        dav.putFile(
            DavProtocol.manifestUrl(a),
            DavManifest.encode(a, emptyList(), "书桌主机").encodeToByteArray(),
        )
        val b = backend(dav)
        b.enumerateSlots().getOrThrow()
        assertEquals(setOf(DavProtocol.deviceShort(a)), b.deviceNames().keys)

        // 下一次枚举在 PROPFIND 阶段失败：不能拿上一轮的名字继续用
        dav.unauthorized = true
        assertTrue(b.enumerateSlots().isFailure)
        assertTrue(b.deviceNames().isEmpty())
    }

    // ---------------------------------------------------------------- 服务端模拟

    /** 一个够用的 WebDAV 服务端：只实现被测代码会用到的那几个方法。 */
    private class FakeDav(val prefix: String = "D:") {
        val files = linkedMapOf<String, ByteArray>()
        val dirs = linkedSetOf<String>()
        val log = mutableListOf<String>()

        var allow = "OPTIONS, GET, PUT, PROPFIND, MKCOL, DELETE, MOVE"
        var unauthorized = false

        /** 模拟"上传被截断"：PUT 只存一半。 */
        var truncatePut = false

        /**
         * `getlastmodified` 的默认值（HTTP 日期）。测试时钟固定为 2026-12-11 14:40 UTC
         * （见 `nowMillis`），所以这个"2026-12-10 11:03"默认是**过期**的残骸。
         * 按路径单独覆盖用 [modifiedByPath]，设成 null 表示服务端不给这个属性。
         */
        var modified: String? = "Thu, 10 Dec 2026 11:03:01 GMT"
        /** 设了就固定回这个状态（模拟服务端拒绝 DELETE，如只读挂载点）。 */
        var deleteStatus: HttpStatusCode? = null


        fun putFile(rawPath: String, bytes: ByteArray) {
            val path = decode(rawPath)
            files[path] = bytes
            var cur = path.substringBeforeLast('/', "")
            while (cur.isNotEmpty() && dirs.add(cur)) cur = cur.substringBeforeLast('/', "")
        }

        /** 每次请求实际解析到的 host：钉住"站内路径必须补上基地址"（v1.53 踩过 localhost:80）。 */
        val hosts = mutableListOf<String>()

        fun engine() = MockEngine { req ->
            val rawPath = req.url.encodedPath
            val path = decode(rawPath)
            log += "${req.method.value} $path"
            hosts += req.url.host

            when {
                unauthorized -> respondError(HttpStatusCode.Unauthorized)
                req.method.value == "OPTIONS" -> respond(
                    ByteArray(0),
                    HttpStatusCode.OK,
                    headersOf("Allow" to listOf(allow), "DAV" to listOf("1, 2")),
                )

                req.method.value == "MKCOL" -> if (dirs.add(path)) respond("", HttpStatusCode.Created)
                else respond("exists", HttpStatusCode.MethodNotAllowed)

                req.method.value == "PUT" -> {
                    val body = req.body.toByteArray()
                    files[path] = if (truncatePut) body.copyOf(body.size / 2) else body
                    putFile(path, files[path]!!)
                    respond("", HttpStatusCode.Created)
                }

                req.method.value == "GET" -> files[path]?.let {
                    respond(ByteReadChannel(it), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/octet-stream"))
                } ?: respondError(HttpStatusCode.NotFound)

                req.method.value == "DELETE" -> when {
                    deleteStatus != null -> respond("", deleteStatus!!)
                    files.remove(path) != null -> respond("", HttpStatusCode.NoContent)
                    // 目录的 DELETE 按 RFC 4918 是递归的；这里照样递归，才能验"整目录残骸"被收掉
                    dirs.remove(path) -> {
                        files.keys.filter { it.startsWith("$path/") }.forEach { files.remove(it) }
                        dirs.filter { it.startsWith("$path/") }.toList().forEach { dirs.remove(it) }
                        respond("", HttpStatusCode.NoContent)
                    }
                    else -> respondError(HttpStatusCode.NotFound)
                }

                // MOVE 的 Destination 是绝对 URL；这里只取路径。刻意**不实现 Overwrite**，和 Alist 一样
                req.method.value == "MOVE" -> {
                    val dest = decode(DavXml.pathOf(req.headers["Destination"]!!))
                    val src = files[path]
                    if (src != null) {
                        files[dest] = src
                        files.remove(path)
                        respond("", HttpStatusCode.Created)
                    } else if (dirs.contains(path)) {
                        // 目录型版本的 MOVE：整棵子树一起改名（真实服务端就是这样）
                        val prefix = "$path/"
                        for (k in files.keys.filter { it.startsWith(prefix) }) {
                            files[dest + k.removePrefix(path)] = files.remove(k)!!
                        }
                        for (d in dirs.filter { it == path || it.startsWith(prefix) }.toList()) {
                            dirs.remove(d)
                            dirs += dest + d.removePrefix(path)
                        }
                        respond("", HttpStatusCode.Created)
                    } else {
                        respondError(HttpStatusCode.NotFound)
                    }
                }

                req.method.value == "PROPFIND" -> respond(
                    multistatus(path, req.headers["Depth"] ?: "1"),
                    HttpStatusCode.MultiStatus,
                    headersOf(HttpHeaders.ContentType, "application/xml; charset=utf-8"),
                )

                else -> respondError(HttpStatusCode.MethodNotAllowed)
            }
        }

        private fun multistatus(path: String, depth: String): String {
            if (!dirs.contains(path) && !files.containsKey(path)) return ""
            val sb = StringBuilder("""<?xml version="1.0" encoding="utf-8"?><$prefix""".trimEnd(':'))
                .append("multistatus xmlns:D=\"DAV:\">")
            fun entry(p: String, isDir: Boolean, size: Long) {
                sb.append("<$prefix").append("response><$prefix").append("href>").append(p).append("</$prefix")
                    .append("href><$prefix").append("propstat><$prefix").append("prop>")
                if (isDir) sb.append("<$prefix").append("resourcetype><$prefix").append("collection/></$prefix").append("resourcetype>")
                else sb.append("<$prefix").append("resourcetype/><$prefix").append("getcontentlength>")
                    .append(size).append("</$prefix").append("getcontentlength>")
                modified?.let {
                    sb.append("<$prefix").append("getlastmodified>").append(it).append("</$prefix")
                        .append("getlastmodified>")
                }
                sb.append("</$prefix").append("prop><$prefix").append("status>HTTP/1.1 200 OK</$prefix>")
                    .append("status></$prefix>").append("propstat></$prefix").append("response>")
            }
            entry(path, dirs.contains(path), files[path]?.size?.toLong() ?: 0L)
            if (depth != "0") {
                val prefixPath = if (path.endsWith("/")) path else "$path/"
                dirs.filter { it != path && it.startsWith(prefixPath) && !it.removePrefix(prefixPath).contains('/') }
                    .forEach { entry(it, true, 0) }
                files.filterKeys { it.startsWith(prefixPath) && !it.removePrefix(prefixPath).contains('/') }
                    .forEach { (p, b) -> entry(p, false, b.size.toLong()) }
            }
            sb.append("</$prefix").append("multistatus>")
            return sb.toString()
        }

        private fun decode(s: String): String = DavProtocol.percentDecode(s)
    }

    private class FakeFs : FileOps {
        val dirs = linkedSetOf<String>()
        val files = linkedMapOf<String, ByteArray>()

        override fun canonical(path: String) = path
        override fun kind(path: String) = when {
            files.containsKey(path) -> EntryKind.FILE
            dirs.contains(path) -> EntryKind.DIRECTORY
            else -> EntryKind.MISSING
        }

        override fun mkdirs(path: String): Boolean = dirs.add(path)
        override fun writeBytes(path: String, bytes: ByteArray): Boolean {
            files[path] = bytes
            return true
        }

        override fun readBytes(path: String): ByteArray? = files[path]
        override fun delete(path: String): Boolean = files.remove(path) != null
        override fun list(path: String): List<FsEntry>? = dirs.filter { it.startsWith("$path/") }.map {
            FsEntry(it, it.substringAfterLast('/'), true, 0, 0)
        }
    }
}
