package dev.savesync.mobile.sync

import dev.savesync.mobile.domain.RootBinding
import dev.savesync.mobile.domain.SyncScope

/**
 * 协调器依赖的三个工作端口。
 *
 * 它们**不是**新的 SPI——§16.2 只冻结了 `EmulatorAdapter` / `StorageBackend` / `PlatformRuntime`。
 * 这里只是把"巡检"和"对账"两步切成可替换的端口，让调度逻辑能在纯 JVM 上用假实现咬住，
 * 真实现分别是 ① 的 `FileOps` 扫描与 ② 的 `WebDavBackend` + `ThreeWayMerge`（④ 接线）。
 */

/**
 * 巡检"没读到内容"的三种原因（v1.23）。
 *
 * 必须结构化，不能靠 `uncheckedReason` 的文字匹配——上层要据此决定"能不能修"：
 * 只有 [UNREACHABLE] 是"这个目录现在打不开"，可以就地降级；
 * [NOT_WRITABLE] 说明库里已经降级过了，再写一遍纯属空转；
 * [NO_ADAPTER] 是适配器没注册，跟目录健康无关，绝不能因此把用户的根标记成坏的。
 */
enum class UncheckedCause {
    /** 库里就记着不可写（上一轮已降级 / 只读挂载）。 */
    NOT_WRITABLE,

    /** 路径存在性检查失败：目录被删、被换成同名文件、SD 卡拔出、权限被回收。 */
    UNREACHABLE,

    /** 没有对应模拟器的适配器——配置问题，不是目录问题。 */
    NO_ADAPTER,
}

/** 本地巡检结果（§5.1.3 第 ① 步：只读 mtime/size，不联网）。 */
data class LocalScan(
    val rootKey: String,
    /** 与上次快照相比有变化（mtime/size/checksum 任一不同）。 */
    val changed: Boolean,
    /** 文件已稳定（连续 5–8 秒 checksum 不变，§5.1.2）；false → 本轮传输延后。 */
    val stable: Boolean = true,
    val slotCount: Int = 0,
    /**
     * 这一轮**根本没读到内容**，值为具体原因（给用户看）。
     *
     * 必须与"读到了但没变化"分开。两者都是 `changed = false`，但含义相反：
     * 前者等于**没检查**。混在一起时，全部目录都打不开会得到一个"零变化"的结论，
     * 结果页就会说"已是最新"——用户以为存档已经在云上了。
     */
    val uncheckedReason: String? = null,
    /** 同 [uncheckedReason]，但结构化——给引擎判断"要不要把它记成坏的"。 */
    val cause: UncheckedCause? = null,
) {
    val unchecked: Boolean get() = uncheckedReason != null
}

interface LocalScanner {
    suspend fun scan(binding: RootBinding): LocalScan
}

/**
 * 巡检顺带维护的根目录健康（v1.23）。
 *
 * 单独一个端口而不是让引擎直接拿 [RootBindingWriter]，理由和 [RootBindingWriter] 本身一样：
 * "引擎只写同步状态，不写绑定事实"这条在类型上就要看得见。这里只开两个**由巡检事实驱动**的动作。
 *
 * 为什么两个方向不对称：降级是免费的（巡检本来就跑了 `fs.kind`），恢复要写探针文件（有成本）。
 * 所以降级每轮都做，恢复只在"目录看起来回来了"时才做——见实现的 `fs.kind` 前置判断。
 */
interface RootHealthKeeper {

    /**
     * 巡检发现目录打不开 → 把库里那行降级。
     *
     * **只写库，不写探针文件**：判定依据是 `fs.kind()` 这个纯 stat 结果。
     * 已降级的行再调无效（实现里按 capability 早退），所以每轮巡检调都安全。
     */
    suspend fun markUnreachable(binding: RootBinding, reason: String)

    /**
     * 已降级的根：目录回来了就重跑完整探针。返回恢复后的绑定（可能仍不可用）。
     *
     * 实现**必须**先做 `fs.kind != DIRECTORY` 早退——`RootValidator` 第 1 步对
     * "父目录存在但没有该目录"会 `mkdirs` 替用户创建。恢复探针绝不能顺手造出
     * 一个用户删掉的目录（那会让下一轮巡检把空目录当"存档全没了"）。
     */
    suspend fun tryRecover(binding: RootBinding): RootBinding?
}

/** 云端对账结果（§5.1.3 第 ② 步：PROPFIND → 三向合并 → 只传差异）。 */
data class ReconcileResult(
    val uploaded: Int = 0,
    val downloaded: Int = 0,
    val keptBoth: Int = 0,
    val deferred: Int = 0,
    val pendingDelete: Int = 0,
    val failed: Int = 0,
    val errorMessage: String? = null,
    /**
     * 被保护性拦下的槽位数（一个都没传）。
     *
     * 与 [failed] 分开：这不是出错，是我们**主动不干**——典型场景是存档根设太宽，
     * 一次检出上百个"存档"且没有任何历史记录。混进 failed 会让主页报"出错"，
     * 混进 deferred 会被解释成"文件还在写入，等等就好"，两种都是假话。
     */
    val blocked: Int = 0,
    val blockedReason: String? = null,
    /**
     * 顺手归档掉的云端旧版本数（v1.49）。
     *
     * 不算"同步结果"，也不进主页文案——它是家务事，用户不需要为它做什么。
     * 但必须能观测：保留策略写错（比如把 [VersionRetention] 的排序弄反）
     * 会表现为"每轮都在删版本"，这个计数是唯一能提前发现它的地方。
     */
    val pruned: Int = 0,
    /**
     * 被隔离的坏版本数（v1.50）：云端版本的内容与它文件名里的 checksum 不符。
     *
     * 与 [pruned] 分开、也**不算失败**：这一版已经被移进 `_trash/`（可回滚），
     * 同一个槽位当轮就重新按上一版判过了。但它必须进结果页——
     * 用户有权知道"云端有一版是坏的"，否则他只会看到一次莫名其妙的下载。
     */
    val quarantined: Int = 0,
    /**
     * 跟随其他设备删除的槽位数（v1.77）：云端这个槽位空了、本机快照还在，而回收站里
     * 躺着一份和本机逐字节相同的归档版本——那一版是被人删掉的，不是丢了，于是**不再上传**。
     *
     * 与 [uploaded] 分开：它俩在用户眼里是相反的两件事（"传上去了" vs "特意没传"）。
     * 混进 [uploaded] 就等于报了个假的传输数，混进 [failed] 更糟——什么都没出错。
     */
    val converged: Int = 0,
)

interface RemoteReconciler {
    /** [allowTransfer]=false 时（AUTO_OFF）本方法不会被调用，仅巡检。 */
    suspend fun reconcile(binding: RootBinding): ReconcileResult
}

/** 把 `SyncScope` 解析成要扫的 root——"scope 唯一影响的就是扫哪些 root"（§5.1.6）。 */
interface RootResolver {
    suspend fun resolve(scope: SyncScope): List<RootBinding>
}
