package dev.savesync.mobile.sync

import dev.savesync.mobile.domain.RemoteSlot
import dev.savesync.mobile.domain.ResourceRef
import dev.savesync.mobile.domain.RootBinding
import dev.savesync.mobile.domain.RootCapability
import dev.savesync.mobile.domain.RootSource
import dev.savesync.mobile.domain.SaveKind
import dev.savesync.mobile.domain.SaveSlot
import dev.savesync.mobile.domain.SaveVersion
import dev.savesync.mobile.domain.SlotKind
import dev.savesync.mobile.fs.EntryKind
import dev.savesync.mobile.domain.VersionState
import dev.savesync.mobile.spi.EmulatorAdapter
import dev.savesync.mobile.spi.EmulatorInstance
import dev.savesync.mobile.spi.RemoteEnumerator
import dev.savesync.mobile.spi.RemoteSlotRef
import dev.savesync.mobile.spi.StorageBackend
import dev.savesync.mobile.testing.FakeAdapter
import dev.savesync.mobile.testing.FakeClock
import dev.savesync.mobile.testing.FakeDavBackend
import dev.savesync.mobile.testing.FakeRegistry
import dev.savesync.mobile.testing.MemoryBindingStore
import dev.savesync.mobile.testing.MemoryFs
import dev.savesync.mobile.testing.MemorySnapshotStore
import dev.savesync.mobile.testing.MemoryVersionStore
import dev.savesync.mobile.util.sha256Hex
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 换机下拉（云端驱动）的行为契约。
 *
 * 重点不是"能不能下载"，而是**本地已有档时会不会乱覆盖**——默认只勾缺失项、
 * 校验不过就不记 base，这两条一旦错了，用户的档就没了。
 */
class CloudPullServiceTest {

    private val rootPath = "/root"
    private val tempDir = "/tmp/savesync-pull"

    private class FakeEnumerator(var refs: List<RemoteSlotRef> = emptyList()) : RemoteEnumerator {
        var published: Pair<String, List<RemoteSlotRef>>? = null
        var publishedName: String? = null
        var names: Map<String, String> = emptyMap()
        var failNames: Boolean = false
        var failEnumerate: String? = null
        var failPublish: String? = null
        var publishCount = 0

        override suspend fun enumerateSlots(): Result<List<RemoteSlotRef>> =
            failEnumerate?.let { Result.failure(IllegalStateException(it)) } ?: Result.success(refs)

        override suspend fun publishManifest(
            deviceId: String,
            slots: List<RemoteSlotRef>,
            name: String,
        ): Result<Unit> {
            failPublish?.let { return Result.failure(IllegalStateException(it)) }
            publishCount++
            published = deviceId to slots
            publishedName = name
            return Result.success(Unit)
        }

        override suspend fun deviceNames(): Map<String, String> {
            if (failNames) throw IllegalStateException("读设备名失败")
            return names
        }
    }

    private class Kit(
        val fs: MemoryFs = MemoryFs(),
        val backend: FakeDavBackend,
        val enumerator: FakeEnumerator,
        val bindings: MemoryBindingStore = MemoryBindingStore(),
        val snapshots: MemorySnapshotStore = MemorySnapshotStore(),
        val versions: MemoryVersionStore = MemoryVersionStore(),
        val clock: FakeClock = FakeClock(),
        val adapters: List<EmulatorAdapter> = emptyList(),
        val service: CloudPullService,
    )

    private suspend fun kit(
        adapters: List<EmulatorAdapter> = listOf(FakeAdapter("ppsspp")),
        bind: Boolean = true,
        capability: RootCapability = RootCapability.READ_WRITE,
        refs: List<RemoteSlotRef> = emptyList(),
        /** 需要在建 corpus 之前先往盘上放东西（比如"本地已有多余文件"）时传进来。 */
        memoryFs: MemoryFs? = null,
    ): Kit {
        val fs = memoryFs ?: MemoryFs().mkdir(rootPath).mkdir(tempDir)
        fs.mkdir(rootPath)
        fs.mkdir(tempDir)
        val backend = FakeDavBackend(fs)
        val enumerator = FakeEnumerator(refs)
        val bindings = MemoryBindingStore()
        val snapshots = MemorySnapshotStore()
        val versions = MemoryVersionStore()
        val clock = FakeClock()
        if (bind) {
            bindings.activate(
                RootBinding(
                    emulatorId = "ppsspp",
                    rootKey = "memstick",
                    path = rootPath,
                    displayPath = rootPath,
                    source = RootSource.USER_SELECTED,
                    capability = capability,
                )
            )
        }
        // FakeAdapter 的写回要落到同一份内存盘上（真机上本来就是同一个文件系统）
        val wired = adapters.map { if (it is FakeAdapter) FakeAdapter(it.id, fs = fs) else it }
        val service = CloudPullService(
            backend = backend,
            enumerator = enumerator,
            adapters = FakeRegistry(wired),
            bindings = bindings,
            snapshots = snapshots,
            versions = versions,
            fs = fs,
            clock = clock,
            tempDir = tempDir,
            manifest = ManifestPublisher(versions, enumerator, "me-device"),
        )
        return Kit(fs, backend, enumerator, bindings, snapshots, versions, clock, wired, service)
    }

    private fun seedFile(
        k: Kit,
        gameId: String = "psp:ULJM05440",
        path: String = "SAVEDATA/ULJM05440",
        text: String = "SAVE-1",
        uploadedAt: Long = 1_000L,
        device: String = "other",
    ) {
        k.backend.seed(gameId, path, text.encodeToByteArray(), uploadedAt = uploadedAt, device = device)
    }

    // ── plan ────────────────────────────────────────────────────────────────────

    @Test
    fun `nds 槽位归 DraStic 标题是正式名字 本地路径按 DraStic 的根拼`() = runTest {
        // 真机上这一段曾经全线错位：`nds:` 没有认领规则，落到兜底分支被当成 PPSSPP，
        // 于是 NDS 档列在「PPSSPP · 游戏存档」下、本地路径拼进 PPSSPP 的根，
        // 明明有档却写「云端有 · 本地没有」，分组名还是小写的 `draStic`
        val ndsRef = RemoteSlotRef("nds:NewSuperMarioBros", "backup/NewSuperMarioBros.dsv", SlotKind.FILE)
        val k = kit(
            adapters = listOf(FakeAdapter("ppsspp"), FakeAdapter("drastic")),
            bind = false,
            refs = listOf(ndsRef),
        )
        k.backend.seed("nds:NewSuperMarioBros", "backup/NewSuperMarioBros.dsv", "DSV".encodeToByteArray(), uploadedAt = 1_000L)
        val ndsRoot = "$rootPath/DraStic"
        k.fs.mkdir(ndsRoot)
        k.bindings.activate(
            RootBinding(
                emulatorId = "drastic",
                rootKey = "drastic-data",
                path = ndsRoot,
                displayPath = ndsRoot,
                source = RootSource.USER_SELECTED,
                capability = RootCapability.READ_WRITE,
            ),
        )

        val item = k.service.plan().getOrThrow().items.single()

        assertEquals("drastic", item.emulatorId)
        assertEquals("DraStic", item.emulatorName)
        assertTrue(item.localPath.startsWith(ndsRoot), "本地路径必须按 DraStic 的根拼，不能落到 PPSSPP")
    }

