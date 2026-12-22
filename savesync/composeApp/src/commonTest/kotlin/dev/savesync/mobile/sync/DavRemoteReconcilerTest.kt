package dev.savesync.mobile.sync

import dev.savesync.mobile.domain.RootCapability
import dev.savesync.mobile.domain.SlotKind
import dev.savesync.mobile.domain.VersionState
import dev.savesync.mobile.testing.FakeAdapter
import dev.savesync.mobile.testing.FakeClock
import dev.savesync.mobile.testing.FakeDavBackend
import dev.savesync.mobile.testing.FakeRegistry
import dev.savesync.mobile.testing.MemoryFs
import dev.savesync.mobile.testing.MemorySnapshotStore
import dev.savesync.mobile.testing.MemoryVersionStore
import dev.savesync.mobile.testing.binding
import dev.savesync.mobile.testing.fileSlot
import dev.savesync.mobile.fs.SlotHasher
import dev.savesync.mobile.testing.version
import dev.savesync.mobile.util.sha256Hex
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 云端对账真实现（§5.1.3 / §5.2 / §5.4）。
 *
 * 假后端模拟 WebDAV 的关键契约：`upload` **只返回 checksum 不返回 versionKey**。
 * 所以"上传后回查 versionKey 记 base"这条必须真的跑起来——否则真机上每轮都会重传，
 * 单测全绿而用户流量爆炸。
 */
class DavRemoteReconcilerTest {

    private val root = "/sdcard/Documents/PSP"
    private val temp = "/cache/dl"
    private val b = binding("ppsspp", path = root)
    private val clock = FakeClock(1_700_000_000_000L)

    private inner class F(content: String = "hello", mtime: Long = 1_699_999_990_000L) {
        val fs = MemoryFs().mkdir(root)
        val adapter: FakeAdapter
        val backend: FakeDavBackend
        val snapshots = MemorySnapshotStore()
        val versions = MemoryVersionStore()
        val abs = "$root/SAVEDATA/A/DATA.BIN"

        init {
            fs.write(abs, content.encodeToByteArray(), mtime)
            adapter = FakeAdapter(
                "ppsspp",
                slots = listOf(
                    fileSlot("ppsspp", "psp:A", "SAVEDATA/A/DATA.BIN", abs, content.encodeToByteArray().size.toLong(), mtime)
                ),
                fs = fs,
            )
            backend = FakeDavBackend(fs)
        }

        fun reconciler(cloudKeep: Int = VersionRetention.DEFAULT_KEEP) = DavRemoteReconciler(
            adapters = FakeRegistry(listOf(adapter)),
            backend = backend,
            fs = fs,
            snapshots = snapshots,
            versions = versions,
            clock = clock,
            deviceId = "dev1",
            tempDir = temp,
            cloudKeep = cloudKeep,
        )

        fun ck(s: String) = sha256Hex(s.encodeToByteArray())
    }

    @Test
    fun `上传后按保留数归档云端旧版本`() = runBlocking {
        val f = F("v1")
        f.reconciler(cloudKeep = 2).reconcile(b) // 第 1 版
        // 模拟以前几轮上传留下的老版本（都比这一版旧）
        for (i in 1..3) {
            f.backend.seed("psp:A", "SAVEDATA/A/DATA.BIN", "old$i".encodeToByteArray(), 1_699_000_000_000L + i)
        }
        f.fs.write(f.abs, "v2".encodeToByteArray(), 1_700_000_100_000L)

        val r = f.reconciler(cloudKeep = 2).reconcile(b)

        assertEquals(1, r.uploaded, "本地改过、远端还是 base → 上传")
        assertEquals(3, r.pruned, "1(旧) + 3(更旧) + 1(本次) = 5，留 2 归档 3")
        assertEquals(2, f.backend.remote.values.single().size, "云端真的只剩 2 个版本")
        assertEquals(
            listOf("v1", "v2"),
            f.backend.remote.values.single().sortedBy { it.uploadedAt }.map { it.bytes.decodeToString() },
            "留下的必须是最近两版；3 个种子里的最旧内容不能还占着位置",
        )
    }

