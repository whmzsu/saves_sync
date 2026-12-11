package dev.savesync.mobile.ui

import androidx.compose.runtime.mutableStateOf
import dev.savesync.mobile.domain.CloudConfig
import dev.savesync.mobile.net.DavConfig
import dev.savesync.mobile.net.DavPreflight
import dev.savesync.mobile.net.DavProtocol
import dev.savesync.mobile.net.PreflightReport
import dev.savesync.mobile.net.ServerPresets

/**
 * 配置页的表单状态与动作（UI §4.5）。
 *
 * 逻辑与 UI 分离：这里是纯 Kotlin + Compose State，预检/保存以 lambda 注入，
 * 所以表单行为（选预设预填、测试、前 3 项不过不许保存）能在 commonTest 里验证，
 * 不需要起 Android 或真网络。
 */
data class CloudFormState(
    val presetId: String = "nextcloud",
    val url: String = "",
    val username: String = "",
    val password: String = "",
    val report: PreflightReport? = null,
    val testing: Boolean = false,
    val message: String = "",
)

class CloudConfigController(
    private val probe: suspend (DavConfig) -> PreflightReport,
    private val save: suspend (CloudConfig, String) -> Boolean,
    private val loadConfig: suspend () -> CloudConfig?,
    private val loadPassword: suspend () -> String?,
    private val nowMillis: () -> Long = { 0L },
    private val onSaved: (CloudConfig) -> Unit = {},
) {
    val state = mutableStateOf(CloudFormState())

    /** 进入配置页：已有配置则回填（密码从 Keystore 读，用户不改就沿用）。 */
    suspend fun loadExisting() {
        val c = loadConfig()
        if (c == null) {
            // 地址留空，模板只作 placeholder：v1.51 之前把模板写进 value，
            // 用户点进输入框直接打字（或粘贴）时，输入会**插在模板中间**，
            // 变成 `https://<地址>//http://192.168.1.68:8080/` 这种既不像模板也不像地址的东西，
            // 而且不点全选根本删不干净。占位符不参与值，就没有这个问题。
            state.value = CloudFormState(presetId = ServerPresets.nextcloud.id, url = ServerPresets.nextcloud.prefill)
            return
        }
        state.value = CloudFormState(
            presetId = c.presetId,
            url = c.baseUrl,
            username = c.username,
            password = loadPassword() ?: "",
            report = null,
        )
    }

    fun selectPreset(id: String) {
        val preset = ServerPresets.byId(id)
        // 带 `<域名>` / `<地址>` 的模板只作 placeholder（写进值的话，用户直接打字或粘贴会**插在模板中间**，
        // 变成 `https://<地址>//http://host:8080/`，且不点全选删不干净）。
        // 完全确定的地址（坚果云 `https://dav.jianguoyun.com/dav/`）仍预填——那是真的省一次手打。
        state.value = state.value.copy(presetId = id, url = preset.prefill, report = null, message = "")
    }

    fun editUrl(v: String) = update { copy(url = v, report = null, message = "") }
    fun editUsername(v: String) = update { copy(username = v, report = null, message = "") }
    fun editPassword(v: String) = update { copy(password = v, report = null, message = "") }

    /** 测试连接：先做必填校验，再跑六项预检；异常统一转成"连不上"。 */
    suspend fun testConnection() {
        val s = state.value
        if (s.url.isBlank() || s.username.isBlank() || s.password.isBlank()) {
            update { copy(message = "地址、账号、密码都要填") }
            return
        }
        update { copy(testing = true, message = "正在连接…（最多 10 秒）", report = null) }
        val report = try {
            probe(DavConfig(DavProtocol.normalizeBase(s.url), s.username.trim(), s.password))
        } catch (e: Throwable) {
            update { copy(testing = false, message = "连不上。检查网络或地址") }
            return
        }
        update { copy(testing = false, report = report, message = report.statusText) }
    }

    /** 保存：只有预检通过才允许写盘，且配置对象里绝不带密码。 */
    suspend fun saveConfig(): Boolean {
        val s = state.value
        val report = s.report
        if (report == null || !report.canSave) {
            update { copy(message = "请先通过「测试连接」") }
            return false
        }
        if (s.url.isBlank() || s.username.isBlank() || s.password.isBlank()) {
            update { copy(message = "地址、账号、密码都要填") }
            return false
        }
        val config = CloudConfig(
            presetId = s.presetId,
            baseUrl = DavProtocol.normalizeBase(s.url),
            username = s.username.trim(),
            capabilities = report.capabilities,
            conditionalWrite = report.conditionalWrite,
            remoteCount = report.remoteCount,
            connectedAt = nowMillis(),
        )
        val ok = save(config, s.password)
        if (ok) onSaved(config)
        update { copy(message = if (ok) "已保存，返回主页" else "保存失败，请重试") }
        return ok
    }

    private fun update(block: CloudFormState.() -> CloudFormState) {
        state.value = state.value.block()
    }
}
