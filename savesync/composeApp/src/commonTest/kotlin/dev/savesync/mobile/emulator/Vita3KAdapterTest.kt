package dev.savesync.mobile.emulator

import dev.savesync.mobile.domain.GameIdentity
import dev.savesync.mobile.domain.ResourceRef
import dev.savesync.mobile.domain.RootBinding
import dev.savesync.mobile.domain.RootCapability
import dev.savesync.mobile.domain.RootSource
import dev.savesync.mobile.domain.SaveKind
import dev.savesync.mobile.domain.SaveSlot
import dev.savesync.mobile.domain.SlotKind
import dev.savesync.mobile.spi.PackageInventory
import dev.savesync.mobile.spi.RootPath
import dev.savesync.mobile.sync.EmulatorNames
import dev.savesync.mobile.testing.MemoryFs
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Vita3K（PS Vita）适配器契约测试。
 *
 * 重点在五条会真让用户丢档或误判的判据：
 * ① 数据目录 / ux0 / ux0/user/00 / savedata / 游戏目录 五种输入归一到**同一个根**
 * ② 槽位路径只有 9 位标题 ID，**不许出现 ux0/user/00/savedata**——否则换机恢复会写错层
 * ③ 只认用户 00，其他用户目录不采但在根上说明
 * ④ 空目录不算存档；目录里有文件（含子目录）才算
 * ⑤ 写回只允许落在 `<…>/ux0/user/00/savedata/<标题 ID>`，云端脏路径一律拒绝
 */
class Vita3KAdapterTest {

    private val home = "/storage/emulated/0"
    private val dataDir = "$home/Vita3K"
    private val ux0 = "$dataDir/ux0"
    private val userDir = "$ux0/user/00"
    private val root = "$userDir/savedata"
    private val pkg = "org.vita3k.emulator"
    private val tid = "GRZB00002"

    /** 真机实测形态：启动 vitaSnake 后建出的 `savedata/GRZB00002/`（后写入游戏文件）。 */
    private fun withGame(fs: MemoryFs, savedataRoot: String = root, titleId: String = tid): MemoryFs {
        val dir = "$savedataRoot/$titleId"
        return fs
            .mkdir("$dir/sce_sys")
            .write("$dir/data0001.bin", ByteArray(4096) { 7 })
            .write("$dir/sce_sys/param.sfo", ByteArray(124) { 3 })
    }

    /** 只有 `ux0/user/00/savedata` 骨架（用户已创建、还没存档）。 */
    private fun scaffold(): MemoryFs = MemoryFs()
        .mkdir(dataDir)
        .mkdir(ux0)
        .mkdir("$ux0/user")
        .mkdir(userDir)
        .mkdir(root)

    private fun adapter(fs: MemoryFs, installed: List<String> = listOf(pkg)) =
        Vita3KAdapter(fs, FakeInventory(installed), home)

    private fun binding(
        path: String = root,
        capability: RootCapability = RootCapability.READ_WRITE,
    ) = RootBinding(
        emulatorId = Vita3KAdapter.ID,
        rootKey = Vita3KAdapter.ROOT_KEY,
        path = path,
        displayPath = path,
        source = RootSource.USER_SELECTED,
        capability = capability,
    )

    // ------------------------------------------------------------------ 归一

    @Test
    fun `五种输入归一到同一个根`() {
        val fs = withGame(scaffold())
        val a = adapter(fs)

        assertEquals(RootPath.Resolved(root), a.normalizeRootPath(dataDir), "用户会填首启向导选的数据目录")
        assertEquals(RootPath.Resolved(root), a.normalizeRootPath(ux0))
        assertEquals(RootPath.Resolved(root), a.normalizeRootPath(userDir))
        assertEquals(RootPath.Resolved(root), a.normalizeRootPath(root))
        assertEquals(RootPath.Resolved(root), a.normalizeRootPath("$root/$tid"), "指进某个游戏目录也应上跳")
    }