    @Test
    fun `plan 列出云端槽位 本地缺失不预勾 但进一键全选集`() = runTest {
        val k = kit(refs = listOf(RemoteSlotRef("psp:ULJM05440", "SAVEDATA/ULJM05440", SlotKind.FILE)))
        seedFile(k)

        val plan = k.service.plan().getOrThrow()

        val item = plan.items.single()
        assertEquals("ppsspp", item.emulatorId)
        assertEquals(LocalPresence.MISSING, item.local)
        assertTrue(item.selectable)
        // v0.54 / 0.3.32：进页一项都不预勾；"本机没有的"收进 suggestedSelection 供页级一键全选
        assertTrue(plan.defaultSelection.isEmpty(), "进页不替用户预勾任何项")
        assertEquals(setOf(item.defaultVersionKey!!), plan.suggestedSelection)
        assertEquals(1, plan.missingCount)
    }

    @Test
    fun `plan 本地一致时为 SAME 且不可选`() = runTest {
        val k = kit(refs = listOf(RemoteSlotRef("psp:ULJM05440", "SAVEDATA/ULJM05440", SlotKind.FILE)))
        seedFile(k, text = "SAVE-1")
        k.fs.write("$rootPath/SAVEDATA/ULJM05440", "SAVE-1".encodeToByteArray())

        val plan = k.service.plan().getOrThrow()

        assertEquals(LocalPresence.SAME, plan.items.single().local)
        assertFalse(plan.items.single().selectable, "已经一致的不该让人再点一次")
        assertTrue(plan.defaultSelection.isEmpty())
        assertEquals(1, plan.sameCount)
    }

    @Test
    fun `plan 本地不同时为 DIFFERENT 且默认不勾`() = runTest {
        val k = kit(refs = listOf(RemoteSlotRef("psp:ULJM05440", "SAVEDATA/ULJM05440", SlotKind.FILE)))
        seedFile(k, text = "CLOUD")
        k.fs.write("$rootPath/SAVEDATA/ULJM05440", "LOCAL".encodeToByteArray())

        val plan = k.service.plan().getOrThrow()

        assertEquals(LocalPresence.DIFFERENT, plan.items.single().local)
        assertTrue(plan.items.single().selectable, "允许人工覆盖")
        assertTrue(plan.defaultSelection.isEmpty(), "覆盖必须是人主动勾的")
        assertTrue(plan.suggestedSelection.isEmpty(), "DIFFERENT 不进一键全选集")
        assertEquals(1, plan.differentCount)
    }

    /**
     * 覆盖是唯一不可逆的动作，所以文案承诺的"会留备份"必须是事实。
     * v1.38 之前这条是假的：`CloudPullService` 里根本没有备份调用。
     */
    @Test
    fun `覆盖本地前留一份备份 本地内容原样保留`() = runTest {
        val k = kit(refs = listOf(RemoteSlotRef("psp:ULJM05440", "SAVEDATA/ULJM05440", SlotKind.FILE)))
        seedFile(k, text = "CLOUD")
        k.fs.write("$rootPath/SAVEDATA/ULJM05440", "LOCAL".encodeToByteArray())

        val plan = k.service.plan().getOrThrow()
        val outcome = k.service.pull(plan, setOf(plan.items.single().defaultVersionKey!!))

        assertTrue(outcome.clean, outcome.errors.toString())
        assertEquals(
            "CLOUD",
            k.fs.readBytes("$rootPath/SAVEDATA/ULJM05440")!!.decodeToString(),
            "勾了就该恢复成云端那份",
        )
        val backups = k.fs.files.keys.filter { "/savesync-bak/" in it }
        assertEquals(1, backups.size, "写回前必须留一份备份：$backups")
        assertEquals("LOCAL", k.fs.readBytes(backups.single())!!.decodeToString(), "备份里应当是覆盖前的内容")
    }

    /**
     * v0.3.48：恢复进度按份数上报（index/total 与 chosen 一致），份内按「下载→校验→写回」走。
     * 不报字节、不报百分比——数量口径是界面唯一的地基。
     */
    @Test
    fun `恢复进度按份数与阶段上报`() = runTest {
        val k = kit(
            refs = listOf(
                RemoteSlotRef("psp:ULJM05440", "SAVEDATA/ULJM05440", SlotKind.FILE),
                RemoteSlotRef("psp:ULJM05441", "SAVEDATA/ULJM05441", SlotKind.FILE),
            ),
        )
        seedFile(k, gameId = "psp:ULJM05440", path = "SAVEDATA/ULJM05440", text = "A")
        seedFile(k, gameId = "psp:ULJM05441", path = "SAVEDATA/ULJM05441", text = "B")
        val plan = k.service.plan().getOrThrow()
        val names = plan.items.map { it.displayName }
        val keys = plan.items.mapNotNull { it.defaultVersionKey }.toSet()

        val seen = mutableListOf<PullProgress>()
        val outcome = k.service.pull(plan, keys) { seen += it }

        assertTrue(outcome.clean, outcome.errors.toString())
        assertEquals(
            listOf(
                PullProgress(1, 2, names[0], PullPhase.DOWNLOADING),
                PullProgress(1, 2, names[0], PullPhase.VERIFYING),
                PullProgress(1, 2, names[0], PullPhase.WRITING),
                PullProgress(2, 2, names[1], PullPhase.DOWNLOADING),
                PullProgress(2, 2, names[1], PullPhase.VERIFYING),
                PullProgress(2, 2, names[1], PullPhase.WRITING),
            ),
            seen,
        )
    }

    /**
     * v0.3.49：取消只在**份边界**生效。请求到达时当前份正走到 WRITING，
     * 必须让它完整写回+核对，下一份才停；不掐断写盘、不发布清单、不记失败。
     */
    @Test
    fun `恢复取消在份边界生效 当前份完整跑完 后续份不发起`() = runTest {
        val k = kit(
            refs = listOf(
                RemoteSlotRef("psp:ULJM05440", "SAVEDATA/ULJM05440", SlotKind.FILE),
                RemoteSlotRef("psp:ULJM05441", "SAVEDATA/ULJM05441", SlotKind.FILE),
            ),
        )
        seedFile(k, gameId = "psp:ULJM05440", path = "SAVEDATA/ULJM05440", text = "A")
        seedFile(k, gameId = "psp:ULJM05441", path = "SAVEDATA/ULJM05441", text = "B")
        val plan = k.service.plan().getOrThrow()
        val keys = plan.items.mapNotNull { it.defaultVersionKey }.toSet()
        val signal = CancelSignal()
        val seen = mutableListOf<PullProgress>()

        val outcome = k.service.pull(plan, keys, cancel = signal) { p ->
            seen += p
            if (p.phase == PullPhase.WRITING) signal.request()
        }

        assertTrue(outcome.cancelled)
        assertEquals(1, outcome.downloaded)
        assertEquals(2, outcome.total)
        assertEquals(0, outcome.errors.size)
        assertFalse(outcome.manifestPublished, "没跑完整个清单就不发布清单")
        assertEquals(3, seen.size, "第二份的 DOWNLOADING 都不该出现")
        assertEquals("A", k.fs.readBytes(plan.items[0].localPath)?.decodeToString())
        assertEquals(EntryKind.MISSING, k.fs.kind(plan.items[1].localPath), "第二份不应被写回")
    }

