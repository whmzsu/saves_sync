package dev.savesync.mobile.emulator

import dev.savesync.mobile.domain.ResourceRef
import dev.savesync.mobile.domain.RootBinding
import dev.savesync.mobile.domain.RootCapability
import dev.savesync.mobile.domain.RootSource
import dev.savesync.mobile.domain.SaveKind
import dev.savesync.mobile.domain.SlotKind
import dev.savesync.mobile.fs.SlotHasher
import dev.savesync.mobile.spi.PackageInventory
import dev.savesync.mobile.spi.RootPath
import dev.savesync.mobile.testing.MemoryFs
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 3DS 适配器契约测试。
 *
 * 重点在五条会真让用户丢档或误判的判据：
 * ① 三种输入（user folder / `sdmc/Nintendo 3DS` / 身份目录）归一到**同一个根**
 * ② 槽位路径里**不许出现 `id0/id1`**——否则换设备后恢复会写进"对方的"身份目录
 * ③ 只认 `title/00040000`；更新（`0004000E`）与追加内容（`0004008C`）不采
 * ④ `.metadata` 与存档目录**成对**，缺一个模拟器就读不出，所以它必须参与 checksum
 * ⑤ 写回只允许落在 `<身份目录>/title/00040000/<tid8>`，云端脏路径一律拒绝
 */
class ThreeDsAdapterTest {

    private val home = "/storage/emulated/0"
    private val user = "$home/Azahar"
    private val nintendo = "$user/sdmc/Nintendo 3DS"
    private val id0 = "0".repeat(32)
    private val id1 = "0".repeat(32)
    private val root = "$nintendo/$id0/$id1"
    private val pkg = "org.azahar_emu.azahar"

    /** 《卡比猎人Z》的实测形态：一个 `savedata.dat` + 同名的 16 B `.metadata`。 */
    private fun withKirby(
        fs: MemoryFs,
        identityDir: String = root,
        tid8: String = "001a0000",
    ): MemoryFs {
        val dir = "$identityDir/title/00040000/$tid8"
        return fs
            .mkdir(dir)
            .write("$dir/data/00000001.metadata", ByteArray(16) { 1 })
            .write("$dir/data/00000001/savedata.dat", ByteArray(8464) { 2 })
    }

    private fun fs(): MemoryFs = MemoryFs()
        .mkdir(nintendo)
        .mkdir("$nintendo/$id0")
        .mkdir(root)

    private fun adapter(fs: MemoryFs, installed: List<String> = listOf(pkg)) =
        ThreeDsAdapter(fs, FakeInventory(installed), home)

    private fun binding(
        path: String = root,
        capability: RootCapability = RootCapability.READ_WRITE,
    ) = RootBinding(
        emulatorId = ThreeDsAdapter.ID,
        rootKey = ThreeDsAdapter.ROOT_KEY,
        path = path,
        displayPath = path,
        source = RootSource.USER_SELECTED,
        capability = capability,
    )

    // ------------------------------------------------------------------ 归一

    @Test
    fun `三种输入归一到同一个根`() {
        val fs = withKirby(fs())
        val a = adapter(fs)

        val fromUser = a.normalizeRootPath(user)
        val fromNintendo = a.normalizeRootPath(nintendo)
        val fromRoot = a.normalizeRootPath(root)

        assertEquals(RootPath.Resolved(root), fromUser, "用户只会填 user folder")
        assertEquals(RootPath.Resolved(root), fromNintendo)
        assertEquals(RootPath.Resolved(root), fromRoot)
    }

    @Test
    fun `只有 Private 目录时不产根 也不猜`() = runBlocking<Unit> {
        // `Nintendo 3DS/Private/` 是缓存与主机身份，不是身份目录；把它当根会同步一堆本机数据
        val fs = MemoryFs().mkdir("$nintendo/Private/00020400/phtcache.bin")
        val a = adapter(fs)

        assertTrue(a.discover().single().roots.isEmpty())
        assertTrue(a.normalizeRootPath(user) is RootPath.Refused)
    }

    @Test
    fun `两个身份目录时只取存档最多的那个 并在说明里讲清`() = runBlocking<Unit> {
        val other = "$nintendo/${"a".repeat(32)}/${"b".repeat(32)}"
        val fs = withKirby(fs())
        // 另一个身份目录只有一个游戏
        withKirby(fs, identityDir = other, tid8 = "000c8100")

        val roots = adapter(fs).discover().single().roots
        assertEquals(listOf(root), roots.map { it.path }, "两份都有档时按数量取多的，平手取字典序")

        val notice = adapter(fs).rootNotice(binding())!!
        assertTrue(notice.contains("2 个 Nintendo 3DS 身份目录"), "只同步了一个就必须说清：$notice")
    }

    @Test
    fun `认不出时给可执行的下一步 而不是一句目录不对`() {
        val a = adapter(fs())

        val refused = a.normalizeRootPath("$home/Download")
        assertTrue(refused is RootPath.Refused)
        assertTrue(refused.reason.contains("用户文件夹"), "要告诉用户该填哪一层：${refused.reason}")
    }