    @Test
    fun `没有 ux0 时拒绝 并告诉用户该填哪一层`() {
        val a = adapter(MemoryFs().mkdir("$home/Download"))

        val refused = a.normalizeRootPath("$home/Download")
        assertTrue(refused is RootPath.Refused)
        assertTrue(refused.reason.contains("数据目录"), "要告诉用户该填数据目录：${refused.reason}")
    }

    @Test
    fun `ux0 在但还没建立 savedata 时拒绝 并给出下一步`() = runBlocking<Unit> {
        // 装完固件但还没建用户/进游戏存过档
        val fs = MemoryFs().mkdir(dataDir).mkdir(ux0)
        val a = adapter(fs)

        assertTrue(a.discover().single().roots.isEmpty())
        val refused = a.normalizeRootPath(dataDir)
        assertTrue(refused is RootPath.Refused)
        assertTrue(refused.reason.contains("还没有建立"), refused.reason)
        assertTrue(refused.reason.contains("存一次档"), refused.reason)
    }

    @Test
    fun `认不出时不会建目录`() {
        val fs = MemoryFs().mkdir(dataDir).mkdir(ux0)

        adapter(fs).normalizeRootPath(dataDir)

        assertTrue(fs.kind(root) == dev.savesync.mobile.fs.EntryKind.MISSING, "不许替用户 mkdirs")
    }

    // ------------------------------------------------------------------ 枚举

    @Test
    fun `一个游戏一个槽位 槽位路径就是标题 ID`() = runBlocking<Unit> {
        val fs = withGame(scaffold())

        val slots = adapter(fs).identify(binding())

        assertEquals(1, slots.size)
        val slot = slots.single()
        assertEquals(tid, slot.relativePath, "槽位路径只有标题 ID，不含 ux0 层级")
        assertEquals(SlotKind.DIRECTORY, slot.kind)
        assertEquals("vita:GRZB00002", slot.game.gameId)
        assertEquals("GRZB00002", slot.game.displayName, "存档里没有可读的游戏名，诚实显示标题 ID")
        assertEquals("vita3k", slot.game.sourceEmulator)
        assertTrue(slot.sizeBytes > 0)
    }

    @Test
    fun `换一台设备数据目录不同 槽位路径与 gameId 不变`() = runBlocking<Unit> {
        val fsA = withGame(scaffold())
        val otherData = "$home/PSVitaData"
        val fsB = withGame(
            MemoryFs().mkdir(otherData).mkdir("$otherData/ux0").mkdir("$otherData/ux0/user").mkdir("$otherData/ux0/user/00"),
            savedataRoot = "$otherData/ux0/user/00/savedata",
        )

        val a = adapter(fsA).identify(binding()).single()
        val b = adapter(fsB).identify(binding(path = "$otherData/ux0/user/00/savedata")).single()

        assertEquals(a.relativePath, b.relativePath)
        assertEquals(a.game.gameId, b.game.gameId)
    }

    @Test
    fun `大小写折叠成大写标题 ID`() = runBlocking<Unit> {
        val dir = "$root/pcse00001"
        val fs = scaffold().mkdir(dir).write("$dir/data0001.bin", ByteArray(8))

        val slot = adapter(fs).identify(binding()).single()

        assertEquals("pcse00001", slot.localRef.let { (it as ResourceRef.FsPath).path }.substringAfterLast('/'))
        assertEquals("PCSE00001", slot.relativePath)
        assertEquals("vita:PCSE00001", slot.game.gameId)
        assertEquals("PCSE00001", slot.game.displayName)
    }

    @Test
    fun `空目录不算存档`() = runBlocking<Unit> {
        // vitaSnake 启动时 Vita3K 先建了个空的 savedata/GRZB00002，真正内容没写进来
        val fs = scaffold().mkdir("$root/$tid")

        assertTrue(adapter(fs).identify(binding()).isEmpty())
    }

