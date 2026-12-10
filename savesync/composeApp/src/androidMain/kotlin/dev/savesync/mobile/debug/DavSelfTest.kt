package dev.savesync.mobile.debug

import android.util.Log
import dev.savesync.mobile.domain.GameIdentity
import dev.savesync.mobile.domain.ResourceRef
import dev.savesync.mobile.domain.SaveSlot
import dev.savesync.mobile.domain.SlotKind
import dev.savesync.mobile.fs.AndroidFileOps
import dev.savesync.mobile.net.DavConfig
import dev.savesync.mobile.net.WebDavBackend
import dev.savesync.mobile.util.sha256Hex
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout

/**
 * 四家 WebDAV 服务端的**真机**往返联调（§8.6 四条硬约束的现场验证）。
 *
 * `adb shell am start -n dev.savesync.mobile/.MainActivity --ez davtest true`
 *
 * 每家都跑同一条链路：探测能力 → 上传 → 列举 → 下载并校验 checksum → 归档 → 再列举。
 * 任何一家在任一步失败都必须报出来——四家行为差异正是这轮要证明"引擎不需要分支"的依据。
 */
object DavSelfTest {

    private data class Target(val name: String, val base: String, val user: String, val pass: String)

    private val targets = listOf(
        Target("Apache mod_dav", "http://192.168.1.68:8080", "savesync", "SaveSync2026!"),
        Target("Alist", "http://192.168.1.68:8191/dav/saves", "admin", "SaveSync2026!"),
        Target("Nextcloud", "http://192.168.1.68:8192/remote.php/dav/files/admin", "admin", "SaveSync2026!"),
        Target("rclone", "http://192.168.1.68:8193", "admin", "SaveSync2026!"),
    )

    private const val GAME_ID = "psp:DAVTST001"
    private const val SLOT = "SAVEDATA/DAVTST001"

    suspend fun run(cacheDir: String): String {
        val sb = StringBuilder()
        var pass = 0
        var fail = 0
        val fs = AndroidFileOps()

        sb.appendLine("WebDAV 四家联调")

        for (t in targets) {
            sb.appendLine()
            sb.appendLine("── ${t.name}  ${t.base}")
            val http = HttpClient(OkHttp) {
                install(HttpTimeout) {
                    requestTimeoutMillis = 20_000
                    connectTimeoutMillis = 8_000
                    socketTimeoutMillis = 20_000
                }
            }
            val backend = WebDavBackend(
                http = http,
                config = DavConfig(t.base, t.user, t.pass),
                deviceId = "davtest1",
                fs = fs,
                nowMillis = { System.currentTimeMillis() },
            )

            fun ok(label: String, detail: String = "") {
                pass++
                sb.appendLine("  PASS $label${if (detail.isEmpty()) "" else " · $detail"}")
            }

            fun bad(label: String, err: String) {
                fail++
                sb.appendLine("  FAIL $label · $err")
            }

            try {
                val caps = backend.probe()
                ok("probe", "MOVE=${caps.atomicWrite} LOCK=${caps.serverLock}")

                // 清场：上一轮遗留版本先归档，保证断言从干净状态开始
                backend.list(GAME_ID, SLOT).getOrNull()?.forEach { backend.archive(it) }

                val before = backend.list(GAME_ID, SLOT).getOrThrow()
                if (before.isEmpty()) ok("list 空目录") else bad("list 空目录", "残留 ${before.size} 条")

                val content = "savesync-${t.name}-roundtrip".encodeToByteArray()
                val src = "$cacheDir/src.sav"
                if (!fs.writeBytes(src, content)) throw IllegalStateException("写本地源文件失败：$src")
                val checksum = backend.upload(slot(content), ResourceRef.FsPath(src)).getOrThrow()
                if (checksum == sha256Hex(content)) ok("upload", checksum.take(8)) else bad("upload", "checksum 不一致")

                val list = backend.list(GAME_ID, SLOT).getOrThrow()
                if (list.size == 1) ok("list 1 条", list[0].versionKey)
                else bad("list 1 条", "实际 ${list.size} 条")

                val remote = list.firstOrNull()
                if (remote == null) {
                    bad("download", "没有可下载版本")
                } else {
                    val dest = "$cacheDir/dl-${t.name.replace(' ', '_')}.sav"
                    backend.download(remote, ResourceRef.FsPath(dest)).getOrThrow()
                    val got = fs.readBytes(dest)
                    if (got != null && got.contentEquals(content)) ok("download + checksum")
                    else bad("download + checksum", "内容不一致")

                    backend.archive(remote).getOrThrow()
                    val after = backend.list(GAME_ID, SLOT).getOrThrow()
                    if (after.isEmpty()) ok("archive 后清空") else bad("archive 后清空", "还剩 ${after.size} 条")
                }
            } catch (e: Throwable) {
                bad("链路中断", "${e::class.simpleName}: ${e.message}")
            } finally {
                http.close()
            }
        }

        sb.appendLine()
        sb.appendLine("结果：$pass 通过 / $fail 失败")
        val report = sb.toString()
        report.lineSequence().forEach { Log.i("SaveSync", "dav| $it") }
        return report
    }

    private fun slot(bytes: ByteArray) = SaveSlot(
        game = GameIdentity(
            platform = "psp",
            gameId = GAME_ID,
            displayName = "DAV 联调",
            sourceEmulator = "ppsspp",
        ),
        kind = SlotKind.FILE,
        relativePath = SLOT,
        checksum = sha256Hex(bytes),
        sizeBytes = bytes.size.toLong(),
        modifiedAt = System.currentTimeMillis(),
        localRef = ResourceRef.FsPath(""),
    )
}
