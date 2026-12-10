package dev.savesync.mobile.sync

import dev.savesync.mobile.domain.BindingState
import dev.savesync.mobile.domain.ResourceRef
import dev.savesync.mobile.domain.RootBinding
import dev.savesync.mobile.domain.RootCapability
import dev.savesync.mobile.domain.RootSource
import dev.savesync.mobile.domain.SaveSlot
import dev.savesync.mobile.domain.SlotKind
import dev.savesync.mobile.fs.PathPolicy
import dev.savesync.mobile.fs.PeerVerdict
import dev.savesync.mobile.fs.PersistenceVerdict
import dev.savesync.mobile.spi.EmulatorAdapter
import dev.savesync.mobile.spi.EmulatorInstance
import dev.savesync.mobile.testing.FakeAdapter
import dev.savesync.mobile.testing.FakeClock
import dev.savesync.mobile.testing.FakeRegistry
import dev.savesync.mobile.testing.MemoryBindingStore
import dev.savesync.mobile.testing.MemoryFs
import dev.savesync.mobile.testing.binding
import dev.savesync.mobile.testing.fileSlot
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 扫描与确认：咬住"探针在前、identify 在后"和"默认不替用户做决定"两条。
 *
 * 这两条写反都不会崩——只会让界面显示"0 个存档"而一切看起来正常，
 * 用户以为存档丢了（§4.6 的原话）。
 */
class ScanServiceTest {

    private val root = "/storage/emulated/0/Documents/PSP"
    private val rootB = "/storage/emulated/0/Download/PSP"

    private fun slot(path: String, gameId: String, size: Long = 8, mtime: Long = 1_000) =
        fileSlot("ppsspp", gameId, "SAVEDATA/$gameId", path, size, mtime, kind = SlotKind.DIRECTORY)

    private fun fsWith(vararg dirs: String): MemoryFs {
        val fs = MemoryFs()
        dirs.forEach { fs.mkdir(it) }
        return fs
    }

    private fun service(
        fs: MemoryFs,
        adapter: EmulatorAdapter,
        policy: PathPolicy = FakePolicy(),
        store: MemoryBindingStore = MemoryBindingStore(),
    ): Triple<ScanService, MemoryBindingStore, FakeClock> {
        val clock = FakeClock()
        val svc = ScanService(
            adapters = FakeRegistry(listOf(adapter)),
            validator = RootValidator(fs, policy),
            store = store,
            writer = store,
            fs = fs,
            clock = clock,
        )
        return Triple(svc, store, clock)
    }

    @Test
    fun `可写根产出候选与证据`() = runBlocking<Unit> {
        val fs = fsWith("$root/SAVEDATA/ULJM05440", "$root/PPSSPP_STATE")
        val adapter = FakeScanAdapter(
            id = "ppsspp",
            roots = listOf(binding("ppsspp", path = root, capability = RootCapability.UNKNOWN)),
            slots = listOf(slot("$root/SAVEDATA/ULJM05440", "psp:ULJM05440", mtime = 5_000)),
        )
        val (svc, _, _) = service(fs, adapter)

        val report = svc.scan()
        assertEquals(1, report.emulators.size)
        val c = report.emulators.single().roots.single()
        assertTrue(c.usable, "探针通过后 capability 必须是 READ_WRITE")
        assertEquals(1, c.evidence.saveCount)
        assertEquals(5_000L, c.evidence.latestModifiedAt)
        assertFalse(c.alreadyActive)
        assertNotNull(c.binding.validatedAt, "可写根必须记录校验时间")
    }

    @Test
    fun `探针失败时不去 identify 且带原因`() = runBlocking<Unit> {
        val fs = fsWith("$root/SAVEDATA/ULJM05440")
        val adapter = FakeScanAdapter(
            id = "ppsspp",
            roots = listOf(binding("ppsspp", path = root, capability = RootCapability.UNKNOWN)),
            slots = listOf(slot("$root/SAVEDATA/ULJM05440", "psp:ULJM05440")),
        )
        val (svc, _, _) = service(fs, adapter, policy = FakePolicy(peer = PeerVerdict.DENIED))

        val c = svc.scan().emulators.single().roots.single()
        assertFalse(c.usable)
        assertEquals(RootCapability.READ_ONLY, c.binding.capability)
        assertEquals(0, c.evidence.saveCount, "不可写根不该再跑 identify（结果只会是 0 且误导）")
        assertTrue(c.validationMessage?.isNotBlank() == true)
    }

