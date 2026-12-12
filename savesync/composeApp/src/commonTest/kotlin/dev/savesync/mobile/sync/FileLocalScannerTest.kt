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
        assertEquals(UncheckedCause.NOT_WRITABLE, r.cause, "不可写不是'目录不见了'，不许触发降级")
    }

    @Test
    fun `已降级的根 回放库里存的原因而不是笼统写成不可写`() = runBlocking {
        val f = fixture()
        val degraded = b.copy(capability = RootCapability.INVALID, note = "目录不存在或无法访问")
        val r = f.scanner().scan(degraded)
        assertEquals(
            "目录不存在或无法访问",
            r.uncheckedReason,
            "降级是我们自己写的，note 里有用户看得懂的原话，不能被'不可写'盖掉",
        )
        assertEquals(UncheckedCause.NOT_WRITABLE, r.cause)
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
        assertEquals("$root/GONE 不存在（被删、改名，或存储卡没插）", r.uncheckedReason)
        assertEquals(UncheckedCause.UNREACHABLE, r.cause, "这一类才该把库里那行降级")
    }

    @Test
    fun `根被换成同名文件 原因要说出这一点`() = runBlocking {
        val f = fixture()
        // 真机上最常见的一种坏法：目录被删掉，同名的空文件被建出来（v1.23 实测现场）
        f.fs.files[root] = "broken".encodeToByteArray()
        val r = f.scanner().scan(b)
        assertTrue(r.unchecked)
        assertEquals(UncheckedCause.UNREACHABLE, r.cause)
        assertEquals(
            "$root 是一个文件，不是目录",
            r.uncheckedReason,
            "笼统写'无法访问'，用户看着目录就在那儿，只会去查云盘和网络",
        )
    }

    @Test
    fun `没有对应适配器 返回未检查`() = runBlocking {
        val f = fixture()
        f.addSlot("SAVEDATA/A/DATA.BIN", "A", "x", 1_700_000_000_000L)
        val r = f.scanner().scan(b.copy(emulatorId = "unknown"))
        assertFalse(r.changed)
        assertTrue(r.unchecked)
        assertEquals("没有对应的模拟器适配器", r.uncheckedReason)
        assertEquals(
            UncheckedCause.NO_ADAPTER,
            r.cause,
            "适配器没注册是配置问题，绝不能因此把用户的存档目录标记成坏的",
        )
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
    fun `整目录根删掉唯一存档 判 changed`() = runBlocking {
        val f = fixture()
        // 整目录槽位：快照里 1 条，这次一个槽位都没有（目录空了或者整个删了）
        f.snapshots.upsert(
            LocalSnapshotRecord("custom:Lab", "root", "x", 1, 1, SlotKind.DIRECTORY, root)
        )
        assertTrue(
            f.scanner().scan(b).changed,
            "1/1=100% 走比例熔断会让删档永久静默（M34 双机实测：主页显示已同步、待确认页一条都没有）",
        )
    }

    @Test
    fun `两个槽位的根删掉一个 判 changed`() = runBlocking {
        val f = fixture()
        repeat(2) { i ->
            f.snapshots.upsert(
                LocalSnapshotRecord("psp:G$i", "SAVEDATA/G$i/DATA.BIN", "x", 1, 1, SlotKind.FILE, root)
            )
        }
        f.addSlot("SAVEDATA/G1/DATA.BIN", "G1", "y", 1_699_999_990_000L)
        // 剩下的那个与 base 一致 → 只有"消失"这一件事能让 changed 为真
        f.versions.insert(version("v1", "psp:G1", "SAVEDATA/G1/DATA.BIN", f.ck("y"), 1_699_999_995_000L))
        assertTrue(f.scanner().scan(b).changed, "2 个里删 1 个（50%）也是真删，别按比例挡掉")
    }

    @Test
    fun `两个槽位的根全没了 仍按熔断挡住`() = runBlocking {
        val f = fixture()
        repeat(2) { i ->
            f.snapshots.upsert(
                LocalSnapshotRecord("psp:G$i", "SAVEDATA/G$i/DATA.BIN", "x", 1, 1, SlotKind.FILE, root)
            )
        }
        assertFalse(f.scanner().scan(b).changed, "整根清空更像清卡/换机，继续挡")
    }

    @Test
    fun `批量消失 触发熔断 不当成删除`() = runBlocking {        val f = fixture()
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
