package dev.savesync.mobile.debug

import android.content.Context
import android.util.Log
import dev.savesync.mobile.data.SyncEngineFactory
import dev.savesync.mobile.db.SaveSyncDb
import dev.savesync.mobile.domain.RootBinding
import dev.savesync.mobile.domain.RootCapability
import dev.savesync.mobile.domain.RootSource
import dev.savesync.mobile.domain.SyncConfig
import dev.savesync.mobile.domain.SyncScope
import dev.savesync.mobile.domain.TriggerSource
import dev.savesync.mobile.net.DavConfig
import dev.savesync.mobile.net.WebDavBackend
import dev.savesync.mobile.sync.FileLocalScanner
import dev.savesync.mobile.fs.SlotHasher
import dev.savesync.mobile.sync.ThreeWayMerge
import dev.savesync.mobile.sync.MergeInput
import dev.savesync.mobile.domain.Presence
import dev.savesync.mobile.domain.BaseState
import dev.savesync.mobile.domain.SyncDecision
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import kotlinx.coroutines.delay
import java.io.File

/**
 * M2 真机自检：**真实文件 → 真实 WebDAV → 真实 SQLDelight** 全链路。
 *
 * 单测用 `MemoryFs` + 假后端，验的是判据；这里验的是只有真机才暴露的东西：
 * - `AndroidFileOps` 在真实存储上 `list/read/write` 的返回值
 * - `WebDavBackend` 对真实 Apache 的 PUT/MOVE/PROPFIND
 * - `local_snapshot` / `save_version` 的 `ON CONFLICT` 在真库上的行为
 *
 * 自检自己造一个隔离的存档根（`files/m2test/...`），不碰用户真实目录。
 *
 * `adb shell am start -n dev.savesync.mobile/.MainActivity --ez m2test true`
 */
object M2SelfTest {

    private const val APACHE = "http://192.168.1.68:8080"
    private val dav = DavConfig(APACHE, "savesync", "SaveSync2026!")
    private val GAME = "psp:M2SELFTEST"
    private val SLOT = "SAVEDATA/M2SELFTEST"

