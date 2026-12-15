package dev.savesync.mobile.ui

import dev.savesync.mobile.domain.CloudConfig
import dev.savesync.mobile.domain.RootCapability
import dev.savesync.mobile.domain.SaveKind
import dev.savesync.mobile.domain.SlotKind
import dev.savesync.mobile.domain.SyncConfig
import dev.savesync.mobile.spi.BackendCapabilities
import dev.savesync.mobile.sync.LocalSnapshotRecord
import dev.savesync.mobile.testing.FakeAdapter
import dev.savesync.mobile.testing.FakeClock
import dev.savesync.mobile.testing.FakeRegistry
import dev.savesync.mobile.testing.MemoryBindingStore
import dev.savesync.mobile.testing.MemorySettingsStore
import dev.savesync.mobile.testing.MemorySnapshotStore
import dev.savesync.mobile.testing.MemoryStateStore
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
 * 主页数据装配：状态点与节奏带必须来自事实表，不能"乐观显示"。
 *
 * 重点咬住两条会骗人的：
 * - 只巡检没传输 → 不该显示"已同步"（`lastSuccessAt` 必须为空）
 * - 单模拟器同步后 → 不能把"上次全量"改写成刚刚
 */
class HomeRepositoryTest {

    private val now = 1_700_000_000_000L
    private val min = 60_000L

    private fun repo(
        bindings: MemoryBindingStore,
        states: MemoryStateStore = MemoryStateStore(),
        settings: MemorySettingsStore = MemorySettingsStore(),
        cloud: CloudConfig? = null,
        slots: List<dev.savesync.mobile.domain.SaveSlot> = emptyList(),
        snapshots: MemorySnapshotStore = MemorySnapshotStore(),
        notice: String? = null,
    ): HomeRepository {
        val adapter = FakeAdapter("ppsspp", slots = slots)
        adapter.notice = notice
        return HomeRepository(
            bindings = bindings,
            stateStore = states,
            settings = settings,
            adapters = FakeRegistry(listOf(adapter)),
            snapshots = snapshots,
            cloud = { cloud },
            clock = FakeClock(now),
            nameOf = { if (it == "ppsspp") "PPSSPP" else it },
        )
    }

    /** 造一行快照，证明这个根参与过同步（[RootRow.everSynced] 的唯一判据）。 */
    private fun snapshot(rootPath: String) = LocalSnapshotRecord(
        gameId = "psp:A",
        slotPath = "SAVEDATA/A",
        checksum = "abc",
        sizeBytes = 8,
        modifiedAt = now - min,
        slotKind = SlotKind.DIRECTORY,
        rootPath = rootPath,
    )

    private fun cfg() = CloudConfig(
        presetId = "other", baseUrl = "http://x", username = "u",
        capabilities = BackendCapabilities(), conditionalWrite = false,
        remoteCount = 12, connectedAt = now, conflictSlots = 2,
    )

    @Test
    fun `行内改要拿到绝对路径 而不是缩短后的显示路径`() = runBlocking<Unit> {
        val store = MemoryBindingStore().apply {
            activate(
                binding(
                    "ppsspp",
                    path = "/storage/emulated/0/Documents/PSP",
                    capability = RootCapability.READ_WRITE,
                ).copy(displayPath = "Documents/PSP"),
            )
        }
        val row = repo(
            store,
            slots = listOf(fileSlot("ppsspp", "psp:X", "SAVEDATA/X", "/a", size = 8, mtime = 1_000)),
        ).load().rows.single()

        // v1.38：显示也走绝对路径。短路径在 SD 卡 / 双开（emulated/10）下会指向不同位置
        // 却长得一模一样，用户没法判断"这是不是我那个目录"
        assertEquals("/storage/emulated/0/Documents/PSP", row.path, "显示的是绝对路径")
        assertEquals(
            "/storage/emulated/0/Documents/PSP",
            row.absolutePath,
            "填回输入框的必须是绝对路径，否则探针会以'要填绝对路径'拒绝——真机上撞过一次",
        )
    }

