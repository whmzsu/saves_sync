package dev.savesync.mobile.sync

import dev.savesync.mobile.domain.RootBinding
import dev.savesync.mobile.domain.RootSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 路径重叠判定（v1.37）。
 *
 * 这条判错的两个方向都很难在真机上发现：**漏判** = 同一批文件被两条链路各传一遍、
 * 恢复时互相覆盖；**误判** = 用户永远加不进来那个合法的目录。所以既要有正例也要有反例。
 */
class PathOverlapTest {

    private fun b(
        emulatorId: String,
        path: String,
        rootKey: String = "memstick",
        label: String? = null,
    ) = RootBinding(
        emulatorId = emulatorId,
        rootKey = rootKey,
        path = path,
        displayPath = path,
        source = RootSource.DEFAULT,
        customLabel = label,
    )

    @Test
    fun `归一化只做斜杠与首尾空白`() {
        assertEquals("/a/b", PathOverlap.normalize("/a/b/"))
        assertEquals("/a/b", PathOverlap.normalize("//a//b"))
        assertEquals("/a/b", PathOverlap.normalize(" /a/b "))
        // 根不能变成空串：那会让 "/" 看起来像"谁都不是的子目录"
        assertEquals("/", PathOverlap.normalize("/"))
    }

    @Test
    fun `同一目录 末尾斜杠不同也算同一目录`() {
        assertEquals(PathRelation.SAME, PathOverlap.relation("/a/b", "/a/b/"))
    }

    @Test
    fun `一父一子两个方向都是嵌套`() {
        assertEquals(PathRelation.NESTED, PathOverlap.relation("/a/b", "/a/b/c"))
        assertEquals(PathRelation.NESTED, PathOverlap.relation("/a/b/c", "/a/b"))
    }

    /** 前缀相同但不是同一层：`/a/bc` 不在 `/a/b` 下面。按字符串 `startsWith` 判就会误拒。 */
    @Test
    fun `前缀相同但不同层 不算嵌套`() {
        assertEquals(PathRelation.DISJOINT, PathOverlap.relation("/a/bc", "/a/b"))
        assertEquals(PathRelation.DISJOINT, PathOverlap.relation("/storage/emulated/0/PSP2", "/storage/emulated/0/PSP"))
    }

    @Test
    fun `存储根包住一切`() {
        assertEquals(PathRelation.NESTED, PathOverlap.relation("/", "/storage"))
        assertEquals(PathRelation.NESTED, PathOverlap.relation("/storage", "/"))
    }

    /** 改自己那条（同 emulatorId + rootKey）不算冲突，否则用户永远改不了已确认的目录。 */
    @Test
    fun `同一条绑定与自己不比`() {
        val old = b("custom:甲", "/a", rootKey = "dir", label = "甲")
        val moved = old.copy(path = "/a/新位置")
        assertNull(PathOverlap.find(moved, listOf(old)))
    }

    @Test
    fun `不同模拟器指向同一目录是冲突`() {
        val existing = b("custom:甲", "/a", rootKey = "dir", label = "甲")
        val candidate = b("custom:乙", "/a/", rootKey = "dir", label = "乙")
        val c = assertNotNull(PathOverlap.find(candidate, listOf(existing)))
        assertEquals(PathRelation.SAME, c.relation)
    }

    @Test
    fun `候选在别人目录里面 与 别人在候选里面 说法不同`() {
        val parent = b("ppsspp", "/storage/emulated/0/PSP")
        val inside = PathOverlap.find(b("custom:乙", "/storage/emulated/0/PSP/SAVEDATA", "dir"), listOf(parent))
        assertTrue(assertNotNull(inside).candidateInside, "候选在父目录里面")

        val outside = PathOverlap.find(b("custom:乙", "/storage/emulated/0", "dir"), listOf(parent))
        assertTrue(!assertNotNull(outside).candidateInside, "父目录在候选里面")
    }

    /** 拒绝理由必须点名"是谁占了"：只说"路径冲突"，用户会以为是自己打错了。 */
    @Test
    fun `拒绝理由点出占用者`() {
        val owner = b("ppsspp", "/storage/emulated/0/PSP")
        val msg = PathOverlap.describe(assertNotNull(PathOverlap.find(b("custom:乙", "/storage/emulated/0/PSP", "dir"), listOf(owner))))
        assertTrue(msg.contains("PPSSPP"), msg)
        assertTrue(msg.contains("/storage/emulated/0/PSP"), msg)

        val customOwner = b("custom:甲", "/a", rootKey = "dir", label = "小霸王")
        val msg2 = PathOverlap.describe(assertNotNull(PathOverlap.find(b("custom:乙", "/a/b", "dir"), listOf(customOwner))))
        assertTrue(msg2.contains("小霸王"), "自定义目录要说用户起的名字，不是说 custom:甲")
    }
}
