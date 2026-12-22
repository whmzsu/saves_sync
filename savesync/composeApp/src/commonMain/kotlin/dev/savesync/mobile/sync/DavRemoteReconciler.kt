package dev.savesync.mobile.sync

import dev.savesync.mobile.domain.BaseState
import dev.savesync.mobile.domain.ConflictPolicy
import dev.savesync.mobile.domain.DeletePolicy
import dev.savesync.mobile.domain.KeepBothPolicy
import dev.savesync.mobile.domain.Presence
import dev.savesync.mobile.domain.RemoteSlot
import dev.savesync.mobile.domain.ResourceRef
import dev.savesync.mobile.domain.RootBinding
import dev.savesync.mobile.domain.RootCapability
import dev.savesync.mobile.domain.SaveSlot
import dev.savesync.mobile.emulator.WholeDirAdapter
import dev.savesync.mobile.emulator.isCustomRoot
import dev.savesync.mobile.domain.SaveVersion
import dev.savesync.mobile.domain.SlotKind
import dev.savesync.mobile.domain.SyncDecision
import dev.savesync.mobile.domain.VersionState
import dev.savesync.mobile.fs.EntryKind
import dev.savesync.mobile.fs.FileOps
import dev.savesync.mobile.fs.SaveBackup
import dev.savesync.mobile.fs.SlotHasher
import dev.savesync.mobile.fs.TempWorkspace
import dev.savesync.mobile.net.CorruptRemoteVersionException
import dev.savesync.mobile.spi.ArchivedVersionReader
import dev.savesync.mobile.spi.StorageBackend

/**
 * 云端对账真实现（架构 §5.1.3 第 ② 步 / §5.2 / §5.4）。
 *
 * 流程：每个同步单元 `(gameId, slot)` 取 base(`save_version`) + local(`FileOps` 算) + remote(`PROPFIND`)，
 * 归一成三态后交给 [ThreeWayMerge]，再按结论**执行真实动作**。
 *
 * 四条必须写死的约束：
 *
 * 1. **checksum 一律归一化到 8 位再比较**：远端能给的只有 `versionKey` 里的 8 位，
 *    本地是完整 64 位，直接 `==` 永远不相等。
 * 2. **下载走临时区**：`backend.download` 落到临时路径 → 校验（backend 内做）→ `.bak` 备份现有文件
 *    → 适配器 `writeBack` → 再更新快照。任一步失败都不能污染存档（§5.4）。
 * 3. **上传后要回查 versionKey 才能记 base**：`StorageBackend.upload` 只返回 checksum（SPI 已冻结），
 *    所以再 `list` 一次按 checksum 找回刚传的版本；找不回就用合成键兜底，绝不"上传成功但 base 没前进"
 *    ——否则每轮都重传同一份。
 * 4. **KEEP_BOTH 记成冲突组**，不是"把本地覆盖上去"：上传本地为新版本 + 把远端版本一起登记到同一
 *    `conflictGroup`，base 变成并列组，下次两边都没再改时命中 #10 不再重复冲突。
 *
 * 范围：**本地驱动的双向同步**。换机（云端驱动）由 [CloudPullService] 负责——两者共用三向合并，
 * 但入口相反：这里先知道本地有哪些槽位，那边先知道云端有哪些。远端"没有版本"仍然映射成
 * `Absent`，但在**判出 UPLOAD 之后**会去回收站问一句（[cloudDeletedThisVersion]，v1.77）：
 * 那一版是被别的设备删掉的、本机这份没改过，就不再传回去。
 */