    @Test
    fun `没有绑定与云盘时不可就绪`() = runBlocking<Unit> {
        val data = repo(MemoryBindingStore()).load()
        assertFalse(data.cloudConfigured)
        assertEquals(0, data.confirmedRootCount)
        assertFalse(data.ready)
        assertTrue(data.rhythm(now).startsWith("尚未同步"))
    }

    @Test
    fun `只有云盘没有目录也不就绪`() = runBlocking<Unit> {
        val data = repo(MemoryBindingStore(), cloud = cfg()).load()
        assertTrue(data.cloudConfigured)
        assertEquals(12, data.remoteCount)
        // v1.76：冲突槽位数与份数同一时刻、同一次遍历得来，主页据此提示去恢复页挑一版
        assertEquals(2, data.conflictSlots)
        assertFalse(data.ready, "必须两个条件都满足")
    }

    @Test
    fun `可用根数出存档数且未同步为灰`() = runBlocking<Unit> {
        val b = MemoryBindingStore().apply { activate(binding("ppsspp", path = "/psp")) }
        val slot = fileSlot("ppsspp", "psp:A", "SAVEDATA/A", "/psp/SAVEDATA/A", 8, now - min, SlotKind.DIRECTORY)
        val data = repo(b, cloud = cfg(), slots = listOf(slot)).load()

        val row = data.rows.single()
        assertEquals(1, row.saveCount)
        assertEquals(RowState.NOT_SYNCED, row.state)
        assertEquals(1, data.confirmedRootCount)
        assertTrue(data.ready)
        assertNotNull(row.latestModifiedAt)
    }

    @Test
    fun `即时存档单独计数 不混进可同步的存档数`() = runBlocking<Unit> {
        // 真机原型：PPSSPP 显示"14 个存档"，其中 9 个是 .ppst 即时存档——
        // v1.45 起它们也上传（带架构/系统标签），但仍单独计数：首页的"游戏存档"说的是
        // 可无条件用的电池存档，混在一起用户拿去对"云端 N 份版本"永远对不上
        val b = MemoryBindingStore().apply { activate(binding("ppsspp", path = "/psp")) }
        val battery = listOf(
            fileSlot("ppsspp", "psp:A", "SAVEDATA/A", "/psp/SAVEDATA/A", 8, now, SlotKind.DIRECTORY),
            fileSlot("ppsspp", "psp:B", "SAVEDATA/B", "/psp/SAVEDATA/B", 8, now, SlotKind.DIRECTORY),
        )
        val states = (0..2).map { i ->
            fileSlot(
                "ppsspp", "psp:S$i", "PPSSPP_STATE/S$i.ppst", "/psp/PPSSPP_STATE/S$i.ppst",
                4, now, saveKind = SaveKind.STATE,
            )
        }
        val row = repo(b, cloud = cfg(), slots = battery + states).load().rows.single()

        assertEquals(5, row.saveCount, "总数仍是 5：即时存档也是真实存在的存档，不能从列表里抹掉")
        assertEquals(3, row.stateSaveCount, "其中 3 个是即时存档（单独计数）")
    }

    @Test
    fun `全量成功后为已同步且节奏带正常`() = runBlocking<Unit> {
        val b = MemoryBindingStore().apply { activate(binding("ppsspp", path = "/psp")) }
        val states = MemoryStateStore().apply {
            markSuccess("*", now - 12 * min, now - 13 * min)
            // 真实全量成功会给参与的模拟器各写一行；只有 '*' 那一行是 v1.19 之前的老数据
            markSuccess("ppsspp", now - 12 * min, now - 13 * min)
            markLocalCheck("*", now - 12 * min)
        }
        val data = repo(b, states, cloud = cfg()).load()
        assertEquals(RowState.SYNCED, data.rows.single().state)
        assertEquals(now - 12 * min, data.lastFullSuccessAt)
        assertTrue(data.rhythm(now).startsWith("上次同步 12 分钟前"))
    }