    @Test
    fun `不持久目录直接拒绝且不写探针`() = runBlocking<Unit> {
        val fs = fsWith("$root/SAVEDATA")
        val adapter = FakeScanAdapter(
            id = "ppsspp",
            roots = listOf(binding("ppsspp", path = root, capability = RootCapability.UNKNOWN)),
        )
        val (svc, _, _) = service(
            fs, adapter,
            policy = FakePolicy(persistence = PersistenceVerdict.no("清数据就没了")),
        )
        val c = svc.scan().emulators.single().roots.single()
        assertFalse(c.usable)
        assertEquals(RootCapability.INVALID, c.binding.capability)
        assertEquals("清数据就没了", c.validationMessage)
        assertTrue(fs.files.keys.none { it.contains(".savesync-probe-") }, "持久性不过关就不该写探针")
    }

    @Test
    fun `单模拟器单根有存档才自动确认`() = runBlocking<Unit> {
        val fs = fsWith("$root/SAVEDATA/ULJM05440")
        val withSave = FakeScanAdapter(
            id = "ppsspp",
            roots = listOf(binding("ppsspp", path = root, capability = RootCapability.UNKNOWN)),
            slots = listOf(slot("$root/SAVEDATA/ULJM05440", "psp:ULJM05440")),
        )
        val (svc, _, _) = service(fs, withSave)
        assertNotNull(svc.scan().autoConfirm)

        // 同一个根但一个存档都没有 → 不许自动确认（空目录可能是探错了）
        val empty = FakeScanAdapter(
            id = "ppsspp",
            roots = listOf(binding("ppsspp", path = root, capability = RootCapability.UNKNOWN)),
        )
        val (svc2, _, _) = service(fs, empty)
        assertNull(svc2.scan().autoConfirm, "空目录必须让用户看过")
    }

    @Test
    fun `一级条目过多的目录给警告且不自动确认`() = runBlocking<Unit> {
        // 根选成存储根/公共目录的形态：探针全过，但一级条目是真实存档根的两个数量级
        val fs = MemoryFs()
        fs.mkdir(root)
        repeat(BROAD_ENTRY_LIMIT + 1) { fs.mkdir("$root/junk-$it") }

        // 即使来源是 DETECTED（本来最可信、会直接自动确认），也必须拦住
        val adapter = FakeScanAdapter(
            id = "ppsspp",
            roots = listOf(
                binding("ppsspp", path = root, capability = RootCapability.UNKNOWN)
                    .copy(source = RootSource.DETECTED)
            ),
            slots = listOf(slot("$root/SAVEDATA/A", "psp:A")),
        )
        val (svc, _, _) = service(fs, adapter)
        val report = svc.scan()
        val c = report.emulators.single().roots.single()

        assertTrue(c.broad, "条目数异常要被标出来")
        assertNotNull(c.warning, "必须给用户看得见的警告")
        assertNull(report.autoConfirm, "目录宽得不像存档目录时，一律要用户自己确认")
    }

    @Test
    fun `配置里读到的路径即使空也可自动确认`() = runBlocking<Unit> {
        val fs = fsWith(root)
        val adapter = FakeScanAdapter(
            id = "ppsspp",
            roots = listOf(
                binding("ppsspp", path = root, capability = RootCapability.UNKNOWN)
                    .copy(source = RootSource.DETECTED)
            ),
        )
        val (svc, _, _) = service(fs, adapter)
        assertNotNull(svc.scan().autoConfirm, "DETECTED 是最可信来源，不该被当成启发式猜测")
    }

