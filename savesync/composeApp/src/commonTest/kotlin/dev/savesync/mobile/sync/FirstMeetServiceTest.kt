package dev.savesync.mobile.sync

import dev.savesync.mobile.domain.GameIdentity
import dev.savesync.mobile.domain.RemoteSlot
import dev.savesync.mobile.domain.ResourceRef
import dev.savesync.mobile.domain.RootBinding
import dev.savesync.mobile.domain.RootCapability
import dev.savesync.mobile.domain.RootSource
import dev.savesync.mobile.domain.SaveSlot
import dev.savesync.mobile.domain.SaveVersion
import dev.savesync.mobile.domain.SlotKind
import dev.savesync.mobile.domain.VersionState
import dev.savesync.mobile.fs.SlotHasher
import dev.savesync.mobile.spi.EmulatorAdapter
import dev.savesync.mobile.testing.FakeAdapter
import dev.savesync.mobile.testing.MemoryBindingStore
import dev.savesync.mobile.testing.MemoryFs
import dev.savesync.mobile.testing.MemoryVersionStore
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 首次相遇（v1.69）。
 *
 * 这一层要咬住的是"什么时候问"和"什么时候不问"——问错了是骚扰，
 * 不问就是静默把两份进度中的一份变成第二版（M34 双机实测 S1/S3）。
 *
 * 特别注意：**适配器在识别阶段一律返回 `checksum = ""`**（为了快，不读盘）。
 * 所以"内容一样不一样"必须由这个服务自己算；把它当成"校验和为空就不判"，
 * 功能会整体失效——真机上第一版就是这么没弹出来的。
 */
class FirstMeetServiceTest {

    private val root = "/sdcard/SyncMeet"
    private val bytesA = ByteArray(4096) { 'A'.code.toByte() }
    private val bytesB = ByteArray(4096) { 'B'.code.toByte() }

    private fun fsWith(bytes: ByteArray? = bytesA): MemoryFs {
        val fs = MemoryFs().mkdir(root)
        if (bytes != null) fs.writeBytes("$root/lab.sav", bytes)
        return fs
    }

    private fun binding(emulatorId: String = "custom:SyncMeet", path: String = root) = RootBinding(
        emulatorId = emulatorId,
        rootKey = "dir",
        path = path,
        displayPath = path,
        source = RootSource.USER_SELECTED,
        capability = RootCapability.READ_WRITE,
        customLabel = "SyncMeet",
    )

    private fun slot(
        emulatorId: String = "custom:SyncMeet",
        gameId: String = "custom:SyncMeet",
        path: String = "root",
        kind: SlotKind = SlotKind.DIRECTORY,
        localPath: String = root,
    ) = SaveSlot(
        game = GameIdentity(
            platform = "custom",
            gameId = gameId,
            displayName = "SyncMeet",
            sourceEmulator = emulatorId,
        ),
        kind = kind,
        relativePath = path,
        // 与生产侧一致：识别阶段不算 checksum
        checksum = "",
        sizeBytes = 4096,
        modifiedAt = 1_000,
        localRef = ResourceRef.FsPath(localPath),
    )

    /** 目录槽位的云端 checksum 就是聚合值（与上传时同一个公式）。 */
    private fun dirChecksum(bytes: ByteArray) = SlotHasher.aggregate(listOf("lab.sav" to bytes))

    private fun remote(checksum: String, key: String = "v1-dev-abcd1234") = RemoteSlot(
        versionKey = key,
        checksum = checksum,
        modifiedAt = 2_000,
        deviceId = "da01760fdeadbeef",
        sizeBytes = 4096,
    )

    private fun registry(vararg adapters: EmulatorAdapter) = object : AdapterRegistry {
        private val map = adapters.associateBy { it.id }
        override fun byEmulatorId(id: String): EmulatorAdapter? = map[id]
        override fun all(): List<EmulatorAdapter> = adapters.toList()
    }

    private suspend fun bindingsOf(vararg rows: RootBinding): MemoryBindingStore {
        val store = MemoryBindingStore()
        rows.forEach { store.activate(it) }
        return store
    }

    private fun service(
        adapters: AdapterRegistry,
        bindings: MemoryBindingStore,
        fs: MemoryFs = fsWith(),
        versions: MemoryVersionStore = MemoryVersionStore(),
        cloud: suspend (String, String) -> Result<List<RemoteSlot>> = { _, _ ->
            Result.success(listOf(remote(dirChecksum(bytesB))))
        },
    ) = FirstMeetService(
        bindings = bindings,
        adapters = adapters,
        versions = versions,
        fs = fs,
        cloud = cloud,
    )

    @Test
    fun `云端有版本 本地内容不同 本机没记录 才需要问`() = runBlocking {
        val adapter = FakeAdapter("custom:SyncMeet", slots = listOf(slot()))
        val svc = service(registry(adapter), bindingsOf(binding()))

        val report = svc.check()

        assertEquals(1, report.items.size)
        val item = report.items.single()
        assertEquals("custom:SyncMeet", item.gameId)
        assertEquals("root", item.slotPath)
        assertEquals("v1-dev-abcd1234", item.remoteVersionKey)
        assertEquals(0, report.unknown)
    }

