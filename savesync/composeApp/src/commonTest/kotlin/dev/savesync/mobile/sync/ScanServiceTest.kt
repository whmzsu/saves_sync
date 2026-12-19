package dev.savesync.mobile.sync

import dev.savesync.mobile.domain.BindingState
import dev.savesync.mobile.domain.ResourceRef
import dev.savesync.mobile.domain.RootBinding
import dev.savesync.mobile.domain.RootCapability
import dev.savesync.mobile.domain.RootSource
import dev.savesync.mobile.domain.SaveSlot
import dev.savesync.mobile.domain.SlotKind
import dev.savesync.mobile.emulator.MelonDsAdapter
import dev.savesync.mobile.emulator.WholeDirAdapter
import dev.savesync.mobile.fs.EntryKind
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
        customTypes: List<CustomRootType> = emptyList(),
    ): Triple<ScanService, MemoryBindingStore, FakeClock> {
        val clock = FakeClock()
        val svc = ScanService(
            adapters = FakeRegistry(listOf(adapter), customTypes),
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
    fun `一个根都没找到时带出找过的位置`() = runBlocking<Unit> {
        // 换机用户第一次进扫描页就是这个状态：模拟器装了，但一次都没存过档
        val fs = fsWith()
        val adapter = FakeScanAdapter(id = "ppsspp", roots = emptyList(), hints = listOf(root, rootB))
        val (svc, _, _) = service(fs, adapter)

        val e = svc.scan().emulators.single()

        assertTrue(e.roots.isEmpty())
        assertEquals(listOf(root, rootB), e.candidatePaths, "界面靠它说清'我找过哪儿'")
        assertTrue(fs.files.keys.none { it.startsWith(root) }, "只报位置，绝不顺手把目录建出来")
    }

    @Test
    fun `一个根都没找到时带出适配器自己的目录说明`() = runBlocking<Unit> {
        // v1.89：melonDS 的目录是用户在设置里自己挑的，通用那句"启动玩一下、目录由它自己建"对它是假话
        val fs = fsWith()
        val adapter = FakeScanAdapter(
            id = "melonds",
            roots = emptyList(),
            noRootsHintText = "melonDS 的目录由你在设置里挑",
        )
        val (svc, _, _) = service(fs, adapter)

        assertEquals("melonDS 的目录由你在设置里挑", svc.scan().emulators.single().noRootsHint)
    }

    @Test
    fun `已经找到根就不列找过的位置`() = runBlocking<Unit> {
        // 探到根时界面逐条展示路径与证据，再补一串"我也找过这些"只是噪音
        val fs = fsWith("$root/SAVEDATA/ULJM05440")
        val adapter = FakeScanAdapter(
            id = "ppsspp",
            roots = listOf(binding("ppsspp", path = root, capability = RootCapability.UNKNOWN)),
            slots = listOf(slot("$root/SAVEDATA/ULJM05440", "psp:ULJM05440")),
            hints = listOf(root, rootB),
        )
        val (svc, _, _) = service(fs, adapter)

        val e = svc.scan().emulators.single()

        assertEquals(1, e.roots.size)
        assertTrue(e.candidatePaths.isEmpty())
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
        assertEquals(1, written.saved, "被拒的只有不可用那条：${written.refused.map { it.reason }}")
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

    // ── v1.23：巡检顺带修目录健康 ────────────────────────────────────────────────

    @Test
    fun `markUnreachable 就地降级 不改 state`() = runBlocking<Unit> {
        val fs = fsWith(root)
        val store = MemoryBindingStore()
        store.activate(binding("ppsspp", path = root))
        val (svc, _, _) = service(fs, FakeScanAdapter("ppsspp", emptyList()), store = store)
        val before = store.activeAll().single()

        svc.markUnreachable(before, "目录不存在或无法访问")

        val after = store.activeAll().single()
        assertEquals(RootCapability.INVALID, after.capability, "降级后引擎才会跳过它")
        assertEquals("目录不存在或无法访问", after.note, "原因要原样留着给主页显示")
        assertNull(after.validatedAt, "不可用就不该再有'上次验证通过'的时间")
        assertEquals(BindingState.ACTIVE, after.state, "降级不删行——用户要能看到它坏了")
    }

    @Test
    fun `markUnreachable 对已降级的行不重复写`() = runBlocking<Unit> {
        val fs = fsWith(root)
        val store = MemoryBindingStore()
        store.activate(binding("ppsspp", path = root, capability = RootCapability.INVALID))
        val (svc, _, clock) = service(fs, FakeScanAdapter("ppsspp", emptyList()), store = store)
        val before = store.activeAll().single()

        svc.markUnreachable(before, "又调了一次")

        // 早退是按 capability 判的：行早就不是 READ_WRITE，这次调用什么都不该做
        assertEquals(before, store.activeAll().single(), "已降级的行不该被重写一遍")
    }

    @Test
    fun `目录不存在时恢复探针不创建目录`() = runBlocking<Unit> {
        // RootValidator 第 1 步对"父目录在、自己没有"会 mkdirs——恢复探针绝不能顺手造出来
        val fs = fsWith("/storage/emulated/0/Documents") // 父在、目标不在
        val store = MemoryBindingStore()
        val gone = binding("ppsspp", path = root, capability = RootCapability.INVALID)
        store.activate(gone)
        val (svc, _, _) = service(fs, FakeScanAdapter("ppsspp", emptyList()), store = store)

        val r = svc.tryRecover(store.activeAll().single())

        assertNull(r, "目录不在就没什么可恢复的")
        assertEquals(
            dev.savesync.mobile.fs.EntryKind.MISSING,
            fs.kind(root),
            "绝不能替用户把删掉的目录建回来——空目录下一轮会被当成'存档全没了'",
        )
        assertEquals(RootCapability.INVALID, store.activeAll().single().capability, "探针没跑，状态不变")
    }

    @Test
    fun `目录回来了恢复探针把它升回可写`() = runBlocking<Unit> {
        val fs = fsWith(root)
        val store = MemoryBindingStore()
        store.activate(binding("ppsspp", path = root, capability = RootCapability.INVALID))
        val (svc, _, _) = service(fs, FakeScanAdapter("ppsspp", emptyList()), store = store)

        val r = svc.tryRecover(store.activeAll().single())

        assertNotNull(r, "探针通过就该返回恢复后的绑定")
        assertEquals(RootCapability.READ_WRITE, r.capability)
        assertEquals(
            RootCapability.READ_WRITE,
            store.activeAll().single().capability,
            "恢复要落库，否则下一轮巡检还是跳过它",
        )
    }

    @Test
    fun `目录在但仍不可写 恢复探针返回空`() = runBlocking<Unit> {        val backing = fsWith(root)
        // 只读挂载：看得见、读得到，就是写不进去
        val readOnly = ReadOnlyFs(backing)
        val store = MemoryBindingStore()
        store.activate(binding("ppsspp", path = root, capability = RootCapability.INVALID))
        val svc = ScanService(
            adapters = FakeRegistry(listOf(FakeScanAdapter("ppsspp", emptyList()))),
            validator = RootValidator(readOnly, FakePolicy()),
            store = store,
            writer = store,
            fs = readOnly,
            clock = FakeClock(),
        )

        val r = svc.tryRecover(store.activeAll().single())

        assertNull(r, "只是'看得见'不算恢复，写不进去照样不能用")
        assertEquals(
            RootCapability.READ_ONLY,
            store.activeAll().single().capability,
            "结论要落库——否则下一轮又跑一遍探针，白写",
        )
    }

    @Test
    fun `恢复后清掉旧失败原因 但不误删适配器的长期提示`() = runBlocking<Unit> {
        val fs = fsWith(root, rootB)
        val store = MemoryBindingStore()
        // 降级过的根：note 就是失败原因，恢复了它就不成立
        store.activate(binding("ppsspp", path = root, capability = RootCapability.INVALID))
        // 一直健康的根：note 是适配器给的长期提示，不许抹掉
        store.activate(
            binding("retroarch", rootKey = "saves", path = rootB).copy(
                note = "目录存在，但没有骨架可验证它确实是 RetroArch 的存档目录，请确认",
            ),
        )
        val (svc, _, _) = service(fs, FakeScanAdapter("ppsspp", emptyList()), store = store)

        val recovered = svc.tryRecover(store.activeAll().first { it.emulatorId == "ppsspp" })
        assertNotNull(recovered)
        assertNull(recovered.note, "探针都通过了，'目录不存在或无法访问'就不能再挂着")

        val healthy = store.activeAll().first { it.emulatorId == "retroarch" }
        val revalidated = svc.revalidate(healthy)
        assertEquals(
            "目录存在，但没有骨架可验证它确实是 RetroArch 的存档目录，请确认",
            revalidated.note,
            "适配器的长期提示不是失败原因，重验不该顺手删掉",
        )
    }

    // ── 手动指定目录（v1.24）───────────────────────────────────────────────────

    private val customType = CustomRootType(
        adapterId = "ppsspp",
        label = "PPSSPP",
        rootKey = "memstick",
        pathHint = "/storage/emulated/0/PSP",
    )

    /**
     * 最重要的一条：手输路径最容易打错，而 `RootValidator` 第 1 步在"父目录存在"时会 `mkdirs`。
     * 如果我们先调探针再判路径，就会替用户建出一个他根本没想要的目录，
     * 下一轮巡检看到空目录 → 判"存档全没了"（M0 那个毁档形态）。
     */
    @Test
    fun `手动指定目录：不存在就拒绝 且绝不替用户创建`() = runBlocking<Unit> {
        val fs = MemoryFs().apply { mkdir("/storage/emulated/0") }
        val (svc, _, _) = service(fs, FakeScanAdapter("ppsspp", emptyList()), customTypes = listOf(customType))

        val r = svc.probeCustomRoot("ppsspp", "/storage/emulated/0/MyPSP")

        assertTrue(r is CustomProbeResult.Refused)
        assertTrue((r as CustomProbeResult.Refused).reason.contains("不存在"), "要说清是路径不存在：${r.reason}")
        assertEquals(
            EntryKind.MISSING,
            fs.kind("/storage/emulated/0/MyPSP"),
            "探针会 mkdirs——这条路径必须先被拦住，否则等于替用户造了一个目录",
        )
    }

    @Test
    fun `手动指定目录：同名文件要说清是文件`() = runBlocking<Unit> {
        val fs = MemoryFs().apply {
            mkdir("/storage/emulated/0")
            write("/storage/emulated/0/MyPSP", byteArrayOf(1))
        }
        val (svc, _, _) = service(fs, FakeScanAdapter("ppsspp", emptyList()), customTypes = listOf(customType))

        val r = svc.probeCustomRoot("ppsspp", "/storage/emulated/0/MyPSP") as CustomProbeResult.Refused
        assertTrue(r.reason.contains("是一个文件"), "用户看到'无法访问'只会去查权限：${r.reason}")
    }

    @Test
    fun `手动指定目录：相对路径与空路径直接拒绝`() = runBlocking<Unit> {
        val fs = fsWith(root)
        val (svc, _, _) = service(fs, FakeScanAdapter("ppsspp", emptyList()), customTypes = listOf(customType))

        assertTrue(svc.probeCustomRoot("ppsspp", "PSP") is CustomProbeResult.Refused)
        assertTrue(svc.probeCustomRoot("ppsspp", "   ") is CustomProbeResult.Refused)
    }

    @Test
    fun `手动指定目录：不支持的类型拒绝`() = runBlocking<Unit> {
        val fs = fsWith(root)
        // 注册表不提供类型 = 这个构建不支持，不能假装成功
        val (svc, _, _) = service(fs, FakeScanAdapter("ppsspp", emptyList()))

        assertTrue(svc.probeCustomRoot("ppsspp", root) is CustomProbeResult.Refused)
    }

    @Test
    fun `手动指定目录：可写目录跑通探针 并沿用适配器的 rootKey`() = runBlocking<Unit> {
        val custom = "/storage/emulated/0/MyPSP"
        val fs = fsWith(custom, "$custom/SAVEDATA/ULJM05440")
        val adapter = FakeScanAdapter(
            id = "ppsspp",
            roots = emptyList(), // 没装模拟器时 discover() 返回空，正是这条路径存在的理由
            slots = listOf(slot("$custom/SAVEDATA/ULJM05440", "psp:ULJM05440")),
        )
        val (svc, _, _) = service(fs, adapter, customTypes = listOf(customType))

        val r = svc.probeCustomRoot("ppsspp", "$custom/") as CustomProbeResult.Probed

        assertTrue(r.candidate.usable)
        assertEquals(RootCapability.READ_WRITE, r.candidate.binding.capability)
        assertEquals(
            "memstick",
            r.candidate.binding.rootKey,
            "必须沿用适配器的 key——否则 confirm 时取代不了旧行，同一个模拟器会出现两个 ACTIVE 根",
        )
        assertEquals(RootSource.USER_SELECTED, r.candidate.binding.source)
        assertEquals("$custom/", r.candidate.binding.displayPath, "UI 锚点是用户输入的原文，不是 canonical 后的路径")
        assertEquals(1, r.candidate.evidence.saveCount, "证据要真跑 identify，不能拿 0 冒充")
    }

    // ── 自定义目录：名字即身份（v1.35 / 重名 v1.36）──────────────────────────────

    private val wholeDirType = CustomRootType(
        adapterId = WholeDirAdapter.ID,
        label = "整个目录",
        rootKey = WholeDirAdapter.ROOT_KEY,
        pathHint = "/storage/emulated/0/…",
    )

    private fun customService(fs: MemoryFs, store: MemoryBindingStore = MemoryBindingStore()):
        Triple<ScanService, MemoryBindingStore, FakeClock> =
        service(fs, WholeDirAdapter(fs), store = store, customTypes = listOf(wholeDirType))

    private fun customBinding(path: String, name: String) = RootBinding(
        emulatorId = WholeDirAdapter.emulatorIdOf(name),
        rootKey = WholeDirAdapter.ROOT_KEY,
        path = path,
        displayPath = path,
        source = RootSource.USER_SELECTED,
        capability = RootCapability.READ_WRITE,
        customLabel = name,
    )

    /**
     * 用户明确的规则：**不允许同名**。
     *
     * 重名不会报错、只会"看起来正常"——`activate()` 把同 emulatorId 的旧行 SUPERSEDED，
     * 主页上原来那张卡片静悄悄消失，云端旧版本还挂在同一个 gameId 下被新目录接管。
     * 所以在落库前就要拦住，并且说清是名字的问题。
     */
    @Test
    fun `自定义目录：名字已被用过就拒绝 且不做探针`() = runBlocking<Unit> {
        val a = "/storage/emulated/0/GBA"
        val b = "/storage/emulated/0/GBA2"
        val fs = fsWith(a, b)
        val store = MemoryBindingStore().apply { activate(customBinding(a, "小霸王")) }
        val (svc, _, _) = customService(fs, store)

        // 首尾空白不算新名字：判重口径是 trim 后的字面
        val r = svc.probeCustomRoot(WholeDirAdapter.ID, b, " 小霸王 ") as CustomProbeResult.Refused

        assertTrue(r.reason.contains("这个名字已经用过"), "文案要直说重名，别让用户猜：${r.reason}")
        assertTrue(r.reason.contains(a), "还要指出它现在指向哪个目录：${r.reason}")
    }

    /** 改目录（同一条绑定的路径变了）不是重名：`allowDuplicateName` 就是"我在改这一条"。 */
    @Test
    fun `自定义目录：改自己那条的目录不算重名`() = runBlocking<Unit> {
        val a = "/storage/emulated/0/GBA"
        val b = "/storage/emulated/0/GBA-new"
        val fs = fsWith(a, b)
        val store = MemoryBindingStore().apply { activate(customBinding(a, "小霸王")) }
        val (svc, _, _) = customService(fs, store)

        val r = svc.probeCustomRoot(WholeDirAdapter.ID, b, "小霸王", allowDuplicateName = true)

        assertTrue(r is CustomProbeResult.Probed, "同一个名字换目录是「修改」，不是新增：$r")
        assertEquals("custom:小霸王", (r as CustomProbeResult.Probed).candidate.binding.emulatorId)
    }

    /** 名字不同就各是各的存档，允许并存——否则"一个目录一份"就无从新增第二个。 */
    @Test
    fun `自定义目录：不同名字可以并存`() = runBlocking<Unit> {
        val a = "/storage/emulated/0/GBA"
        val b = "/storage/emulated/0/SFC"
        val fs = fsWith(a, b)
        val store = MemoryBindingStore().apply { activate(customBinding(a, "小霸王")) }
        val (svc, _, _) = customService(fs, store)

        val r = svc.probeCustomRoot(WholeDirAdapter.ID, b, "超任")

        assertTrue(r is CustomProbeResult.Probed)
        assertEquals("custom:超任", (r as CustomProbeResult.Probed).candidate.binding.emulatorId)
    }

    /**
     * 0.3.41 用户要求：**取消自定义目录的文件数上限**。
     * 文件再多（超过旧的 5000 上限）也只说明这个目录里存档多，不能拦着确认使用。
     */
    @Test
    fun `自定义目录：文件数超过旧上限 不再判宽也不拦确认`() = runBlocking<Unit> {
        val dir = "/storage/emulated/0/多文件"
        val fs = MemoryFs().apply { mkdir(dir) }
        repeat(5_001) { fs.writeText("$dir/save-$it.bin", "x") }
        val (svc, _, _) = customService(fs)

        val r = svc.probeCustomRoot(WholeDirAdapter.ID, dir, "多文件")

        assertTrue(r is CustomProbeResult.Probed, "文件多不该被拒：$r")
        val c = (r as CustomProbeResult.Probed).candidate
        assertFalse(c.broad, "文件数不再是宽目录判据")
        assertNull(c.warning, "不该再出现「这个目录下有 N 个文件」的警告")
        assertTrue(c.usable)
    }

    /** 一级条目数对"整个目录"同样没有判别力：子目录很多也不该判宽。 */
    @Test
    fun `自定义目录：一级条目超过旧上限 也不再判宽`() = runBlocking<Unit> {
        val dir = "/storage/emulated/0/多子目录"
        val fs = MemoryFs().apply { repeat(BROAD_ENTRY_LIMIT + 1) { mkdir("$dir/game-$it") } }
        val (svc, _, _) = customService(fs)

        val r = svc.probeCustomRoot(WholeDirAdapter.ID, dir, "多子目录")

        assertTrue(r is CustomProbeResult.Probed, "条目多不该被拒：$r")
        val c = (r as CustomProbeResult.Probed).candidate
        assertFalse(c.broad, "自定义整目录不看一级条目数")
        assertNull(c.warning)
    }

    /**
     * 0.3.43 真机反馈：melonDS 的手动指定 ROM 目录（600+ 游戏）点不了「确认使用」。
     *
     * melonDS 的根就是用户的 ROM 目录，ROM 与同名 `.sav` / `.mlN` 平铺在一起，
     * 几百个游戏时一级条目过千是正常形态——与自定义整目录同理，不能按「宽得不像存档目录」拦。
     */
    @Test
    fun `手动指定目录 melonDS：600 个游戏的 ROM 目录 不判宽 且可确认`() = runBlocking<Unit> {
        val dir = "/storage/emulated/0/Roms/NDS"
        val fs = MemoryFs().apply {
            mkdir(dir)
            repeat(600) { i ->
                write("$dir/Game$i.nds", byteArrayOf(1))
                write("$dir/Game$i.sav", byteArrayOf(2))
            }
        }
        val adapter = FakeScanAdapter(
            id = MelonDsAdapter.ID,
            roots = emptyList(),
            slots = listOf(
                fileSlot(MelonDsAdapter.ID, "melonds:Game0", "Game0.sav", "$dir/Game0.sav", 1, 1_000, platform = "nds"),
            ),
            rootNoticeText = "按 melonDS 的 ROM 旁模式同步（只认同名的 .sav / .ml0-.ml8）",
        )
        val melonDsType = CustomRootType(
            adapterId = MelonDsAdapter.ID,
            label = "melonDS",
            rootKey = "NDS",
            pathHint = dir,
        )
        val (svc, _, _) = service(fs, adapter, customTypes = listOf(melonDsType))

        val r = svc.probeCustomRoot(MelonDsAdapter.ID, dir) as CustomProbeResult.Probed

        assertTrue(r.candidate.usable)
        assertEquals(1_200, r.candidate.evidence.entryCount, "证据照实报一级条目数")
        assertFalse(r.candidate.broad, "melonDS 根是 ROM 目录，条目多不等于选错目录")
        assertNull(r.candidate.warning, "不该出现「不像存档目录」的警告")
        assertEquals(
            "按 melonDS 的 ROM 旁模式同步（只认同名的 .sav / .ml0-.ml8）",
            r.candidate.modeNotice,
            "检查结果要写明按哪种口径识别（v1.89）",
        )
    }

    /**
     * v1.88：关掉 Save next to ROM file、把存档目录指到共享存储的用户，手选这个纯存档
     * 目录（只有 .sav/.mlN、没有 ROM）时要能确认。与 ROM 目录同理，条目多不等于选错目录。
     */
    @Test
    fun `手动指定目录 melonDS：纯存档目录 无 ROM 也能确认`() = runBlocking<Unit> {
        val dir = "/storage/emulated/0/melonDS/saves"
        val fs = MemoryFs().apply {
            mkdir(dir)
            repeat(300) { i ->
                write("$dir/Game$i.sav", byteArrayOf(2))
                write("$dir/Game$i.ml0", byteArrayOf(3))
            }
        }
        val adapter = FakeScanAdapter(
            id = MelonDsAdapter.ID,
            roots = emptyList(),
            slots = listOf(
                fileSlot(MelonDsAdapter.ID, "melonds:Game0", "Game0.sav", "$dir/Game0.sav", 1, 1_000, platform = "nds"),
            ),
            rootNoticeText = "按 melonDS 的独立存档目录同步（收全部 .sav / .ml0-.ml8）",
        )
        val melonDsType = CustomRootType(
            adapterId = MelonDsAdapter.ID,
            label = "melonDS",
            rootKey = "NDS",
            pathHint = dir,
        )
        val (svc, _, _) = service(fs, adapter, customTypes = listOf(melonDsType))

        val r = svc.probeCustomRoot(MelonDsAdapter.ID, dir) as CustomProbeResult.Probed

        assertTrue(r.candidate.usable)
        assertFalse(r.candidate.broad, "纯存档目录条目多也不判宽，能确认使用")
        assertNull(r.candidate.warning)
        assertEquals(
            "按 melonDS 的独立存档目录同步（收全部 .sav / .ml0-.ml8）",
            r.candidate.modeNotice,
            "检查结果要写明按哪种口径识别（v1.89）",
        )
    }

    // ── 路径不许重叠（v1.37）────────────────────────────────────────────────────

    /**
     * 父目录与子目录同时挂进来，同一批文件会被传两遍（云端两份内容相同、键不同），
     * 恢复时互相覆盖——而界面上两条都写着"已同步"。所以新增时就要拒。
     */
    @Test
    fun `自定义目录：子目录落进已有目录里就拒绝 且不做探针`() = runBlocking<Unit> {
        val parent = "/storage/emulated/0/PSP"
        val child = "$parent/SAVEDATA"
        val fs = fsWith(parent, child)
        val store = MemoryBindingStore().apply { activate(customBinding(parent, "小霸王")) }
        val (svc, _, _) = customService(fs, store)

        val r = svc.probeCustomRoot(WholeDirAdapter.ID, child, "超任") as CustomProbeResult.Refused

        assertTrue(r.reason.contains("里面"), "要说清是嵌在别人的目录里：${r.reason}")
        assertTrue(r.reason.contains("「小霸王」"), "还要点名是谁占的：${r.reason}")
    }

    @Test
    fun `自定义目录：同一目录换个名字也不行`() = runBlocking<Unit> {
        val dir = "/storage/emulated/0/PSP"
        val fs = fsWith(dir)
        val store = MemoryBindingStore().apply { activate(customBinding(dir, "小霸王")) }
        val (svc, _, _) = customService(fs, store)

        val r = svc.probeCustomRoot(WholeDirAdapter.ID, dir, "超任") as CustomProbeResult.Refused

        assertTrue(r.reason.contains("已经是"), r.reason)
        assertTrue(r.reason.contains("「小霸王」"), r.reason)
    }

    /**
     * 选一个更深的目录当新落点，是"改这一条"，不是"新增一条"。
     * 判重必须放行，否则用户把自己的目录改到子目录里就再也改不动了。
     */
    @Test
    fun `自定义目录：改自己那条到子目录不算重叠`() = runBlocking<Unit> {
        val parent = "/storage/emulated/0/PSP"
        val child = "$parent/sub"
        val fs = fsWith(parent, child)
        val store = MemoryBindingStore().apply { activate(customBinding(parent, "小霸王")) }
        val (svc, _, _) = customService(fs, store)

        val r = svc.probeCustomRoot(WholeDirAdapter.ID, child, "小霸王", allowDuplicateName = true)

        assertTrue(r is CustomProbeResult.Probed, "同一条绑定换路径是「修改」：$r")
    }

    /**
     * 落库这一层要能自己判：库里已有的绑定 + **同一批里刚接受的**都要比。
     * 只跟库里比的话，一次勾中 `/PSP` 与 `/PSP/SAVEDATA` 会双双写进去——正好造成重叠。
     */
    @Test
    fun `确认时同一批里的父子目录只写第一条`() = runBlocking<Unit> {
        val parent = "/storage/emulated/0/PSP"
        val child = "$parent/SAVEDATA"
        val fs = fsWith(parent, child)
        val (svc, store, _) = customService(fs)

        val r = svc.confirm(
            listOf(customBinding(parent, "小霸王"), customBinding(child, "超任")),
        )

        assertEquals(1, r.saved)
        assertEquals(1, r.refused.size)
        assertTrue(r.refused.single().reason.contains("里面"), r.refused.single().reason)
        assertEquals(listOf(parent), store.activeAll().map { it.path }, "子目录不能落库")
    }

    /** 跨模拟器也要拦：PPSSPP 的根与一个嵌在里面的自定义目录同样是重叠。 */
    @Test
    fun `确认时内置根与嵌进去的自定义目录不能并存`() = runBlocking<Unit> {
        val psp = "/storage/emulated/0/Documents/PSP"
        val inner = "$psp/SAVEDATA"
        val fs = fsWith(psp, inner)
        val store = MemoryBindingStore().apply {
            activate(binding("ppsspp", path = psp, capability = RootCapability.READ_WRITE))
        }
        val (svc, _, _) = customService(fs, store)

        val r = svc.confirm(listOf(customBinding(inner, "小霸王")))

        assertEquals(0, r.saved)
        assertTrue(r.refused.single().reason.contains("PPSSPP"), r.refused.single().reason)
    }

    /**
     * 移除（v1.37）之后名字必须真的空出来：名字的唯一性来自 ACTIVE 行，
     * 降级之后 `activeAll()` 看不到它，判重与路径都得放行——否则"移除"只是个摆设，
     * 用户想换个目录重来会被自己的旧名字挡住。
     */
    @Test
    fun `移除之后同名可以重新添加`() = runBlocking<Unit> {
        val a = "/storage/emulated/0/PSP"
        val b = "/storage/emulated/0/PSP-backup"
        val fs = fsWith(a, b)
        val store = MemoryBindingStore().apply { activate(customBinding(a, "小霸王")) }
        val (svc, _, _) = customService(fs, store)

        assertTrue(
            svc.probeCustomRoot(WholeDirAdapter.ID, b, "小霸王") is CustomProbeResult.Refused,
            "先确认它本来是被名字挡住的",
        )

        store.deactivate("custom:小霸王")

        assertTrue(
            svc.probeCustomRoot(WholeDirAdapter.ID, b, "小霸王") is CustomProbeResult.Probed,
            "移除后名字释放，重新添加应当通过",
        )
    }
    /**
     * 大小写别名（v1.64，真机 K80 上 melonDS 报了 `Roms/` `ROMs/` `roms/` 三条，`ls -id` 同一个 inode）。
     *
     * 三条一模一样的卡片会让用户迷惑，而「全选」一步就能把同一目录绑成三个根——
     * 存档数 ×3、同一文件传三次、恢复写三遍。只留先出现的那条。
     */
    @Test
    fun `只差大小写且内容一致的根只留一条候选`() = runBlocking<Unit> {
        val a = "/storage/emulated/0/Roms/NDS"
        val b = "/storage/emulated/0/ROMs/NDS"
        val c = "/storage/emulated/0/roms/NDS"
        val fs = MemoryFs()
        for (dir in listOf(a, b, c)) {
            fs.mkdir(dir)
            fs.write("$dir/034.nds", ByteArray(4))
        }
        val adapter = FakeScanAdapter(
            id = "melonds",
            roots = listOf(a, b, c).map { binding("melonds", path = it, capability = RootCapability.UNKNOWN) },
        )
        val (svc, _, _) = service(fs, adapter)

        val roots = svc.scan().emulators.single().roots
        assertEquals(1, roots.size, "同一目录的三个大小写别名只能出一条候选")
        assertEquals(a, roots.single().binding.path, "保留适配器 hint 里排在前面的那条")
    }

    /** 反过来：大小写不同**且**内容不同，就是两个真目录，一条都不许吞。 */
    @Test
    fun `只差大小写但内容不同的根都保留`() = runBlocking<Unit> {
        val a = "/storage/emulated/0/Roms/NDS"
        val b = "/storage/emulated/0/ROMs/NDS"
        val fs = MemoryFs()
        fs.mkdir(a); fs.write("$a/034.nds", ByteArray(4))
        fs.mkdir(b); fs.write("$b/Zelda.nds", ByteArray(4))
        val adapter = FakeScanAdapter(
            id = "melonds",
            roots = listOf(a, b).map { binding("melonds", path = it, capability = RootCapability.UNKNOWN) },
        )
        val (svc, _, _) = service(fs, adapter)

        assertEquals(2, svc.scan().emulators.single().roots.size)
    }
}

/** 只读挂载的假文件系统：其余都转发给 [inner]，只把写操作判失败。 */
private class ReadOnlyFs(private val inner: MemoryFs) : dev.savesync.mobile.fs.FileOps {
    override fun canonical(path: String) = inner.canonical(path)
    override fun kind(path: String) = inner.kind(path)
    override fun list(path: String) = inner.list(path)
    override fun readBytes(path: String) = inner.readBytes(path)
    override fun mkdirs(path: String) = inner.mkdirs(path)
    override fun writeBytes(path: String, bytes: ByteArray) = false
    override fun delete(path: String) = false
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
    /** 一个根都没找到时 `candidatePaths` 报出来的位置（v1.52）。 */
    private val hints: List<String> = emptyList(),
    /** `rootNotice` 的固定返回值（v1.89）：用来观察 `probeCustomRoot` 是否把识别口径带进 `modeNotice`。 */
    private val rootNoticeText: String? = null,
    /** 没有候选时 `noRootsHint` 的返回值（v1.89）。 */
    private val noRootsHintText: String? = null,
) : EmulatorAdapter {

    override val packageNames = listOf("fake.$id")

    override suspend fun discover(): List<EmulatorInstance> = listOf(
        EmulatorInstance(adapterId = id, packageName = packageNames.first(), displayName = id.uppercase(), roots = roots)
    )

    override suspend fun locate(instance: EmulatorInstance): List<RootBinding> = roots

    override suspend fun candidatePaths(instance: EmulatorInstance): List<String> = hints

    override suspend fun noRootsHint(instance: EmulatorInstance): String? = noRootsHintText

    override suspend fun rootNotice(binding: RootBinding): String? = rootNoticeText

    override suspend fun identify(binding: RootBinding): List<SaveSlot> =
        if (binding.capability != RootCapability.READ_WRITE) emptyList() else slots

    override suspend fun writeBack(slot: SaveSlot, source: ResourceRef) = Result.success(Unit)
}