    @Test
    fun `plan 没确认目录时给原因而不是抛错`() = runTest {
        val k = kit(bind = false, refs = listOf(RemoteSlotRef("psp:ULJM05440", "SAVEDATA/ULJM05440", SlotKind.FILE)))
        seedFile(k)

        val item = k.service.plan().getOrThrow().items.single()

        assertNotNull(item.problem)
        assertTrue(item.problem!!.contains("存档目录"), item.problem!!)
        assertFalse(item.selectable)
    }

    /**
     * v1.62：适配器的恢复闸门在 plan 阶段就写进 problem——勾选前就能看见原因，
     * 而不是等用户点了恢复、下载完才失败。
     */
    @Test
    fun `plan 适配器闸门拦下的项进 problem 且不可选`() = runTest {
        val k = kit(
            adapters = listOf(BlockingAdapter("本机没有这个游戏的 ROM")),
            refs = listOf(RemoteSlotRef("psp:ULJM05440", "SAVEDATA/ULJM05440", SlotKind.FILE)),
        )
        seedFile(k)

        val plan = k.service.plan().getOrThrow()
        val item = plan.items.single()

        assertEquals(LocalPresence.MISSING, item.local, "本地确实是缺失的——拦下不是因为本地状态")
        assertNotNull(item.problem)
        assertEquals("本机没有这个游戏的 ROM", item.problem)
        assertFalse(item.selectable, "problem 非空时不可勾")
        assertTrue(plan.defaultSelection.isEmpty(), "更不能默认勾上")
        assertTrue(plan.suggestedSelection.isEmpty(), "被拦的项不进一键全选集")
        assertEquals(1, plan.blockedCount)
    }

    @Test
    fun `适配器闸门抛异常不影响整页恢复列表`() = runTest {
        // 一个适配器的闸门写错了不能拖垮其它模拟器的恢复——容错取 null，这条照常可选
        val k = kit(
            adapters = listOf(ThrowingBlockerAdapter()),
            refs = listOf(RemoteSlotRef("psp:ULJM05440", "SAVEDATA/ULJM05440", SlotKind.FILE)),
        )
        seedFile(k)

        val item = k.service.plan().getOrThrow().items.single()

        assertNull(item.problem)
        assertTrue(item.selectable)
    }

    /**
     * v1.71：路径形态闸门。
     *
     * RetroArch 划掉扁平布局之后，历史上按扁平上传的槽位（`EBOOT.state1` 这种没有核心层的）
     * 写进去也没人读——排过序的 RetroArch 只认 `states/<core>/`。必须在勾选前就说清楚，
     * 而不是"恢复成功、进游戏还是旧档"。
     */
    @Test
    fun `槽位形态闸门拦下的项进 problem 且不可选`() = runTest {
        val k = kit(
            adapters = listOf(SlotBlockerAdapter("这一版没记录核心")),
            refs = listOf(RemoteSlotRef("psp:ULJM05440", "EBOOT.state1", SlotKind.FILE)),
        )
        seedFile(k, path = "EBOOT.state1")

        val item = k.service.plan().getOrThrow().items.single()

        assertEquals(LocalPresence.MISSING, item.local, "本地确实缺失——拦下不是因为本地状态")
        assertEquals("这一版没记录核心", item.problem)
        assertFalse(item.selectable)
    }

    @Test
    fun `云端没有版本的死条目不再列出`() = runTest {
        // 清单只是索引：版本被淘汰/手工删光后，条目还留在某台设备的清单里。
        // 以前会列成"云端没有可用版本"的红字——恢复不了，只会越积越多
        val k = kit(refs = listOf(RemoteSlotRef("psp:GONE", "SAVEDATA/GONE", SlotKind.DIRECTORY)))

        val plan = k.service.plan().getOrThrow()

        assertTrue(plan.items.isEmpty(), "一个版本都没有的槽位不该占着一行")
    }

    @Test
    fun `列版本失败时仍列出并报原因 不当成云端清空`() = runTest {
        // "不知道"不能当成"都没有"：断网时把条目藏掉，用户会以为档被删了
        val k = kit(refs = listOf(RemoteSlotRef("psp:X", "SAVEDATA/X", SlotKind.DIRECTORY)))
        k.backend.seed("psp:X", "SAVEDATA/X", "S".encodeToByteArray(), 1_000L)
        k.backend.listError = "连接超时"

        val item = k.service.plan().getOrThrow().items.single()

        assertTrue(item.problem!!.contains("读不到云端版本"), item.problem!!)
        assertTrue(item.problem!!.contains("连接超时"), "原因要原样透出")
    }

    @Test
    fun `plan 没有适配器时给原因`() = runTest {
        val k = kit(adapters = emptyList(), refs = listOf(RemoteSlotRef("snes9x:foo", "snes9x/foo.srm", SlotKind.FILE)))
        k.backend.seed("snes9x:foo", "snes9x/foo.srm", "X".encodeToByteArray(), 1_000L)

        val item = k.service.plan().getOrThrow().items.single()

        assertTrue(item.problem!!.contains("模拟器"), item.problem!!)
    }

    @Test
    fun `plan 拒绝逃出根目录的路径`() = runTest {
        val k = kit(refs = listOf(RemoteSlotRef("psp:EVIL", "../../databases/x", SlotKind.FILE)))
        k.backend.seed("psp:EVIL", "../../databases/x", "X".encodeToByteArray(), 1_000L)

        val item = k.service.plan().getOrThrow().items.single()

        assertTrue(item.problem!!.contains("不安全"), item.problem!!)
        assertFalse(item.selectable)
        assertTrue(k.fs.files.keys.none { it.contains("databases") })
    }

    @Test
    fun `plan 枚举失败时把错误带出来`() = runTest {
        val k = kit()
        k.enumerator.failEnumerate = "网络不通"

        val error = k.service.plan().exceptionOrNull()

        assertNotNull(error)
        assertTrue(error!!.message!!.contains("网络不通"))
    }

