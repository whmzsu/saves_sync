package dev.savesync.mobile.sync

import dev.savesync.mobile.domain.PlatformTag
import dev.savesync.mobile.domain.RemoteSlot
import dev.savesync.mobile.domain.SlotKind
import dev.savesync.mobile.spi.RemoteSlotRef
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 恢复页的"同不同构"判断（v1.45）。
 *
 * 两条规则必须钉住，它们是"默认值"的全部内容：
 * 1. **可见**只看架构 + 系统：模拟器/核心版本不同的版本也要留在默认列表里（用户要能选）；
 * 2. **默认勾选**优先完全同构（架构 + 系统 + 核心/模拟器版本），没有再退到同架构同系统。
 *
 * 真机上这两条只在换机时才走得通，所以只能靠单测守。
 */
class PullPlatformFilterTest {

    private val local = PlatformTag("a64", 34, "pp-1.17.1")

    private fun version(key: String, tag: String?, at: Long) = RemoteSlot(
        versionKey = key,
        checksum = key.takeLast(8),
        modifiedAt = at,
        deviceId = "dev00001",
        sizeBytes = 1024,
        platform = tag?.let(PlatformTag::parse),
    )

    private fun item(versions: List<RemoteSlot>, localTag: PlatformTag? = local) = PullItem(
        ref = RemoteSlotRef("ppsspp:ULJM05440", "PPSSPP_STATE/ULJM05440.ppst", SlotKind.FILE),
        emulatorId = "ppsspp",
        emulatorName = "PPSSPP",
        displayName = "ULJM05440",
        remote = versions.first(),
        versions = versions,
        rootPath = "/psp",
        localPath = "/psp/PPSSPP_STATE/ULJM05440.ppst",
        local = LocalPresence.MISSING,
        localPlatform = localTag,
        tagged = versions.any { it.platform != null },
    )

    @Test
    fun `默认勾选完全同构的那一版 哪怕它更旧`() {
        val newest = version("v3", "a64-o34-pp-1.18.0", 300) // 同架构同系统，但模拟器版本不同
        val same = version("v2", "a64-o34-pp-1.17.1", 200) // 完全同构
        val it = item(listOf(newest, same))

        assertEquals("v2", it.defaultVersionKey, "完全同构优先于'更新'：读不出的新版本没有价值")
    }

    @Test
    fun `同架构同系统但版本不同 仍在默认可见列表里`() {
        val newest = version("v3", "a64-o34-pp-1.18.0", 300)
        val same = version("v2", "a64-o34-pp-1.17.1", 200)
        val it = item(listOf(newest, same))

        assertEquals(2, it.samePlatformVersions.size, "用户要能直接看到并选版本不同的那几份")
        assertTrue(it.otherPlatformVersions.isEmpty())
    }

    @Test
    fun `不同架构或不同系统 收进折叠区 但仍可选`() {
        val same = version("v3", "a64-o34-pp-1.17.1", 300)
        val arm32 = version("v2", "a32-o34-pp-1.17.1", 200)
        val otherOs = version("v1", "a64-o31-pp-1.17.1", 100)
        val it = item(listOf(same, arm32, otherOs))

        assertEquals(listOf("v3"), it.samePlatformVersions.map { it.versionKey })
        assertEquals(setOf("v2", "v1"), it.otherPlatformVersions.map { it.versionKey }.toSet())
    }

    @Test
    fun `完全同构都不存在时 退到同架构同系统的最新一版`() {
        val newest = version("v3", "a64-o34-pp-1.18.0", 300)
        val older = version("v2", "a64-o34-pp-1.18.0", 200)
        val other = version("v1", "x64-o34-pp-1.17.1", 100)
        val it = item(listOf(newest, older, other))

        assertEquals("v3", it.defaultVersionKey)
    }

    @Test
    fun `云端没有平台段时不分组 也不改默认`() {
        // 电池存档、或 v1.44 之前上传的版本：一律照旧显示全部，默认最新
        val newest = version("v3", null, 300)
        val older = version("v2", null, 200)
        val it = item(listOf(newest, older))

        assertEquals(false, it.tagged)
        assertEquals(2, it.samePlatformVersions.size)
        assertTrue(it.otherPlatformVersions.isEmpty())
        assertEquals("v3", it.defaultVersionKey)
    }