    @Test
    fun `没有上传时不动云端版本`() = runBlocking {
        val f = F("hello")
        f.reconciler(cloudKeep = 1).reconcile(b)
        for (i in 1..3) {
            f.backend.seed("psp:A", "SAVEDATA/A/DATA.BIN", "old$i".encodeToByteArray(), 1_699_000_000_000L + i)
        }

        // 本地没变 → NOOP，不该顺手清理（清理只跟着"真的写了新版本"走）
        val r = f.reconciler(cloudKeep = 1).reconcile(b)

        assertEquals(0, r.uploaded)
        assertEquals(0, r.pruned)
        assertEquals(4, f.backend.remote.values.single().size)
    }

    @Test
    fun `冷启动本地有远端空 上传并记 base`() = runBlocking {
        val f = F("hello")
        val r = f.reconciler().reconcile(b)
        assertEquals(1, r.uploaded)
        assertEquals(1, f.backend.remote.values.sumOf { it.size }, "云端应多出一个版本")
        val base = f.versions.latest("psp:A", "SAVEDATA/A/DATA.BIN")
        assertNotNull(base, "上传后必须记 base，否则下一轮会重传")
        assertEquals(f.ck("hello").take(8), base.checksum.take(8))
        assertTrue(base.versionKey.isNotEmpty())
    }

    /**
     * v0.3.48：对账器在真正发起传输前上报事件（上传 → UPLOAD，下载 → DOWNLOAD），带槽位显示名。
     * 这是同步进度句「正在上传第 k 个：xxx」的唯一数据源。
     */
    @Test
    fun `上传与下载都上报传输事件`() = runBlocking {
        val f = F("hello")
        val uploadEvents = mutableListOf<TransferEvent>()
        f.reconciler().reconcile(b) { uploadEvents += it }
        assertEquals(listOf(TransferEvent(SyncPhase.UPLOAD, "psp:A")), uploadEvents)

        val g = F("local-old")
        g.versions.insert(version("v0", "psp:A", "SAVEDATA/A/DATA.BIN", g.ck("local-old"), 1_699_999_995_000L))
        g.backend.seed("psp:A", "SAVEDATA/A/DATA.BIN", "cloud-new".encodeToByteArray(), 1_700_000_100_000L)
        val downloadEvents = mutableListOf<TransferEvent>()
        g.reconciler().reconcile(b) { downloadEvents += it }
        assertEquals(listOf(TransferEvent(SyncPhase.DOWNLOAD, "psp:A")), downloadEvents)
    }

    /** v0.3.49：`runCatching` 必须把传输边界的取消异常重抛，绝不能记成 reconcile 失败。 */
    @Test
    fun `传输边界的取消异常不被当失败吞掉`() = runBlocking {
        val f = F("hello")
        assertFailsWith<SyncCancelledException> {
            f.reconciler().reconcile(b) { throw SyncCancelledException() }
        }
        assertEquals(0, f.versions.bySlot("psp:A", "SAVEDATA/A/DATA.BIN").size, "被拦下时这次上传还没发生")
    }

    @Test
    fun `上传后 base 前进 第二轮不重复上传`() = runBlocking {
        val f = F("hello")
        val rec = f.reconciler()
        rec.reconcile(b)
        val countAfterFirst = f.backend.remote.values.sumOf { it.size }
        val second = rec.reconcile(b)
        assertEquals(0, second.uploaded, "base 已前进 → 第二轮 NOOP，绝不重传")
        assertEquals(countAfterFirst, f.backend.remote.values.sumOf { it.size })
    }

