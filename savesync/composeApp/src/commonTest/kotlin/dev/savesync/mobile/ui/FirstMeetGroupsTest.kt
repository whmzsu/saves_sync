package dev.savesync.mobile.ui

import dev.savesync.mobile.domain.SlotKind
import dev.savesync.mobile.sync.FirstMeetItem
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * 首次相遇弹窗的列表分组（v0.54 / 0.3.32）。
 *
 * 咬住两条：① 按模拟器分组、组间按显示名排序；② **列全**——不再只给前 4 条
 * （从前 `take(4)` + "…还有 N 个"，多模拟器场景用户看不到全局却要统一选择）。
 */
class FirstMeetGroupsTest {

    private fun item(
        emulatorId: String,
        gameId: String,
        slotPath: String = "SAVEDATA/$gameId",
        kind: SlotKind = SlotKind.DIRECTORY,
        rootPath: String = "/sdcard/$emulatorId",
    ) = FirstMeetItem(
        emulatorId = emulatorId,
        gameId = gameId,
        slotPath = slotPath,
        rootPath = rootPath,
        slotKind = kind,
        localChecksum = "aaaa1111",
        remoteVersionKey = "v1-dev-aaaa1111",
        remoteChecksum = "bbbb2222",
        remoteModifiedAt = 1_000L,
        remoteDeviceId = "other",
        sizeBytes = 100L,
    )

    @Test
    fun `按模拟器分组 组间按显示名排序 组内保持输入顺序`() {
        val a = item("vita3k", "GRZB00002")
        val b = item("ppsspp", "ULJM05440")
        val c = item("ppsspp", "ULJS00001")

        val groups = firstMeetGroupsOf(listOf(a, b, c))

        assertEquals(listOf("PPSSPP", "Vita3K"), groups.map { it.first })
        assertEquals(listOf(b, c), groups[0].second)
        assertEquals(listOf(a), groups[1].second)
    }

    @Test
    fun `超过四条也全部列出 不截断`() {
        val items = (1..6).map { item("ppsspp", "GAME$it") }

        val groups = firstMeetGroupsOf(items)

        assertEquals(1, groups.size)
        assertEquals(6, groups.single().second.size, "6 条必须全在，不能只留前 4 条")
        assertEquals(items, groups.single().second, "组内顺序与输入一致，不漏不重")
    }

    @Test
    fun `空列表没有分组`() {
        assertEquals(emptyList(), firstMeetGroupsOf(emptyList()))
    }

    @Test
    fun `整目录条目只显示目录名加整个目录`() {
        val whole = item(
            "custom:SyncMeet2",
            "custom:SyncMeet2",
            slotPath = "root",
            kind = SlotKind.DIRECTORY,
            rootPath = "/sdcard/SyncMeet2",
        )

        assertEquals("SyncMeet2（整个目录）", whole.displayName)
        // 自定义目录不在 EmulatorNames 表里，组头退回兜底名——只要不崩、仍能分组即可
        val groups = firstMeetGroupsOf(listOf(whole))
        assertEquals(1, groups.single().second.size)
    }
}
