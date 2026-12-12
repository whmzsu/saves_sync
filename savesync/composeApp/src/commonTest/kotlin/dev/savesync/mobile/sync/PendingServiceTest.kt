package dev.savesync.mobile.sync

import dev.savesync.mobile.domain.RootBinding
import dev.savesync.mobile.domain.RootCapability
import dev.savesync.mobile.domain.RootSource
import dev.savesync.mobile.domain.SaveVersion
import dev.savesync.mobile.domain.SlotKind
import dev.savesync.mobile.testing.MemoryBindingStore
import dev.savesync.mobile.testing.MemoryFs
import dev.savesync.mobile.testing.MemorySnapshotStore
import dev.savesync.mobile.testing.MemoryStateStore
import dev.savesync.mobile.testing.MemoryVersionStore
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 待确认删除（v1.67）。
 *
 * 这一页最容易出的几个错都在数据层，所以先在这里咬住：
 * 1. 口径必须是"适配器还认不认得"，不是"文件在不在"——真机第一版写错，主页说 2 个、
 *    点进去说 0 个（那两条 `.sav` 文件还在，只是配对的 ROM 被移走了）；
 * 2. 把**还认得出**的槽位列成待确认（用户会清掉一条正在同步的记录）；
 * 3. 把云端的"不知道"当成"没有"（断网时清掉唯一一份云端副本的索引）。
 */
class PendingServiceTest {

    private val root = "/sdcard/Roms/NDS"

    private fun binding(
        emulatorId: String = "melonds",
        path: String = root,
        capability: RootCapability = RootCapability.READ_WRITE,
        customLabel: String? = null,
    ) = RootBinding(
        emulatorId = emulatorId,
        rootKey = "roms",
        path = path,
        displayPath = path,
        source = RootSource.USER_SELECTED,
        capability = capability,
        customLabel = customLabel,
    )

    private fun snapshot(slotPath: String, gameId: String = "melonds") = LocalSnapshotRecord(
        gameId = gameId,
        slotPath = slotPath,
        checksum = "ck-$slotPath",
        sizeBytes = 4096,
        modifiedAt = 1_000,
        slotKind = SlotKind.FILE,
        rootPath = root,
        sampledAt = 1_000,
    )

    /** `activate` 是 suspend，所以不能在 `apply {}` 里调——统一从这里建。 */
    private suspend fun storeOf(vararg rows: RootBinding): MemoryBindingStore {
        val store = MemoryBindingStore()
        rows.forEach { store.activate(it) }
        return store
    }

    private fun service(
        fs: MemoryFs,
        snapshots: MemorySnapshotStore,
        bindings: MemoryBindingStore,
        versions: MemoryVersionStore = MemoryVersionStore(),
        state: MemoryStateStore = MemoryStateStore(),
        current: Set<String> = emptySet(),
        currentKeys: suspend (RootBinding) -> Set<String> = { current },
        cloud: CloudVersionCounter? = CloudVersionCounter { _, _ -> Result.success(0) },
    ) = PendingService(
        bindings = bindings,
        snapshots = snapshots,
        versions = versions,
        stateStore = state,
        fs = fs,
        currentKeys = currentKeys,
        cloud = cloud,
    )

    private fun keyOf(slotPath: String, gameId: String = "melonds") =
        PendingEntry.keyOf(gameId, slotPath)

    @Test
    fun `还认得出的槽位不算待确认`() = runBlocking {
        val fs = MemoryFs().mkdir(root).writeText("$root/魂斗罗4.sav", "x")
        val snapshots = MemorySnapshotStore()
        snapshots.upsert(snapshot("魂斗罗4.sav"))
        val bindings = storeOf(binding())

        val report = service(fs, snapshots, bindings, current = setOf(keyOf("魂斗罗4.sav"))).load()

        assertTrue(report.entries.isEmpty(), "适配器认得出来就不该出现在待确认里")
        assertTrue(report.missingRoots.isEmpty())
        assertTrue(report.allGoneRoots.isEmpty())
    }