    @Test
    fun `base 一致 云端较新 下载并写回本地`() = runBlocking {
        val f = F("local-old")
        // base = 本地当前（表示上次已同步），云端又来了更新的版本
        f.versions.insert(version("v0", "psp:A", "SAVEDATA/A/DATA.BIN", f.ck("local-old"), 1_699_999_995_000L))
        f.backend.seed("psp:A", "SAVEDATA/A/DATA.BIN", "cloud-new".encodeToByteArray(), 1_700_000_100_000L)

        val r = f.reconciler().reconcile(b)
        assertEquals(1, r.downloaded)
        assertEquals("cloud-new", f.fs.readBytes(f.abs)!!.decodeToString(), "本地应被云端版本替换")
        // 下载前应有 .bak 备份
        val bak = f.fs.files.keys.firstOrNull { it.contains(".bak-") }
        assertNotNull(bak, "写回前必须有 .bak 备份（§5.4）")
        assertTrue(
            bak.startsWith("$root/savesync-bak/"),
            "备份必须落在同步根之外，否则会被适配器当成新存档：$bak",
        )
        // base 更新为下载版本
        assertEquals(f.ck("cloud-new").take(8), f.versions.latest("psp:A", "SAVEDATA/A/DATA.BIN")!!.checksum.take(8))
        // v1.54：下载完的临时副本不能留在私有缓存里（用户看不见也删不掉）
        assertTrue(f.fs.list(temp).orEmpty().isEmpty(), "下载完的临时副本必须删掉")
    }

    @Test
    fun `目录槽位覆盖前备份放在根之外 不会被认成新游戏`() = runBlocking<Unit> {
        // PPSSPP 的 SAVEDATA/<id>/ 是目录槽位。旧实现备份成 SAVEDATA/<id>.bak-<ts>/，
        // 而 savedataSlots 只按"是不是目录"筛——下一轮就多出一个游戏 psp:<id>.bak-1700…
        val dirAbs = "$root/SAVEDATA/A"
        val fs = MemoryFs().mkdir(root).mkdir(dirAbs)
        fs.write("$dirAbs/DATA.BIN", "local-old".encodeToByteArray(), 1_699_999_990_000L)

        val slot = fileSlot(
            "ppsspp", "psp:A", "SAVEDATA/A", dirAbs, 9, 1_699_999_990_000L,
            kind = SlotKind.DIRECTORY,
        )
        val adapter = FakeAdapter("ppsspp", slots = listOf(slot), fs = fs)
        val backend = FakeDavBackend(fs)
        val versions = MemoryVersionStore()
        // base 必须是**目录聚合** checksum：单文件 sha256 会被判成"本地改过"，走 KEEP_BOTH
        versions.insert(
            version(
                "v0", "psp:A", "SAVEDATA/A",
                SlotHasher.checksumOf(fs, slot) ?: error("算不出目录 checksum"),
                1_699_999_995_000L,
            )
        )
        backend.seedDirectory("psp:A", "SAVEDATA/A", mapOf("DATA.BIN" to "cloud-new".encodeToByteArray()), 1_700_000_100_000L)

        val r = DavRemoteReconciler(
            adapters = FakeRegistry(listOf(adapter)),
            backend = backend,
            fs = fs,
            snapshots = MemorySnapshotStore(),
            versions = versions,
            clock = clock,
            deviceId = "dev1",
            tempDir = temp,
        ).reconcile(b)

        assertEquals(1, r.downloaded, "r=$r")
        val names = fs.list("$root/SAVEDATA")?.map { it.name }.orEmpty()
        assertTrue(names.none { it.contains(".bak-") }, "备份不能留在 SAVEDATA 下：$names")
        val bak = fs.files.keys.firstOrNull { it.contains("/savesync-bak/") }
        assertNotNull(bak, "备份应落在 <root>/savesync-bak/ 下，用户还找得回来")
    }

