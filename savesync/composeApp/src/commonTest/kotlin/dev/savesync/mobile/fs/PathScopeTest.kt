package dev.savesync.mobile.fs

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * 范围判据（架构 §6.4.2 第 5 步）。
 *
 * 这条判据只回答"这个路径是不是整片存储/容器"，不回答"能不能写"。
 * 写在这里而不是 androidMain，是因为真机测不出"不存在的路径"——
 * 第 1 步可达性会先报错，根本走不到范围判断。
 */
class PathScopeTest {

    private val primary = "/storage/emulated/0"

    private fun risk(path: String, primaryVolume: String = primary) = PathScope.risk(path, primaryVolume)

    @Test
    fun `主存储根被拒`() {
        assertEquals("这是手机存储的根目录", risk(primary))
        assertEquals("这是手机存储的根目录", risk("$primary/"), "尾斜杠必须先归一化")
    }

    @Test
    fun `sdcard 符号链接与分区根被拒`() {
        listOf("/sdcard", "/sdcard/", "/mnt/sdcard", "/storage/self/primary", "/storage/emulated", "/", "/storage")
            .forEach { assertNotNull(risk(it), "$it 应被拒") }
    }

    @Test
    fun `工作资料的存储根也被拒`() {
        // 多用户 / 工作资料：/storage/emulated/10 是另一片完整的用户存储
        assertNotNull(risk("/storage/emulated/10"))
        assertNotNull(risk("/storage/emulated/11"))
        // 但它的子目录是合法候选（用户可能真把模拟器装在工作资料里）
        assertNull(risk("/storage/emulated/10/PSP"))
    }

    @Test
    fun `可移动存储的卷根被拒 子目录放行`() {
        assertNotNull(risk("/storage/1234-ABCD"), "SD 卡根")
        assertNotNull(risk("/mnt/media_rw/1234-ABCD"), "可移动卷的真实挂载点")
        assertNull(risk("/storage/1234-ABCD/PSP"), "SD 卡上的模拟器目录是合法根")
        assertNull(risk("/storage/1234-ABCD/Documents/PSP"))
    }

    @Test
    fun `公共集合目录本身被拒`() {
        listOf("Documents", "Download", "DCIM", "Pictures", "Movies", "Music", "Android").forEach {
            assertNotNull(risk("$primary/$it"), "$it 是容器，不是某个模拟器的档位")
        }
    }

    @Test
    fun `公共目录的子目录放行`() {
        assertNull(risk("$primary/Documents/PSP"))
        assertNull(risk("$primary/Download/PSP"))
        assertNull(risk("$primary/RetroArch/saves"))
    }

    @Test
    fun `系统分区被拒`() {
        listOf("/system", "/vendor", "/product", "/apex", "/data", "/data/media/0").forEach {
            assertNotNull(risk(it), "$it 不该当存档根")
        }
        // /data/local/tmp 的语义是"会被系统清理"（第 4 步持久性），不是"太宽"，不在这一步重复拦
        assertNull(risk("/data/local/tmp"))
    }

    @Test
    fun `Android 子目录交给持久性判断 不在这里重复拦`() {
        // Android/data 的语义是"卸载对应应用会删"（第 4 步），不是"太宽"
        assertNull(risk("$primary/Android/data/com.retroarch"))
        assertNull(risk("$primary/Android/media/com.retroarch"))
    }

    @Test
    fun `非主存储的普通目录不误伤`() {
        assertNull(risk("/data/local/tmp2/app"))
        assertNull(risk("/storage/emulated/0/MyEmu/saves"))
    }

    @Test
    fun `主存储路径可配置`() {
        // 工作资料为主存储的设备：primary 是 /storage/emulated/10
        assertEquals("这是手机存储的根目录", risk("/storage/emulated/10", "/storage/emulated/10"))
        assertNotNull(risk("/storage/emulated/0", "/storage/emulated/10"), "另一用户的根同样要拒")
    }
}
