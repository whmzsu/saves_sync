package dev.savesync.mobile.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 「用哪个应用打开」的候选清单怎么去重（v1.43）。
 *
 * 清单内容由系统查询决定，这里只钉两件**不依赖具体应用**的事：
 * 同一个包只出现一次（否则用户看到两条同名项会以为是 bug），以及原有顺序不被搅乱。
 */
class FolderAppsTest {

    private fun app(
        pkg: String,
        label: String = pkg,
        kind: FolderUriKind = FolderUriKind.FILE,
    ) = FolderApp(
        label = label,
        packageName = pkg,
        activityName = "$pkg.Main",
        kind = kind,
    )

    @Test
    fun `同一个包只出现一次，先来的赢`() {
        // 一个应用可能同时声明 file:// 与 content:// 两个入口：先查到的那条留下
        val apps = listOf(
            app("com.example.filemanager", "文件管理器", FolderUriKind.FILE),
            app("com.example.filemanager", "文件管理器", FolderUriKind.DOCUMENT),
        )

        val deduped = dedupeFolderApps(apps)

        assertEquals(1, deduped.size)
        assertEquals(FolderUriKind.FILE, deduped.single().kind)
    }

    @Test
    fun `不同应用保持原有顺序`() {
        val apps = listOf(
            app("com.a", "A"),
            app("com.b", "B"),
            app("com.c", "C"),
        )

        assertEquals(listOf("A", "B", "C"), dedupeFolderApps(apps).map { it.label })
    }

    @Test
    fun `没有候选时是空清单，不是 null`() {
        assertTrue(dedupeFolderApps(emptyList()).isEmpty())
    }
}
