package dev.savesync.mobile.sync

import dev.savesync.mobile.domain.RootCapability
import dev.savesync.mobile.emulator.WholeDirAdapter
import dev.savesync.mobile.fs.EntryKind
import dev.savesync.mobile.fs.FileOps
import dev.savesync.mobile.fs.PathPolicy
import dev.savesync.mobile.fs.PeerVerdict
import kotlin.random.Random

/**
 * 存档根目录四步探针（架构 §6.4.2）。
 *
 * 铁律：**绝不拿 `list()` 是否为空判断目录可用**。M0 实测：无权限时文件是静默不可见
 * （`list` 返回空、不抛异常），"目录是空的"和"我们看不见"在返回值上完全一样。
 * 所以唯一可信的判据是「写一个探针文件，再读回来比对」。
 *
 * 执行顺序是 1 → 4 → 5 → 2 → 3，不是文档里写的 1 → 2 → 3 → 4：
 * 「持久性」「范围」都是纯字符串判断、无副作用，提前跑可以避免在 `/data/local/tmp/PSP`
 * 这种地方建出目录、写进探针再判它不合格，也能避免往 `/sdcard` 这种整片存储里写探针。
 * 失败仍按各自那一步上报，语义不变。
 */
class RootValidator(
    private val fs: FileOps,
    private val policy: PathPolicy,
) {

    suspend fun validate(candidate: String, emulatorId: String): RootValidation {
        val trimmed = candidate.trim()
        if (trimmed.isEmpty()) {
            return RootValidation.invalid(Step.REACHABLE, "路径不能为空", trimmed)
        }
        if (!trimmed.startsWith("/")) {
            return RootValidation.invalid(Step.REACHABLE, "必须是绝对路径（以 / 开头）", trimmed)
        }

        val path = fs.canonical(trimmed)

        // ---- 第 1 步：可达 ----
        when (fs.kind(path)) {
            EntryKind.DIRECTORY -> Unit
            EntryKind.FILE -> return RootValidation.invalid(Step.REACHABLE, "$path 是一个文件，不是目录", path)
            EntryKind.UNREADABLE -> return RootValidation.invalid(Step.REACHABLE, "无法访问 $path（权限不足）", path)
            EntryKind.MISSING -> {
                // 父目录存在才允许替用户创建；连父目录都没有说明路径打错了
                if (!fs.mkdirs(path)) {
                    return RootValidation.invalid(
                        Step.REACHABLE,
                        "目录不存在，且无法创建：父目录不存在、无写权限，" +
                            "或者它属于其他应用的私有目录（系统不会让我们看见，也不会让我们建）",
                        path,
                    )
                }
            }
        }

        // ---- 第 4 步（前置）：持久性 ----
        val persistence = policy.persistenceOf(path)
        if (!persistence.persistent) {
            return RootValidation.invalid(
                Step.PERSISTENT,
                persistence.reason ?: "该目录不持久：卸载应用或清数据后存档会丢失",
                path,
            )
        }

        // ---- 第 5 步（前置）：范围 ----
        // 这一步防的不是"写不进"，而是"能写但写错整片存储"：根设成 /sdcard 时探针全过、
        // 界面一切正常，同步却可能把别的 App 的档卷上云。见 PathPolicy.scopeRisk。
        policy.scopeRisk(path)?.let { why ->
            return RootValidation.invalid(
                Step.SCOPE,
                "$why，不是某个模拟器的存档目录。" +
                    "同步会把整个目录当成存档来读写，请选模拟器自己的存档目录" +
                    "（如 /storage/emulated/0/PSP、/storage/emulated/0/RetroArch/saves）",
                path,
            )
        }

        // ---- 第 2 步：可写（写 → 读回比对 → 删）----
        val probeName = ".savesync-probe-" + Random.nextLong().toULong().toString(16)
        val probePath = "$path/$probeName"
        val payload = "savesync-probe".encodeToByteArray()

        if (!fs.writeBytes(probePath, payload)) {
            return RootValidation.readOnly(Step.WRITABLE, "目录不可写（只读挂载或权限不足）", path)
        }
        val readBack = fs.readBytes(probePath)
        if (readBack == null || !readBack.contentEquals(payload)) {
            fs.delete(probePath)
            return RootValidation.readOnly(Step.WRITABLE, "写入后读回内容不一致（存储异常或被拦截）", path)
        }
        val cleaned = fs.delete(probePath)
        val warning = if (cleaned) null else "探针文件无法删除，该目录可能只允许新建不允许删除"

        // ---- 第 3 步：被同步方可写 ----
        // 自定义目录**没有"被同步方"**：它不属于任何模拟器，用户指到哪就是哪，
        // 不存在"模拟器写不进去"这回事。照常检查只会得到一句无意义的
        // "请先让它自己在此存一次档"——那句话在自定义目录上根本无从执行。
        if (!WholeDirAdapter.isCustomEmulatorId(emulatorId)) {
            when (policy.peerCanWrite(path, emulatorId)) {
                PeerVerdict.DENIED -> return RootValidation.readOnly(
                    Step.PEER_WRITABLE,
                    // 名字走 `EmulatorNames`：这是唯一判据源，别把内部 id（`ps2`、`3ds`）
                    // 原样抛给用户——卡片上写的是 "PS2"，提示里写 "ps2" 就是两个名字
                    "本应用能写，但 ${EmulatorNames.of(emulatorId)} 在此目录写档会被系统拒绝（不在可写白名单内）",
                    path,
                )
                PeerVerdict.UNKNOWN -> return RootValidation(
                    capability = RootCapability.READ_WRITE,
                    canonicalPath = path,
                    warning = "无法确认 ${EmulatorNames.of(emulatorId)} 能否写入该目录，请先让它自己在此存一次档",
                )
                PeerVerdict.ALLOWED -> Unit
            }
        }

        return RootValidation(
            capability = RootCapability.READ_WRITE,
            canonicalPath = path,
            warning = warning,
        )
    }

    enum class Step {
        REACHABLE,
        WRITABLE,
        PEER_WRITABLE,
        PERSISTENT,

        /** 路径宽到不该当存档根（存储分区根、公共集合目录）。 */
        SCOPE,
    }
}

/**
 * 探针结论。
 *
 * 不用裸 `RootCapability` 返回，是因为 UI 必须能原样展示失败原因（§6.4.2：「校验不通过
 * 就不许保存，并原样展示失败原因」）。`message` 直接进 `RootBinding.note`。
 */
data class RootValidation(
    val capability: RootCapability,
    val canonicalPath: String,
    /** 卡在哪一步；`READ_WRITE` 时为 `null`。 */
    val failedStep: RootValidator.Step? = null,
    /** 失败原因，用户可见；成功时为 `null`。 */
    val message: String? = null,
    /** 通过了但有隐患（如探针删不掉）。不阻止保存。 */
    val warning: String? = null,
) {
    val usable: Boolean get() = capability == RootCapability.READ_WRITE

    companion object {
        fun invalid(step: RootValidator.Step, message: String, path: String) = RootValidation(
            capability = RootCapability.INVALID,
            canonicalPath = path,
            failedStep = step,
            message = message,
        )

        fun readOnly(step: RootValidator.Step, message: String, path: String) = RootValidation(
            capability = RootCapability.READ_ONLY,
            canonicalPath = path,
            failedStep = step,
            message = message,
        )
    }
}
