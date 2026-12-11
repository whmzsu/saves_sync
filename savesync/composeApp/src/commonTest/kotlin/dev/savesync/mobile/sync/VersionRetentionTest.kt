package dev.savesync.mobile.sync

import dev.savesync.mobile.domain.PlatformTag
import dev.savesync.mobile.domain.RemoteSlot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 云端版本保留（v1.49）。
 *
 * 这条策略直接删用户云端的东西，所以每条用例都写清"为什么不能那样删"，
 * 而不只是断言个数。
 */
class VersionRetentionTest {

    private fun v(
        at: Long,
        ck: String = "aaaaaaaa",
        platform: PlatformTag? = null,
    ) = RemoteSlot(
        versionKey = versionKeyOf(at, ck, platform),
        checksum = ck,
        modifiedAt = at,
        deviceId = "dev1",
        sizeBytes = 1000,
        platform = platform,
    )

    /** 与 `DavProtocol.versionKey` 同形的名字（这里不引 net 包，保持策略测试只依赖 domain）。 */
    private fun versionKeyOf(at: Long, ck: String, platform: PlatformTag?) =
        "v$at-dev1-$ck" + (platform?.let { "-${it.encoded}" } ?: "")

    @Test
    fun `不超过保留数时一个都不动`() {
        val vs = (1..10).map { v(it.toLong()) }

        val plan = VersionRetention.plan(vs, keep = 10)

        assertEquals(0, plan.evict.size)
        assertEquals(10, plan.keep.size)
    }

    @Test
    fun `超出的部分按时间从旧到新淘汰`() {
        val vs = (1..12).map { v(it.toLong()) }

        val plan = VersionRetention.plan(vs, keep = 10)

        assertEquals(setOf(1L, 2L), plan.evict.map { it.modifiedAt }.toSet())
        assertEquals(10, plan.keep.size)
    }

    @Test
    fun `传进来的顺序乱掉也按时间判新旧`() {
        // 服务端返回顺序不可依赖：这里把最旧的放在列表第一个
        val vs = listOf(v(1), v(5), v(3), v(2), v(4))

        val plan = VersionRetention.plan(vs, keep = 4)

        assertEquals(listOf(1L), plan.evict.map { it.modifiedAt }, "最旧的 1 走，其余按时间留")
    }

    @Test
    fun `mtime 全相同时用版本名里的时间戳兜底`() {
        // 某些 WebDAV 对目录型槽位回 0/同值；versionKey 以 UTC 时间戳开头，字典序即时间序
        val vs = (1..5).map {
            RemoteSlot(
                versionKey = "v${1700000000 + it}-dev1-aaaaaaaa",
                checksum = "aaaaaaaa",
                modifiedAt = 0,
                deviceId = "dev1",
                sizeBytes = 1,
            )
        }

        val plan = VersionRetention.plan(vs, keep = 3)

        assertEquals(
            listOf("v1700000001-dev1-aaaaaaaa", "v1700000002-dev1-aaaaaaaa"),
            plan.evict.map { it.versionKey }.sorted(),
            "留最新的 3 个，即 …/05、04、03",
        )
    }

    @Test
    fun `每个不同平台的最近一版总会留着`() {
        // 一台 a64 设备传了 5 版，另一台 x64 只传过 1 版（且最旧）
        val a64 = PlatformTag("a64", 37, "ra-mgba")
        val x64 = PlatformTag("x64", 33, "ra-mgba")
        val vs = listOf(v(1, "x64x64x6", x64)) + (2..6).map { v(it.toLong(), "a64a64a$it", a64) }

        val plan = VersionRetention.plan(vs, keep = 2)

        assertTrue(
            plan.keep.any { it.platform == x64 },
            "唯一一份 x64 版本不能被当作'最旧'删掉，否则换设备恢复会静默失去它",
        )
        assertTrue(plan.keep.any { it.modifiedAt == 6L }, "同平台里最新的那版仍在")
        assertEquals(3, plan.evict.size, "a64 的 2..4 三版被淘汰；5、6 在保留区，x64 那份被保险留下")
    }

    @Test
    fun `电池存档没有平台标签 不享受保险`() {
        // 全是 null 标签（老客户端 / 电池存档）：谁都能用，所以纯按时间淘汰
        val vs = (1..8).map { v(it.toLong()) }

        val plan = VersionRetention.plan(vs, keep = 3)

        assertEquals(5, plan.evict.size)
        assertEquals(setOf(6L, 7L, 8L), plan.keep.map { it.modifiedAt }.toSet())
    }

    @Test
    fun `刚上传的那一版永远不淘汰`() {
        // 极端：keep=1 且刚传的那版 mtime 反而更小（服务端时钟偏差），也要保它
        val newest = v(9, "newnewne")
        val vs = listOf(v(1), v(2), newest)

        val plan = VersionRetention.plan(vs, keep = 1, protect = newest.versionKey)

        assertTrue(plan.keep.any { it.versionKey == newest.versionKey })
        assertTrue(plan.evict.none { it.versionKey == newest.versionKey })
    }

    @Test
    fun `keep 小于 1 时不清空云端`() {
        val vs = (1..5).map { v(it.toLong()) }

        val plan = VersionRetention.plan(vs, keep = 0)

        assertEquals(0, plan.evict.size, "0 份等于删库，不是可配置的值——宁可不动")
    }
}
