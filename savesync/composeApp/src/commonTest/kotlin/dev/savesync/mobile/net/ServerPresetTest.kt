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
        // 通用 WebDAV：只预填到 host，路径留给用户（各家不同，猜错就是必然 404）
        assertEquals("https://<地址>/", ServerPresets.other.urlTemplate)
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
    fun `通用 WebDAV 填完主机就是可用地址`() {
        val filled = ServerPresets.fill(ServerPresets.other.urlTemplate, mapOf("地址" to "nas.example.com:dav"))
        // 占位符替换不能把用户填的路径吞掉，也不能留下尖括号
        assertEquals("https://nas.example.com:dav/", filled)
        assertTrue('<' !in filled)
    }

    @Test
    fun `坚果云模板无占位符 选中即得可用地址`() {
        val filled = ServerPresets.fill(ServerPresets.jianguoyun.urlTemplate, emptyMap())
        assertEquals("https://dav.jianguoyun.com/dav/", filled)
    }
}
