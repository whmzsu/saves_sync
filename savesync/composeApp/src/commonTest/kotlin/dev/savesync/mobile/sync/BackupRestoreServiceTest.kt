package dev.savesync.mobile.sync

import dev.savesync.mobile.domain.ResourceRef
import dev.savesync.mobile.domain.RootBinding
import dev.savesync.mobile.domain.RootCapability
import dev.savesync.mobile.domain.RootSource
import dev.savesync.mobile.domain.SaveSlot
import dev.savesync.mobile.fs.EntryKind
import dev.savesync.mobile.spi.EmulatorAdapter
import dev.savesync.mobile.spi.EmulatorInstance
import dev.savesync.mobile.testing.MemoryFs
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 本地还原的契约（v1.44）。
 *
 * 这是本 App 第二条**会改用户文件**的路（第一条是从云端恢复），所以要把三件事钉住：
 * ① 覆盖前一定先备份当前存档；② 备份失败就一个字节都不动；
 * ③ 目标路径只能从备份路径反推出来，且不许跑出存档根。
 */
class BackupRestoreServiceTest {

    private val appBackupRoot = "/app/backup"

    private fun service(
        fs: MemoryFs,
        binding: RootBinding,
        now: Long = 5_000,
        running: suspend (String) -> Boolean? = { null },
        adapter: EmulatorAdapter? = null,
    ) = BackupRestoreService(
        bindings = FakeBindings(binding),
        fs = fs,
        appBackupRoot = appBackupRoot,
        clock = FixedClock(now),
        adapters = FakeRegistry(adapter),
        running = running,
    )

    @Test
    fun `普通根 还原文件会覆盖当前存档 并先备份当前`() = runBlocking<Unit> {
        val fs = MemoryFs()
            .mkdir("/root/SAVEDATA/X")
            .mkdir("/root/savesync-bak/SAVEDATA/X")
            .write("/root/SAVEDATA/X/a.sav", "NEW".encodeToByteArray())
            .write("/root/savesync-bak/SAVEDATA/X/a.sav.bak-1000", "OLD".encodeToByteArray())

        val result = service(fs, normalRoot()).restore(
            emulatorId = "ppsspp",
            backupPath = "/root/savesync-bak/SAVEDATA/X/a.sav.bak-1000",
            keep = 3,
        )

        assertTrue(result is BackupRestoreResult.Done, "还原应该成功：$result")
        assertEquals("OLD", fs.readBytes("/root/SAVEDATA/X/a.sav")!!.decodeToString())
        val safety = (result as BackupRestoreResult.Done).safetyBackup
        assertNotNull(safety, "覆盖前必须留一份当前存档")
        assertEquals("NEW", fs.readBytes(safety)!!.decodeToString(), "安全备份里是覆盖前的内容")
    }

    @Test
    fun `整目录根 还原到目录本身 本地多出来的文件保留`() = runBlocking<Unit> {
        val fs = MemoryFs()
            .mkdir("/game")
            .mkdir("/app/backup/savesync-bak/custom_test")
            .mkdir("/app/backup/savesync-bak/custom_test/custom_test/root.bak-1000")
            .write("/game/a.bin", "NEW".encodeToByteArray())
            .write("/game/extra.bin", "KEEP".encodeToByteArray())
            .write("/app/backup/savesync-bak/custom_test/custom_test/root.bak-1000/a.bin", "OLD".encodeToByteArray())

        val result = service(fs, customRoot("/game")).restore(
            emulatorId = "custom:test",
            backupPath = "/app/backup/savesync-bak/custom_test/custom_test/root.bak-1000",
            keep = 3,
        )

        assertTrue(result is BackupRestoreResult.Done, "整目录还原应该成功：$result")
        assertEquals("OLD", fs.readBytes("/game/a.bin")!!.decodeToString())
        // 与「从云端恢复」同一个写回语义：不删本地独有的文件
        assertEquals("KEEP", fs.readBytes("/game/extra.bin")!!.decodeToString())
    }

    @Test
    fun `模拟器还开着就拒绝 且当前存档一个字节不动`() = runBlocking<Unit> {
        val fs = MemoryFs()
            .mkdir("/root/SAVEDATA/X")
            .mkdir("/root/savesync-bak/SAVEDATA/X")
            .write("/root/SAVEDATA/X/a.sav", "NEW".encodeToByteArray())
            .write("/root/savesync-bak/SAVEDATA/X/a.sav.bak-1000", "OLD".encodeToByteArray())

        val result = service(
            fs = fs,
            binding = normalRoot(),
            running = { true },
            adapter = fakeAdapter("ppsspp", listOf("org.ppsspp.ppsspp")),
        ).restore("ppsspp", "/root/savesync-bak/SAVEDATA/X/a.sav.bak-1000", keep = 3)

        assertEquals(RestoreRefusal.RUNNING, (result as BackupRestoreResult.Refused).cause)
        assertEquals("NEW", fs.readBytes("/root/SAVEDATA/X/a.sav")!!.decodeToString())
        assertTrue(fs.list("/root/savesync-bak/SAVEDATA/X")!!.none { it.name.endsWith(".bak-5000") })
    }