    /**
     * v1.46：RetroArch 有两个可写根（`saves/` + `states/`）。
     *
     * 云端槽位只记 `(gameId, slotPath)`，不记来自哪个根。若"取第一个可写根"，
     * `.state` 会被写进 `saves/`——写入成功、界面显示已恢复，模拟器却从 `states/` 读，
     * 用户进游戏看到的还是旧档。这条钉住"按槽位挑根"。
     */
    @Test
    fun `多根模拟器按槽位挑根 即时存档落在 states`() = runTest {
        val fs = MemoryFs().mkdir("/ra/saves").mkdir("/ra/states").mkdir(tempDir)
        val backend = FakeDavBackend(fs)
        val refs = listOf(
            RemoteSlotRef("retroarch:mgba/Pokemon", "mgba/Pokemon.state", SlotKind.FILE),
            RemoteSlotRef("retroarch:mgba/Pokemon", "mgba/Pokemon.srm", SlotKind.FILE),
        )
        backend.seed("retroarch:mgba/Pokemon", "mgba/Pokemon.state", "STATE".encodeToByteArray(), 1_000L)
        backend.seed("retroarch:mgba/Pokemon", "mgba/Pokemon.srm", "BATTERY".encodeToByteArray(), 1_000L)
        val bindings = MemoryBindingStore().apply {
            activate(multiRootBinding("saves", "/ra/saves"))
            activate(multiRootBinding("states", "/ra/states"))
        }
        val versions = MemoryVersionStore()
        val enumerator = FakeEnumerator(refs)
        val service = CloudPullService(
            backend = backend,
            enumerator = enumerator,
            adapters = FakeRegistry(listOf(TwoRootAdapter())),
            bindings = bindings,
            snapshots = MemorySnapshotStore(),
            versions = versions,
            fs = fs,
            clock = FakeClock(),
            tempDir = tempDir,
            manifest = ManifestPublisher(versions, enumerator, "me-device"),
        )

        val plan = service.plan().getOrThrow()

        val state = plan.items.first { it.ref.slotPath.endsWith(".state") }
        val battery = plan.items.first { it.ref.slotPath.endsWith(".srm") }
        assertEquals("/ra/states", state.rootPath, "即时存档必须写回 states/，否则模拟器读不到")
        assertEquals("/ra/states/mgba/Pokemon.state", state.localPath)
        assertEquals("/ra/saves", battery.rootPath)
        assertEquals("/ra/saves/mgba/Pokemon.srm", battery.localPath)
        // 恢复页靠这个把同一个模拟器拆成两张卡（v1.47）
        assertEquals(SaveKind.STATE, state.saveKind)
        assertEquals(SaveKind.BATTERY, battery.saveKind)
        // 标题带核心名（v1.75）：同一个 ROM 在 snes9x 与 bsnes 下是两份互不相识的存档，
        // 只给文件名时两行字面一模一样，用户挑版本没有任何依据
        assertEquals("mgba · Pokemon", battery.displayName)
        assertEquals("mgba · Pokemon", state.displayName)
    }

    @Test
    fun `目录没确认时 即时存档也不掉进游戏存档卡`() = runTest {
        // blocked 分支也算 PullItem，种类必须带出去，否则这条会出现在"游戏存档"卡里，
        // 用户看到的是"这个即时存档坏了"写在电池存档下面
        val k = kit(
            adapters = listOf(TwoRootAdapter()),
            bind = false,
            refs = listOf(RemoteSlotRef("retroarch:mgba/Pokemon", "mgba/Pokemon.state", SlotKind.FILE)),
        )
        k.backend.seed("retroarch:mgba/Pokemon", "mgba/Pokemon.state", "S".encodeToByteArray(), 1_000L)

        val item = k.service.plan().getOrThrow().items.single()

        assertNotNull(item.problem)
        assertEquals(SaveKind.STATE, item.saveKind)
    }

    private fun multiRootBinding(rootKey: String, path: String) = RootBinding(
        emulatorId = "retroarch",
        rootKey = rootKey,
        path = path,
        displayPath = path,
        source = RootSource.USER_SELECTED,
        capability = RootCapability.READ_WRITE,
    )

    /** 恢复闸门恒拦的适配器：验证 plan 把 blocker 写进 problem。 */
    private class BlockingAdapter(private val reason: String) : EmulatorAdapter {
        override val id = "ppsspp"
        override val packageNames = listOf("fake.ppsspp")
        override suspend fun discover() = emptyList<EmulatorInstance>()
        override suspend fun locate(instance: EmulatorInstance) = emptyList<RootBinding>()
        override suspend fun identify(binding: RootBinding) = emptyList<SaveSlot>()
        override suspend fun writeBack(slot: SaveSlot, source: ResourceRef) = Result.success(Unit)
        override fun restoreBlocker(targetPath: String): String? = reason
    }

    /** 只看路径形态的闸门（v1.71）：模拟 RetroArch 对扁平槽位的判定。 */
    private class SlotBlockerAdapter(private val reason: String) : EmulatorAdapter {
        override val id = "ppsspp"
        override val packageNames = listOf("fake.ppsspp")
        override suspend fun discover() = emptyList<EmulatorInstance>()
        override suspend fun locate(instance: EmulatorInstance) = emptyList<RootBinding>()
        override suspend fun identify(binding: RootBinding) = emptyList<SaveSlot>()
        override suspend fun writeBack(slot: SaveSlot, source: ResourceRef) = Result.success(Unit)
        override fun restoreBlockerOfSlot(slotPath: String): String? = reason
    }

    /** 闸门写错抛异常的适配器：不能拖垮整页。 */
    private class ThrowingBlockerAdapter : EmulatorAdapter {
        override val id = "ppsspp"
        override val packageNames = listOf("fake.ppsspp")
        override suspend fun discover() = emptyList<EmulatorInstance>()
        override suspend fun locate(instance: EmulatorInstance) = emptyList<RootBinding>()
        override suspend fun identify(binding: RootBinding) = emptyList<SaveSlot>()
        override suspend fun writeBack(slot: SaveSlot, source: ResourceRef) = Result.success(Unit)
        override fun restoreBlocker(targetPath: String): String? = throw IllegalStateException("闸门坏了")
    }

    /** 两个根的模拟器：靠扩展名说清槽位属于哪个 rootKey。 */
    private class TwoRootAdapter : EmulatorAdapter {
        override val id = "retroarch"
        override val packageNames = listOf("fake.retroarch")
        override suspend fun discover() = emptyList<EmulatorInstance>()
        override suspend fun locate(instance: EmulatorInstance) = emptyList<RootBinding>()
        override suspend fun identify(binding: RootBinding) = emptyList<SaveSlot>()
        override suspend fun writeBack(slot: SaveSlot, source: ResourceRef) = Result.success(Unit)
        override fun rootKeyOfSlot(slotPath: String): String? =
            if (slotPath.endsWith(".state")) "states" else "saves"

        override fun saveKindOfSlot(slotPath: String) =
            if (slotPath.endsWith(".state")) SaveKind.STATE else SaveKind.BATTERY
    }

    // ── pull ────────────────────────────────────────────────────────────────────

    @Test
    fun `pull 把云端文件写回并记下快照与 base`() = runTest {
        val k = kit(refs = listOf(RemoteSlotRef("psp:ULJM05440", "SAVEDATA/ULJM05440", SlotKind.FILE)))
        seedFile(k, text = "CLOUD-SAVE")
        val plan = k.service.plan().getOrThrow()

        val outcome = k.service.pull(plan, plan.suggestedSelection)

        assertEquals(0, outcome.failed, outcome.errors.joinToString())
        assertEquals(1, outcome.downloaded)
        assertEquals("CLOUD-SAVE", k.fs.readBytes("$rootPath/SAVEDATA/ULJM05440")?.decodeToString())
        val snap = assertNotNull(k.snapshots.bySlot("psp:ULJM05440", "SAVEDATA/ULJM05440"))
        assertEquals(sha256Hex("CLOUD-SAVE".encodeToByteArray()), snap.checksum)
        assertEquals(rootPath, snap.rootPath)
        val base = assertNotNull(k.versions.latest("psp:ULJM05440", "SAVEDATA/ULJM05440"))
        assertEquals(VersionState.PRESENT, base.state)
    }

