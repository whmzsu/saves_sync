package dev.savesync.mobile.ui

import dev.savesync.mobile.sync.PullPhase
import dev.savesync.mobile.sync.PullProgress
import dev.savesync.mobile.sync.SyncPhase
import dev.savesync.mobile.sync.SyncProgress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** 进度文案（v0.3.48）：数量口径、不出现百分比/剩余时间。 */
class ProgressTextTest {

    @Test
    fun `同步阶段与传输序号文案`() {
        assertEquals(
            "正在检查本机 1/3：RetroArch",
            ProgressText.sync(SyncProgress(SyncPhase.SCAN, rootIndex = 1, rootTotal = 3, emulatorName = "RetroArch")),
        )
        assertEquals(
            "正在核对 2/3：melonDS",
            ProgressText.sync(SyncProgress(SyncPhase.RECONCILE, rootIndex = 2, rootTotal = 3, emulatorName = "melonDS")),
        )
        assertEquals(
            "正在上传第 4 个：PokemonBlack",
            ProgressText.sync(SyncProgress(SyncPhase.UPLOAD, transferOrdinal = 4, slotName = "PokemonBlack")),
        )
        assertEquals(
            "正在下载第 1 个：NestedGame",
            ProgressText.sync(SyncProgress(SyncPhase.DOWNLOAD, transferOrdinal = 1, slotName = "NestedGame")),
        )
        // 同步句里不出现"共/百分比/剩"：总传输量事先不可知，不许编造
        val all = listOf(SyncPhase.SCAN, SyncPhase.RECONCILE, SyncPhase.UPLOAD, SyncPhase.DOWNLOAD).map {
            ProgressText.sync(SyncProgress(it, 1, 2, "X", 1, "Y"))
        }
        assertTrue(all.none { "%" in it || "剩" in it || "预计" in it })
    }

    @Test
    fun `恢复主句与阶段副行`() {
        val p = PullProgress(2, 5, "PokemonBlack", PullPhase.DOWNLOADING)
        assertEquals("正在恢复 2/5：PokemonBlack", ProgressText.pull(p))
        assertEquals("下载中", ProgressText.pullPhase(PullPhase.DOWNLOADING))
        assertEquals("校验中", ProgressText.pullPhase(PullPhase.VERIFYING))
        assertEquals("写回中", ProgressText.pullPhase(PullPhase.WRITING))
    }

    @Test
    fun `恢复进度条只按已完成份数推进`() {
        // 第 k 份进行中 = 已完成 k-1 份；不按字节编造
        assertEquals(0f, ProgressText.pullFraction(PullProgress(1, 4, "A", PullPhase.DOWNLOADING)))
        assertEquals(0.5f, ProgressText.pullFraction(PullProgress(3, 4, "A", PullPhase.DOWNLOADING)))
        assertEquals(0f, ProgressText.pullFraction(PullProgress(1, 0, "A", PullPhase.DOWNLOADING)))
    }

    @Test
    fun `主页按钮与节奏带在同步中用进度句 其他时候保持原样`() {
        val p = SyncProgress(SyncPhase.UPLOAD, transferOrdinal = 2, slotName = "PokemonBlack")
        assertEquals("同步存档", ProgressText.homeButtonLabel(syncing = false, progress = null, stageLabel = null))
        assertEquals("同步中…", ProgressText.homeButtonLabel(syncing = true, progress = p, stageLabel = "检查云端…"))
        // 只有预检阶段、尚无进度句时按钮沿用阶段标签（检查云端…）
        assertEquals("检查云端…", ProgressText.homeButtonLabel(syncing = true, progress = null, stageLabel = "检查云端…"))
        assertEquals("同步中…", ProgressText.homeButtonLabel(syncing = true, progress = null, stageLabel = null))

        assertEquals("每 10 分钟检查 · 下次稍后", ProgressText.homeSyncLine(false, null, null, "每 10 分钟检查 · 下次稍后"))
        assertEquals("正在上传第 2 个：PokemonBlack", ProgressText.homeSyncLine(true, p, "检查云端…", "idle"))
        assertEquals("正在检查云端…", ProgressText.homeSyncLine(true, null, "检查云端…", "idle"))
        assertEquals("同步中…", ProgressText.homeSyncLine(true, null, null, "idle"))
    }

    /** v0.3.49：阶段边界取消的三态文案，口径仍是数量，不写失败也不说"完成"。 */
    @Test
    fun `停止态文案按已完成份数与传输次数如实报数`() {
        val p = PullProgress(2, 5, "PokemonBlack", PullPhase.WRITING)
        assertEquals("正在停止…（已完成 1/5）", ProgressText.pullStopping(p))
        assertEquals("正在停止…", ProgressText.pullStopping(null))
        assertEquals("已停止：已恢复 1 个，剩余 4 个未恢复", ProgressText.pullStopped(1, 5))
        assertEquals("正在停止…（已完成 3 次传输）", ProgressText.homeSyncStopping(3))
        assertEquals("正在停止…", ProgressText.homeSyncStopping(0))
        assertEquals("已停止同步，完成 3 次传输，其余未处理", ProgressText.syncStopped(3))
        assertEquals("取消", ProgressText.homeCancelLabel(false))
        assertEquals("正在停止…", ProgressText.homeCancelLabel(true))
        assertEquals("取消恢复", ProgressText.restoreButtonLabel(true, false, 3))
        assertEquals("正在停止…", ProgressText.restoreButtonLabel(true, true, 3))
        assertEquals("恢复 3 个存档", ProgressText.restoreButtonLabel(false, false, 3))
        assertEquals("正在停止…（已完成 3 次传输）", ProgressText.homeSyncLine(true, null, null, "idle", stopping = true, transfers = 3))
        assertEquals("已停止同步，完成 3 次传输，其余未处理",
            ProgressText.homeSyncLine(false, null, null, "idle", stoppedText = ProgressText.syncStopped(3)))
    }
}