    @Test
    fun `多命中一律不自动确认`() = runBlocking<Unit> {
        val fs = fsWith("$root/SAVEDATA/A", rootB)
        val adapter = FakeScanAdapter(
            id = "ppsspp",
            roots = listOf(
                binding("ppsspp", path = root, capability = RootCapability.UNKNOWN),
                binding("ppsspp", path = rootB, capability = RootCapability.UNKNOWN),
            ),
            slots = listOf(slot("$root/SAVEDATA/A", "psp:A")),
        )
        val (svc, _, _) = service(fs, adapter)
        assertNull(svc.scan().autoConfirm)
    }

    @Test
    fun `确认只写可写根并把旧绑定降级`() = runBlocking<Unit> {
        val fs = fsWith("$root/SAVEDATA/A")
        // 旧绑定指向一个"路径其实是个文件"的地方：探针必须判它不可用，
        // 确认时不能把它一起写进去（否则以后每轮同步都在这里失败）
        fs.write(rootB, ByteArray(1))
        val old = binding("ppsspp", path = rootB).copy(capability = RootCapability.READ_WRITE)
        val store = MemoryBindingStore().apply { activate(old) }
        val adapter = FakeScanAdapter(
            id = "ppsspp",
            roots = listOf(
                binding("ppsspp", path = root, capability = RootCapability.UNKNOWN),
                binding("ppsspp", path = rootB, capability = RootCapability.UNKNOWN),
            ),
            slots = listOf(slot("$root/SAVEDATA/A", "psp:A")),
        )
        val (svc, _, _) = service(fs, adapter, store = store)
        val report = svc.scan()

        val usable = report.emulators.single().usableRoots
        assertEquals(1, usable.size)
        val written = svc.confirm(usable.map { it.binding })
        assertEquals(1, written)
        assertEquals(listOf(root), store.activeAll().map { it.path })
        assertTrue(store.activeAll().single().capability == RootCapability.READ_WRITE)
        assertEquals(BindingState.SUPERSEDED, store.stateOf(rootB))
    }

    @Test
    fun `重新扫描能识别已启用`() = runBlocking<Unit> {
        val fs = fsWith("$root/SAVEDATA/A")
        val store = MemoryBindingStore().apply {
            activate(binding("ppsspp", path = root).copy(capability = RootCapability.READ_WRITE))
        }
        val adapter = FakeScanAdapter(
            id = "ppsspp",
            roots = listOf(binding("ppsspp", path = root, capability = RootCapability.UNKNOWN)),
            slots = listOf(slot("$root/SAVEDATA/A", "psp:A")),
        )
        val (svc, _, _) = service(fs, adapter, store = store)
        assertTrue(svc.scan().emulators.single().roots.single().alreadyActive)
        assertNull(svc.scan().autoConfirm, "已启用就不需要再自动确认一次")
    }

    @Test
    fun `discover 抛异常不炸整轮扫描`() = runBlocking<Unit> {
        val fs = fsWith(root)
        val broken = object : EmulatorAdapter {
            override val id = "broken"
            override val packageNames = listOf("broken.pkg")
            override suspend fun discover(): List<EmulatorInstance> = throw IllegalStateException("包管理器不可用")
            override suspend fun locate(instance: EmulatorInstance) = emptyList<RootBinding>()
            override suspend fun identify(binding: RootBinding) = emptyList<SaveSlot>()
            override suspend fun writeBack(slot: SaveSlot, source: ResourceRef) = Result.success(Unit)
        }
        val ok = FakeScanAdapter(
            id = "ppsspp",
            roots = listOf(binding("ppsspp", path = root, capability = RootCapability.UNKNOWN)),
        )
        val clock = FakeClock()
        val svc = ScanService(
            adapters = FakeRegistry(listOf(broken, ok)),
            validator = RootValidator(fs, FakePolicy()),
            store = MemoryBindingStore(),
            writer = MemoryBindingStore(),
            fs = fs,
            clock = clock,
        )
        val report = svc.scan()
        assertEquals(2, report.emulators.size)
        assertEquals("包管理器不可用", report.emulators.first { it.adapterId == "broken" }.error)
        assertTrue(report.hasAnyUsable, "一个适配器坏掉不该让另一个的扫描结果消失")
    }