    @Test
    fun `选中的那份是最旧的时候 清理不会把它删掉`() = runBlocking<Unit> {
        val fs = MemoryFs()
            .mkdir("/root/SAVEDATA/X")
            .mkdir("/root/savesync-bak/SAVEDATA/X")
            .write("/root/SAVEDATA/X/a.sav", "NEW".encodeToByteArray())
            .write("/root/savesync-bak/SAVEDATA/X/a.sav.bak-1000", "OLD".encodeToByteArray())
            .write("/root/savesync-bak/SAVEDATA/X/a.sav.bak-3000", "MID".encodeToByteArray())

        // keep=1：安全备份写入后，清理会想删掉最旧的几份，其中包括还原源
        val result = service(fs, normalRoot()).restore(
            emulatorId = "ppsspp",
            backupPath = "/root/savesync-bak/SAVEDATA/X/a.sav.bak-1000",
            keep = 1,
        )

        assertTrue(result is BackupRestoreResult.Done, "源被清理掉的话还原会失败：$result")
        assertEquals("OLD", fs.readBytes("/root/SAVEDATA/X/a.sav")!!.decodeToString())
        assertEquals(
            EntryKind.FILE,
            fs.kind("/root/savesync-bak/SAVEDATA/X/a.sav.bak-1000"),
            "正在被还原的那一份不能被清理",
        )
    }

    @Test
    fun `备份已经不在了 说清楚而不是当成成功`() = runBlocking<Unit> {
        val fs = MemoryFs().mkdir("/root")

        val result = service(fs, normalRoot())
            .restore("ppsspp", "/root/savesync-bak/a.sav.bak-1000", keep = 3)

        assertEquals(RestoreRefusal.NOT_FOUND, (result as BackupRestoreResult.Refused).cause)
    }

    @Test
    fun `路径里有上级目录时拒绝 不许跑出存档根`() = runBlocking<Unit> {
        val fs = MemoryFs()
            .mkdir("/root/savesync-bak")
            .mkdir("/root/savesync-bak/../evil")
            .write("/root/savesync-bak/../evil/x.bak-1000", "X".encodeToByteArray())

        val result = service(fs, normalRoot())
            .restore("ppsspp", "/root/savesync-bak/../evil/x.bak-1000", keep = 3)

        assertEquals(RestoreRefusal.NO_BINDING, (result as BackupRestoreResult.Refused).cause)
    }

    // ------------------------------------------------------------------ 夹具

    private fun normalRoot(path: String = "/root") = RootBinding(
        emulatorId = "ppsspp",
        rootKey = "memstick",
        path = path,
        displayPath = path,
        source = RootSource.DEFAULT,
        capability = RootCapability.READ_WRITE,
    )

    private fun customRoot(path: String) = RootBinding(
        emulatorId = "custom:test",
        rootKey = "dir",
        path = path,
        displayPath = path,
        source = RootSource.USER_SELECTED,
        capability = RootCapability.READ_WRITE,
        customLabel = "test",
    )

    private fun fakeAdapter(id: String, packages: List<String>) = object : EmulatorAdapter {
        override val id: String = id
        override val packageNames: List<String> = packages
        override suspend fun discover(): List<EmulatorInstance> = emptyList()
        override suspend fun locate(instance: EmulatorInstance): List<RootBinding> = emptyList()
        override suspend fun identify(binding: RootBinding): List<SaveSlot> = emptyList()
        override suspend fun writeBack(slot: SaveSlot, source: ResourceRef): Result<Unit> = Result.success(Unit)
    }

    private class FakeBindings(private val binding: RootBinding) : RootBindingStore {
        override suspend fun activeAll(): List<RootBinding> = listOf(binding)
        override suspend fun activeByEmulator(emulatorId: String): List<RootBinding> =
            listOf(binding).filter { it.emulatorId == emulatorId }
    }

    private class FixedClock(private val now: Long) : Clock {
        override fun nowMillis(): Long = now
        override fun uptimeMillis(): Long = 0
    }

    private class FakeRegistry(private val adapter: EmulatorAdapter?) : AdapterRegistry {
        override fun byEmulatorId(id: String): EmulatorAdapter? = adapter
        override fun all(): List<EmulatorAdapter> = listOfNotNull(adapter)
    }
}
