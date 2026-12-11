package dev.savesync.mobile.emulator

import dev.savesync.mobile.fs.EntryKind
import dev.savesync.mobile.fs.FileOps

/**
 * 声明式根目录描述——`emulator.yaml` 里 `saveRoots[]` 的 Kotlin 形态（架构 §4.2）。
 *
 * 首批两个模拟器用内置类（有定制逻辑，§4.3），所以这里只做数据结构，不引 yaml 解析器。
 */
data class RootSpec(
    /** 进 `RootBinding.rootKey`，改了就等于换了一代绑定。 */
    val key: String,
    val label: String,
    /** 默认值，**不是定值**：运行时以 `RootBinding` 为准（§3.5）。 */
    val defaultTemplate: String,
    val structure: DirStructure,
    /** 探测顺序 + UI 推荐项；不限制用户手输。 */
    val hintDirs: List<String> = emptyList(),
    val userSelectable: Boolean = true,
)

/**
 * 目录骨架：既是"这是不是本模拟器的根"的判据，也是置信度来源。
 *
 * **判据必须是骨架不是内容**（§4.1.1 实测）：M0 那台机器的 `SAVEDATA/` 是空的
 * （建过骨架但没跑过游戏）。若按"里面有没有 gameId 子目录"判定，会得出"没找到 PPSSPP"。
 */
data class DirStructure(
    /** 存档骨架，必须全部存在。 */
    val save: List<String> = emptyList(),
    /** 即时存档骨架，必须全部存在。 */
    val state: List<String> = emptyList(),
    /** 命中越多置信度越高，但不参与"是否命中"的判定。 */
    val marker: List<String> = emptyList(),
) {

    /** 命中返回证据，未命中返回 `null`。 */
    fun matchAt(fs: FileOps, root: String): SkeletonMatch? {
        if (fs.kind(root) != EntryKind.DIRECTORY) return null
        val required = (save + state).distinct()
        if (required.any { fs.kind(child(root, it)) != EntryKind.DIRECTORY }) return null
        val markers = marker.filter { fs.kind(child(root, it)) != EntryKind.MISSING }
        return SkeletonMatch(required, markers)
    }

    private fun child(root: String, name: String) = root.trimEnd('/') + "/" + name
}

data class SkeletonMatch(
    val required: List<String>,
    val markers: List<String>,
) {
    /** 没有任何骨架可验时（如全新安装的 `saves/`）为 0——**这不算强证据，UI 必须请用户确认**。 */
    val evidence: Int get() = required.size + markers.size
}

/** 适配器共用的路径与统计工具（避免每个适配器各写一份递归）。 */
internal object AdapterIo {

    /** 目录总字节数与最新 mtime；空目录返回 `0 to 0`。 */
    fun stats(fs: FileOps, dir: String): Pair<Long, Long> {
        var size = 0L
        var newest = 0L
        val stack = ArrayDeque<String>().apply { addLast(dir) }
        while (stack.isNotEmpty()) {
            val cur = stack.removeLast()
            val entries = fs.list(cur) ?: continue
            for (e in entries) {
                if (e.isDirectory) {
                    stack.addLast(e.path)
                } else {
                    size += e.size
                    if (e.lastModified > newest) newest = e.lastModified
                }
            }
        }
        return size to newest
    }

    /** 递归列出目录下所有文件（相对该目录）。不可读时返回空表。 */
    fun filesUnder(fs: FileOps, dir: String): List<FsRelative> {
        val out = ArrayList<FsRelative>()
        val stack = ArrayDeque<Pair<String, String>>().apply { addLast(dir to "") }
        while (stack.isNotEmpty()) {
            val (cur, rel) = stack.removeLast()
            for (e in fs.list(cur) ?: emptyList()) {
                val childRel = if (rel.isEmpty()) e.name else "$rel/${e.name}"
                if (e.isDirectory) stack.addLast(e.path to childRel)
                else out += FsRelative(e.path, childRel)
            }
        }
        return out
    }

    /**
     * 单文件复制；父目录不存在时先建（只建一级，与 `FileOps.mkdirs` 的语义一致）。
     * v1.53 起走 [FileOps.copyFile]，由平台实现流式搬运——写回路径上不再整块读文件。
     */
    fun copyFile(fs: FileOps, from: String, to: String): Boolean {
        fs.mkdirs(to.substringBeforeLast('/', ""))
        return fs.copyFile(from, to)
    }

    /** 用户可见的短路径：去掉公共存储前缀，UI 的「唯一锚点」不许显示成 `emulated/0`（§3.5）。 */
    fun displayPath(home: String, path: String): String {
        val p = path.trimEnd('/')
        val h = home.trimEnd('/')
        return if (p.startsWith("$h/")) p.removePrefix("$h/") else p
    }
}

data class FsRelative(val absolutePath: String, val relativePath: String)
