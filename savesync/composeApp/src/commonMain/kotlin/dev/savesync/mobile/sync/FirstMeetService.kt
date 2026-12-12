package dev.savesync.mobile.sync

import dev.savesync.mobile.domain.RemoteSlot
import dev.savesync.mobile.domain.RootBinding
import dev.savesync.mobile.domain.SlotKind
import dev.savesync.mobile.fs.FileOps
import dev.savesync.mobile.fs.SlotHasher

/**
 * 首次相遇（v1.69）：**云端早就有这个槽位的历史，本机这个槽位的文件又和它不一样，
 * 而本机从来没同步过它**——三件事同时成立。
 *
 * 为什么必须单独判一次：对账遇到这种情形只会走 KEEP_BOTH（两边都留）。数据是安全的，
 * 但用户看到的是"同步完成，本机已是最新"，而两台机器的档其实不同（M34 双机实测 S1/S3）。
 * 同一份存档在别的设备上有进度、这台设备上也有进度，这件事只能由人来决定，代码猜不得。
 *
 * 判据刻意做成**幂等**的，这样"断网时不问、下次再问"不需要任何额外状态：
 * 只要本机还没有这个槽位的版本记录（`save_version` 为空），它就仍然是"首次相遇"。
 * 用户一旦做了选择（拉下来 / 传上去），记录就有了，下一轮自然不再问。
 */
data class FirstMeetItem(
    val emulatorId: String,
    val gameId: String,
    val slotPath: String,
    val rootPath: String,
    val slotKind: SlotKind,
    val localChecksum: String,
    val remoteVersionKey: String,
    val remoteChecksum: String,
    val remoteModifiedAt: Long,
    val remoteDeviceId: String,
    val sizeBytes: Long,
) {

    /** 与 `PullItem.ref` 用同一个键：`gameId\nslotPath`（分隔符不能用 `/`，它会出现在 slotPath 里）。 */
    val key: String get() = "$gameId\n$slotPath"

    val emulatorName: String get() = EmulatorNames.of(emulatorId)

    /**
     * 列表标题。
     *
     * 自定义根的名字通常就是目录名，直接拼成 `SyncMeet2 · SyncMeet2（整个目录）`
     * 是同一句话说两遍（真机弹窗里就是这样）。重名时只留后半句。
     */
    val title: String
        get() {
            val dir = rootPath.trimEnd('/').substringAfterLast('/')
            return if (emulatorName.equals(dir, ignoreCase = true)) displayName else "$emulatorName · $displayName"
        }

    /**
     * 只显示槽位名；整目录槽位用**目录名** + "（整个目录）"。
     *
     * 不能按 `slotPath` 取名字：整目录槽位的 `slotPath` 是占位符（`root` 或空串），
     * 直接显示就是一行 `root`——M34 真机截图里就是这样，用户不知道那是谁。
     * 整目录的内容本来就是 `rootPath` 那个目录，用它才对应得上用户在文件管理器里看到的东西。
     */
    val displayName: String
        get() {
            val dir = rootPath.trimEnd('/').substringAfterLast('/')
            val leaf = slotPath.trimEnd('/').substringAfterLast('/')
            return when {
                slotKind == SlotKind.DIRECTORY -> "${dir.ifBlank { leaf }}（整个目录）"
                leaf.isNotBlank() -> leaf
                else -> dir
            }
        }
}

/**
 * @property items 需要人决定的槽位（按模拟器、槽位排好序，界面直接用）。
 * @property unknown 查不出云端版本的槽位数（断网 / 密码失效 / 云盘没连）。
 *   **不问也不传**：查不出来就没有"云端有历史"这个前提，此时多问一句只是骚扰；
 *   而判据是幂等的，下次联网后的那次同步仍会命中。
 */
data class FirstMeetReport(
    val items: List<FirstMeetItem> = emptyList(),
    val unknown: Int = 0,
)

class FirstMeetService(
    private val bindings: RootBindingStore,
    private val adapters: AdapterRegistry,
    private val versions: SaveVersionStore,
    private val fs: FileOps,
    private val cloud: suspend (gameId: String, slotPath: String) -> Result<List<RemoteSlot>>,
) {

    /**
     * @param emulatorId null = 全部根（底部"同步存档"）；给了 id 就只看这一个（行尾"同步"）。
     */
    suspend fun check(emulatorId: String? = null): FirstMeetReport {
        val roots = if (emulatorId.isNullOrBlank()) {
            bindings.activeAll()
        } else {
            bindings.activeByEmulator(emulatorId)
        }
        val items = ArrayList<FirstMeetItem>()
        var unknown = 0
        for (b in roots) {
            val adapter = adapters.byEmulatorId(b.emulatorId) ?: continue
            // 认不出这个根（适配器抛错 / 目录被拔）时整根跳过：没有"本地内容"可比，
            // 也就谈不上相遇。这条和 PendingService 的处理不同——那边要报"根读不到"，
            // 这里报了也没人能做什么。
            val slots = runCatching { adapter.identify(b) }.getOrNull() ?: continue
            for (slot in slots) {
                val gameId = slot.game.gameId
                val slotPath = slot.relativePath
                // 本机同步过这个槽位 → 不是首次相遇，交给对账按"改没改"处理
                if (versions.bySlot(gameId, slotPath).isNotEmpty()) continue
                // 先问云端（便宜），再算本地内容（要读盘）：顺序反了就会为了"云端根本没有
                // 版本"的槽位白读一遍存档
                val remote = cloud(gameId, slotPath)
                val list = remote.getOrNull()
                if (list == null) {
                    unknown++
                    continue
                }
                val latest = list.maxByOrNull { it.modifiedAt } ?: continue
                // 识别阶段刻意不算 checksum（适配器为了快，全都返回空串），所以这里自己算。
                // 算不出来（读不到 / 空目录）时不判：拿空串去比会把"读不到"当成
                // "和云端不一样"，每次同步都弹一次
                val localCk = if (slot.checksum.isNotEmpty()) {
                    slot.checksum
                } else {
                    SlotHasher.checksumOf(fs, slot) ?: continue
                }
                // 内容一样 → 只是两边各自有一份相同的档，直接对齐即可，不用问
                if (SlotHasher.short(latest.checksum) == SlotHasher.short(localCk)) continue
                items += FirstMeetItem(
                    emulatorId = b.emulatorId,
                    gameId = gameId,
                    slotPath = slotPath,
                    rootPath = b.path,
                    slotKind = slot.kind,
                    localChecksum = localCk,
                    remoteVersionKey = latest.versionKey,
                    remoteChecksum = latest.checksum,
                    remoteModifiedAt = latest.modifiedAt,
                    remoteDeviceId = latest.deviceId,
                    sizeBytes = slot.sizeBytes,
                )
            }
        }
        return FirstMeetReport(
            items = items.sortedWith(compareBy({ it.emulatorId }, { it.slotPath })),
            unknown = unknown,
        )
    }
}