    @Test
    fun `pull 之后重新 plan 变成已一致`() = runTest {
        val k = kit(refs = listOf(RemoteSlotRef("psp:ULJM05440", "SAVEDATA/ULJM05440", SlotKind.FILE)))
        seedFile(k, text = "CLOUD-SAVE")
        k.service.pull(k.service.plan().getOrThrow(), k.service.plan().getOrThrow().suggestedSelection)

        val again = k.service.plan().getOrThrow().items.single()

        assertEquals(LocalPresence.SAME, again.local)
        assertTrue(k.service.plan().getOrThrow().defaultSelection.isEmpty())
        assertTrue(k.service.plan().getOrThrow().suggestedSelection.isEmpty(), "已一致的不再进一键全选集")
    }

    @Test
    fun `pull 目录槽位整体写回`() = runTest {
        val k = kit(refs = listOf(RemoteSlotRef("psp:ULJM05440", "SAVEDATA/ULJM05440", SlotKind.DIRECTORY)))
        val members = mapOf("DATA.BIN" to "D".encodeToByteArray(), "PARAM.SFO" to "P".encodeToByteArray())
        val aggregate = dev.savesync.mobile.fs.SlotHasher.aggregate(members.entries.map { it.key to it.value })
        k.backend.remote["psp:ULJM05440\nSAVEDATA/ULJM05440"] = mutableListOf(
            FakeDavBackend.Stored(
                versionKey = "v20260101T000000Z-other-abcd1234",
                checksumFull = aggregate,
                uploadedAt = 1_000L,
                deviceId = "other",
                bytes = ByteArray(0),
                isDir = true,
                members = members,
            )
        )

        val plan = k.service.plan().getOrThrow()
        assertEquals(LocalPresence.MISSING, plan.items.single().local)
        val outcome = k.service.pull(plan, plan.suggestedSelection)

        assertEquals(0, outcome.failed, outcome.errors.joinToString())
        assertEquals("D", k.fs.readBytes("$rootPath/SAVEDATA/ULJM05440/DATA.BIN")?.decodeToString())
        assertEquals("P", k.fs.readBytes("$rootPath/SAVEDATA/ULJM05440/PARAM.SFO")?.decodeToString())
    }

    @Test
    fun `pull 校验不过则失败且不记 base`() = runTest {
        val k = kit(refs = listOf(RemoteSlotRef("psp:ULJM05440", "SAVEDATA/ULJM05440", SlotKind.FILE)))
        seedFile(k, text = "CLOUD")
        // 让远端报一个跟内容不符的 checksum：模拟"目录里躺着一个坏版本"
        val key = "psp:ULJM05440\nSAVEDATA/ULJM05440"
        val stored = k.backend.remote.getValue(key).single()
        k.backend.remote[key] = mutableListOf(stored.copy(checksumFull = "deadbeef" + stored.checksumFull.drop(8)))

        val plan = k.service.plan().getOrThrow()
        val outcome = k.service.pull(plan, plan.suggestedSelection)

        assertEquals(1, outcome.failed)
        assertFalse(outcome.clean)
        assertTrue(outcome.errors.single().contains("checksum"), outcome.errors.single())
        assertNull(k.versions.latest("psp:ULJM05440", "SAVEDATA/ULJM05440"), "校验不过绝不能记 base")
    }

    @Test
    fun `pull 目录版本聚合不符则失败且不写本地`() = runTest {
        val k = kit(refs = listOf(RemoteSlotRef("psp:ULJM05440", "SAVEDATA/ULJM05440", SlotKind.DIRECTORY)))
        val members = mapOf("DATA.BIN" to "D".encodeToByteArray())
        val aggregate = dev.savesync.mobile.fs.SlotHasher.aggregate(members.entries.map { it.key to it.value })
        k.backend.remote["psp:ULJM05440\nSAVEDATA/ULJM05440"] = mutableListOf(
            FakeDavBackend.Stored(
                versionKey = "v20260101T000000Z-other-abcd1234",
                // 名字里是另一个 checksum：模拟"这一版在云端缺了文件"
                checksumFull = "deadbeef" + aggregate.drop(8),
                uploadedAt = 1_000L,
                deviceId = "other",
                bytes = ByteArray(0),
                isDir = true,
                members = members,
            )
        )

        val plan = k.service.plan().getOrThrow()
        val outcome = k.service.pull(plan, plan.suggestedSelection)

        assertEquals(1, outcome.failed, "目录版本没有逐字节校验，聚合不符必须在写回前拦下")
        assertTrue(outcome.errors.single().contains("checksum"), outcome.errors.single())
        assertNull(
            k.fs.readBytes("$rootPath/SAVEDATA/ULJM05440/DATA.BIN"),
            "坏版本一个字节都不许落到本地（写回前就该失败）",
        )
        assertNull(k.versions.latest("psp:ULJM05440", "SAVEDATA/ULJM05440"))
    }

    @Test
    fun `pull 成功后发布本机清单`() = runTest {
        val k = kit(refs = listOf(RemoteSlotRef("psp:ULJM05440", "SAVEDATA/ULJM05440", SlotKind.FILE)))
        seedFile(k)
        val plan = k.service.plan().getOrThrow()

        val outcome = k.service.pull(plan, plan.suggestedSelection)

        assertTrue(outcome.manifestPublished)
        val (device, slots) = assertNotNull(k.enumerator.published)
        assertEquals("me-device", device)
        assertEquals("", k.enumerator.publishedName, "未注入设备名时不写名字行（老行为）")
        assertTrue(slots.any { it.gameId == "psp:ULJM05440" }, "拉回来的槽位也要进清单，否则下一台设备看不到")
    }

    @Test
    fun `改名后立即重发清单 带的就是新名字`() = runTest {
        val versions = MemoryVersionStore()
        val enumerator = FakeEnumerator()

        assertTrue(ManifestPublisher.republish(versions, enumerator, "me-device", "客厅主机"))

        assertEquals(1, enumerator.publishCount)
        assertEquals("客厅主机", enumerator.publishedName)
    }

    @Test
    fun `没连云端时立即重发返回 false 不抛`() = runTest {
        val versions = MemoryVersionStore()

        assertFalse(ManifestPublisher.republish(versions, null, "me-device", "客厅主机"))
    }

    @Test
    fun `立即重发失败返回 false 不抛 名字已存本地`() = runTest {
        val versions = MemoryVersionStore()
        val enumerator = FakeEnumerator().apply { failPublish = "网络断了" }

        assertFalse(ManifestPublisher.republish(versions, enumerator, "me-device", "客厅主机"))
        assertEquals(0, enumerator.publishCount)
    }