    @Test
    fun `老数据只有全量行 但根有快照 仍然算已同步`() = runBlocking<Unit> {
        // v1.19 之前的 sync_state 只有 '*' 一行。这类设备的卡片不能因为缺 per-emulator 行就变灰——
        // 快照表里有这个根的行，就证明它确实同步过（v1.68 收紧回落条件后要咬住这条兼容）
        val b = MemoryBindingStore().apply { activate(binding("ppsspp", path = "/psp")) }
        val states = MemoryStateStore().apply { markSuccess("*", now - 12 * min, now - 13 * min) }
        val snaps = MemorySnapshotStore().apply { upsert(snapshot("/psp")) }
        val data = repo(b, states, cloud = cfg(), snapshots = snaps).load()
        assertEquals(RowState.SYNCED, data.rows.single().state)
        assertTrue(data.rows.single().roots.single().everSynced)
    }

    @Test
    fun `新加的模拟器一次都没同步过 不借用上次全量冒充已同步`() = runBlocking<Unit> {
        // 真机撞到的场景：PPSSPP 同步成功过，用户随后新加一个自定义目录。
        // 新目录没有任何快照，却因为全局 '*' 有成功时间而顶着绿点——用户以为它在传，其实一次都没传
        val b = MemoryBindingStore().apply {
            activate(binding("ppsspp", path = "/psp"))
            activate(binding("custom:lab", rootKey = "root", path = "/sdcard/SyncLab"))
        }
        val states = MemoryStateStore().apply {
            markSuccess("*", now - 12 * min, now - 13 * min)
            markSuccess("ppsspp", now - 12 * min, now - 13 * min)
        }
        val snaps = MemorySnapshotStore().apply { upsert(snapshot("/psp")) }
        val data = repo(b, states, cloud = cfg(), snapshots = snaps).load()

        val custom = data.rows.single { it.emulatorId == "custom:lab" }
        assertEquals(RowState.NOT_SYNCED, custom.state, "从没参与过任何一轮同步，不能是绿点")
        assertFalse(custom.roots.single().everSynced)
        assertEquals(RowState.SYNCED, data.rows.single { it.emulatorId == "ppsspp" }.state, "老的那行不受影响")
    }

    @Test
    fun `多根里新加的那个标还没同步过 卡片仍是绿的`() = runBlocking<Unit> {
        // 绿点说的是"这台设备同步过"，不能因为新挂了一个根就把整张卡片按成灰的；
        // 但新根那一行必须自己说清楚——否则用户看到绿点就以为 states/ 也在传
        val b = MemoryBindingStore().apply {
            activate(binding("ppsspp", rootKey = "memstick", path = "/psp"))
            activate(binding("ppsspp", rootKey = "states", path = "/psp-states"))
        }
        val states = MemoryStateStore().apply { markSuccess("ppsspp", now - min, now - min) }
        val snaps = MemorySnapshotStore().apply { upsert(snapshot("/psp")) }
        val data = repo(b, states, cloud = cfg(), snapshots = snaps).load()

        val row = data.rows.single()
        assertEquals(RowState.SYNCED, row.state)
        assertTrue(row.roots.single { it.path == "/psp" }.everSynced)
        assertFalse(row.roots.single { it.path == "/psp-states" }.everSynced, "新挂的根还没传过东西")
    }

    @Test
    fun `扫不到的根说明挂在根上 不混进探针 note`() = runBlocking<Unit> {
        // v1.71：RetroArch 布局不符时这个根贡献 0 个槽位。只显示"0 个存档"会被读成
        // "我的档没了"——原因必须能看见；而且要走独立字段，不能塞进 note
        // （note 会被探针的 warning 顶掉，`ScanService.caveat` 那次教训）
        val b = MemoryBindingStore().apply { activate(binding("ppsspp", path = "/ra/states")) }
        val notice = "根下 44 个存档是平铺的，都没有采集"
        val data = repo(b, cloud = cfg(), notice = notice).load()

        val row = data.rows.single()
        assertEquals(notice, row.roots.single().layoutNotice)
        assertNull(row.note, "根级说明不是探针结论，别占那个字段")
    }

    @Test
    fun `单模拟器成功后不改写上次全量`() = runBlocking<Unit> {
        val b = MemoryBindingStore().apply { activate(binding("ppsspp", path = "/psp")) }
        val states = MemoryStateStore().apply {
            markSuccess("*", now - 3 * 60 * min, now - 3 * 60 * min)   // 上次全量 3 小时前
            markSuccess("ppsspp", now - 1 * min, now - 1 * min)        // 刚单同步
        }
        val data = repo(b, states, cloud = cfg()).load()
        assertEquals("PPSSPP", data.lastSingleName)
        assertTrue(data.rhythm(now).startsWith("PPSSPP 已同步"))
        assertTrue(data.rhythm(now).contains("上次全量 3 小时前"))
    }