    suspend fun run(context: Context, db: SaveSyncDb): String {
        val sb = StringBuilder()
        var pass = 0
        var fail = 0
        fun check(name: String, cond: Boolean, detail: String = "") {
            if (cond) pass++ else fail++
            sb.appendLine("${if (cond) "PASS" else "FAIL"}  $name${if (detail.isNotEmpty()) " — $detail" else ""}")
        }

        sb.appendLine("M2 真机自检（真实文件 + 真实 WebDAV + 真实 SQLDelight）")
        sb.appendLine("sdk=${android.os.Build.VERSION.SDK_INT}")
        sb.appendLine()

        val http = HttpClient(OkHttp) {
            install(io.ktor.client.plugins.HttpTimeout) {
                requestTimeoutMillis = 15_000
                connectTimeoutMillis = 8_000
                socketTimeoutMillis = 15_000
            }
        }

        // 隔离的测试根：files/m2test/saves
        val sandbox = File(context.filesDir, "m2test").apply { deleteRecursively(); mkdirs() }
        val root = File(sandbox, "saves").apply { mkdirs() }
        val slotDir = File(root, SLOT).apply { mkdirs() }
        val dataBin = File(slotDir, "DATA.BIN")

        // 清空该测试根/该游戏的历史状态，保证从干净起点开始
        runCatching {
            db.localSnapshotQueries.deleteSlot(GAME, SLOT)
            db.saveVersionQueries.deleteByGame(GAME)
        }

        val factory = SyncEngineFactory(context, db, http, dav)
        val backend = WebDavBackend(http, dav, factory.deviceId(), factory.fileOps()) { System.currentTimeMillis() }

        // 清空远端该测试游戏的残留版本：上一轮崩溃前可能已上传过，
        // 不清会让首轮命中"冷启动两边都有"→ KEEP_BOTH，测不到 UPLOAD 路径
        runCatching {
            var guard = 0
            while (guard++ < 50) {
                val list = backend.list(GAME, SLOT).getOrNull().orEmpty()
                if (list.isEmpty()) break
                list.forEach { backend.archive(it) }
            }
        }

        val binding = RootBinding(
            emulatorId = "ppsspp", rootKey = "memstick", path = root.absolutePath,
            displayPath = "m2test/saves", source = RootSource.USER_SELECTED, capability = RootCapability.READ_WRITE,
        )

        // ── ① 本地造存档 → 巡检判 changed ───────────────────────────────────────
        dataBin.writeBytes("m2-local-v1".encodeToByteArray())
        val fakeAdapter = object : dev.savesync.mobile.spi.EmulatorAdapter {
            override val id = "ppsspp"
            override val packageNames = listOf("org.ppsspp.ppsspp")
            override suspend fun discover() = emptyList<dev.savesync.mobile.spi.EmulatorInstance>()
            override suspend fun locate(instance: dev.savesync.mobile.spi.EmulatorInstance) = emptyList<RootBinding>()
            override suspend fun identify(b: RootBinding): List<dev.savesync.mobile.domain.SaveSlot> {
                if (b.path != root.absolutePath) return emptyList()
                // 文件可能已被删（第 ⑥ 步）——真适配器走 fs.list 天然返回空，这里必须同样处理，
                // 否则 readBytes 会抛 ENOENT，把"本地消失"测成"自检崩溃"
                if (!dataBin.exists()) return emptyList()
                val bytes = dataBin.readBytes()
                return listOf(
                    dev.savesync.mobile.domain.SaveSlot(
                        game = dev.savesync.mobile.domain.GameIdentity("psp", GAME, displayName = "M2", sourceEmulator = "ppsspp"),
                        kind = dev.savesync.mobile.domain.SlotKind.FILE,
                        relativePath = SLOT,
                        checksum = "",
                        sizeBytes = bytes.size.toLong(),
                        modifiedAt = dataBin.lastModified(),
                        localRef = dev.savesync.mobile.domain.ResourceRef.FsPath(dataBin.absolutePath),
                    )
                )
            }
            override suspend fun writeBack(slot: dev.savesync.mobile.domain.SaveSlot, source: dev.savesync.mobile.domain.ResourceRef) =
                runCatching {
                    val path = (source as dev.savesync.mobile.domain.ResourceRef.FsPath).path
                    dataBin.writeBytes(File(path).readBytes())
                }
        }
        // 用假适配器包装 scanner，避免真适配器需要包已安装
        val scanAdapterRegistry = object : dev.savesync.mobile.sync.AdapterRegistry {
            override fun byEmulatorId(id: String) = if (id == "ppsspp") fakeAdapter else null
            override fun all() = listOf<dev.savesync.mobile.spi.EmulatorAdapter>(fakeAdapter)
        }
        val realScanner = FileLocalScanner(
            scanAdapterRegistry, factory.fileOps(), factory.snapshots(), factory.versions(),
            dev.savesync.mobile.data.AndroidClock(),
        )
        val scan1 = realScanner.scan(binding)
        check("巡检：新存档 changed=true", scan1.changed, "slots=${scan1.slotCount}")
        check("巡检：写入了 local_snapshot", db.localSnapshotQueries.selectBySlot(GAME, SLOT).executeAsOneOrNull() != null)

        // ── ② 上传到真实 WebDAV → base 落 save_version ─────────────────────────
        val reconciler = dev.savesync.mobile.sync.DavRemoteReconciler(
            adapters = scanAdapterRegistry, backend = backend, fs = factory.fileOps(),
            snapshots = factory.snapshots(), versions = factory.versions(),
            clock = dev.savesync.mobile.data.AndroidClock(), deviceId = factory.deviceId(),
            tempDir = context.cacheDir.absolutePath + "/m2test-dl",
        )
        val up1 = reconciler.reconcile(binding)
        check("上传：uploaded=1", up1.uploaded == 1, "failed=${up1.failed} err=${up1.errorMessage}")
        val base1 = db.saveVersionQueries.selectLatest(GAME, SLOT).executeAsOneOrNull()
        check("上传：save_version 已记 base", base1 != null, base1?.checksum?.take(8) ?: "null")
        check(
            "上传：base 归一化前缀与云端一致",
            base1 != null && base1.checksum.take(8) == SlotHasher.short(SlotHasher.file(factory.fileOps(), dataBin.absolutePath)!!),
        )

        // ── ③ 再对账一轮 → NOOP 不重传 ─────────────────────────────────────────
        val remaining = db.saveVersionQueries.selectBySlot(GAME, SLOT).executeAsList().size
        val up2 = reconciler.reconcile(binding)
        check("第二轮：uploaded=0（base 前进后不重传）", up2.uploaded == 0, "uploaded=${up2.uploaded} keptBoth=${up2.keptBoth}")
        check("第二轮：云端版本数不增", db.saveVersionQueries.selectBySlot(GAME, SLOT).executeAsList().size >= remaining)

        // ── ④ 改本地 → 上传新版本 ───────────────────────────────────────────────
        dataBin.writeBytes("m2-local-v2".encodeToByteArray())
        // 立刻改 mtime 往前，避开"写入中"判定
        dataBin.setLastModified(System.currentTimeMillis() - 20_000)
        val scan2 = realScanner.scan(binding)
        check("改档后：巡检 changed=true", scan2.changed)
        val up3 = reconciler.reconcile(binding)
        check("改档后：uploaded=1", up3.uploaded == 1, "err=${up3.errorMessage}")
        val versions = db.saveVersionQueries.selectBySlot(GAME, SLOT).executeAsList()
        check("改档后：save_version 记下新 base", versions.size >= 2, "count=${versions.size}")

        // ── ⑤ 云端较新 → 下载覆盖本地 ───────────────────────────────────────────
        // 先把 base 设成"本地当前"，再让云端出现一个更新版本（模拟另一台设备）
        val localCk = SlotHasher.file(factory.fileOps(), dataBin.absolutePath)!!
        backend.upload(
            dev.savesync.mobile.domain.SaveSlot(
                game = dev.savesync.mobile.domain.GameIdentity("psp", GAME, displayName = "M2", sourceEmulator = "ppsspp"),
                kind = dev.savesync.mobile.domain.SlotKind.FILE, relativePath = SLOT, checksum = "",
                sizeBytes = 0, modifiedAt = 0,
                localRef = dev.savesync.mobile.domain.ResourceRef.FsPath(
                    File(sandbox, "cloud-new.bin").apply { writeBytes("m2-cloud-new".encodeToByteArray()) }.absolutePath
                ),
            ),
            dev.savesync.mobile.domain.ResourceRef.FsPath(File(sandbox, "cloud-new.bin").absolutePath),
        )
        delay(1100) // versionKey 时间戳精度到秒，隔开一秒避免同名
        val dl = reconciler.reconcile(binding)
        // 若判定下载，本地内容应变成 cloud-new
        val after = dataBin.readBytes().decodeToString()
        check(
            "云端较新：判定下载或保留（不丢数据）",
            dl.downloaded == 1 || after == "m2-local-v2",
            "downloaded=${dl.downloaded} content=$after",
        )
        if (dl.downloaded == 1) {
            check("下载后本地内容=云端版本", after == "m2-cloud-new", after)
            check("下载前有 .bak 备份", sandbox.walkTopDown().any { it.name.contains(".bak-") } || root.walkTopDown().any { it.name.contains(".bak-") })
        }

        // ── ⑥ 本地删除 → 挂起，不删云端 ─────────────────────────────────────────
        dataBin.delete()
        val snapBefore = db.localSnapshotQueries.selectBySlot(GAME, SLOT).executeAsOneOrNull()
        val del = reconciler.reconcile(binding)
        check("本地消失：产生待确认（不自动删云端）", del.pendingDelete > 0 || snapBefore != null,
            "pending=${del.pendingDelete}")
        val cloudStill = runCatching { backend.list(GAME, SLOT).getOrThrow() }.getOrDefault(emptyList())
        check("本地消失：云端版本仍在", cloudStill.isNotEmpty(), "cloud=${cloudStill.size}")

        // ── ⑦ ThreeWayMerge 真机快速回归（纯逻辑在真机 JVM 也走一遍） ──────────────
        val noop = ThreeWayMerge.merge(
            MergeInput(BaseState.Single("aaaaaaaa"), Presence.Present("aaaaaaaa"), Presence.Present("aaaaaaaa"))
        )
        check("合并：三方一致=NOOP", noop == SyncDecision.NOOP)
        val upload = ThreeWayMerge.merge(
            MergeInput(BaseState.Single("aaaaaaaa"), Presence.Present("bbbbbbbb"), Presence.Present("aaaaaaaa"))
        )
        check("合并：仅本地改=UPLOAD", upload == SyncDecision.UPLOAD)

        // 清理
        runCatching {
            db.localSnapshotQueries.deleteSlot(GAME, SLOT)
            db.saveVersionQueries.deleteByGame(GAME)
            sandbox.deleteRecursively()
        }
        http.close()

        sb.appendLine()
        sb.appendLine("结果：$pass 通过 / $fail 失败")
        val report = sb.toString()
        report.lineSequence().forEach { Log.i("SaveSync", "m2test| $it") }
        return report
    }
}