    // ------------------------------------------------------------------ 枚举

    @Test
    fun `一个游戏一个槽位 槽位路径是 title 前缀加标题 ID`() = runBlocking<Unit> {
        val fs = withKirby(fs())

        val slots = adapter(fs).identify(binding())

        assertEquals(1, slots.size)
        assertEquals("title/00040000/001a0000", slots.single().relativePath)
        assertEquals(SlotKind.DIRECTORY, slots.single().kind, "整游戏目录才是槽位，.metadata 在它外面")
        assertEquals("3ds:00040000001a0000", slots.single().game.gameId)
        assertEquals("001A0000", slots.single().game.displayName, "存档里没有游戏名，只能诚实显示标题 ID")
    }

    @Test
    fun `换一台设备 id0 不同 槽位路径与 gameId 不变`() = runBlocking<Unit> {
        // 真机上 id0/id1 可能各生成各的；进了槽位路径就会变成两个身份、云端旧版本对不上
        val otherId = "9f3c".repeat(8)
        val fsA = withKirby(fs())
        val fsB = MemoryFs().mkdir("$nintendo/$otherId")
        withKirby(fsB, identityDir = "$nintendo/$otherId/${"7".repeat(32)}")

        val a = adapter(fsA).identify(binding()).single()
        val b = ThreeDsAdapter(fsB, FakeInventory(listOf(pkg)), home)
            .identify(binding(path = "$nintendo/$otherId/${"7".repeat(32)}")).single()

        assertEquals(a.relativePath, b.relativePath)
        assertEquals(a.game.gameId, b.game.gameId)
    }

    @Test
    fun `更新与追加内容不产槽位 但根上要说明`() = runBlocking<Unit> {
        val fs = fs().mkdir("$root/title/0004000E/001b3700").mkdir("$root/title/0004008C/001c3d00")
        val a = adapter(fs)

        assertTrue(a.identify(binding()).isEmpty(), "系统数据同步过去只会打架")

        val notice = a.rootNotice(binding())!!
        assertTrue(notice.contains("0004000E") && notice.contains("0004008C"), notice)
    }

    @Test
    fun `data 为空不算存档`() = runBlocking<Unit> {
        // 只建了骨架、还没在游戏里存过档：0 个存档是事实，不是错误
        val fs = fs().mkdir("$root/title/00040000/001a0000/data")

        assertTrue(adapter(fs).identify(binding()).isEmpty())
    }

    @Test
    fun `一个存档都没有时根上说清去哪存一次`() = runBlocking<Unit> {
        val notice = adapter(fs()).rootNotice(binding())!!
        assertTrue(notice.contains("还没有游戏存档"), notice)
    }

    @Test
    fun `metadata 参与 checksum 删掉它就等于存档变了`() = runBlocking<Unit> {
        val fs = withKirby(fs())
        val slot = adapter(fs).identify(binding()).single()
        val before = SlotHasher.checksumOf(fs, slot)

        fs.delete("$root/title/00040000/001a0000/data/00000001.metadata")
        val after = SlotHasher.checksumOf(fs, slot)

        assertTrue(before != null && after != null)
        assertTrue(before != after, "metadata 与目录是一对，它变了存档就变了")
    }

    @Test
    fun `只读根不枚举槽位`() = runBlocking<Unit> {
        val fs = withKirby(fs())

        assertTrue(adapter(fs).identify(binding(capability = RootCapability.READ_ONLY)).isEmpty())
    }

    @Test
    fun `不是本适配器的 rootKey 一律不枚举`() = runBlocking<Unit> {
        val fs = withKirby(fs())

        assertTrue(adapter(fs).identify(binding().copy(rootKey = "memstick")).isEmpty())
    }

    @Test
    fun `槽位种类是电池存档且不带版本`() = runBlocking<Unit> {
        val fs = withKirby(fs())
        val slot = adapter(fs).identify(binding()).single()

        assertEquals(SaveKind.BATTERY, slot.saveKind)
        assertNull(slot.variant, "3DS 存档与模拟器版本无关")
        assertEquals(SaveKind.BATTERY, adapter(fs).saveKindOfSlot(slot.relativePath))
    }

    // ------------------------------------------------------------------ 写回