    @Test
    fun `内容相同就不要问 只是两边各有一份一样的档`() = runBlocking {
        val adapter = FakeAdapter("custom:SyncMeet", slots = listOf(slot()))
        // 云端版本名里只有 checksum 前 8 位，比较必须归一化
        val svc = service(
            registry(adapter),
            bindingsOf(binding()),
            cloud = { _, _ -> Result.success(listOf(remote(dirChecksum(bytesA).take(8)))) },
        )

        assertTrue(svc.check().items.isEmpty())
    }

    @Test
    fun `本机同步过这个槽位 就不再算首次相遇`() = runBlocking {
        val adapter = FakeAdapter("custom:SyncMeet", slots = listOf(slot()))
        val versions = MemoryVersionStore()
        versions.insert(
            SaveVersion(
                versionKey = "v0-local-00000000",
                gameId = "custom:SyncMeet",
                slotPath = "root",
                checksum = "aaaa0000",
                uploadedAt = 500,
                deviceId = "me",
                state = VersionState.PRESENT,
                slotKind = SlotKind.DIRECTORY,
            ),
        )
        val svc = service(registry(adapter), bindingsOf(binding()), versions = versions)

        assertTrue(svc.check().items.isEmpty(), "本机有记录 = 已做过决定，交给对账按改了没改处理")
    }

    @Test
    fun `云端没有版本 就是首次上传 不问`() = runBlocking {
        val adapter = FakeAdapter("custom:SyncMeet", slots = listOf(slot()))
        val svc = service(
            registry(adapter),
            bindingsOf(binding()),
            cloud = { _, _ -> Result.success(emptyList()) },
        )

        assertTrue(svc.check().items.isEmpty())
    }

    @Test
    fun `云端查不出来时 记未知 不能当成没有也不弹窗`() = runBlocking {
        val adapter = FakeAdapter("custom:SyncMeet", slots = listOf(slot()))
        val svc = service(
            registry(adapter),
            bindingsOf(binding()),
            cloud = { _, _ -> Result.failure(IllegalStateException("断网")) },
        )

        val report = svc.check()
        assertTrue(report.items.isEmpty(), "查不出就不问——没有'云端有历史'这个前提")
        assertEquals(1, report.unknown, "但要能说出'这一轮有几个没问成'")
    }

    @Test
    fun `本地读不到内容时跳过 不能把读不到当成不一样`() = runBlocking {
        val adapter = FakeAdapter("custom:SyncMeet", slots = listOf(slot()))
        // 目录是空的：SlotHasher 对空目录返回 null
        val svc = service(registry(adapter), bindingsOf(binding()), fs = fsWith(bytes = null))

        assertTrue(svc.check().items.isEmpty())
    }

    @Test
    fun `按模拟器过滤 只查指定的那个根`() = runBlocking {
        val a = FakeAdapter(
            "custom:A",
            slots = listOf(slot(emulatorId = "custom:A", gameId = "custom:A", localPath = "/sdcard/A")),
        )
        val b = FakeAdapter(
            "custom:B",
            slots = listOf(slot(emulatorId = "custom:B", gameId = "custom:B", localPath = "/sdcard/B")),
        )
        val fs = MemoryFs().mkdir("/sdcard/A").mkdir("/sdcard/B")
        fs.writeBytes("/sdcard/A/lab.sav", bytesA)
        fs.writeBytes("/sdcard/B/lab.sav", bytesA)
        val svc = service(
            registry(a, b),
            bindingsOf(binding("custom:A", "/sdcard/A"), binding("custom:B", "/sdcard/B")),
            fs = fs,
        )

        assertEquals(listOf("custom:A"), svc.check("custom:A").items.map { it.emulatorId })
        assertEquals(2, svc.check().items.size)
    }

    @Test
    fun `整目录槽位的标题用目录名 不是占位符 root`() = runBlocking {
        val adapter = FakeAdapter("custom:SyncMeet", slots = listOf(slot()))
        val item = service(registry(adapter), bindingsOf(binding())).check().items.single()

        assertEquals("SyncMeet（整个目录）", item.displayName)
        assertEquals(
            "SyncMeet（整个目录）",
            item.title,
            "自定义根的名字就是目录名，别再拼一遍「SyncMeet · SyncMeet（整个目录）」",
        )
    }

    @Test
    fun `内置适配器的标题带上模拟器名`() = runBlocking {
        val adapter = FakeAdapter(
            "melonds",
            slots = listOf(
                slot(
                    emulatorId = "melonds",
                    gameId = "nds:x",
                    path = "lab.sav",
                    kind = SlotKind.FILE,
                    localPath = "$root/lab.sav",
                ),
            ),
        )
        val item = service(
            registry(adapter),
            bindingsOf(binding("melonds", root)),
        ).check().items.single()

        assertEquals("lab.sav", item.displayName)
        assertTrue(item.title.contains(" · "), "不是自定义根时要能看出这是哪个模拟器的档")
    }
}