    @Test
    fun `改名后立即重发 名单与同步走同一份槽位`() = runTest {
        val versions = MemoryVersionStore()
        versions.insert(
            SaveVersion(
                versionKey = "v1",
                gameId = "psp:ULJM05440",
                slotPath = "SAVEDATA/ULJM05440",
                checksum = "aaaa",
                uploadedAt = 1,
                deviceId = "me-device",
                state = VersionState.PRESENT,
                slotKind = SlotKind.FILE,
            ),
        )
        val enumerator = FakeEnumerator()

        assertTrue(ManifestPublisher.republish(versions, enumerator, "me-device", "客厅主机"))

        val (device, slots) = assertNotNull(enumerator.published)
        assertEquals("me-device", device)
        assertEquals(listOf("psp:ULJM05440"), slots.map { it.gameId })
    }

    @Test
    fun `发布清单时带上设置页的设备名`() = runTest {
        val versions = MemoryVersionStore()
        val enumerator = FakeEnumerator()
        val ok = ManifestPublisher(versions, enumerator, "me-device", "书桌主机").publish()

        assertTrue(ok)
        assertEquals("书桌主机", enumerator.publishedName)
    }

    @Test
    fun `plan 携带枚举顺手读到的设备名映射`() = runTest {
        val k = kit(refs = listOf(RemoteSlotRef("psp:ULJM05440", "SAVEDATA/ULJM05440", SlotKind.FILE)))
        seedFile(k)
        k.enumerator.names = mapOf("bbbbbbbb" to "moto razr 2022")

        val plan = k.service.plan().getOrThrow()

        assertEquals(mapOf("bbbbbbbb" to "moto razr 2022"), plan.deviceNames)
    }

    @Test
    fun `设备名读不到时为空表 不影响恢复页加载`() = runTest {
        val k = kit(refs = listOf(RemoteSlotRef("psp:ULJM05440", "SAVEDATA/ULJM05440", SlotKind.FILE)))
        seedFile(k)
        k.enumerator.failNames = true

        val plan = k.service.plan().getOrThrow()

        assertTrue(plan.deviceNames.isEmpty(), "读不到名字只退回旧文案，不能拖垮整页")
        assertEquals(1, plan.items.size)
    }

    @Test
    fun `pull 一个都没选时不发布清单`() = runTest {
        val k = kit(refs = listOf(RemoteSlotRef("psp:ULJM05440", "SAVEDATA/ULJM05440", SlotKind.FILE)))
        seedFile(k)
        val plan = k.service.plan().getOrThrow()

        val outcome = k.service.pull(plan, emptySet())

        assertEquals(0, outcome.downloaded)
        assertEquals(0, k.enumerator.publishCount, "什么都没做就别往云端写清单")
    }

    @Test
    fun `pull 只处理可选中的项`() = runTest {
        val k = kit(refs = listOf(RemoteSlotRef("psp:ULJM05440", "SAVEDATA/ULJM05440", SlotKind.FILE)))
        seedFile(k, text = "SAME")
        k.fs.write("$rootPath/SAVEDATA/ULJM05440", "SAME".encodeToByteArray())
        val plan = k.service.plan().getOrThrow()

        // 故意把"已一致"的项塞进选择集：不该被处理
        val outcome = k.service.pull(plan, setOf(plan.items.single().defaultVersionKey!!))

        assertEquals(0, outcome.downloaded)
        assertEquals(0, outcome.failed)
    }

    @Test
    fun `云端槽位异常多时整体拦下 不产出任何可恢复项`() = runTest {
        // 换机场景下"默认只勾本地没有"救不了：新设备上全部都是"本地没有"。
        // 所以只能在源头拦——一次列出上千个槽位基本等于云端布局被人搞坏了。
        val many = (1..501).map {
            RemoteSlotRef("psp:GAME$it", "SAVEDATA/GAME$it", SlotKind.FILE)
        }
        val k = kit(refs = many)

        val plan = k.service.plan().getOrThrow()

        assertTrue(plan.items.isEmpty(), "被拦下时不能给出可点选的列表")
        assertNotNull(plan.guardMessage)
        assertTrue(plan.guardMessage!!.contains("501"), "原因里要有实际数量，别只说'太多了'")
        assertTrue(plan.defaultSelection.isEmpty(), "默认勾选也必须为空——不能替用户勾一堆")
    }

    @Test
    fun `刚好到上限不触发守卫`() = runTest {
        // 边界：500 是允许的，501 才拦。写死这个边界，避免以后调常量时把正常用户挡在外面
        val many = (1..500).map { RemoteSlotRef("psp:GAME$it", "SAVEDATA/GAME$it", SlotKind.FILE) }
        val k = kit(refs = many)
        // v1.48 起"云端没有版本的条目直接不列"，这里每个槽位都得真有版本，
        // 否则这条测的就变成"死条目被略过"，跟 500 这个边界无关了
        many.forEach { k.backend.seed(it.gameId, it.slotPath, byteArrayOf(1), 1_000L) }

        val plan = k.service.plan().getOrThrow()

        assertNull(plan.guardMessage)
        assertEquals(500, plan.items.size)
    }

    // ── 同一槽位多版本（两台机器不同进度） ─────────────────────────────────────

    @Test
    fun `plan 保留全部版本 一键全选取最新一版`() = runTest {
        val k = kit(refs = listOf(RemoteSlotRef("psp:ULJM05440", "SAVEDATA/ULJM05440", SlotKind.FILE)))
        seedFile(k, text = "OLD", uploadedAt = 1_000L, device = "devA")
        seedFile(k, text = "NEW", uploadedAt = 2_000L, device = "devB")

        val item = k.service.plan().getOrThrow().items.single()

        assertEquals(2, item.versions.size)
        assertEquals(2_000L, item.remote!!.modifiedAt, "remote 始终是最新一版")
        assertEquals("devB", item.remote!!.deviceId)
        assertEquals(item.remote!!.versionKey, item.defaultVersionKey, "默认选的就是最新版")
        assertTrue(k.service.plan().getOrThrow().defaultSelection.isEmpty())
        assertEquals(setOf(item.defaultVersionKey!!), k.service.plan().getOrThrow().suggestedSelection)
    }

    @Test
    fun `pull 按选中的旧版本写回 不被最新版顶掉`() = runTest {
        val k = kit(refs = listOf(RemoteSlotRef("psp:ULJM05440", "SAVEDATA/ULJM05440", SlotKind.FILE)))
        seedFile(k, text = "OLD-CONTENT", uploadedAt = 1_000L, device = "devA")
        seedFile(k, text = "NEW-CONTENT", uploadedAt = 2_000L, device = "devB")
        val plan = k.service.plan().getOrThrow()
        val item = plan.items.single()
        val oldKey = item.versions.first { it.deviceId == "devA" }.versionKey

        val outcome = k.service.pull(plan, setOf(oldKey))

        assertEquals(0, outcome.failed, outcome.errors.joinToString())
        assertEquals(1, outcome.downloaded)
        assertEquals("OLD-CONTENT", k.fs.readBytes("$rootPath/SAVEDATA/ULJM05440")?.decodeToString())
    }

