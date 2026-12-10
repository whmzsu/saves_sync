package dev.savesync.mobile.sync

import dev.savesync.mobile.domain.RootCapability
import dev.savesync.mobile.domain.SlotKind
import dev.savesync.mobile.domain.VersionState
import dev.savesync.mobile.testing.FakeAdapter
import dev.savesync.mobile.testing.FakeClock
import dev.savesync.mobile.testing.FakeRegistry
import dev.savesync.mobile.testing.MemoryFs
import dev.savesync.mobile.testing.MemorySnapshotStore
import dev.savesync.mobile.testing.MemoryVersionStore
import dev.savesync.mobile.testing.binding
import dev.savesync.mobile.testing.fileSlot
import dev.savesync.mobile.testing.version
import dev.savesync.mobile.util.sha256Hex
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 本地巡检判据（§5.1.3 / §5.2.1）。
 *
 * 这些用例的价值在于：写错了**不会崩**，只会"看起来很平静地漏同步"或"平静地删掉存档"，
 * 所以必须用纯逻辑把它们钉死。
 */
class FileLocalScannerTest {

    private val root = "/sdcard/Documents/PSP"
    private val b = binding("ppsspp", path = root)

    private fun fixture(now: Long = 1_700_000_000_000L): Fixture {
        val fs = MemoryFs().mkdir(root)
        val adapter = FakeAdapter("ppsspp")
        val registry = FakeRegistry(listOf(adapter))
        return Fixture(fs, adapter, registry, now)
    }

    private inner class Fixture(
        val fs: MemoryFs,
        val adapter: FakeAdapter,
        val registry: FakeRegistry,
        now: Long,
    ) {
        val clock = FakeClock(now)
        val snapshots = MemorySnapshotStore()
        val versions = MemoryVersionStore()
        fun scanner() = FileLocalScanner(registry, fs, snapshots, versions, clock, stabilityWindowMs = 8_000L)

        /** 放一个文件进 fs，并让适配器报出这个槽位。 */
        fun addSlot(rel: String, name: String, content: String, mtime: Long): String {
            val abs = "$root/$rel"
            fs.write(abs, content.encodeToByteArray(), mtime)
            val slot = fileSlot(
                emulatorId = "ppsspp",
                gameId = "psp:$name",
                relativePath = rel,
                absPath = abs,
                size = content.encodeToByteArray().size.toLong(),
                mtime = mtime,
            )
            adapter.slots = adapter.slots + slot
            return abs
        }

        fun ck(content: String) = sha256Hex(content.encodeToByteArray())
    }

    @Test
    fun `只读根 返回未检查并说明原因`() = runBlocking {
        val f = fixture()
        f.addSlot("SAVEDATA/A/DATA.BIN", "A", "x", 1_700_000_000_000L)
        val r = f.scanner().scan(b.copy(capability = RootCapability.READ_ONLY))
        assertFalse(r.changed)
        assertEquals(0, r.slotCount)
        assertTrue(r.unchecked, "只读根等于没检查，不能混进'无变化'")
        assertEquals("目录不可写", r.uncheckedReason)
    }

    @Test
    fun `根不可达 返回未检查并说明原因`() = runBlocking {
        val f = fixture()
        // 快照里有过一个槽位，但这次根路径不存在
        f.snapshots.upsert(
            LocalSnapshotRecord("psp:A", "SAVEDATA/A/DATA.BIN", "old", 1, 1, SlotKind.FILE, "$root/GONE")
        )
        val gone = b.copy(path = "$root/GONE")
        val r = f.scanner().scan(gone)
        assertFalse(r.changed, "根不可达绝不能判成删除——这是第一个毁档路径")
        assertTrue(r.unchecked)
        assertEquals("目录不存在或无法访问", r.uncheckedReason)
    }

    @Test
    fun `没有对应适配器 返回未检查`() = runBlocking {
        val f = fixture()
        f.addSlot("SAVEDATA/A/DATA.BIN", "A", "x", 1_700_000_000_000L)
        val r = f.scanner().scan(b.copy(emulatorId = "unknown"))
        assertFalse(r.changed)
        assertTrue(r.unchecked)
        assertEquals("没有对应的模拟器适配器", r.uncheckedReason)
    }

    @Test
    fun `正常读到的根标记为已检查`() = runBlocking {
        val f = fixture()
        f.addSlot("SAVEDATA/A/DATA.BIN", "A", "hello", 1_699_999_990_000L)
        val r = f.scanner().scan(b)
        assertFalse(r.unchecked, "读到内容就不该带原因——否则结果页会说'打不开'")
        assertEquals(null, r.uncheckedReason)
    }

    @Test
    fun `新存档 base 为空 changed`() = runBlocking {
        val f = fixture()
        f.addSlot("SAVEDATA/A/DATA.BIN", "A", "hello", 1_699_999_990_000L)
        val r = f.scanner().scan(b)
        assertTrue(r.changed)
        assertEquals(1, r.slotCount)
        // 快照已写入
        assertEquals(f.ck("hello"), f.snapshots.bySlot("psp:A", "SAVEDATA/A/DATA.BIN")!!.checksum)
    }

