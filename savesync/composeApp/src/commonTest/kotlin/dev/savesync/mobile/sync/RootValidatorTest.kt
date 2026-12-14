package dev.savesync.mobile.sync

import dev.savesync.mobile.domain.RootCapability
import dev.savesync.mobile.fs.EntryKind
import dev.savesync.mobile.fs.FileOps
import dev.savesync.mobile.fs.FsEntry
import dev.savesync.mobile.fs.PathPolicy
import dev.savesync.mobile.fs.PeerVerdict
import dev.savesync.mobile.fs.PersistenceVerdict
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 四步探针的契约测试（§6.4.2）。
 *
 * 重点不是"能通过的目录能通过"，而是**每条失败路径能不能给出正确的能力等级**——
 * 把 `READ_ONLY` 误判成 `READ_WRITE` 的后果是每次同步都白跑一遍再报错，
 * 把 `INVALID` 误判成 `READ_WRITE` 的后果是用户以为存档在同步、其实一直在同步一个空目录。
 */
class RootValidatorTest {

    private val home = "/storage/emulated/0"
    private val docs = "$home/Documents"
    private val psp = "$docs/PSP"

    private fun validate(
        path: String,
        fs: FakeFs = FakeFs().apply { preCreate(docs) },
        policy: FakePolicy = FakePolicy(),
        emulatorId: String = "ppsspp",
    ): RootValidation = runBlocking { RootValidator(fs, policy).validate(path, emulatorId) }

    @Test
    fun `正常目录判为可读写且不留探针`() {
        val fs = FakeFs().apply { preCreate(psp) }
        val r = validate(psp, fs)

        assertEquals(RootCapability.READ_WRITE, r.capability)
        assertNull(r.failedStep)
        assertNull(r.warning)
        assertEquals(psp, r.canonicalPath)
        assertTrue(fs.files.isEmpty(), "探针必须清掉，否则会污染存档目录")
    }

    @Test
    fun `过宽的目录直接拒绝 且不写探针`() {
        // 存储根能写、持久、探针也过——只靠前三步拦不住。这一步专门防"能写但写错整片存储"
        val fs = FakeFs().apply { preCreate(home) }
        val r = validate(home, fs, FakePolicy(scope = "这是手机存储的根目录"))

        assertEquals(RootCapability.INVALID, r.capability)
        assertEquals(RootValidator.Step.SCOPE, r.failedStep)
        val msg = assertNotNull(r.message)
        assertTrue(msg.contains("存档目录"), "原因要说清它不该当存档根：$msg")
        assertTrue(fs.files.isEmpty(), "判定在写探针之前，不能往存储根里写东西")
    }

    @Test
    fun `目录不存在但父目录在 自动创建`() {
        val fs = FakeFs().apply { preCreate(docs) }
        val r = validate("$docs/PSP", fs)

        assertEquals(RootCapability.READ_WRITE, r.capability)
        assertTrue(fs.dirs.contains(psp))
    }

    @Test
    fun `父目录不存在时不猜 报不可达`() {
        val r = validate("/storage/emulated/0/NoSuchDir/PSP", FakeFs().apply { preCreate(home) })

        assertEquals(RootCapability.INVALID, r.capability)
        assertEquals(RootValidator.Step.REACHABLE, r.failedStep)
    }

    @Test
    fun `路径指向文件时不是目录`() {
        val fs = FakeFs().apply { preCreate(docs); files[psp] = byteArrayOf(1) }
        val r = validate(psp, fs)

        assertEquals(RootCapability.INVALID, r.capability)
        assertEquals(RootValidator.Step.REACHABLE, r.failedStep)
    }

    @Test
    fun `相对路径直接拒绝`() {
        val r = validate("Documents/PSP")
        assertEquals(RootCapability.INVALID, r.capability)
        assertTrue(r.message!!.contains("绝对路径"))
    }

    @Test
    fun `写失败判为只读而不是有效`() {
        val fs = FakeFs().apply { preCreate(psp); writeFails = true }
        val r = validate(psp, fs)

        assertEquals(RootCapability.READ_ONLY, r.capability)
        assertEquals(RootValidator.Step.WRITABLE, r.failedStep)
    }

    @Test
    fun `能写但读不回 判为只读并清掉探针`() {
        val fs = FakeFs().apply { preCreate(psp); corruptReadBack = true }
        val r = validate(psp, fs)

        assertEquals(RootCapability.READ_ONLY, r.capability)
        assertEquals(RootValidator.Step.WRITABLE, r.failedStep)
        assertTrue(fs.files.isEmpty(), "读回不一致也要尽力清理探针")
    }

    @Test
    fun `探针删不掉仍然可用 但要带警告`() {
        val fs = FakeFs().apply { preCreate(psp); deleteFails = true }
        val r = validate(psp, fs)

        assertEquals(RootCapability.READ_WRITE, r.capability)
        assertNotNull(r.warning)
    }

    @Test
    fun `空目录可写就是可用 不能拿 list 判空`() {
        val fs = FakeFs().apply { preCreate(psp) }
        assertTrue(fs.list(psp)!!.isEmpty(), "前置：这确实是个空目录")

        assertEquals(RootCapability.READ_WRITE, validate(psp, fs).capability)
    }