class DavRemoteReconciler(
    private val adapters: AdapterRegistry,
    private val backend: StorageBackend,
    private val fs: FileOps,
    private val snapshots: LocalSnapshotStore,
    private val versions: SaveVersionStore,
    private val clock: Clock,
    private val deviceId: String,
    /** 下载临时区（应用私有缓存目录），写回成功后可保留供排障。 */
    private val tempDir: String,
    private val policy: ConflictPolicy = KeepBothPolicy,
    private val deletePolicy: DeletePolicy = DeletePolicy.KEEP_CLOUD,
    /** 本机清单发布（v1.19）。为 null 时退化成"远端不可枚举"，只做本地驱动的同步。 */
    private val manifest: ManifestPublisher? = null,
    /**
     * 整目录自定义根的备份根（v1.38）。
     *
     * 这类根不能把 `savesync-bak/` 写进被同步的目录（会被当成存档内容一起上传），
     * 只能落到应用私有目录。默认退化到 [tempDir]——测试与自检不必造这个端口，
     * **生产环境必须传 filesDir 下的目录**（cache 会被系统清掉）。
     */
    private val backupDir: String? = null,
    /**
     * 每个槽位保留几份备份（v1.40）。由设置页的份数传进来，默认 [SaveBackup.KEEP]——
     * 引擎不自己读偏好，单测也不必造一个设置存储。
     */
    private val backupKeep: Int = SaveBackup.KEEP,
    /**
     * 云端每个槽位保留几个版本（v1.49）。超出的在**上传成功之后**归档到 `_trash/`。
     *
     * 只在写入了新版本时清理：没上传就没有新增，清理纯属浪费往返。
     */
    private val cloudKeep: Int = VersionRetention.DEFAULT_KEEP,
) : ProgressAwareReconciler {

    private val backupRoot: String = backupDir ?: tempDir

    private val workspace = TempWorkspace.Session(fs, tempDir, TEMP_PREFIX) { clock.nowMillis() }

    override suspend fun reconcile(binding: RootBinding): ReconcileResult = reconcile(binding) { }

    override suspend fun reconcile(
        binding: RootBinding,
        onTransfer: suspend (TransferEvent) -> Unit,
    ): ReconcileResult {
        if (binding.capability != RootCapability.READ_WRITE) return ReconcileResult()
        val adapter = adapters.byEmulatorId(binding.emulatorId) ?: return ReconcileResult()

        val now = clock.nowMillis()
        // 上一次同步如果被系统杀掉（低内存 / 用户强杀），下载临时区的 `finally` 不会执行：
        // 每轮开始先扫掉超龄残骸，否则私有缓存里会攒下整份存档副本（v1.54）
        TempWorkspace.sweep(fs, tempDir, TEMP_PREFIX, now)
        val current = adapter.identify(binding)
        val byKey = current.associateBy { key(it.game.gameId, it.relativePath) }
        val priorRows = snapshots.byRoot(binding.path)

        var result = ReconcileResult()
        val handled = HashSet<String>()

        // ⓪ 上传侧的对称熔断（下载/删除侧早有 §5.2.1 熔断 1、2，上传侧从来没设过）
        // 全新根（无任何快照）+ 一次检出上百个"存档"，只可能是根选宽了：/sdcard 或 Documents
        // 被当成存档根时，适配器会把里面别的 App 的档一并认成存档，静默传上云。
        // v1.45 起即时存档也计入：它同样会占云端空间，同样是"根选宽了"的信号
        val uploadable = current.filter { !(it.kind == SlotKind.DIRECTORY && it.relativePath.isEmpty()) }
        if (uploadable.size > MAX_UPLOAD_BURST && priorRows.isEmpty()) {
            return ReconcileResult(
                blocked = uploadable.size,
                blockedReason = "这个目录下有 ${uploadable.size} 个存档，但没有任何同步记录。" +
                    "为避免把非存档文件传上云，已暂停传输，请先确认存档目录是否选对",
            )
        }

        // ① 当前存在的槽位
        for (slot in current) {
            // v1.45：即时存档也上传了。它以前在这里被 `!saveKind.portable` 跳过，
            // 理由是"跨设备/跨版本读不出"——那个判断没错，但结论错了：读不出的存档
            // 仍然值得备份到云端（用户会在同一台机器上回滚），正确做法是**带上环境标签**
            // 让恢复时能分辨，而不是干脆不传。
            if (slot.kind == SlotKind.DIRECTORY && slot.relativePath.isEmpty()) continue
            handled += key(slot.game.gameId, slot.relativePath)
            result = runCatching { reconcileOne(adapter, binding, slot, now, onTransfer) }
                .fold(
                    onSuccess = { result.merge(it) },
                    onFailure = {
                        // v0.3.49：用户请求停止时在传输边界抛出的受控中止，绝不能被记成"同步失败"
                        if (it is SyncCancelledException) throw it
                        result.copy(failed = result.failed + 1, errorMessage = it.message ?: "reconcile 失败")
                    },
                )
        }

        // ② 快照里有过、这次没出现的（本地消失）——只在少量时处理，交给删除确认
        val disappeared = priorRows.filter { key(it.gameId, it.slotPath) !in byKey }
        val suspicious = disappeared.size > MAX_DISAPPEAR_BATCH ||
            disappeared.size.toDouble() / priorRows.size.coerceAtLeast(1) > MAX_DISAPPEAR_RATIO
        if (!suspicious) {
            for (row in disappeared) {
                if (key(row.gameId, row.slotPath) in handled) continue
                result = runCatching { reconcileMissing(binding, row, now) }
                    .fold(
                        onSuccess = { result.merge(it) },
                        onFailure = { result.copy(failed = result.failed + 1, errorMessage = it.message ?: "reconcile 失败") },
                    )
            }
        }
        // 疑似批量消失不产生任何删除动作（§5.2.1 熔断 2），只在结果里透出待办数
        else if (disappeared.isNotEmpty()) {
            result = result.copy(pendingDelete = result.pendingDelete + disappeared.size)
        }

        // 只有真的往云端写了东西才更新清单：没上传时清单内容不可能变，
        // 多发一次 PUT 只会让慢速云盘上的每轮同步多一次往返
        if (result.uploaded > 0 || result.keptBoth > 0) {
            runCatching { manifest?.publish() }
        }

        return result
    }

    // ── 单个存在槽位 ────────────────────────────────────────────────────────────

    /**
     * @param quarantineBudget 本轮还允许隔离几个坏版本（v1.50）。
     *   正常一两次就够；给上限是为了挡住"云端几十版全是垃圾"时无限来回。
     */
    private suspend fun reconcileOne(
        adapter: dev.savesync.mobile.spi.EmulatorAdapter,
        binding: RootBinding,
        slot: SaveSlot,
        now: Long,
        onTransfer: suspend (TransferEvent) -> Unit,
        quarantineBudget: Int = MAX_QUARANTINE_PER_SLOT,
    ): ReconcileResult {
        val localCk = SlotHasher.checksumOf(fs, slot)
            ?: return ReconcileResult(deferred = 1) // 读不到：本轮不判，延后
        val gameId = slot.game.gameId
        val slotPath = slot.relativePath

        val remoteList = backend.list(gameId, slotPath).getOrThrow()
        val remoteLatest = remoteList.firstOrNull()

        val merge = ThreeWayMerge.merge(
            MergeInput(
                base = baseStateOf(gameId, slotPath),
                local = Presence.Present(SlotHasher.short(localCk)),
                remote = remoteLatest?.let { Presence.Present(SlotHasher.short(it.checksum)) } ?: Presence.Absent,
                localStable = true, // 协调器只在 scan.stable 时才调 reconcile
                policy = policy,
                deletePolicy = deletePolicy,
            )
        )

        return when (merge) {
            SyncDecision.UPLOAD -> {
                // v1.77：判出 UPLOAD 之后先问一句"云端这个槽位是不是被删空的"
                if (remoteLatest == null && cloudDeletedThisVersion(gameId, slotPath, localCk)) {
                    ReconcileResult(converged = 1)
                } else {
                    // v0.3.48：真正发起上传之前上报（失败也已计入本轮序号）
                    onTransfer(TransferEvent(SyncPhase.UPLOAD, slotNameOf(slot)))
                    val full = backend.upload(slot, slot.localRef).getOrThrow()
                    recordBase(gameId, slotPath, full, slot.kind, now)
                    ReconcileResult(uploaded = 1, pruned = pruneVersions(gameId, slotPath))
                }
            }

            SyncDecision.DOWNLOAD -> {
                if (remoteLatest == null) return ReconcileResult(failed = 1, errorMessage = "判定 DOWNLOAD 但远端版本为空")
                try {
                    onTransfer(TransferEvent(SyncPhase.DOWNLOAD, slotNameOf(slot)))
                    downloadInto(adapter, binding, slot, remoteLatest, now)
                    ReconcileResult(downloaded = 1)
                } catch (corrupt: CorruptRemoteVersionException) {
                    // 坏版本没有出口的话，这个存档会**永久**停在"同步失败"：每轮都选中同一版、
                    // 每轮都在同一个字节上失败，用户既不知道该删哪个文件，也没法让同步过去。
                    // 处理方式：把这一版移进 `_trash/`（服务端 90 天可回滚，不是 DELETE），
                    // 然后**立刻重新判一次**——上一版成为最新，绝大多数情况下这一轮就恢复正常。
                    if (quarantineBudget <= 0) {
                        return ReconcileResult(
                            failed = 1,
                            errorMessage = "云端连续多个版本校验失败，已移入回收站；本轮先跳过这个存档（本地存档未改动）",
                        )
                    }
                    // 归档没成功就不能继续：否则下一轮还会选中同一版，等于什么都没做
                    if (backend.archive(remoteLatest).isFailure) throw corrupt
                    val retry = reconcileOne(adapter, binding, slot, now, onTransfer, quarantineBudget - 1)
                    retry.copy(quarantined = retry.quarantined + 1)
                }
            }

            SyncDecision.KEEP_BOTH -> {
                keepBoth(slot, remoteLatest, localCk, now, onTransfer)
                ReconcileResult(keptBoth = 1, pruned = pruneVersions(gameId, slotPath))
            }

            SyncDecision.NOOP -> {
                // 冷启动两边一致（#8 同值）时补记 base，避免下次又从头判
                if (baseStateOf(gameId, slotPath) is BaseState.None && remoteLatest != null) {
                    recordBase(gameId, slotPath, localCk, slot.kind, now)
                }
                ReconcileResult()
            }

            SyncDecision.DEFERRED -> ReconcileResult(deferred = 1)

            // v1.45 起即时存档也走上传，这个分支不再被产生；留着是为了旧三向合并实现
            // 万一仍返回它时不会误判成"已处理"（静默当成 NOOP，比错误上传安全）
            SyncDecision.SKIP_STATE -> ReconcileResult()

            SyncDecision.PENDING_DELETE_DECISION,
            SyncDecision.LOCAL_MODIFIED_CLOUD_DELETED,
            SyncDecision.LOCAL_DELETED_REMOTE_MODIFIED,
            SyncDecision.KEEP_LOCAL_CLOUD_DELETED,
            SyncDecision.PROPAGATE_DELETE,
            -> ReconcileResult(pendingDelete = 1) // 需要人决定，本轮不动
        }
    }

    // ── 云端那个槽位被删空了吗 ───────────────────────────────────────────────────

    /**
     * 云端这个槽位一版都没有，而回收站里躺着一份和本机**逐字节相同**的归档版本（v1.77）。
     *
     * 这正是 v1.74 那个"删了又回来"的形态：`deleteVersion` 只把文件 `MOVE` 进 `_trash/`、
     * 不写墓碑，别的设备（以及删完之后的这台机器自己）下一轮看到"云端这个槽位空了"就按
     * 保守策略重传，删除被当场撤销。回收站里那条归档是唯一物证。
     *
     * 三道闸门，任何一条不成立都退回原来的 UPLOAD——**宁可多传一次，也不拿回收站抽风
     * 当"用户的档被删了"的证据**：
     * 1. 云端这个槽位**一版都没有**（调用方保证）。云端还有别的版本时就该按常规冲突走；
     * 2. 后端能读回收站（[ArchivedVersionReader] 旁路端口）。读不到 = 没有墓碑；
     * 3. 归档版本的 `checksum8` 等于本机当前 `checksum8`。本机改过就是另一份内容，照常上传
     *    ——"改动存档内容后再同步"也正是文案里给用户的出路。
     *
     * **刻意不设"本机同步过这个槽位"的前置条件**：`deleteVersion` 会删掉那一条 base，
     * 于是"自己删自己传的那版"在库里和"从没同步过的新槽位"长得一模一样——按快照判也没用，
     * 扫描器每轮都给所有槽位写快照。加这个闸门的代价是自删之后立刻反弹回云端（界面
     * 明明说删掉了），而收益只是省掉一次会 404 的 PROPFIND。所以宁可多问一次。
     *
     * 判据只有云端这一处：本地**不留**"已跟随删除"的记录（用户拍板：只读回收站）。
     * 代价是收敛窗口 = 回收站保留期，回收站到期清扫后墓碑消失，本机若一直没同步过，
     * 这一版会重新上传——等于把 v1.74"接受重传"的行为往后推 90 天。
     */
    private suspend fun cloudDeletedThisVersion(gameId: String, slotPath: String, localCk: String): Boolean {
        val reader = backend as? ArchivedVersionReader ?: return false
        val archived = reader.archivedVersions(gameId, slotPath).getOrNull() ?: return false
        val short = SlotHasher.short(localCk)
        return archived.any { it.checksum == short }
    }

    // ── 本地消失的槽位 ──────────────────────────────────────────────────────────

    private suspend fun reconcileMissing(
        binding: RootBinding,
        row: LocalSnapshotRecord,
        now: Long,
    ): ReconcileResult {
        val local: Presence = row.localDeletedAt?.let { Presence.Deleted(it) } ?: Presence.Absent
        val remoteList = backend.list(row.gameId, row.slotPath).getOrThrow()
        val remoteLatest = remoteList.firstOrNull()
        val remote: Presence = remoteLatest?.let { Presence.Present(SlotHasher.short(it.checksum)) } ?: Presence.Absent

        val merge = ThreeWayMerge.merge(
            MergeInput(
                base = baseStateOf(row.gameId, row.slotPath),
                local = local,
                remote = remote,
                localStable = true,
                policy = policy,
                deletePolicy = deletePolicy,
            )
        )
        return when (merge) {
            SyncDecision.NOOP -> ReconcileResult()
            SyncDecision.UPLOAD -> ReconcileResult() // 本地已没了，没有东西可传
            SyncDecision.DOWNLOAD -> ReconcileResult(pendingDelete = 1) // 由上层恢复流程显式触发，不自动拉
            else -> ReconcileResult(pendingDelete = 1)
        }
    }

    // ── 动作实现 ────────────────────────────────────────────────────────────────

    private suspend fun downloadInto(
        adapter: dev.savesync.mobile.spi.EmulatorAdapter,
        binding: RootBinding,
        slot: SaveSlot,
        remote: RemoteSlot,
        now: Long,
    ) {
        val tmp = workspace.prepare(slot.kind)
        try {
            backend.download(remote, ResourceRef.FsPath(tmp)).getOrThrow()
            // 校验放在**写回之前**（v1.50）：文件槽位由 backend.download 逐字节校验，
            // 目录槽位没有等价的单点检查——`downloadTree` 少搬一个文件也算"成功"。
            // 一旦写回本地才发现不对，覆盖已经发生，只能靠 .bak 挽回
            verifyDownloaded(slot, tmp, remote)

            // 写回前备份本地（§5.4 第 4 步）。**本地存在但备份失败 → 中止**：
            // 覆盖是唯一不可逆的动作，宁可这一轮同步不上，也不能把没备份的档盖掉
            val localPath = (slot.localRef as? ResourceRef.FsPath)?.path
            val existed = localPath != null && fs.kind(localPath) != EntryKind.MISSING
            if (existed && !backupLocal(binding, slot, now)) {
                throw IllegalStateException("覆盖前备份失败，已中止（本地存档未改动）：${slot.relativePath}")
            }

            adapter.writeBack(slot, ResourceRef.FsPath(tmp)).getOrThrow()

            // 以写回后的真实内容为准更新快照与 base（不信任远端 8 位）
            val full = SlotHasher.checksumOf(fs, slot)
                ?: throw IllegalStateException("写回后读不到槽位：${slot.relativePath}")
            snapshots.upsert(
                LocalSnapshotRecord(
                    gameId = slot.game.gameId,
                    slotPath = slot.relativePath,
                    checksum = full,
                    sizeBytes = slot.sizeBytes,
                    modifiedAt = slot.modifiedAt,
                    slotKind = slot.kind,
                    rootPath = binding.path,
                    sampledAt = now,
                )
            )
            versions.insert(
                SaveVersion(
                    versionKey = remote.versionKey,
                    gameId = slot.game.gameId,
                    slotPath = slot.relativePath,
                    checksum = full,
                    uploadedAt = remote.modifiedAt,
                    deviceId = remote.deviceId,
                    state = VersionState.PRESENT,
                    slotKind = slot.kind,
                )
            )
        } finally {
            // 成功失败都不留副本（v1.54）：私有缓存里的整份存档，用户看不见也删不掉
            workspace.remove(tmp)
        }
    }

    /**
     * 目录槽位的下载校验（v1.50）：与 [SlotHasher.aggregate] 同一个公式。
     *
     * 文件槽位不在这里重算——`WebDavBackend.download` 已经把整个字节流 hash 过一遍，
     * 再算一次只是把大文件读两遍。目录槽位相反：**没有任何一层**校验过聚合值，
     * 所以必须在这里补上，否则"少文件"会被当成一次成功的下载。
     */
    private suspend fun verifyDownloaded(slot: SaveSlot, tmp: String, remote: RemoteSlot) {
        if (slot.kind != SlotKind.DIRECTORY) return
        val actual = SlotHasher.directory(fs, tmp)
            ?: throw IllegalStateException("下载下来的目录读不出来：${slot.relativePath}")
        if (SlotHasher.short(actual) != SlotHasher.short(remote.checksum)) {
            throw CorruptRemoteVersionException(remote.versionKey, remote.checksum, SlotHasher.short(actual))
        }
    }

    private suspend fun keepBoth(
        slot: SaveSlot,
        remote: RemoteSlot?,
        localCk: String,
        now: Long,
        onTransfer: suspend (TransferEvent) -> Unit,
    ) {
        val gameId = slot.game.gameId
        val slotPath = slot.relativePath
        val group = "cg:$gameId|$slotPath|$now"

        // KEEP_BOTH 的第二份同样是上传——计入「第 k 个传输」，不然序号会凭跳格
        onTransfer(TransferEvent(SyncPhase.UPLOAD, slotNameOf(slot)))
        val full = backend.upload(slot, slot.localRef).getOrThrow()
        val uploadedKey = findUploadedVersionKey(gameId, slotPath, full) ?: "up-${SlotHasher.short(full)}-$now"
        versions.insert(
            SaveVersion(
                versionKey = uploadedKey,
                gameId = gameId,
                slotPath = slotPath,
                checksum = full,
                uploadedAt = now,
                deviceId = deviceId,
                conflictGroup = group,
                state = VersionState.PRESENT,
                slotKind = slot.kind,
            )
        )
        // 远端那一份也登记进同一组，base 才会是并列组而不是单值
        if (remote != null) {
            versions.insert(
                SaveVersion(
                    versionKey = remote.versionKey,
                    gameId = gameId,
                    slotPath = slotPath,
                    checksum = remote.checksum,
                    uploadedAt = remote.modifiedAt,
                    deviceId = remote.deviceId,
                    conflictGroup = group,
                    state = VersionState.PRESENT,
                    slotKind = slot.kind,
                )
            )
        }
    }

    // ── 云端版本保留（v1.49）────────────────────────────────────────────────────

    /**
     * 把超出 [cloudKeep] 的旧版本归档到 `_trash/`（服务端可回滚，不是 DELETE）。
     *
     * 三点必须坚持：
     * 1. **重新 list 一次**，不用本轮开头那份：上传刚发生，旧列表里没有新版本，
     *    按旧列表算会少淘汰一个，长期看每轮都多留一份。
     * 2. `list` 失败 / 某个版本归档失败**只跳过，不抛**：清理失败是"多占几个 MB"，
     *    让它把整轮同步标成失败，用户会以为存档没传上去。
     * 3. 返回成功归档的个数——[ReconcileResult.pruned] 是这条策略唯一的观测点。
     */
    private suspend fun pruneVersions(gameId: String, slotPath: String): Int {
        val versions = backend.list(gameId, slotPath).getOrNull() ?: return 0
        val evict = VersionRetention.plan(versions, cloudKeep).evict
        var done = 0
        for (v in evict) {
            if (backend.archive(v).isSuccess) done++
        }
        return done
    }

    // ── base 解析 ───────────────────────────────────────────────────────────────

    private suspend fun baseStateOf(gameId: String, slotPath: String): BaseState {
        val latest = versions.latest(gameId, slotPath) ?: return BaseState.None
        if (latest.state == VersionState.DELETED) {
            return BaseState.Deleted(latest.deletedAt ?: latest.uploadedAt)
        }
        val group = latest.conflictGroup
        if (group != null) {
            val cks = versions.bySlot(gameId, slotPath)
                .filter { it.conflictGroup == group && it.state == VersionState.PRESENT }
                .map { SlotHasher.short(it.checksum) }
                .toSet()
            if (cks.size >= 2) return BaseState.ConflictGroup(cks)
        }
        return BaseState.Single(SlotHasher.short(latest.checksum))
    }

    /** 上传后回查刚创建的 versionKey：`upload` 只返回 checksum，SPI 冻结不能改返回值。 */
    private suspend fun findUploadedVersionKey(gameId: String, slotPath: String, fullChecksum: String): String? {
        val short = SlotHasher.short(fullChecksum)
        val list = backend.list(gameId, slotPath).getOrNull().orEmpty()
        // list 按 modifiedAt 倒序，取第一份 checksum 对得上的就是刚传的
        return list.firstOrNull { it.checksum.equals(short, ignoreCase = true) }?.versionKey
    }

    private suspend fun recordBase(gameId: String, slotPath: String, fullChecksum: String, kind: SlotKind, now: Long) {
        val vk = findUploadedVersionKey(gameId, slotPath, fullChecksum) ?: "up-${SlotHasher.short(fullChecksum)}-$now"
        versions.insert(
            SaveVersion(
                versionKey = vk,
                gameId = gameId,
                slotPath = slotPath,
                checksum = fullChecksum,
                uploadedAt = now,
                deviceId = deviceId,
                state = VersionState.PRESENT,
                slotKind = kind,
            )
        )
    }

    // ── 临时区与备份 ────────────────────────────────────────────────────────────

    /**
     * 覆盖前留一手。返回 `false` = 没备份成功，调用方**不许覆盖**。
     *
     * 落点分两类（见 [SaveBackup]）：普通根写在用户存储的 `<root>/savesync-bak/`；
     * 整目录自定义根写在应用私有 [backupRoot]——写进目录本身会被当成存档内容一起上传，
     * 每轮 hash 都变，云端版本会无限膨胀。
     *
     * **必须放在槽位路径之外**：PPSSPP 的 `savedataSlots` 把 `SAVEDATA/` 下每个目录都当成一个游戏，
     * 所以 `SAVEDATA/<id>.bak-<ts>/` 会在下一轮被认成新游戏 `psp:<id>.bak-1700…` 并上传。
     * 放到 `<root>/savesync-bak/` 后两个适配器都跳得过：PPSSPP 只看 `SAVEDATA/`，
     * RetroArch 与槽位哈希都按 [SaveBackup.isBackupDir] 点名跳过。
     * 备份仍在用户存储里，文件管理器看得到——这也是 v1.41 把点开头的隐藏名改掉的原因。
     */
    private fun backupLocal(binding: RootBinding, slot: SaveSlot, now: Long): Boolean {
        val path = (slot.localRef as? ResourceRef.FsPath)?.path ?: return false
        if (slot.relativePath.isEmpty()) return false
        return if (binding.isCustomRoot) {
            val rel = "${SaveBackup.segment(binding.emulatorId)}/${WholeDirAdapter.ROOT_SLOT}"
            SaveBackup.of(fs, path, backupRoot, rel, now, backupKeep) != null
        } else {
            SaveBackup.of(fs, path, binding.path, slot.relativePath, now, backupKeep) != null
        }
    }

    /** 进度句里的槽位名（v0.3.48）：用适配器给玩家看的显示名，空则退回相对路径。 */
    private fun slotNameOf(slot: SaveSlot): String =
        slot.game.displayName.ifBlank { slot.relativePath }

    private fun key(gameId: String, slotPath: String) = "$gameId\n$slotPath"

    /**
     * 逐个槽位结果的累加。
     *
     * **每加一个计数字段，这里必须一起加**：`ReconcileResult` 用的是显式字段列表，
     * 漏一个不会有任何编译错误，只会在真机上看不到那个数——v1.77 的 `converged`
     * 第一次就是这么被吃掉的（单测当场抓到）。
     */
    private fun ReconcileResult.merge(other: ReconcileResult) = ReconcileResult(
        uploaded = uploaded + other.uploaded,
        downloaded = downloaded + other.downloaded,
        keptBoth = keptBoth + other.keptBoth,
        deferred = deferred + other.deferred,
        pendingDelete = pendingDelete + other.pendingDelete,
        failed = failed + other.failed,
        errorMessage = other.errorMessage ?: errorMessage,
        pruned = pruned + other.pruned,
        quarantined = quarantined + other.quarantined,
        converged = converged + other.converged,
    )

    private companion object {
        /** 临时工作区名前缀：`<tempDir>/dl-<时间戳>-<序号>`。sweep 靠它识别自己的残留。 */
        const val TEMP_PREFIX = "dl"

        const val MAX_DISAPPEAR_BATCH = 10
        const val MAX_DISAPPEAR_RATIO = 0.30

        /**
         * 一个槽位一轮最多隔离几个坏版本（v1.50）。
         *
         * 3 个足够：真正的坏版本通常是"上传时断了一次"，不会连续三版都是垃圾。
         * 而云端若真有几十版全坏，逐个归档等于把整轮同步拖成一次大清理——
         * 此时报一句"连续多个版本校验失败"比闷头删十分钟更有用。
         */
        const val MAX_QUARANTINE_PER_SLOT = 3

        /**
         * 全新根一次能接受的"存档"上限。
         *
         * 100 已经很宽松：PSP 玩满 100 个游戏、每个都存过档才会撞到。撞到就停下来问人，
         * 比默默把 300 个来路不明的文件传上云强——上传虽然可撤销，但隐私已经出去了。
         */
        const val MAX_UPLOAD_BURST = 100
    }
}