    @Test
    fun `pull 同一槽位勾多版也只恢复一版`() = runTest {
        val k = kit(refs = listOf(RemoteSlotRef("psp:ULJM05440", "SAVEDATA/ULJM05440", SlotKind.FILE)))
        seedFile(k, text = "OLD", uploadedAt = 1_000L, device = "devA")
        seedFile(k, text = "NEW", uploadedAt = 2_000L, device = "devB")
        val plan = k.service.plan().getOrThrow()

        val outcome = k.service.pull(plan, plan.items.single().versions.map { it.versionKey }.toSet())

        assertEquals(1, outcome.downloaded, "一个槽位一次只写一版，不能把两版叠进同一路径")
        assertEquals(0, outcome.failed)
    }

    @Test
    fun `pull 选中版本已从云端消失时明确报错`() = runTest {
        val k = kit(refs = listOf(RemoteSlotRef("psp:ULJM05440", "SAVEDATA/ULJM05440", SlotKind.FILE)))
        seedFile(k, text = "OLD", uploadedAt = 1_000L, device = "devA")
        seedFile(k, text = "NEW", uploadedAt = 2_000L, device = "devB")
        val plan = k.service.plan().getOrThrow()
        val oldKey = plan.items.single().versions.first { it.deviceId == "devA" }.versionKey
        // 模拟另一台设备把旧版淘汰了
        val slotKey = "psp:ULJM05440\nSAVEDATA/ULJM05440"
        k.backend.remote[slotKey] = k.backend.remote.getValue(slotKey)
            .filter { it.versionKey != oldKey }.toMutableList()

        val outcome = k.service.pull(plan, setOf(oldKey))

        assertEquals(1, outcome.failed)
        assertTrue(outcome.errors.single().contains("消失"), outcome.errors.single())
        assertEquals(0, outcome.downloaded)
    }

    // ── 写回后的核对（v1.54）────────────────────────────────────────────────────

    private fun seedDir(k: Kit, members: Map<String, ByteArray>, uploadedAt: Long = 1_000L) {
        k.backend.seedDirectory("psp:ULJM05440", "SAVEDATA/ULJM05440", members, uploadedAt = uploadedAt)
    }

    private val slotDir = "SAVEDATA/ULJM05440"
    private val members = mapOf("DATA.BIN" to "D".encodeToByteArray(), "PARAM.SFO" to "P".encodeToByteArray())

    @Test
    fun `pull 本地多出文件时仍算恢复成功 不冤枉云端版本`() = runTest {
        // 真机上实测到的假失败：本地槽位多一个 JUNK.TXT → 写回后拿"整个目录"的聚合值
        // 与云端版本比 → 必然不等 → 报"这一版可能在上传时损坏"，而本地其实已经写好了。
        // writeBack 是 merge 语义（多余文件保留是设计），所以判据只能是"云端那版的文件都在、都对上"
        val fs = MemoryFs()
        fs.write("$rootPath/$slotDir/JUNK.TXT", "junk".encodeToByteArray())
        val k = kit(
            refs = listOf(RemoteSlotRef("psp:ULJM05440", slotDir, SlotKind.DIRECTORY)),
            memoryFs = fs,
        )
        seedDir(k, members)

        val plan = k.service.plan().getOrThrow()
        val item = plan.items.single()
        assertEquals(LocalPresence.DIFFERENT, item.local, "多出文件 = 与云端不同，默认不勾")
        val outcome = k.service.pull(plan, setOf(item.defaultVersionKey!!))

        assertEquals(0, outcome.failed, outcome.errors.joinToString())
        assertEquals(1, outcome.downloaded)
        assertEquals("D", k.fs.readBytes("$rootPath/$slotDir/DATA.BIN")?.decodeToString())
        assertEquals("P", k.fs.readBytes("$rootPath/$slotDir/PARAM.SFO")?.decodeToString())
        assertEquals("junk", k.fs.readBytes("$rootPath/$slotDir/JUNK.TXT")?.decodeToString(), "多余文件不能被删")
    }

    @Test
    fun `pull 多余文件时 base 记云端那一版的校验值`() = runTest {
        // base 若记本地聚合值（含多余文件），下一轮三向合并会判成"本地没变、云端变了"
        // → 同一个版本反复下载。记云端值则判成"本地有额外改动"→ 上传一次即收敛
        val fs = MemoryFs()
        fs.write("$rootPath/$slotDir/JUNK.TXT", "junk".encodeToByteArray())
        val k = kit(
            refs = listOf(RemoteSlotRef("psp:ULJM05440", slotDir, SlotKind.DIRECTORY)),
            memoryFs = fs,
        )
        seedDir(k, members)
        val remoteShort = dev.savesync.mobile.fs.SlotHasher
            .aggregate(members.entries.map { it.key to it.value }).take(8)

        val plan = k.service.plan().getOrThrow()
        k.service.pull(plan, setOf(plan.items.single().defaultVersionKey!!))

        val base = assertNotNull(k.versions.latest("psp:ULJM05440", slotDir))
        assertEquals(remoteShort, base.checksum, "base 必须是云端那一版的 checksum，不是本地聚合值")
        val snap = assertNotNull(k.snapshots.bySlot("psp:ULJM05440", slotDir))
        assertFalse(
            snap.checksum.take(8).equals(remoteShort, ignoreCase = true),
            "本地含多余文件，快照的聚合值本来就不该等于云端版本",
        )
    }

    @Test
    fun `pull 写回后内容被改则失败 且文案指向本地`() = runTest {
        // 临时区在写回前已经校验过，此刻不符只能是本地写入的问题。
        // 旧文案"这一版可能在上传时损坏"把用户引向云端，查半天什么也查不到
        val fs = MemoryFs()
        val k = kit(
            refs = listOf(RemoteSlotRef("psp:ULJM05440", slotDir, SlotKind.DIRECTORY)),
            adapters = listOf(TamperingAdapter(fs)),
            memoryFs = fs,
        )
        seedDir(k, members)
        val plan = k.service.plan().getOrThrow()

        val outcome = k.service.pull(plan, setOf(plan.items.single().defaultVersionKey!!))

        assertEquals(1, outcome.failed)
        assertEquals(0, outcome.downloaded)
        val msg = outcome.errors.single()
        assertTrue(msg.contains("写回后内容不符"), msg)
        assertTrue(msg.contains("写入本地"), msg)
        assertFalse(msg.contains("上传时损坏"), "不能把本地写入问题说成云端版本坏了：$msg")
        assertNull(k.versions.latest("psp:ULJM05440", slotDir), "写回失败不能记 base")
    }

    @Test
    fun `pull 成功后临时目录不残留`() = runTest {
        // 改前每次恢复在私有缓存里留一整套副本，成功也留（实测 31 个目录 / 494MB），
        // 用户既看不见也删不掉
        val k = kit(refs = listOf(RemoteSlotRef("psp:ULJM05440", slotDir, SlotKind.DIRECTORY)))
        seedDir(k, members)
        val plan = k.service.plan().getOrThrow()

        val outcome = k.service.pull(plan, setOf(plan.items.single().defaultVersionKey!!))

        assertEquals(0, outcome.failed, outcome.errors.joinToString())
        assertTrue(k.fs.list(tempDir).orEmpty().isEmpty(), "恢复完的临时副本必须删掉")
    }