    @Test
    fun `模拟器写不进时降为只读并点名模拟器`() {
        val policy = FakePolicy(peer = PeerVerdict.DENIED)
        val r = validate(psp, FakeFs().apply { preCreate(psp) }, policy, emulatorId = "ppsspp")

        assertEquals(RootCapability.READ_ONLY, r.capability)
        assertEquals(RootValidator.Step.PEER_WRITABLE, r.failedStep)
        // 点名要用**用户看得懂的名字**（`EmulatorNames` 是唯一判据源）：之前这里直接插内部 id，
        // 卡片上写 "PPSSPP"、提示里写 "ppsspp"，PS2 更糟——界面上根本没出现过 "ps2" 这个词
        assertTrue(r.message!!.contains("PPSSPP"), r.message)
    }

    @Test
    fun `模拟器可写性判不了时放行但提示`() {
        val policy = FakePolicy(peer = PeerVerdict.UNKNOWN)
        val r = validate(psp, FakeFs().apply { preCreate(psp) }, policy)

        assertEquals(RootCapability.READ_WRITE, r.capability)
        assertNotNull(r.warning)
    }

    @Test
    fun `Android data 下的目录判为不持久 且不产生任何写入`() {
        val bad = "$home/Android/data/org.ppsspp.ppsspp/files/PSP"
        val fs = FakeFs().apply { preCreate(bad) }
        val policy = FakePolicy(
            persistence = PersistenceVerdict.no("在 Android/data 下，卸载 PPSSPP 会连存档一起删"),
        )

        val r = validate(bad, fs, policy)

        assertEquals(RootCapability.INVALID, r.capability)
        assertEquals(RootValidator.Step.PERSISTENT, r.failedStep)
        assertTrue(r.message!!.contains("卸载"))
        assertTrue(fs.writes.isEmpty(), "持久性检查前置，不应在临时目录里写探针")
    }

    @Test
    fun `尾部斜杠与重复斜杠归一`() {
        val fs = FakeFs().apply { preCreate(psp) }
        val r = validate("$docs//PSP/", fs)

        assertEquals(RootCapability.READ_WRITE, r.capability)
        assertEquals(psp, r.canonicalPath)
    }

    // ---------------------------------------------------------------- fakes

    private class FakeFs : FileOps {
        val dirs = linkedSetOf<String>()
        val files = mutableMapOf<String, ByteArray>()

        var writeFails = false
        var corruptReadBack = false
        var deleteFails = false

        /** 记录写过的路径，用于断言"没有产生副作用"。 */
        val writes = mutableListOf<String>()

        fun preCreate(path: String) {
            var cur = ""
            for (seg in path.trim('/').split('/')) {
                cur = "$cur/$seg"
                dirs += cur
            }
        }

        override fun canonical(path: String): String {
            val segs = ArrayDeque<String>()
            for (s in path.replace(Regex("/+"), "/").split('/')) {
                when (s) {
                    "", "." -> Unit
                    ".." -> if (segs.isNotEmpty()) segs.removeLast()
                    else -> segs.addLast(s)
                }
            }
            return "/" + segs.joinToString("/")
        }

        override fun kind(path: String): EntryKind = when {
            files.containsKey(path) -> EntryKind.FILE
            dirs.contains(path) -> EntryKind.DIRECTORY
            else -> EntryKind.MISSING
        }

        override fun mkdirs(path: String): Boolean {
            val parent = path.substringBeforeLast('/', "")
            if (!dirs.contains(parent)) return false
            dirs += path
            return true
        }

        override fun writeBytes(path: String, bytes: ByteArray): Boolean {
            if (writeFails) return false
            if (!dirs.contains(path.substringBeforeLast('/', ""))) return false
            files[path] = if (corruptReadBack) ByteArray(bytes.size) else bytes.copyOf()
            writes += path
            return true
        }

        override fun readBytes(path: String): ByteArray? = files[path]

        override fun delete(path: String): Boolean {
            if (deleteFails) return false
            return files.remove(path) != null || dirs.remove(path)
        }

        override fun list(path: String): List<FsEntry>? {
            if (!dirs.contains(path)) return null
            val prefix = if (path == "/") "/" else "$path/"
            return (files.keys + dirs).filter { it != path && it.startsWith(prefix) }
                .map { p ->
                    FsEntry(
                        path = p,
                        name = p.removePrefix(prefix).substringBefore('/'),
                        isDirectory = dirs.contains(p),
                        size = files[p]?.size?.toLong() ?: 0L,
                        lastModified = 0L,
                    )
                }
        }
    }

    private class FakePolicy(
        private val peer: PeerVerdict = PeerVerdict.ALLOWED,
        private val persistence: PersistenceVerdict = PersistenceVerdict.OK,
        private val scope: String? = null,
    ) : PathPolicy {
        override fun peerCanWrite(path: String, emulatorId: String) = peer
        override fun persistenceOf(path: String) = persistence
        override fun scopeRisk(path: String) = scope
    }
}
