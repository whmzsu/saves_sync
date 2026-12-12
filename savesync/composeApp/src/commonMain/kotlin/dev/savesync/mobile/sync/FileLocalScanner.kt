package dev.savesync.mobile.sync

import dev.savesync.mobile.domain.RootBinding
import dev.savesync.mobile.domain.RootCapability
import dev.savesync.mobile.domain.SaveSlot
import dev.savesync.mobile.domain.SaveVersion
import dev.savesync.mobile.domain.VersionState
import dev.savesync.mobile.fs.EntryKind
import dev.savesync.mobile.fs.FileOps
import dev.savesync.mobile.fs.SlotHasher

/**
 * 本地巡检真实现（架构 §5.1.3 第 ① 步：**只读，不联网**）。
 *
 * 三条必须写死的判据：
 *
 * 1. **`changed` 以 `save_version` 的 base（上次成功同步的版本）为基准**，不是"上次巡检看到的"。
 *    否则文件刚改完、本轮因不稳定被判 `DEFERRED`，快照却已更新成新 checksum，
 *    下一轮就判"没变化"→ **永久漏传**。以 base 为准时，只有真正上传成功、base 前进后才算"没变"。
 * 2. **只读根 / 路径不可达 → 直接返回"无变化"**，绝不进入消失检测。
 *    M0 实测：无权限时 `list` 返回空而不是报错，把它当"全删了"是第一个毁档路径（§5.2.1 熔断 1）。
 * 3. **消失检测带批量熔断**：一次消失 > 10 个或 > 30% → 宁可当"没变化"不动作（§5.2.1 熔断 2）。
 *    例外：根内只有一两个槽位时比例恒超阈值（1/1=100%），这类根按绝对数判——
 *    只消失 1 个就算真删，否则删档会永久静默（见 [isSuspiciousDisappearance]）。
 *
 * 便宜路径：快照里 `sizeBytes/modifiedAt/slotKind` 三项都对得上就复用快照 checksum，不重读文件。
 * 这是"周期设 5 分钟也不耗流量"的前提——绝大多数轮次止步于 stat。
 */