    @Test
    fun `非九位标题 ID 的目录不认`() = runBlocking<Unit> {
        val fs = scaffold()
            .mkdir("$root/sce_sys").write("$root/sce_sys/a.bin", ByteArray(4))
            .mkdir("$root/ABCD1234").write("$root/ABCD1234/a.bin", ByteArray(4))
            .mkdir("$root/TOO_LONG_ID").write("$root/TOO_LONG_ID/a.bin", ByteArray(4))

        assertTrue(adapter(fs).identify(binding()).isEmpty())
    }

    @Test
    fun `只认用户 00 其他用户目录不采但根上说明`() = runBlocking<Unit> {
        val fs = scaffold()
            .mkdir("$ux0/user/01/savedata/PCSE00001")
            .write("$ux0/user/01/savedata/PCSE00001/data0001.bin", ByteArray(16) { 5 })
        withGame(fs)

        val slots = adapter(fs).identify(binding())
        assertEquals(listOf("vita:GRZB00002"), slots.map { it.game.gameId })

        val notice = adapter(fs).rootNotice(binding())!!
        assertTrue(notice.contains("01") && notice.contains("只同步 00"), "多个用户时必须说清：$notice")
    }

    @Test
    fun `一个存档都没有时根上说清去哪存一次`() = runBlocking<Unit> {
        val notice = adapter(scaffold()).rootNotice(binding())!!

        assertTrue(notice.contains("还没有游戏存档"), notice)
    }

    @Test
    fun `根路径不是 savedata 层时不枚举`() = runBlocking<Unit> {
        val fs = withGame(scaffold())
        val a = adapter(fs)

        // 有人把数据目录存成了根：下面直接是 ux0/…，不是标题 ID 目录
        assertTrue(a.identify(binding(path = dataDir)).isEmpty())
        assertTrue(a.identify(binding(path = userDir)).isEmpty())
        assertNull(a.rootNotice(binding(path = dataDir)))
    }

    @Test
    fun `只读根不枚举槽位`() = runBlocking<Unit> {
        val fs = withGame(scaffold())

        assertTrue(adapter(fs).identify(binding(capability = RootCapability.READ_ONLY)).isEmpty())
    }

    @Test
    fun `不是本适配器的 rootKey 一律不枚举`() = runBlocking<Unit> {
        val fs = withGame(scaffold())

        assertTrue(adapter(fs).identify(binding().copy(rootKey = "memstick")).isEmpty())
    }

    @Test
    fun `槽位种类是电池存档且不带版本`() = runBlocking<Unit> {
        val fs = withGame(scaffold())
        val slot = adapter(fs).identify(binding()).single()

        assertEquals(SaveKind.BATTERY, slot.saveKind)
        assertNull(slot.variant, "Vita 存档与模拟器版本无关；Vita3K 也没有即时存档")
        assertEquals(SaveKind.BATTERY, adapter(fs).saveKindOfSlot(slot.relativePath))
    }

    // ------------------------------------------------------------------ 写回

    @Test
    fun `写回整目录 逐文件到位且保留本地多余文件`() = runBlocking<Unit> {
        val fs = withGame(scaffold())
        // 云端那一版：内容不同，还多一个文件
        val cloud = "/tmp/pull/$tid"
        fs.mkdir("$cloud/sce_sys")
            .write("$cloud/data0001.bin", ByteArray(4096) { 9 })
            .write("$cloud/sce_sys/param.sfo", ByteArray(124) { 8 })
            .write("$cloud/extra.bin", "extra".encodeToByteArray())
        // 本地独有的文件（merge 语义：不删）
        fs.write("$root/$tid/local.bin", "keep".encodeToByteArray())

        val slot = adapter(fs).identify(binding()).single()
        val r = adapter(fs).writeBack(slot, ResourceRef.FsPath(cloud))

        assertTrue(r.isSuccess, "${r.exceptionOrNull()}")
        assertEquals(9, fs.files.getValue("$root/$tid/data0001.bin").first().toInt())
        assertEquals(8, fs.files.getValue("$root/$tid/sce_sys/param.sfo").first().toInt())
        assertEquals("extra", fs.files.getValue("$root/$tid/extra.bin").decodeToString())
        assertEquals("keep", fs.files.getValue("$root/$tid/local.bin").decodeToString(), "不许替用户删文件")
    }