    @Test
    fun `认不出且云端没有版本 可以清理记录`() = runBlocking {
        val fs = MemoryFs().mkdir(root) // 目录在，档没了
        val snapshots = MemorySnapshotStore()
        snapshots.upsert(snapshot("生化危机 死寂.sav"))
        val bindings = storeOf(binding())

        val report = service(fs, snapshots, bindings).load()

        assertEquals(1, report.entries.size)
        val e = report.entries.single()
        assertEquals("生化危机 死寂.sav", e.displayName)
        assertEquals(0, e.cloudVersions)
        assertFalse(e.filePresent)
        assertTrue(e.canClearRecord, "云端也没版本 → 只剩记录，可以清")
        assertFalse(e.hasCloudCopy)
        assertEquals(listOf(e), report.clearableRecords)
    }

    @Test
    fun `文件还在但认不出 不能对用户说本地已删除`() = runBlocking {
        val fs = MemoryFs().mkdir(root).writeText("$root/魂斗罗4.sav", "x")
        val snapshots = MemorySnapshotStore()
        snapshots.upsert(snapshot("魂斗罗4.sav"))
        val bindings = storeOf(binding())

        // 文件在盘上，但适配器不认（真实成因：ROM 被移走，`.sav` 还在）
        val report = service(fs, snapshots, bindings, current = emptySet()).load()

        val e = report.entries.single()
        assertTrue(e.filePresent, "界面要靠这个字段把文案从「已删除」改成「认不出」")
    }

    @Test
    fun `云端有版本时只能恢复 不给清理`() = runBlocking {
        val fs = MemoryFs().mkdir(root)
        val snapshots = MemorySnapshotStore()
        snapshots.upsert(snapshot("魂斗罗4.sav"))
        val bindings = storeOf(binding())

        val report = service(
            fs, snapshots, bindings,
            cloud = CloudVersionCounter { _, _ -> Result.success(3) },
        ).load()

        val e = report.entries.single()
        assertTrue(e.hasCloudCopy)
        assertFalse(e.canClearRecord, "云端还有 3 版：清记录等于放弃恢复，不能给这个入口")
        assertTrue(report.clearableRecords.isEmpty())
    }

    @Test
    fun `文件还在且云端有版本时 仍然可以清理记录 但不能恢复`() = runBlocking {
        val fs = MemoryFs().mkdir(root).writeText("$root/034.sav", "x")
        val snapshots = MemorySnapshotStore()
        snapshots.upsert(snapshot("034.sav"))
        val bindings = storeOf(binding())

        val report = service(
            fs, snapshots, bindings,
            current = emptySet(),
            cloud = CloudVersionCounter { _, _ -> Result.success(2) },
        ).load()

        val e = report.entries.single()
        assertTrue(e.filePresent && e.hasCloudCopy)
        assertFalse(e.canRestore, "文件还在时恢复没有意义：问题不是内容不符，是这个槽位不被认得")
        assertTrue(e.canClearRecord, "文件在盘上、云端版本另存，清记录不碰任何一边，得给出路")
    }

    @Test
    fun `文件不在且云端版本未知时不许清记录`() = runBlocking {
        val fs = MemoryFs().mkdir(root)
        val snapshots = MemorySnapshotStore()
        snapshots.upsert(snapshot("034.sav"))
        val bindings = storeOf(binding())

        val e = service(
            fs, snapshots, bindings,
            cloud = CloudVersionCounter { _, _ -> Result.failure(IllegalStateException("断网")) },
        ).load().entries.single()

        assertFalse(e.canRestore)
        assertFalse(e.canClearRecord, "断网时清掉，可能是唯一一份云端副本的索引")
    }

    @Test
    fun `云端查不到时版本数是未知 不是 0`() = runBlocking {
        val fs = MemoryFs().mkdir(root)
        val snapshots = MemorySnapshotStore()
        snapshots.upsert(snapshot("魂斗罗4.sav"))
        val bindings = storeOf(binding())

        val report = service(
            fs, snapshots, bindings,
            cloud = CloudVersionCounter { _, _ -> Result.failure(IllegalStateException("超时")) },
        ).load()

        val e = report.entries.single()
        assertEquals(-1, e.cloudVersions, "断网不能写成 0——那正好是允许清理的前提")
        assertFalse(e.canClearRecord)
    }