    // ── v1.21：已确认的绑定也要重验 ──────────────────────────────────────────

    @Test
    fun `重验不通过时把降级写回事实表 行仍是 ACTIVE`() = runBlocking<Unit> {
        // 把根做成**文件**：第 1 步可达性直接判 INVALID，不必依赖权限
        val fs = fsWith("/storage/emulated/0/Documents")
        val bad = "/storage/emulated/0/Documents/PSP"
        fs.writeBytes(bad, byteArrayOf(1, 2))
        val store = MemoryBindingStore()
        store.activate(binding("ppsspp", path = bad, capability = RootCapability.READ_WRITE))
        val (svc, s, _) = service(fs, FakeScanAdapter("ppsspp", emptyList()), store = store)

        val after = svc.revalidate(s.activeAll().single())

        assertEquals(RootCapability.INVALID, after.capability)
        val row = s.activeAll().single()
        // 这条是本次修复的核心：不写回的话，库里仍是 READ_WRITE，下次同步照旧去扫这个坏路径
        assertEquals(RootCapability.INVALID, row.capability, "不可用的结论必须落库")
        assertEquals(BindingState.ACTIVE, row.state, "降级不删行——用户要能看到它坏了")
        assertNotNull(row.note, "必须留下原因，否则界面只能说'出错了'")
    }

    @Test
    fun `启动重验只报坏掉的根 好根不受影响`() = runBlocking<Unit> {
        val good = "/storage/emulated/0/Documents/PSP"
        val bad = "/storage/emulated/0/Download/RetroArch/saves"
        val fs = fsWith(good, "/storage/emulated/0/Download/RetroArch")
        fs.writeBytes(bad, byteArrayOf(3))
        val store = MemoryBindingStore()
        store.activate(binding("ppsspp", path = good))
        store.activate(binding("retroarch", rootKey = "saves", path = bad))
        val (svc, _, _) = service(fs, FakeScanAdapter("ppsspp", emptyList()), store = store)

        val report = svc.revalidateAll()

        assertEquals(2, report.checked)
        assertEquals(1, report.degraded.size, "只有坏掉的那条该被报出来")
        assertEquals(bad, report.degraded.single().path)
        assertTrue(report.degraded.single().reason.isNotBlank())
        assertFalse(report.allGood)
        assertEquals(
            RootCapability.READ_WRITE,
            store.activeAll().first { it.emulatorId == "ppsspp" }.capability,
            "好根不能被顺手降级",
        )
    }
}

// ── 夹具 ──────────────────────────────────────────────────────────────────────

private class FakePolicy(
    var peer: PeerVerdict = PeerVerdict.ALLOWED,
    var persistence: PersistenceVerdict = PersistenceVerdict.OK,
) : PathPolicy {
    override fun peerCanWrite(path: String, emulatorId: String) = peer
    override fun persistenceOf(path: String) = persistence
}

/** 可配置 discover/locate/identify 的适配器（M2Fixtures 的 FakeAdapter 只吐 slots，没有根）。 */
private class FakeScanAdapter(
    override val id: String,
    private val roots: List<RootBinding>,
    private val slots: List<SaveSlot> = emptyList(),
) : EmulatorAdapter {

    override val packageNames = listOf("fake.$id")

    override suspend fun discover(): List<EmulatorInstance> = listOf(
        EmulatorInstance(adapterId = id, packageName = packageNames.first(), displayName = id.uppercase(), roots = roots)
    )

    override suspend fun locate(instance: EmulatorInstance): List<RootBinding> = roots

    override suspend fun identify(binding: RootBinding): List<SaveSlot> =
        if (binding.capability != RootCapability.READ_WRITE) emptyList() else slots

    override suspend fun writeBack(slot: SaveSlot, source: ResourceRef) = Result.success(Unit)
}
