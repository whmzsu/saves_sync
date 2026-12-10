package dev.savesync.mobile.fs

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * SAF tree document id → 绝对路径（v1.27 目录选择器）。
 *
 * 这些字符串直接决定用户选完目录后输入框里出现什么路径，拼错一个字符就会落到
 * "探针找不到存档"的静默失败，所以每条格式都要钉死。
 */
class TreeDocumentIdTest {

    private val primary = "/storage/emulated/0"

    @Test
    fun `主存储顶层目录`() {
        assertEquals("$primary/PSP", TreeDocumentId.toPath("primary:PSP", primary))
        assertEquals("$primary/Documents/PSP", TreeDocumentId.toPath("primary:Documents/PSP", primary))
    }

    @Test
    fun `SD卡卷目录`() {
        assertEquals("/storage/1234-ABCD/PSP", TreeDocumentId.toPath("1234-ABCD:PSP", primary))
        assertEquals(
            "/storage/1234-ABCD/RetroArch/saves",
            TreeDocumentId.toPath("1234-ABCD:RetroArch/saves", primary),
        )
    }

    @Test
    fun `raw前缀直接给绝对路径`() {
        assertEquals("/storage/emulated/0/ppsspp/PSP", TreeDocumentId.toPath("raw:/storage/emulated/0/ppsspp/PSP"))
    }

    @Test
    fun `存储分区根返回null不当存档根`() {
        assertNull(TreeDocumentId.toPath("primary:", primary))
        assertNull(TreeDocumentId.toPath("primary:/", primary))
    }

    @Test
    fun `第三方provider格式返回null走手填降级`() {
        assertNull(TreeDocumentId.toPath("com.example.provider:folder", primary))
        assertNull(TreeDocumentId.toPath("something-weird", primary))
        assertNull(TreeDocumentId.toPath(null, primary))
        assertNull(TreeDocumentId.toPath("   ", primary))
    }

    @Test
    fun `相对路径里的重复斜杠归一`() {
        assertEquals(
            "$primary/PSP/SAVEDATA",
            TreeDocumentId.toPath("primary:PSP//SAVEDATA", primary),
        )
    }
}