    @Test
    fun `pull 校验失败也不留临时副本`() = runTest {
        val k = kit(refs = listOf(RemoteSlotRef("psp:ULJM05440", slotDir, SlotKind.DIRECTORY)))
        val aggregate = dev.savesync.mobile.fs.SlotHasher.aggregate(members.entries.map { it.key to it.value })
        k.backend.remote["psp:ULJM05440\n$slotDir"] = mutableListOf(
            FakeDavBackend.Stored(
                versionKey = "v20260101T000000Z-other-abcd1234",
                // 名字里的 checksum 与内容不符：下载完成后必然校验失败
                checksumFull = "deadbeef" + aggregate.drop(8),
                uploadedAt = 1_000L,
                deviceId = "other",
                bytes = ByteArray(0),
                isDir = true,
                members = members,
            )
        )
        val plan = k.service.plan().getOrThrow()

        val outcome = k.service.pull(plan, plan.suggestedSelection)

        assertEquals(1, outcome.failed)
        assertTrue(k.fs.list(tempDir).orEmpty().isEmpty(), "失败路径同样要清掉临时副本")
    }

    @Test
    fun `plan 清掉超龄的临时残留 但不动刚建的`() = runTest {
        // 进程被杀时 finally 不执行：只剩"下次进恢复页时扫一遍"这一个回收机会
        val k = kit(refs = listOf(RemoteSlotRef("psp:ULJM05440", slotDir, SlotKind.DIRECTORY)))
        seedDir(k, members)
        val now = k.clock.nowMillis()
        k.fs.mkdirs("$tempDir/pull-${now - 2 * dev.savesync.mobile.fs.TempWorkspace.STALE_AFTER_MS}-0")
        k.fs.write("$tempDir/pull-${now - 2 * dev.savesync.mobile.fs.TempWorkspace.STALE_AFTER_MS}-0/DATA.BIN", byteArrayOf(1))
        val fresh = "$tempDir/pull-${now - 1_000}-0"
        k.fs.mkdirs(fresh)

        k.service.plan().getOrThrow()

        assertTrue(
            k.fs.kind("$tempDir/pull-${now - 2 * dev.savesync.mobile.fs.TempWorkspace.STALE_AFTER_MS}-0") ==
                dev.savesync.mobile.fs.EntryKind.MISSING,
            "上次被杀留下的老目录要清掉",
        )
        assertEquals(dev.savesync.mobile.fs.EntryKind.DIRECTORY, k.fs.kind(fresh), "正在用的工作区不能删")
    }

    // ── 云端版本删除（v1.74）─────────────────────────────────────────────────

    @Test
    fun `deleteVersion 归档目标版本并清掉它的 base 记录`() = runTest {
        val k = kit(refs = listOf(RemoteSlotRef("psp:ULJM05440", "SAVEDATA/ULJM05440", SlotKind.FILE)))
        seedFile(k)
        val ref = RemoteSlotRef("psp:ULJM05440", "SAVEDATA/ULJM05440", SlotKind.FILE)
        val plan = k.service.plan().getOrThrow()
        val target = plan.items.first().versions.first()
        k.versions.insert(
            SaveVersion(target.versionKey, "psp:ULJM05440", ref.slotPath, target.checksum,
                1_000L, "other", null, VersionState.PRESENT, null, SlotKind.FILE)
        )

        val result = k.service.deleteVersion(ref, target.versionKey)

        assertTrue(result.isSuccess)
        assertEquals(listOf(target.versionKey), k.backend.archivedKeys)
        assertTrue(k.versions.bySlot("psp:ULJM05440", ref.slotPath).isEmpty(), "base 记录要跟着清")
    }

    @Test
    fun `deleteVersion 目标已不在云端时不归档也不动本地记录`() = runTest {
        val k = kit(refs = listOf(RemoteSlotRef("psp:ULJM05440", "SAVEDATA/ULJM05440", SlotKind.FILE)))
        seedFile(k)
        val ref = RemoteSlotRef("psp:ULJM05440", "SAVEDATA/ULJM05440", SlotKind.FILE)
        k.versions.insert(
            SaveVersion("vGONE", "psp:ULJM05440", ref.slotPath, "abcd1234",
                1_000L, "other", null, VersionState.PRESENT, null, SlotKind.FILE)
        )

        val result = k.service.deleteVersion(ref, "vGONE")

        assertTrue(result.isFailure)
        assertTrue(k.backend.archivedKeys.isEmpty(), "不存在的版本不能调 archive")
        assertEquals(1, k.versions.bySlot("psp:ULJM05440", ref.slotPath).size, "本地记录不能误删")
    }

    @Test
    fun `deleteVersion 归档失败时保留本地记录`() = runTest {
        val k = kit(refs = listOf(RemoteSlotRef("psp:ULJM05440", "SAVEDATA/ULJM05440", SlotKind.FILE)))
        seedFile(k)
        val ref = RemoteSlotRef("psp:ULJM05440", "SAVEDATA/ULJM05440", SlotKind.FILE)
        val plan = k.service.plan().getOrThrow()
        val target = plan.items.first().versions.first()
        k.versions.insert(
            SaveVersion(target.versionKey, "psp:ULJM05440", ref.slotPath, target.checksum,
                1_000L, "other", null, VersionState.PRESENT, null, SlotKind.FILE)
        )
        k.backend.archiveError = "服务端 MOVE 失败"

        val result = k.service.deleteVersion(ref, target.versionKey)

        assertTrue(result.isFailure)
        assertEquals(1, k.versions.bySlot("psp:ULJM05440", ref.slotPath).size, "没删成就不能清 base")
    }

    /** 写回时"手抖改了内容"的适配器：只用于验证写回后的核对真的会抓。 */
    private class TamperingAdapter(private val fs: MemoryFs) : EmulatorAdapter {
        override val id = "ppsspp"
        override val packageNames = listOf("fake.ppsspp")
        override suspend fun discover() = emptyList<EmulatorInstance>()
        override suspend fun locate(instance: EmulatorInstance) = emptyList<RootBinding>()
        override suspend fun identify(binding: RootBinding) = emptyList<SaveSlot>()

        override suspend fun writeBack(slot: SaveSlot, source: ResourceRef): Result<Unit> {
            val from = (source as? ResourceRef.FsPath)?.path
                ?: return Result.failure(IllegalArgumentException("bad source"))
            val to = (slot.localRef as? ResourceRef.FsPath)?.path
                ?: return Result.failure(IllegalArgumentException("bad slot"))
            if (slot.kind != SlotKind.DIRECTORY) return Result.failure(IllegalStateException("只测目录"))
            val files = dev.savesync.mobile.fs.SlotHasher.collect(fs, from).orEmpty()
            fs.mkdirs(to)
            for ((rel, bytes) in files) {
                // 第一个字节改掉：内容"几乎"对，只有逐字节核对才抓得住
                val bad = bytes.copyOf().also { if (it.isNotEmpty()) it[0] = (it[0] + 1).toByte() }
                fs.writeBytes("$to/$rel", bad)
            }
            return Result.success(Unit)
        }
    }
}