    @Test
    fun `两边都改 走 KEEP_BOTH 登记冲突组`() = runBlocking {
        val f = F("local-new")
        f.versions.insert(version("v0", "psp:A", "SAVEDATA/A/DATA.BIN", f.ck("base"), 1_699_999_995_000L))
        f.backend.seed("psp:A", "SAVEDATA/A/DATA.BIN", "cloud-new".encodeToByteArray(), 1_700_000_100_000L)

        val r = f.reconciler().reconcile(b)
        assertEquals(1, r.keptBoth)
        assertEquals(0, r.downloaded, "KEEP_BOTH 不能静默覆盖本地")
        // 云端应变成两个版本：原有的 cloud-new + 本地这次上传的 local-new
        assertEquals(2, f.backend.remote.values.sumOf { it.size }, "KEEP_BOTH 要把本地也传上去，两份都留")
        // base 应成为冲突组（两条同 conflictGroup 的版本）
        val rows = f.versions.bySlot("psp:A", "SAVEDATA/A/DATA.BIN")
        assertTrue(rows.any { it.conflictGroup != null }, "应登记 conflictGroup")
        assertEquals("local-new", f.fs.readBytes(f.abs)!!.decodeToString(), "本地文件不该被动")
    }

    @Test
    fun `本地删了云端没改 挂起等确认 不自动删云端`() = runBlocking {
        val f = F("hello")
        // 先同步一次建立 base
        f.reconciler().reconcile(b)
        // 再删掉本地文件、让适配器不再报这个槽位
        f.fs.delete(f.abs)
        f.adapter.slots = emptyList()
        // 快照里保留这条（模拟巡检记录的是"上次看到"）
        f.snapshots.upsert(
            LocalSnapshotRecord("psp:A", "SAVEDATA/A/DATA.BIN", f.ck("hello"), 5, 1_699_999_990_000L, SlotKind.FILE, root)
        )
        val r = f.reconciler().reconcile(b)
        assertEquals(1, r.pendingDelete, "本地删 + 云端未改 → 挂起确认（#13），绝不自动删云端")
        assertEquals(1, f.backend.remote.values.sumOf { it.size }, "云端版本必须还在")
    }

    @Test
    fun `非可写根 直接返回空`() = runBlocking {
        val f = F("hello")
        val r = f.reconciler().reconcile(b.copy(capability = RootCapability.READ_ONLY))
        assertEquals(0, r.uploaded)
        assertEquals(0, r.downloaded)
    }

    @Test
    fun `云端 list 失败 记 failed 不抛到崩溃`() = runBlocking {
        val f = F("hello")
        f.backend.listError = "500 server error"
        val r = f.reconciler().reconcile(b)
        assertEquals(1, r.failed)
        assertTrue(r.errorMessage!!.contains("500"))
    }

    @Test
    fun `即时存档 也上传 不再本地截留`() = runBlocking {
        // v1.45：以前这里断言"不上传"（跨设备/跨版本读不出）。判断没错，结论错了——
        // 读不出的存档仍然值得备份到云端（同机回滚就是它的主用途），正确做法是带上
        // 架构/系统/核心标签让恢复时能分辨，而不是干脆不传。
        val f = F("state")
        // 槽位必须真的存在于本地文件系统：读不到字节的槽位按"本轮不判"延后，
        // 那个分支与"上不上传"无关（这里要验的正是后者）
        f.fs.write("$root/PPSSPP_STATE/A.ppst", "state".encodeToByteArray(), 1_699_999_990_000L)
        f.adapter.slots = listOf(
            fileSlot(
                "ppsspp", "psp:A", "PPSSPP_STATE/A.ppst", "$root/PPSSPP_STATE/A.ppst", 5, 1_699_999_990_000L,
            ).copy(saveKind = dev.savesync.mobile.domain.SaveKind.STATE)
        )
        val r = f.reconciler().reconcile(b)
        assertEquals(1, r.uploaded)
        assertEquals(1, f.backend.remote.values.sumOf { it.size })
    }