    @Test
    fun `云盘没连时整页仍可列出 但都不可清理`() = runBlocking {
        val fs = MemoryFs().mkdir(root)
        val snapshots = MemorySnapshotStore()
        snapshots.upsert(snapshot("魂斗罗4.sav"))
        val bindings = storeOf(binding())

        val report = service(fs, snapshots, bindings, cloud = null).load()

        assertEquals(1, report.entries.size)
        assertFalse(report.cloudAvailable)
        assertTrue(report.clearableRecords.isEmpty())
    }

    @Test
    fun `根目录打不开时只报目录 不列条目`() = runBlocking {
        val fs = MemoryFs() // 根本没有这个目录
        val snapshots = MemorySnapshotStore()
        snapshots.upsert(snapshot("魂斗罗4.sav"))
        val bindings = storeOf(binding())

        val report = service(fs, snapshots, bindings).load()

        assertTrue(report.entries.isEmpty(), "根都读不到，逐条列出来只会被误清")
        assertEquals(listOf(root), report.missingRoots)
    }

    @Test
    fun `绑定被降级成不可写时同样按打不开处理`() = runBlocking {
        val fs = MemoryFs().mkdir(root)
        val snapshots = MemorySnapshotStore()
        snapshots.upsert(snapshot("魂斗罗4.sav"))
        val bindings = storeOf(binding(capability = RootCapability.UNKNOWN))

        val report = service(fs, snapshots, bindings).load()

        assertTrue(report.entries.isEmpty())
        assertEquals(listOf(root), report.missingRoots)
    }

    @Test
    fun `适配器认不出这个根时不列条目`() = runBlocking {
        val fs = MemoryFs().mkdir(root)
        val snapshots = MemorySnapshotStore()
        snapshots.upsert(snapshot("魂斗罗4.sav"))
        val bindings = storeOf(binding())

        val report = service(
            fs, snapshots, bindings,
            currentKeys = { throw IllegalStateException("读不了") },
        ).load()

        assertTrue(report.entries.isEmpty())
        assertEquals(listOf(root), report.missingRoots)
    }

    @Test
    fun `整个根下的存档全认不出时单独标出来`() = runBlocking {
        val fs = MemoryFs().mkdir(root)
        val snapshots = MemorySnapshotStore()
        snapshots.upsert(snapshot("A.sav"))
        snapshots.upsert(snapshot("B.sav"))
        val bindings = storeOf(binding())

        val report = service(fs, snapshots, bindings, current = emptySet()).load()

        // 典型成因不是删档，而是 melonDS 关掉 "Save next to ROM file" 之类
        assertEquals(listOf(root), report.allGoneRoots)
        assertEquals(2, report.entries.size, "仍要列出来，但界面得先拦一道")
    }

    @Test
    fun `只消失一部分时不算整批消失`() = runBlocking {
        val fs = MemoryFs().mkdir(root)
        val snapshots = MemorySnapshotStore()
        snapshots.upsert(snapshot("A.sav"))
        snapshots.upsert(snapshot("B.sav"))
        val bindings = storeOf(binding())

        val report = service(fs, snapshots, bindings, current = setOf(keyOf("A.sav"))).load()

        assertTrue(report.allGoneRoots.isEmpty())
        assertEquals(listOf("B.sav"), report.entries.map { it.displayName })
    }

    @Test
    fun `单槽位根删掉唯一存档时不算整批消失 也不能显示占位名 root`() = runBlocking {
        val fs = MemoryFs().mkdir(root)
        val snapshots = MemorySnapshotStore()
        // 自定义目录：整个目录就是一个 DIRECTORY 槽位，slotPath 是占位符 "root"
        snapshots.upsert(
            LocalSnapshotRecord(
                gameId = "custom:SyncLab",
                slotPath = "root",
                checksum = "ck",
                sizeBytes = 4096,
                modifiedAt = 1_000,
                slotKind = SlotKind.DIRECTORY,
                rootPath = root,
                sampledAt = 1_000,
            )
        )
        val bindings = storeOf(binding(emulatorId = "custom:SyncLab", customLabel = "SyncLab"))

        val report = service(fs, snapshots, bindings, current = emptySet()).load()

        assertTrue(
            report.allGoneRoots.isEmpty(),
            "1/1 全灭对单槽位根是正常删档，不该弹「整批消失」横幅（会和下面的条目自相矛盾）",
        )
        assertEquals(1, report.entries.size)
        assertEquals("NDS（整个目录）", report.entries.single().displayName, "占位符 root 要换成目录名")
    }