class FileLocalScanner(
    private val adapters: AdapterRegistry,
    private val fs: FileOps,
    private val snapshots: LocalSnapshotStore,
    private val versions: SaveVersionStore,
    private val clock: Clock,
    /** 文件写入中的判定窗口（§5.1.2 的 5–8 秒，这里取上界，宁慢一拍不传半个档）。 */
    private val stabilityWindowMs: Long = 8_000L,
    private val maxDisappearBatch: Int = 10,
    private val maxDisappearRatio: Double = 0.30,
) : LocalScanner {

    override suspend fun scan(binding: RootBinding): LocalScan {
        // 只认可写根：只读根同步进去模拟器也读不到；且 identify 会返回空，
        // 不拦就会被当成"全部删除"
        if (binding.capability != RootCapability.READ_WRITE) {
            // 用库里存的原因而不是笼统的"不可写"：降级是我们自己写的
            // （`RootHealthKeeper.markUnreachable`），note 里是"目录不存在或无法访问"这种
            // 用户看得懂的原话。换成"不可写"等于把最有用的信息抹掉。
            return unchecked(binding, binding.note ?: "目录不可写", UncheckedCause.NOT_WRITABLE)
        }
        // 根目录本身不可达（权限被回收 / SD 卡拔出 / 被换成同名文件）→ 不做任何判定
        val kind = fs.kind(binding.path)
        if (kind != EntryKind.DIRECTORY) {
            return unchecked(binding, unreachableReason(binding, kind), UncheckedCause.UNREACHABLE)
        }

        val adapter = adapters.byEmulatorId(binding.emulatorId)
            ?: return unchecked(binding, "没有对应的模拟器适配器", UncheckedCause.NO_ADAPTER)

        val now = clock.nowMillis()
        val slots = adapter.identify(binding)
        val present = HashSet<String>(slots.size * 2)
        var changed = false
        var stable = true

        for (slot in slots) {
            present += key(slot.game.gameId, slot.relativePath)
            val prior = snapshots.bySlot(slot.game.gameId, slot.relativePath)
            val ck = checksumOf(slot, prior)
            if (ck == null) {
                // 读不到既不能当"没变"，也不能当"删了"——本轮不传输，下轮再试
                stable = false
                continue
            }
            // last-seen 快照（便宜路径的缓存）；不参与 changed 判定
            snapshots.upsert(snapshotOf(binding, slot, ck, prior, now))

            if (differsFromBase(ck, versions.latest(slot.game.gameId, slot.relativePath))) changed = true
            if (!isStable(slot.modifiedAt, now)) stable = false
        }

        // 消失检测：上次快照里有、这次没扫到（且用户没记过删除意图）
        val priorRows = snapshots.byRoot(binding.path)
        val disappeared = priorRows.filter {
            key(it.gameId, it.slotPath) !in present && it.localDeletedAt == null
        }
        if (disappeared.isNotEmpty()) {
            // 换机 / 清卡 / 卸载重装的典型形态——绝不置 changed，宁可不删（§5.2.1 熔断 2）
            if (!isSuspiciousDisappearance(disappeared.size, priorRows.size)) changed = true
        }

        return LocalScan(binding.rootKey, changed, stable, slots.size)
    }

    /**
     * 消失是否可疑（§5.2.1 熔断 2）。
     *
     * 纯比例阈值对**小数目根**会失效：整目录槽位、或只有一两个存档的模拟器，
     * 删掉唯一那份就是 1/1 = 100%，恒超 30% → 永远判可疑 → 永远不上报，
     * 云端版本就那么悬着（M34 双机实测：删档后主页显示"0 个存档 · 已同步"，
     * 待确认删除页一条都没有，云端 4 个版本无人处理）。
     *
     * 所以这类根改按**绝对数**判：只消失 1 个就是真删。它照样安全——
     * 判成删除只会进「待确认删除」，云端版本不删，本地也没有文件可删。
     *
     * 整根清空（原本 2 个、两个都没了）仍然挡：那更像清卡或换机。
     */
    private fun isSuspiciousDisappearance(disappeared: Int, prior: Int): Boolean {
        if (disappeared > maxDisappearBatch) return true
        if (prior > SMALL_ROOT_SLOTS) {
            return disappeared.toDouble() / prior.coerceAtLeast(1) > maxDisappearRatio
        }
        return disappeared > 1
    }

    /**
     * "目录打不开"要说清是哪种打不开。
     *
     * 这条原因会原样显示在主页横幅与行内红字上——写笼统的"目录不存在或无法访问"，
     * 用户看到的是"我明明有这个目录啊"，于是去查云盘、查网络，唯独不会想到
     * 它已经被换成了一个同名文件。`fs.kind` 已经给了答案，没有理由不说。
     */
    private fun unreachableReason(binding: RootBinding, kind: EntryKind): String {
        val path = binding.path
        return when (kind) {
            EntryKind.FILE -> "$path 是一个文件，不是目录"
            EntryKind.MISSING -> "$path 不存在（被删、改名，或存储卡没插）"
            EntryKind.UNREADABLE -> "$path 存在但读不到（权限被收回）"
            EntryKind.DIRECTORY -> "目录不存在或无法访问" // 不会走到，保底
        }
    }

    /**
     * 没读到内容：`changed = false` 但带原因。
     *
     * 绝不返回"无变化且一切正常"——那会让上层把它当成一次成功的检查。
     */
    private fun unchecked(binding: RootBinding, reason: String, cause: UncheckedCause) =
        LocalScan(
            binding.rootKey,
            changed = false,
            stable = true,
            slotCount = 0,
            uncheckedReason = reason,
            cause = cause,
        )

    /** 便宜路径：三项元数据都对得上就复用快照 checksum，否则真读一遍（v1.53 起是流式读）。 */
    private suspend fun checksumOf(slot: SaveSlot, prior: LocalSnapshotRecord?): String? {
        if (prior != null && prior.checksum.isNotEmpty() &&
            prior.sizeBytes == slot.sizeBytes &&
            prior.modifiedAt == slot.modifiedAt &&
            prior.slotKind == slot.kind
        ) {
            return prior.checksum
        }
        return SlotHasher.checksumOf(fs, slot)
    }

    /**
     * 与 base 比对（归一化到 8 位，因为远端只给得出 8 位）。
     * base 为墓碑（DELETED）而本地又有文件 = 用户恢复了本地 → 也算"变"（走 #16 上传并清墓碑）。
     */
    private fun differsFromBase(localCk: String, base: SaveVersion?): Boolean = when {
        base == null -> true
        base.state == VersionState.DELETED -> true
        else -> SlotHasher.short(base.checksum) != SlotHasher.short(localCk)
    }

    private fun isStable(modifiedAt: Long, now: Long): Boolean {
        // 拿不到 mtime（0）时无法判断，不能因此永久卡住；其余用"龄期 > 窗口"近似连续不变
        if (modifiedAt <= 0L) return true
        return now - modifiedAt >= stabilityWindowMs
    }

    private fun snapshotOf(
        binding: RootBinding,
        slot: SaveSlot,
        checksum: String,
        prior: LocalSnapshotRecord?,
        now: Long,
    ): LocalSnapshotRecord = LocalSnapshotRecord(
        gameId = slot.game.gameId,
        slotPath = slot.relativePath,
        checksum = checksum,
        sizeBytes = slot.sizeBytes,
        modifiedAt = slot.modifiedAt,
        slotKind = slot.kind,
        rootPath = binding.path,
        // upsert 的 ON CONFLICT 不覆盖 localDeletedAt，这里传什么都不影响已有行
        localDeletedAt = prior?.localDeletedAt,
        sampledAt = now,
    )

    private fun key(gameId: String, slotPath: String) = "$gameId\n$slotPath"

    private companion object {
        /**
         * 少于等于这个槽位数的根，按绝对数判消失（见 [isSuspiciousDisappearance]）。
         *
         * 取 2 的理由：1 个就是整目录槽位/单档根；2 个时删掉一个也过不了 30%（50%），
         * 而"两个都没了"已经能当清卡挡掉。
         */
        const val SMALL_ROOT_SLOTS = 2
    }
}