    @Test
    fun `写回整目录 逐文件到位且保留本地多余文件`() = runBlocking<Unit> {
        val fs = withKirby(fs())
        // 云端那一版：savedata 内容不同，还多一个文件
        val cloud = "/tmp/pull/001a0000"
        fs.mkdir("$cloud/data/00000001")
            .write("$cloud/data/00000001.metadata", ByteArray(16) { 9 })
            .write("$cloud/data/00000001/savedata.dat", ByteArray(8464) { 8 })
            .write("$cloud/data/00000001/extra.bin", "extra".encodeToByteArray())
        // 本地独有的文件（merge 语义：不删）
        fs.write("$root/title/00040000/001a0000/data/00000001/local.bin", "keep".encodeToByteArray())

        val slot = adapter(fs).identify(binding()).single()
        val r = adapter(fs).writeBack(slot, ResourceRef.FsPath(cloud))

        assertTrue(r.isSuccess, "${r.exceptionOrNull()}")
        val dir = "$root/title/00040000/001a0000/data/00000001"
        assertEquals(8, fs.files.getValue("$dir/savedata.dat").first().toInt())
        assertEquals("extra", fs.files.getValue("$dir/extra.bin").decodeToString())
        assertEquals("keep", fs.files.getValue("$dir/local.bin").decodeToString(), "不许替用户删文件")
    }

    @Test
    fun `云端槽位不是游戏本体时拒绝写入`() = runBlocking<Unit> {
        val fs = withKirby(fs())
        val cloud = "/tmp/pull/x"
        fs.mkdir(cloud).write("$cloud/a.bin", "x".encodeToByteArray())
        val slot = adapter(fs).identify(binding()).single()

        for (bad in listOf(
            "title/0004000E/001b3700",
            "title/0004008C/001c3d00",
            "nand/data/00000000/extdata/00048000",
            "title/00040000/001a0000/data",
            "$id0/$id1/title/00040000/001a0000",
        )) {
            val r = adapter(fs).writeBack(slot.copy(relativePath = bad), ResourceRef.FsPath(cloud))
            assertTrue(r.isFailure, "必须拒绝：$bad")
        }
    }

    @Test
    fun `根不是身份目录时拒绝写入`() = runBlocking<Unit> {
        // 有人把 user folder 存成了根：拼出来的路径能通过后缀检查，但 Azahar 根本不读那里
        val fs = withKirby(fs())
        val cloud = "/tmp/pull/001a0000"
        fs.mkdir("$cloud/data/00000001").write("$cloud/data/00000001/savedata.dat", ByteArray(4))
        val slot = adapter(fs).identify(binding()).single()

        val bad = slot.copy(localRef = ResourceRef.FsPath("$user/title/00040000/001a0000"))
        val r = adapter(fs).writeBack(bad, ResourceRef.FsPath(cloud))

        assertTrue(r.isFailure)
        assertTrue(r.exceptionOrNull()!!.message!!.contains("不在 3DS 存档根下"))
    }

    @Test
    fun `恢复前的形态闸门`() {
        val a = adapter(fs())

        assertNull(a.restoreBlockerOfSlot("title/00040000/001a0000"), "合法形态不该拦")
        for (bad in listOf(
            "title/0004000E/001b3700",
            "title/00040000",
            "title/00040000/001a0000/data",
            "$id0/$id1/title/00040000/001a0000",
        )) {
            val why = a.restoreBlockerOfSlot(bad)
            assertTrue(why != null && why.contains("不是 3DS 游戏存档目录"), "必须拦：$bad")
        }
    }

    // ------------------------------------------------------------------ 候选

    @Test
    fun `候选路径里不许出现 Android data`() = runBlocking<Unit> {
        val fs = fs()
        val instance = adapter(fs).discover().single()

        val paths = adapter(fs).candidatePaths(instance)

        assertTrue(paths.isNotEmpty())
        assertTrue(paths.none { it.contains("Android/data") }, "读不到就不许出现在候选里：$paths")
        assertTrue(paths.any { it == "$home/Azahar" })
    }

    @Test
    fun `外置卷上的 user folder 也能命中`() = runBlocking<Unit> {
        // SD 卡放 user folder 是官方 wiki 明确支持的
        val sd = "/storage/1A2B-3C4D"
        val fs = fs().mkdir("$sd/Azahar/sdmc/Nintendo 3DS/$id0")
        withKirby(fs, identityDir = "$sd/Azahar/sdmc/Nintendo 3DS/$id0/$id1")

        val roots = adapter(fs).discover().single().roots

        assertEquals(listOf("$sd/Azahar/sdmc/Nintendo 3DS/$id0/$id1"), roots.map { it.path })
    }

    @Test
    fun `没装模拟器时即使目录在也不报已接入`() = runBlocking<Unit> {
        val fs = withKirby(fs())

        assertTrue(adapter(fs, installed = emptyList()).discover().isEmpty())
    }

    @Test
    fun `认得出四家 fork 的包名`() {
        val a = adapter(MemoryFs())

        assertTrue(a.packageNames.contains("org.azahar_emu.azahar"))
        assertTrue(a.packageNames.contains("io.github.lime3ds.android"))
        assertTrue(a.packageNames.contains("org.citra.citra_emu"))
        assertTrue(a.packageNames.contains("org.citra.emu"), "Citra MMJ 用另一个包名")
    }

    private class FakeInventory(private val packages: List<String>) : PackageInventory {
        override suspend fun installed(): Map<String, String?> = packages.associateWith { "2125.1.2" }
    }
}