    @Test
    fun `全新根一次上百个存档 暂停上传并说明原因`() = runBlocking {
        val f = F("hello")
        // 根选成存储根/公共目录的形态：适配器把一整片存储认成 101 个"存档"
        f.adapter.slots = (0 until 101).map { i ->
            fileSlot(
                "ppsspp", "psp:G$i", "SAVEDATA/G$i/DATA.BIN",
                "$root/SAVEDATA/G$i/DATA.BIN", 5, 1_699_999_990_000L,
            )
        }

        val r = f.reconciler().reconcile(b)

        assertEquals(101, r.blocked, "全新根 + 上百个槽位 = 先停")
        assertNotNull(r.blockedReason)
        assertTrue(r.blockedReason!!.contains("存档"), "原因要说清是存档目录可能选错：${r.blockedReason}")
        assertEquals(0, r.uploaded)
        assertEquals(0, r.failed, "保护性中止不是失败")
        assertEquals(0, f.backend.remote.values.sumOf { it.size }, "一个文件都不许传")
    }

    @Test
    fun `批量消失 不逐个挂起 直接记待办数`() = runBlocking {
        val f = F("hello")
        // 20 条快照，全部本地消失
        repeat(20) { i ->
            f.snapshots.upsert(
                LocalSnapshotRecord("psp:G$i", "SAVEDATA/G$i/DATA.BIN", "x", 1, 1, SlotKind.FILE, root)
            )
        }
        f.adapter.slots = emptyList()
        val r = f.reconciler().reconcile(b)
        assertEquals(20, r.pendingDelete, "批量消失只记待办，不逐个处理（§5.2.1 熔断 2）")
        assertEquals(0, f.backend.remote.values.sumOf { it.size })
    }

    // ── 坏版本隔离（v1.50）──────────────────────────────────────────────────────

    @Test
    fun `云端最新版本坏了 隔离后按上一版判 本轮不算失败`() = runBlocking {
        val f = F("hello")
        f.reconciler().reconcile(b) // 上传 base=hello
        // 另一台设备传了一版，但那一版在云端是坏的
        // 时间必须比刚才那次上传**更新**，否则它根本不是"最新版本"，三向合并不会判 DOWNLOAD
        f.backend.seed("psp:A", "SAVEDATA/A/DATA.BIN", "another".encodeToByteArray(), 1_700_000_600_000L)
        f.backend.remote.values.single().maxByOrNull { it.uploadedAt }!!.let { f.backend.corrupt += it.versionKey }

        val r = f.reconciler().reconcile(b)

        assertEquals(1, r.quarantined, "坏版本必须被隔离")
        assertEquals(0, r.failed, "隔离后再判一次成功，就不能报失败——否则用户以为档没了")
        assertEquals(0, r.downloaded, "隔离后远端退回 base，本地没变就不用下载")
        assertEquals(
            listOf("hello"),
            f.backend.remote.values.single().map { it.bytes.decodeToString() },
            "坏版本应已离开正式目录（进 _trash），正式目录只剩好的那版",
        )
        assertEquals("hello", f.fs.readBytes(f.abs)!!.decodeToString(), "本地存档一个字节都不许动")
    }

    @Test
    fun `只剩坏版本时 隔离后重新上传本地`() = runBlocking {
        val f = F("hello")
        f.reconciler().reconcile(b) // base=hello，云端一版
        // 把云端那版换成"坏的一版"：内容变了、名字也变了（下载必然校验失败）
        f.backend.remote.values.single().clear()
        f.backend.seed("psp:A", "SAVEDATA/A/DATA.BIN", "broken".encodeToByteArray(), 1_700_000_500_000L)
        f.backend.corrupt += f.backend.remote.values.single().single().versionKey

        val r = f.reconciler().reconcile(b)

        assertEquals(1, r.quarantined)
        assertEquals(0, r.failed)
        // 隔离后云端空 → base 有、本地在、远端没了 → 保守重传（§5.2 #2 的邻居分支）
        assertEquals(1, r.uploaded, "云端被清空后要把本地重新传上去，否则这台机器永远没备份")
        assertEquals("hello", f.backend.remote.values.single().single().bytes.decodeToString())
    }