    @Test
    fun `写回到还不存在的游戏目录时自动建目录`() = runBlocking<Unit> {
        val fs = scaffold()
        val cloud = "/tmp/pull/PCSE00001"
        fs.mkdir(cloud).write("$cloud/data0001.bin", ByteArray(32) { 4 })
        val slot = adapter(fs).identify(binding()).firstOrNull()
            ?: SaveSlot(
                game = GameIdentity(
                    platform = "vita",
                    gameId = "vita:PCSE00001",
                    displayName = "PCSE00001",
                    sourceEmulator = "vita3k",
                ),
                kind = SlotKind.DIRECTORY,
                relativePath = "PCSE00001",
                checksum = "",
                sizeBytes = 0,
                modifiedAt = 0,
                localRef = ResourceRef.FsPath("$root/PCSE00001"),
            )

        val r = adapter(fs).writeBack(slot, ResourceRef.FsPath(cloud))

        assertTrue(r.isSuccess, "${r.exceptionOrNull()}")
        assertEquals(4, fs.files.getValue("$root/PCSE00001/data0001.bin").first().toInt())
    }

    @Test
    fun `槽位不是整目录时拒绝写入`() = runBlocking<Unit> {
        val fs = withGame(scaffold())
        val cloud = "/tmp/pull/$tid"
        fs.mkdir(cloud).write("$cloud/data0001.bin", ByteArray(4))
        val slot = adapter(fs).identify(binding()).single()

        val r = adapter(fs).writeBack(slot.copy(kind = SlotKind.FILE), ResourceRef.FsPath(cloud))

        assertTrue(r.isFailure)
    }

    @Test
    fun `写回源不是目录时拒绝`() = runBlocking<Unit> {
        val fs = withGame(scaffold())
        val cloudFile = "/tmp/pull/data.bin"
        fs.write(cloudFile, ByteArray(8))
        val slot = adapter(fs).identify(binding()).single()

        val r = adapter(fs).writeBack(slot, ResourceRef.FsPath(cloudFile))

        assertTrue(r.isFailure)
    }

    @Test
    fun `云端槽位不是标题 ID 时拒绝写入`() = runBlocking<Unit> {
        val fs = withGame(scaffold())
        val cloud = "/tmp/pull/x"
        fs.mkdir(cloud).write("$cloud/a.bin", "x".encodeToByteArray())
        val slot = adapter(fs).identify(binding()).single()

        for (bad in listOf(
            "ux0/user/00/savedata/$tid",
            "$tid/sce_sys",
            "GRZB0000",
            "TOO_LONG_ID",
            "../$tid",
            "",
        )) {
            val r = adapter(fs).writeBack(slot.copy(relativePath = bad), ResourceRef.FsPath(cloud))
            assertTrue(r.isFailure, "必须拒绝：$bad")
        }
    }

    @Test
    fun `根不是 savedata 目录时拒绝写入`() = runBlocking<Unit> {
        // 有人把数据目录存成了根：拼出来的路径能通过后缀检查，但 Vita3K 根本不读那里
        val fs = withGame(scaffold())
        val cloud = "/tmp/pull/$tid"
        fs.mkdir(cloud).write("$cloud/data0001.bin", ByteArray(4))
        val slot = adapter(fs).identify(binding()).single()

        val bad = slot.copy(localRef = ResourceRef.FsPath("$dataDir/$tid"))
        val r = adapter(fs).writeBack(bad, ResourceRef.FsPath(cloud))

        assertTrue(r.isFailure)
        assertTrue(r.exceptionOrNull()!!.message!!.contains("不在 Vita3K 存档根下"))
    }

