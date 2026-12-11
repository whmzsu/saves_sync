package dev.savesync.mobile.sync

import dev.savesync.mobile.domain.RootBinding

/**
 * 两个存档目录的路径关系（v1.37）。
 *
 * 只判三种：同一目录、一父一子、无关。不做"看起来像"的模糊匹配——
 * 判定用的都是 canonical 后的绝对路径，宁可放过一个大小写不同的重复，
 * 也不要误拒一个合法的目录（误拒 = 用户永远加不进来）。
 */
enum class PathRelation { SAME, NESTED, DISJOINT }

/**
 * 候选目录与某条已有绑定重叠。
 *
 * 重叠的后果不是"列表里多一行"：同一批文件会被两条链路各上传一遍（云端两份内容相同、
 * 键不同），恢复时互相覆盖；而在界面上两条都显示"已同步"，用户完全看不出来。
 */
data class PathConflict(
    /** 已经占着这个目录的绑定。 */
    val owner: RootBinding,
    val relation: PathRelation,
    /** 候选目录在 [owner] 里面（false = [owner] 在候选目录里面）。 */
    val candidateInside: Boolean,
)

object PathOverlap {

    /**
     * 归一化：去掉首尾空白、折叠重复斜杠、去掉末尾斜杠（根 `/` 保留）。
     *
     * 不解析 `..` 与符号链接——那要碰文件系统，而这里是纯函数。
     * 真机上的路径在入库前都已经过 `FileOps.canonical`（`/sdcard` → `/storage/emulated/0`），
     * 所以两边都是同一套规则出来的绝对路径。
     */
    fun normalize(path: String): String {
        var s = path.trim()
        while (s.contains("//")) s = s.replace("//", "/")
        if (s.length > 1) s = s.trimEnd('/')
        return s
    }

    fun relation(a: String, b: String): PathRelation {
        val x = normalize(a)
        val y = normalize(b)
        if (x == y) return PathRelation.SAME
        // 根目录包住一切：`/`.startsWith("//") 不成立，必须单独认
        if (x == "/" || y == "/") return PathRelation.NESTED
        // 带 `/` 边界比较：`/a/bc` 不是 `/a/b` 的子目录
        return if (x.startsWith("$y/") || y.startsWith("$x/")) {
            PathRelation.NESTED
        } else {
            PathRelation.DISJOINT
        }
    }

    /**
     * 找第一条与 [candidate] 路径重叠的已有绑定；没有返回 null。
     *
     * **同一 `(emulatorId, rootKey)` 的行跳过**：`activate()` 本来就会把它降级，
     * 那是"改这一条"（换目录），不是新增一条并存的目录。把这种情况判成冲突，
     * 用户就永远改不了自己已经确认过的目录。
     */
    fun find(candidate: RootBinding, existing: List<RootBinding>): PathConflict? {
        val c = normalize(candidate.path)
        for (b in existing) {
            if (b.emulatorId == candidate.emulatorId && b.rootKey == candidate.rootKey) continue
            val rel = relation(c, b.path)
            if (rel == PathRelation.DISJOINT) continue
            val n = normalize(b.path)
            return PathConflict(
                owner = b,
                relation = rel,
                // 同一条时不谈"谁在谁里面"
                candidateInside = rel == PathRelation.NESTED && c != n && c.startsWith("$n/"),
            )
        }
        return null
    }

    /**
     * 给用户看的拒绝理由：**谁占了、会出什么事、下一步怎么办**，一句一条。
     *
     * 不能只说"路径冲突"——用户看不出冲突的是哪个目录，会以为是自己填错了路径，
     * 于是反复重试同一个输入。
     */
    fun describe(conflict: PathConflict): String {
        val ownerName = EmulatorNames.of(conflict.owner)
        val ownerPath = conflict.owner.displayPath.ifBlank { conflict.owner.path }
        return when {
            conflict.relation == PathRelation.SAME ->
                "这个目录已经是「$ownerName」的存档目录（$ownerPath）。同一个目录挂两次，" +
                    "同一批存档会被各传一遍、恢复时互相覆盖——换一个目录。"

            conflict.candidateInside ->
                "这个目录在「$ownerName」的存档目录里面（$ownerPath）。两个目录会各传一遍" +
                    "同一批文件，请换一个不重叠的目录。"

            else ->
                "「$ownerName」的存档目录（$ownerPath）在这个目录里面：选它会把那一整批文件" +
                    "再传一遍。请选更具体的子目录，或先移除 $ownerName。"
        }
    }
}