    @Test
    fun `与 base 一致 changed 为 false`() = runBlocking {
        val f = fixture()
        f.addSlot("SAVEDATA/A/DATA.BIN", "A", "hello", 1_699_999_990_000L)
        f.versions.insert(version("v1", "psp:A", "SAVEDATA/A/DATA.BIN", f.ck("hello"), 1_699_999_995_000L))
        val r = f.scanner().scan(b)
        assertFalse(r.changed, "本地与上次同步版本一致：不该联网")
    }

    @Test
    fun `与 base 不同 changed 为 true`() = runBlocking {
        val f = fixture()
        f.addSlot("SAVEDATA/A/DATA.BIN", "A", "hello2", 1_699_999_990_000L)
        f.versions.insert(version("v1", "psp:A", "SAVEDATA/A/DATA.BIN", f.ck("hello"), 1_699_999_995_000L))
        assertTrue(f.scanner().scan(b).changed)
    }

    @Test
    fun `base 是墓碑但本地有文件 视为改过 要上传`() = runBlocking {
        val f = fixture()
        f.addSlot("SAVEDATA/A/DATA.BIN", "A", "restored", 1_699_999_990_000L)
        f.versions.insert(
            version("v1", "psp:A", "SAVEDATA/A/DATA.BIN", f.ck("restored"), 1_699_999_995_000L, state = VersionState.DELETED)
        )
        assertTrue(f.scanner().scan(b).changed, "用户恢复了本地档 → 必须走上传并清墓碑（#16）")
    }

    @Test
    fun `文件刚写过 判不稳定`() = runBlocking {
        val now = 1_700_000_000_000L
        val f = fixture(now)
        f.addSlot("SAVEDATA/A/DATA.BIN", "A", "x", now - 1_000L) // 1 秒前还在写
        assertFalse(f.scanner().scan(b).stable)
    }

    @Test
    fun `文件龄期足够 判稳定`() = runBlocking {
        val now = 1_700_000_000_000L
        val f = fixture(now)
        f.addSlot("SAVEDATA/A/DATA.BIN", "A", "x", now - 60_000L)
        assertTrue(f.scanner().scan(b).stable)
    }

    @Test
    fun `便宜路径 元数据没变时复用快照 checksum 不重读文件`() = runBlocking {
        val now = 1_700_000_000_000L
        val f = fixture(now)
        val abs = f.addSlot("SAVEDATA/A/DATA.BIN", "A", "hello", now - 60_000L)
        f.versions.insert(version("v1", "psp:A", "SAVEDATA/A/DATA.BIN", f.ck("hello"), now - 59_000L))
        // 第一次扫描写入快照
        f.scanner().scan(b)
        // 之后把文件内容换掉但**保持 mtime/size 不变**，模拟"快照命中就不该重读"
        f.fs.files[abs] = "HELLO".encodeToByteArray() // 同 size，mtime 不动（直接改 map 不经 write）
        val r = f.scanner().scan(b)
        assertEquals(f.ck("hello"), f.snapshots.bySlot("psp:A", "SAVEDATA/A/DATA.BIN")!!.checksum,
            "元数据命中就复用旧 checksum，说明没重读（真机上省掉整文件读）")
        assertFalse(r.changed)
    }

    @Test
    fun `少量消失 判 changed`() = runBlocking {
        val f = fixture()
        // 快照里有一条，但适配器这次不报它（文件被删）
        f.snapshots.upsert(
            LocalSnapshotRecord("psp:A", "SAVEDATA/A/DATA.BIN", "x", 1, 1, SlotKind.FILE, root)
        )
        f.addSlot("SAVEDATA/B/DATA.BIN", "B", "y", 1_699_999_990_000L)
        assertTrue(f.scanner().scan(b).changed, "少量消失要进对账，交给删除确认流程")
    }

    @Test
    fun `批量消失 触发熔断 不当成删除`() = runBlocking {
        val f = fixture()
        // 快照里 20 条，这次全都没有 → 像换机/清卡
        repeat(20) { i ->
            f.snapshots.upsert(
                LocalSnapshotRecord("psp:G$i", "SAVEDATA/G$i/DATA.BIN", "x", 1, 1, SlotKind.FILE, root)
            )
        }
        val r = f.scanner().scan(b)
        assertFalse(r.changed, "一次消失 20 个 → 熔断，绝不判成删除（§5.2.1 熔断 2）")
    }

    @Test
    fun `目录型槽位按目录聚合 checksum`() = runBlocking {
        val f = fixture()
        f.fs.write("$root/SAVEDATA/C/PARAM.SFO", "sfo".encodeToByteArray(), 1_699_999_990_000L)
        f.fs.write("$root/SAVEDATA/C/DATA.BIN", "bin".encodeToByteArray(), 1_699_999_990_000L)
        f.adapter.slots = listOf(
            fileSlot("ppsspp", "psp:C", "SAVEDATA/C", "$root/SAVEDATA/C", 6, 1_699_999_990_000L, SlotKind.DIRECTORY)
        )
        assertTrue(f.scanner().scan(b).changed)
        val ck = f.snapshots.bySlot("psp:C", "SAVEDATA/C")!!.checksum
        assertEquals(64, ck.length, "目录型也应产出完整 sha256")
    }
}