    @Test
    fun `有待传数为黄`() = runBlocking<Unit> {
        val b = MemoryBindingStore().apply { activate(binding("ppsspp", path = "/psp")) }
        val states = MemoryStateStore().apply {
            markSuccess("*", now - min, now - min)
            setPending("ppsspp", 2, now)
        }
        val data = repo(b, states, cloud = cfg()).load()
        assertEquals(RowState.PENDING, data.rows.single().state)
        assertEquals(2, data.pendingDecisionTotal)
    }

    @Test
    fun `失败为红且节奏带报连不上`() = runBlocking<Unit> {
        val b = MemoryBindingStore().apply { activate(binding("ppsspp", path = "/psp")) }
        val states = MemoryStateStore().apply {
            markSuccess("*", now - 3 * 60 * min, now - 3 * 60 * min)
            // 真实协调器失败时 '*' 与 per-emulator 行都会写
            markFailure("*", now - min, "RECONCILE_FAILED", "GET /x → HTTP 503", now - min)
            markFailure("ppsspp", now - min, "RECONCILE_FAILED", "GET /x → HTTP 503", now - min)
        }
        val data = repo(b, states, cloud = cfg()).load()
        assertEquals(RowState.ERROR, data.rows.single().state)
        assertTrue(data.rhythm(now).contains("云盘连不上"))
    }

    @Test
    fun `失败之后单模拟器同步成功 主页不再说云盘连不上`() = runBlocking<Unit> {
        // 全量失败 → 之后单模拟器同步成功。链路显然通着，横幅不能还挂"云盘连不上"
        val b = MemoryBindingStore().apply { activate(binding("ppsspp", path = "/psp")) }
        val states = MemoryStateStore().apply {
            markSuccess("*", now - 3 * 60 * min, now - 3 * 60 * min)
            markFailure("*", now - 30 * min, "RECONCILE_FAILED", "Request timeout has expired", now - 30 * min)
            markSuccess("ppsspp", now - min, now - min)
        }
        val data = repo(b, states, cloud = cfg()).load()
        val rhythm = data.rhythm(now)
        assertTrue(!rhythm.contains("云盘连不上"), rhythm)
        assertTrue(rhythm.contains("PPSSPP"), rhythm)
    }

    @Test
    fun `只读根不算存档且为打不开`() = runBlocking<Unit> {
        val b = MemoryBindingStore().apply {
            activate(binding("ppsspp", path = "/psp", capability = RootCapability.READ_ONLY))
        }
        val slot = fileSlot("ppsspp", "psp:A", "SAVEDATA/A", "/psp/SAVEDATA/A", 8, now)
        val data = repo(b, cloud = cfg(), slots = listOf(slot)).load()
        val row = data.rows.single()
        assertEquals(0, row.saveCount, "只读根不跑 identify，否则会显示有存档却同步不了")
        // v0.54：没有可写根是 BROKEN（打不开），与"可写但还没同步过"的 NOT_SYNCED 分开
        assertEquals(RowState.BROKEN, row.state)
    }

    @Test
    fun `多 root 合并成一行`() = runBlocking<Unit> {
        val b = MemoryBindingStore().apply {
            activate(binding("ppsspp", rootKey = "memstick", path = "/psp"))
            activate(binding("ppsspp", rootKey = "sdcard", path = "/sdcard/PSP"))
        }
        val data = repo(b, cloud = cfg()).load()
        assertEquals(1, data.rows.size)
        assertEquals(2, data.rows.single().rootCount)
        assertEquals(2, data.confirmedRootCount)
    }

    @Test
    fun `总闸关闭时节奏带明说`() = runBlocking<Unit> {
        val b = MemoryBindingStore().apply { activate(binding("ppsspp", path = "/psp")) }
        val states = MemoryStateStore().apply { markSuccess("*", now - 5 * min, now - 5 * min) }
        val data = repo(b, states, settings = MemorySettingsStore(auto = false), cloud = cfg()).load()
        assertTrue(data.rhythm(now).endsWith("自动同步已关闭"))
        assertNull(data.lastSingleName)
    }