    @Test
    fun `本机说不清时 不做任何过滤`() {
        // 拿不到 ABI（profile 为空）时 localPlatform 为 null：不能把全部版本折叠成"读不出"
        val a = version("v2", "a64-o34-pp-1.17.1", 200)
        val b = version("v1", "x64-o31-pp-1.17.1", 100)
        val it = item(listOf(a, b), localTag = null)

        assertEquals(2, it.samePlatformVersions.size, "不知道本机是什么，就不能替用户筛掉")
        assertEquals("v2", it.defaultVersionKey)
        assertNull(it.localPlatform)
    }

    @Test
    fun `老客户端传的版本 与带标签的混在一起时 归入折叠区`() {
        val tagged = version("v3", "a64-o34-pp-1.17.1", 300)
        val old = version("v2", null, 200) // 同一槽位里没记平台段的旧版本
        val it = item(listOf(tagged, old))

        assertTrue(it.tagged)
        assertEquals(listOf("v3"), it.samePlatformVersions.map { it.versionKey })
        assertEquals(listOf("v2"), it.otherPlatformVersions.map { it.versionKey },
            "没记录 ≠ 同构：它必须是可展开查看的第二档")
    }

    // ── v1.61：默认勾选的平台判据（真机上 AVD 的 x64 档被默认勾进 arm64 手机的坑） ──

    @Test
    fun `异架构的档默认不勾 但仍可手动勾`() {
        // 云端只有 AVD（x64）传的档，本机是 a64：defaultVersionKey 会兜到它，
        // 但不能默认勾——真机上它曾把 x64 档悄悄恢复进 arm64 手机的目录
        val x64 = version("v1", "x64-o34-pp-1.17.1", 100)
        val it = item(listOf(x64))

        assertEquals("v1", it.defaultVersionKey, "默认那一版仍是它（展开时能选）")
        assertTrue(it.selectable, "异平台档仍允许人工勾选")
        assertEquals(false, it.defaultSelectable, "但默认绝不勾")
        assertTrue(PullPlan(listOf(it), scannedAt = 0).suggestedSelection.isEmpty())
    }

    @Test
    fun `不同系统但同架构的档也默认不勾`() {
        val it = item(listOf(version("v1", "a64-o31-pp-1.17.1", 100)))

        assertEquals(false, it.defaultSelectable, "system 不同也不该默认勾")
    }

    @Test
    fun `同架构同系统核心版本不同的档 仍默认勾`() {
        // 三级退让允许"同平台但核心版本不同"默认勾，不能收得过紧
        val it = item(listOf(version("v3", "a64-o34-pp-1.18.0", 300)))

        assertTrue(it.defaultSelectable)
        assertEquals(setOf("v3"), PullPlan(listOf(it), scannedAt = 0).suggestedSelection)
    }

    @Test
    fun `电池存档无平台段 照旧默认勾`() {
        // !tagged：没有平台可比，不能因为"不是同构"就把普通 MISSING 档漏掉
        val it = item(listOf(version("v3", null, 300)))

        assertEquals(false, it.tagged)
        assertTrue(it.defaultSelectable)
        assertEquals(setOf("v3"), PullPlan(listOf(it), scannedAt = 0).suggestedSelection)
    }

    @Test
    fun `本机说不清架构时 不做平台判断 照旧默认勾`() {
        val it = item(listOf(version("v1", "x64-o31-pp-1.17.1", 100)), localTag = null)

        assertTrue(it.defaultSelectable, "不知道本机是什么，就不能替用户挡掉")
    }

    @Test
    fun `DIFFERENT 的异平台档 仍默认不勾`() {
        val base = item(listOf(version("v1", "x64-o34-pp-1.17.1", 100)))
        val different = base.copy(local = LocalPresence.DIFFERENT)

        assertEquals(false, different.defaultSelectable)
    }
}
