package dev.savesync.mobile.ui

import dev.savesync.mobile.domain.CloudConfig
import dev.savesync.mobile.net.DavConfig
import dev.savesync.mobile.net.PreflightCheck
import dev.savesync.mobile.net.PreflightReport
import dev.savesync.mobile.spi.BackendCapabilities
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CloudConfigControllerTest {

    private val passingReport = PreflightReport(
        checks = listOf(
            PreflightCheck("root", "根目录", true, true, ""),
            PreflightCheck("mkcol", "建目录", true, true, ""),
            PreflightCheck("rw", "读写", true, true, ""),
        ),
        canSave = true,
        capabilities = BackendCapabilities(atomicWrite = true),
        conditionalWrite = false,
        remoteCount = 37,
        fatal = null,
        statusText = "连接成功 · 已发现 37 个云端存档",
    )

    private fun controller(
        report: PreflightReport = passingReport,
        saveOk: Boolean = true,
        saved: MutableList<Pair<CloudConfig, String>> = mutableListOf(),
    ) = CloudConfigController(
        probe = { report },
        save = { c, p -> saved += c to p; saveOk },
        loadConfig = { null },
        loadPassword = { null },
        nowMillis = { 1L },
    ) to saved

    @Test
    fun `选预设预填地址模板`() = runTest {
        val (c, _) = controller()
        c.selectPreset("nextcloud")
        assertEquals("https://<域名>/remote.php/dav/files/<用户名>/", c.state.value.url)
        c.selectPreset("jianguoyun")
        assertEquals("https://dav.jianguoyun.com/dav/", c.state.value.url)
        c.selectPreset("other")
        // WebDAV 也给骨架：改占位符比从零打一条 URL 强，未替换的 <地址> 会让测试连接失败，
        // 不会变成一条被悄悄保存的假配置
        assertEquals("https://<地址>/", c.state.value.url)
    }

    @Test
    fun `改地址后清空旧预检结果 防止拿旧结果保存新地址`() = runTest {
        val (c, _) = controller()
        c.testWithFullForm(report = passingReport)
        assertTrue(c.state.value.report != null)
        c.editUrl("https://changed/dav/")
        assertNull(c.state.value.report)
    }

    @Test
    fun `必填不全时测试不跑预检`() = runTest {
        var probeCalls = 0
        val c = CloudConfigController(
            probe = { probeCalls++; passingReport },
            save = { _, _ -> true },
            loadConfig = { null },
            loadPassword = { null },
        )
        c.testConnection()
        assertEquals(0, probeCalls)
        assertTrue(c.state.value.message.contains("都要填"))
    }

    @Test
    fun `预检通过后保存 配置对象不含密码`() = runTest {
        val (c, saved) = controller()
        c.testWithFullForm(report = passingReport)
        assertTrue(c.saveConfig())

        assertEquals(1, saved.size)
        val (config, password) = saved[0]
        assertEquals("saveSecret", password)
        assertEquals("https://cloud.example.com/dav/", config.baseUrl)
        assertEquals("alice", config.username)
        assertEquals(37, config.remoteCount)
        assertTrue(config.capabilities.atomicWrite)
        // 配置里没有密码字段——编译期即保证，这里只确认 URL/账号正确
        assertFalse(config.baseUrl.contains("saveSecret"))
    }

    @Test
    fun `预检未通过时不许保存`() = runTest {
        val blocked = passingReport.copy(canSave = false, statusText = "读写失败")
        val (c, saved) = controller(report = blocked)
        c.testWithFullForm(report = blocked)
        assertFalse(c.saveConfig())
        assertTrue(saved.isEmpty())
        assertTrue(c.state.value.message.contains("测试连接"))
    }

    @Test
    fun `没测过直接保存也被拦`() = runTest {
        val (c, saved) = controller()
        assertFalse(c.saveConfig())
        assertTrue(saved.isEmpty())
    }

    @Test
    fun `保存失败给出提示但保留预检结果`() = runTest {
        val (c, _) = controller(saveOk = false)
        c.testWithFullForm(report = passingReport)
        assertFalse(c.saveConfig())
        assertTrue(c.state.value.message.contains("保存失败"))
        assertTrue(c.state.value.report != null)
    }

    /** 填好三项必填字段并跑一次预检。 */
    private suspend fun CloudConfigController.testWithFullForm(report: PreflightReport) {
        editUrl("https://cloud.example.com/dav/")
        editUsername("alice")
        editPassword("saveSecret")
        testConnection()
        // 注入的 probe 恒定返回传入的 report；若测试要换 report，需在 controller 构造时指定
        assertEquals(report.statusText, state.value.message)
    }
}