    @Test
    fun `清理只删快照行 并把待确认数重算到 0`() = runBlocking {
        val fs = MemoryFs().mkdir(root).writeText("$root/还有的.sav", "x")
        val snapshots = MemorySnapshotStore()
        snapshots.upsert(snapshot("魂斗罗4.sav"))
        snapshots.upsert(snapshot("还有的.sav"))
        val bindings = storeOf(binding())
        val state = MemoryStateStore()
        state.setPending("melonds", 2, 1_000)
        val svc = service(
            fs, snapshots, bindings, state = state,
            current = setOf(keyOf("还有的.sav")),
        )

        val entry = svc.load().entries.single()
        svc.clear(entry, now = 2_000)

        assertEquals(null, snapshots.bySlot("melonds", "魂斗罗4.sav"), "记录要真的没了")
        assertEquals(0, state.get("melonds").pendingCount, "主页那个数字必须跟着归零")
        // 另一个槽位仍然认得出，不受影响
        assertEquals("x", fs.files["$root/还有的.sav"]?.decodeToString())
    }

    @Test
    fun `批量清理后剩余条数按模拟器分别记`() = runBlocking {
        val fs = MemoryFs().mkdir(root)
        val snapshots = MemorySnapshotStore()
        snapshots.upsert(snapshot("A.sav"))
        snapshots.upsert(snapshot("B.sav"))
        val bindings = storeOf(binding())
        val state = MemoryStateStore()
        val svc = service(fs, snapshots, bindings, state = state)

        svc.clearAll(svc.load().entries.take(1), now = 2_000)

        assertEquals(1, state.get("melonds").pendingCount, "清掉一条还剩一条")
        assertEquals(1, snapshots.all().size)
    }

    @Test
    fun `countOf 不查云端`() = runBlocking {
        val fs = MemoryFs().mkdir(root)
        val snapshots = MemorySnapshotStore()
        snapshots.upsert(snapshot("A.sav"))
        val bindings = storeOf(binding())
        val svc = service(
            fs, snapshots, bindings,
            cloud = CloudVersionCounter { _, _ -> throw IllegalStateException("清理后重算不该走网络") },
        )

        assertEquals(1, svc.countOf("melonds"))
    }

    @Test
    fun `整目录自定义根的槽位退回目录名`() = runBlocking {
        val dir = "/sdcard/MySaves"
        val fs = MemoryFs().mkdir(dir) // 目录还在，但认不出是存档
        val snapshots = MemorySnapshotStore()
        snapshots.upsert(
            LocalSnapshotRecord(
                gameId = "custom:战棋",
                slotPath = "",
                checksum = "ck",
                sizeBytes = 1,
                modifiedAt = 1,
                slotKind = SlotKind.DIRECTORY,
                rootPath = dir,
                sampledAt = 1,
            )
        )
        val bindings = storeOf(
            RootBinding(
                emulatorId = "custom:战棋",
                rootKey = "dir",
                path = dir,
                displayPath = dir,
                source = RootSource.USER_SELECTED,
                capability = RootCapability.READ_WRITE,
                customLabel = "战棋",
            )
        )

        val e = service(fs, snapshots, bindings).load().entries.single()

        assertEquals("MySaves（整个目录）", e.displayName, "slotPath 为空 → 显示目录名，不能是空标题")
        assertEquals("战棋", e.emulatorName)
    }

    @Test
    fun `上次同步时刻来自版本表`() = runBlocking {
        val fs = MemoryFs().mkdir(root)
        val snapshots = MemorySnapshotStore()
        snapshots.upsert(snapshot("A.sav"))
        val versions = MemoryVersionStore()
        versions.insert(
            SaveVersion(
                versionKey = "v1",
                gameId = "melonds",
                slotPath = "A.sav",
                checksum = "ck",
                uploadedAt = 1_700_000_000_000L,
                deviceId = "d1234567",
                slotKind = SlotKind.FILE,
            )
        )
        val bindings = storeOf(binding())

        val e = service(fs, snapshots, bindings, versions = versions).load().entries.single()

        assertEquals(1_700_000_000_000L, e.lastSyncedAt)
    }
}
