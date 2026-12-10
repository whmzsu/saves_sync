package dev.savesync.mobile.net

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ServerPresetTest {

    @Test
    fun `五家预设齐全且其他在最后`() {
        assertEquals(5, ServerPresets.all.size)
        assertEquals("other", ServerPresets.all.last().id)
    }

    @Test
    fun `按 id 查找 未知 id 回落到其他`() {
        assertEquals("nextcloud", ServerPresets.byId("nextcloud").id)
        assertEquals("other", ServerPresets.byId("nonexistent").id)
    }

    @Test
    fun `各家模板与实测 URL 格式一致`() {
        assertEquals("https://<域名>/remote.php/dav/files/<用户名>/", ServerPresets.nextcloud.urlTemplate)
        assertEquals("https://<地址>:5006/", ServerPresets.synology.urlTemplate)
        assertEquals("https://dav.jianguoyun.com/dav/", ServerPresets.jianguoyun.urlTemplate)
        assertEquals("http://<地址>:5244/dav/", ServerPresets.alist.urlTemplate)
        assertEquals("", ServerPresets.other.urlTemplate)
    }

    @Test
    fun `模板替换占位符 未提供的原样保留`() {
        val filled = ServerPresets.fill(
            ServerPresets.nextcloud.urlTemplate,
            mapOf("域名" to "cloud.example.com"),
        )
        assertEquals("https://cloud.example.com/remote.php/dav/files/<用户名>/", filled)
    }

    @Test
    fun `模板全部占位符替换后无尖括号`() {
        val filled = ServerPresets.fill(
            ServerPresets.nextcloud.urlTemplate,
            mapOf("域名" to "cloud.example.com", "用户名" to "alice"),
        )
        assertEquals("https://cloud.example.com/remote.php/dav/files/alice/", filled)
        assertTrue('<' !in filled && '>' !in filled)
    }

    @Test
    fun `坚果云模板无占位符 选中即得可用地址`() {
        val filled = ServerPresets.fill(ServerPresets.jianguoyun.urlTemplate, emptyMap())
        assertEquals("https://dav.jianguoyun.com/dav/", filled)
    }
}