    @Test
    fun `恢复前的形态闸门`() {
        val a = adapter(scaffold())

        assertNull(a.restoreBlockerOfSlot(tid), "合法形态不该拦")
        assertNull(a.restoreBlockerOfSlot("pcse00001"), "小写也该放行，写回会折叠")
        for (bad in listOf(
            "ux0/user/00/savedata/$tid",
            "$tid/sce_sys",
            "GRZB0000",
            "TOO_LONG_ID",
            "",
        )) {
            val why = a.restoreBlockerOfSlot(bad)
            assertTrue(why != null && why.contains("不是 Vita3K 游戏存档目录"), "必须拦：$bad")
        }
    }

    // ------------------------------------------------------------------ 候选与发现

    @Test
    fun `候选路径里不许出现 Android data`() = runBlocking<Unit> {
        val fs = withGame(scaffold())
        val instance = adapter(fs).discover().single()

        val paths = adapter(fs).candidatePaths(instance)

        assertTrue(paths.isNotEmpty())
        assertTrue(paths.none { it.contains("Android/data") }, "读不到就不许出现在候选里：$paths")
        assertTrue(paths.any { it == "$home/Vita3K" })
    }

    @Test
    fun `外置卷上的数据目录也能命中`() = runBlocking<Unit> {
        val sd = "/storage/1A2B-3C4D"
        val sdData = "$sd/Vita3K"
        val fs = MemoryFs()
            .mkdir(sdData).mkdir("$sdData/ux0").mkdir("$sdData/ux0/user").mkdir("$sdData/ux0/user/00")
        withGame(fs, savedataRoot = "$sdData/ux0/user/00/savedata")

        val roots = adapter(fs).discover().single().roots

        assertEquals(listOf("$sdData/ux0/user/00/savedata"), roots.map { it.path })
    }

    @Test
    fun `没装模拟器时即使目录在也不报已接入`() = runBlocking<Unit> {
        val fs = withGame(scaffold())

        assertTrue(adapter(fs, installed = emptyList()).discover().isEmpty())
    }

    @Test
    fun `已有人工绑定的根时优先返回它`() = runBlocking<Unit> {
        val fs = MemoryFs()
        val custom = "/storage/1A2B-3C4D/MyVita"
        adapter(fs)
        val instance = adapter(fs, installed = listOf(pkg)).discover().single()
        val manual = binding(path = "$custom/ux0/user/00/savedata")

        val located = adapter(fs).locate(instance.copy(roots = listOf(manual)))

        assertEquals(listOf(manual), located)
    }

    @Test
    fun `包名与显示名`() {
        val a = adapter(MemoryFs())

        assertEquals(listOf("org.vita3k.emulator"), a.packageNames)
        assertEquals("vita3k", a.id)
        assertEquals("Vita3K", EmulatorNames.of("vita3k"), "卡片标题必须是品牌大小写")
        val reg = theEmptyRegistry()
        assertEquals("vita3k", reg.byGameId("vita:PCSE00001")?.id, "vita: 归属 Vita3K")
        assertNull(reg.byGameId("ps1:SLPM-86023")?.takeIf { it.id == "vita3k" }, "不许认错主人")
    }

    private fun theEmptyRegistry() = object : dev.savesync.mobile.sync.AdapterRegistry {
        override fun byEmulatorId(id: String): dev.savesync.mobile.spi.EmulatorAdapter? =
            if (id == "vita3k") adapter(MemoryFs()) else null

        override fun all(): List<dev.savesync.mobile.spi.EmulatorAdapter> = listOf(adapter(MemoryFs()))
    }

    private class FakeInventory(private val packages: List<String>) : PackageInventory {
        override suspend fun installed(): Map<String, String?> = packages.associateWith { "0.2.0-12" }
    }
}