    // ── v1.21：确认过但已经坏掉的根 ─────────────────────────────────────────

    @Test
    fun `确认过但写不进去 标为需要重新确认且不就绪`() = runBlocking<Unit> {
        val b = MemoryBindingStore().apply {
            activate(
                binding("ppsspp", path = "/psp", capability = RootCapability.INVALID)
                    .copy(note = "无法访问 /psp（权限不足）")
            )
        }
        val data = repo(b, cloud = cfg()).load()

        val row = data.rows.single()
        assertTrue(row.needsReconfirm, "有 ACTIVE 行却写不进去 = 坏了，不是'从没同步过'")
        assertEquals("/psp", data.brokenRoots.single().path)
        assertEquals("无法访问 /psp（权限不足）", row.note, "原因要原样透出给横幅")
        assertFalse(data.hasWritableRoot)
        assertFalse(data.ready, "一个都写不进去时同步按钮必须置灰，否则点了也是空跑")
    }

    @Test
    fun `只有一个根坏掉时仍可就绪 但坏根要报出来`() = runBlocking<Unit> {
        val b = MemoryBindingStore().apply {
            activate(binding("ppsspp", path = "/psp"))
            activate(
                binding("retroarch", rootKey = "saves", path = "/ra", capability = RootCapability.INVALID)
                    .copy(note = "目录不存在")
            )
        }
        val data = repo(b, cloud = cfg()).load()

        assertEquals(2, data.rows.size)
        assertEquals(1, data.brokenRoots.size)
        assertEquals("retroarch", data.brokenRoots.single().displayName)
        assertTrue(data.hasWritableRoot)
        assertTrue(data.ready, "还有一个好根，不该拦着不让同步")
    }

    @Test
    fun `同一个模拟器两个根 只坏一个时也要报出来`() = runBlocking<Unit> {
        // v1.46 的现实形态：RetroArch 的 saves/ 好好的，states/ 被删了。
        // 按模拟器粒度判"整行坏了"会把这条吞掉——即时存档从此静默不同步，卡片仍写着已同步
        val b = MemoryBindingStore().apply {
            activate(binding("retroarch", rootKey = "saves", path = "/ra/saves"))
            activate(
                binding("retroarch", rootKey = "states", path = "/ra/states", capability = RootCapability.INVALID)
                    .copy(note = "目录不存在或无法访问")
            )
        }
        val data = repo(b, cloud = cfg()).load()

        val row = data.rows.single()
        assertFalse(row.needsReconfirm, "还有一个根能写，同步照样能跑")
        assertEquals(2, row.roots.size)
        assertEquals(listOf("游戏存档", "即时存档"), row.roots.map { it.label }, "多根时每行要标用途")
        assertEquals(listOf(true, false), row.roots.map { it.writable })
        assertEquals("/ra/states", data.brokenRoots.single().path)
        assertEquals("即时存档", data.brokenRoots.single().label)
        assertTrue(data.hasWritableRoot)
    }

    // ── v1.28：设置页"各模拟器"开关 ─────────────────────────────────────────

    @Test
    fun `关掉某个模拟器的自动同步 只影响意愿集合 不改行的事实状态`() = runBlocking<Unit> {
        val b = MemoryBindingStore().apply { activate(binding("ppsspp", path = "/psp")) }
        val data = repo(b, settings = MemorySettingsStore(disabled = setOf("retroarch")), cloud = cfg()).load()

        assertEquals(setOf("retroarch"), data.disabledEmulatorIds, "设置页开关要能读到库里真实的禁用集合")
        // 两条底线：关掉自动同步 ≠ 从这个模拟器列表里消失；也 ≠ 状态点变成"出错"
        assertEquals(1, data.rows.size)
        assertEquals("ppsspp", data.rows.single().emulatorId)
        assertEquals(RowState.NOT_SYNCED, data.rows.single().state, "意愿开关不参与事实状态判定")
    }
}