    @Test
    fun `坏版本归档失败时如实报失败 不假装处理过`() = runBlocking {        val f = F("hello")
        f.reconciler().reconcile(b)
        f.backend.seed("psp:A", "SAVEDATA/A/DATA.BIN", "another".encodeToByteArray(), 1_700_000_600_000L)
        f.backend.corrupt += f.backend.remote.values.single().maxByOrNull { it.uploadedAt }!!.versionKey
        f.backend.archiveError = "MOVE 403"

        val r = f.reconciler().reconcile(b)

        assertEquals(1, r.failed, "归档没成功，这一版还在远端，下一轮还会撞上——必须报出来")
        assertEquals(0, r.quarantined, "没进回收站就不能说隔离了")
        assertTrue(r.errorMessage!!.contains("校验失败"), "原因要指向校验失败：${r.errorMessage}")
    }

    @Test
    fun `坏版本超过上限 停下来报原因 不再无限清理`() = runBlocking {
        val f = F("hello")
        f.reconciler().reconcile(b)
        repeat(4) { i ->
            f.backend.seed("psp:A", "SAVEDATA/A/DATA.BIN", "bad$i".encodeToByteArray(), 1_700_000_600_000L + i)
        }
        f.backend.corrupt += f.backend.remote.values.single()
            .filter { it.bytes.decodeToString().startsWith("bad") }
            .map { it.versionKey }

        val r = f.reconciler().reconcile(b)

        assertEquals(3, r.quarantined, "一轮最多隔离 3 个（MAX_QUARANTINE_PER_SLOT）")
        assertEquals(1, r.failed, "还剩一版坏的没处理，本轮不算成功")
        assertEquals(2, f.backend.remote.values.single().size, "云端留下：好的那版 + 没来得及处理的那版坏")
    }

    @Test
    fun `目录型版本下载上来聚合对不上 也按坏版本处理`() = runBlocking {
        val fs = MemoryFs().mkdir(root)
        fs.write("$root/SAVEDATA/A/DATA.BIN", "hello".encodeToByteArray(), 1_699_999_990_000L)
        val slot = fileSlot(
            "ppsspp", "psp:A", "SAVEDATA/A", "$root/SAVEDATA/A",
            5, 1_699_999_990_000L, kind = SlotKind.DIRECTORY,
        )
        val adapter = FakeAdapter("ppsspp", slots = listOf(slot), fs = fs)
        val backend = FakeDavBackend(fs)
        val snapshots = MemorySnapshotStore()
        val versions = MemoryVersionStore()
        // base = 本地这一版，否则冷启动会走 KEEP_BOTH（不上不下，永远碰不到下载）
        val localAgg = SlotHasher.directory(fs, "$root/SAVEDATA/A")!!
        versions.insert(version("v-base", "psp:A", "SAVEDATA/A", localAgg, 1_699_999_995_000L, slotKind = SlotKind.DIRECTORY))
        // 云端那一版的内容是 "old"，但文件名里写的是另一个 checksum：
        // `downloadTree` 照样搬得下来，只有聚合复核能发现"这版不是它说的那一版"
        backend.seedDirectory("psp:A", "SAVEDATA/A", mapOf("DATA.BIN" to "old".encodeToByteArray()), 1_700_000_000_000L)
        val stored = backend.remote.values.single().single()
        backend.remote.values.single()[0] = stored.copy(checksumFull = "0".repeat(64))

        val reconciler = DavRemoteReconciler(
            adapters = FakeRegistry(listOf(adapter)),
            backend = backend,
            fs = fs,
            snapshots = snapshots,
            versions = versions,
            clock = clock,
            deviceId = "dev1",
            tempDir = temp,
        )
        val r = reconciler.reconcile(binding("ppsspp", path = root))

        assertEquals(1, r.quarantined, "下载后聚合值不符，必须当成坏版本隔离，不能写回本地")
        assertEquals(0, r.failed)
        assertEquals("hello", fs.readBytes("$root/SAVEDATA/A/DATA.BIN")!!.decodeToString(), "本地没被坏版本覆盖")
    }

    // ──────────────────────────────────────────────── 墓碑收敛（v1.77）

