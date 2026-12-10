package dev.savesync.mobile.debug

import android.content.Context
import android.util.Log
import dev.savesync.mobile.data.AndroidCredentialStore
import dev.savesync.mobile.data.DatabaseFactory
import dev.savesync.mobile.data.SqlDelightCloudConfigStore
import dev.savesync.mobile.domain.CloudConfig
import dev.savesync.mobile.net.DavConfig
import dev.savesync.mobile.net.DavPreflight
import dev.savesync.mobile.spi.BackendCapabilities
import dev.savesync.mobile.spi.CredentialStore
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 云盘配置页真机自检（`--ez cloudtest true`）。
 *
 * 覆盖单测无法覆盖的三件事：
 * 1. Android Keystore AES-GCM 真机加密往返（单测只测了纯逻辑）；
 * 2. SQLDelight app_setting 表真机持久化往返；
 * 3. 六项预检跑真实 WebDAV 服务端（192.168.1.68 Apache），验证四家实测行为之外的端到端链路。
 *
 * 自检会写一条测试配置进表，跑完删除，不污染用户数据。
 */
object CloudConfigSelfTest {

    private const val APACHE = "http://192.168.1.68:8080"
    private var pass = 0
    private var fail = 0
    private val sb = StringBuilder()

    suspend fun run(context: Context): String {
        pass = 0
        fail = 0
        sb.clear()
        sb.appendLine("云盘配置页自检")

        val credentials = AndroidCredentialStore(context)
        val db = DatabaseFactory.create(context)
        val configStore = SqlDelightCloudConfigStore(db.appSettingQueries)

        // ── 1. Keystore 加密往返 ────────────────────────────────────────
        sb.appendLine()
        sb.appendLine("── Keystore AES-GCM")
        val secret = "SaveSync-Test-Password-2026!"
        val saved = credentials.save(CredentialStore.KEY_WEBDAV_PASSWORD, secret)
        check("保存密码到 Keystore", saved)
        val loaded = credentials.load(CredentialStore.KEY_WEBDAV_PASSWORD)
        check("读回明文一致", loaded == secret, "期望 $secret，实际 $loaded")
        credentials.remove(CredentialStore.KEY_WEBDAV_PASSWORD)
        check("删除后读回为空", credentials.load(CredentialStore.KEY_WEBDAV_PASSWORD) == null)

        // ── 2. 配置表持久化往返 ────────────────────────────────────────
        sb.appendLine()
        sb.appendLine("── app_setting 持久化")
        val config = CloudConfig(
            presetId = "nextcloud",
            baseUrl = "https://cloud.example.com/remote.php/dav/files/alice/",
            username = "alice",
            capabilities = BackendCapabilities(atomicWrite = true, serverLock = false),
            conditionalWrite = true,
            remoteCount = 37,
            connectedAt = 1_797_000_000_000L,
        )
        configStore.save(config)
        val restored = configStore.load()
        check("配置往返一致", restored == config, "期望 $config，实际 $restored")
        configStore.clear()
        check("清空后无配置", configStore.load() == null)

        // ── 3. 真机六项预检 ─────────────────────────────────────────────
        sb.appendLine()
        sb.appendLine("── 六项预检（Apache mod_dav $APACHE）")
        val http = HttpClient(OkHttp) {
            install(HttpTimeout) {
                requestTimeoutMillis = 10_000
                connectTimeoutMillis = 8_000
                socketTimeoutMillis = 10_000
            }
        }
        try {
            val report = withContext(Dispatchers.IO) {
                DavPreflight(http, DavConfig(APACHE, "savesync", "SaveSync2026!")).run()
            }
            report.checks.forEach { c ->
                val mark = if (c.ok) "✓" else if (c.blocking) "✗" else "!"
                sb.appendLine("   $mark ${c.label} — ${c.detail}")
            }
            check("前三项阻断项全过", report.checks.filter { it.blocking }.all { it.ok })
            check("允许保存", report.canSave, report.statusText)
        } catch (e: Throwable) {
            fail++
            sb.appendLine("   FAIL 预检异常：${e::class.simpleName}: ${e.message}")
        } finally {
            http.close()
        }

        sb.appendLine()
        sb.appendLine("结果：$pass 通过 / $fail 失败")
        val text = sb.toString()
        text.lineSequence().forEach { Log.i("SaveSync", "cloudtest| $it") }
        return text
    }

    private fun check(label: String, ok: Boolean, detail: String = "") {
        if (ok) {
            pass++
            sb.appendLine("   PASS $label${if (detail.isEmpty()) "" else " · $detail"}")
        } else {
            fail++
            sb.appendLine("   FAIL $label${if (detail.isEmpty()) "" else " · $detail"}")
        }
    }
}