    /**
     * 模拟"这一版被删了"：走 `list()` 拿到真实的 [dev.savesync.mobile.domain.RemoteSlot]
     * 再归档——和恢复页 `deleteVersion` 的路径一致（先 list 再 archive），
     * 假后端也因此会把 checksum 记进回收站。
     */
    private suspend fun FakeDavBackend.archiveOnly(gameId: String, slotPath: String): String {
        val remote = list(gameId, slotPath).getOrThrow().single()
        archive(remote).getOrThrow()
        return remote.versionKey
    }

    @Test
    fun `云端那版被别的设备删了 本机没改过 就不再传回去`() = runBlocking {
        val f = F("hello")
        f.reconciler().reconcile(b) // 上传：建立 base 与本地快照
        // 另一台设备把这一版删了：MOVE 进 _trash（归档名里就是这一版的 checksum）
        f.backend.archiveOnly("psp:A", "SAVEDATA/A/DATA.BIN")

        val r = f.reconciler().reconcile(b)

        assertEquals(1, r.converged, "回收站里躺着的就是本机这一份，删除要跟随，不能撤销")
        assertEquals(0, r.uploaded, "一个字节都不该再传上去")
        assertTrue(f.backend.remote.values.single().isEmpty(), "云端必须仍然空着")
        assertEquals("hello", f.fs.readBytes(f.abs)!!.decodeToString(), "本地文件不动")
    }

    @Test
    fun `在恢复页删掉自己传的那版 同步也不会把它又传上去`() = runBlocking {
        val f = F("hello")
        f.reconciler().reconcile(b)
        val key = f.backend.archiveOnly("psp:A", "SAVEDATA/A/DATA.BIN")
        // deleteVersion 的做法：只删这一条 base，不碰本机文件——base 因此变成 None
        f.versions.deleteByKey(key)

        val r = f.reconciler().reconcile(b)

        assertEquals(1, r.converged, "快照还在 → 这仍是'删掉的那一版'，不是新槽位")
        assertEquals(0, r.uploaded)
        assertEquals(1, f.reconciler().reconcile(b).converged, "幂等：下一轮还是收敛，不是每轮换一种说法")
    }

    @Test
    fun `本机改过之后 回收站里那版就不再算数`() = runBlocking {
        val f = F("hello")
        f.reconciler().reconcile(b)
        f.backend.archiveOnly("psp:A", "SAVEDATA/A/DATA.BIN")
        f.fs.write(f.abs, "hello2".encodeToByteArray(), 1_700_000_200_000L)

        val r = f.reconciler().reconcile(b)

        assertEquals(1, r.uploaded, "内容变了就是另一份存档，必须传（文案给的出路就是这条）")
        assertEquals(0, r.converged)
    }

    @Test
    fun `回收站读不到时 宁可多传一次`() = runBlocking {
        val f = F("hello")
        f.reconciler().reconcile(b)
        f.backend.archiveOnly("psp:A", "SAVEDATA/A/DATA.BIN")
        f.backend.archiveListError = "PROPFIND 500"

        val r = f.reconciler().reconcile(b)

        assertEquals(1, r.uploaded, "读不到墓碑就当没有墓碑——不能拿回收站抽风当'档被删了'的证据")
        assertEquals(0, r.converged)
        assertEquals(0, r.failed, "家务失败不许把同步标成失败")
    }

    @Test
    fun `回收站里没有同内容时 新槽位照常上传`() = runBlocking {
        val f = F("hello")
        // 回收站里有别的槽位留下的、内容不同的归档：不能拿它当"这版被删了"的证据
        f.backend.seedArchive("psp:A", "SAVEDATA/A/DATA.BIN", "whatever".encodeToByteArray(), 1_690_000_000_000L)

        val r = f.reconciler().reconcile(b)

        assertEquals(1, r.uploaded, "checksum 对不上就是另一份内容，必须传")
        assertEquals(0, r.converged)
        assertEquals(1, f.backend.archiveQueries, "每轮最多为这类槽位多发这一次 PROPFIND，不循环问")
    }
}
