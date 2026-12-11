package dev.savesync.mobile.fs

/**
 * 覆盖前的本地备份——**全系统唯一实现**（v1.38）。
 *
 * 为什么必须只有一份：覆盖本地存档只有两个入口（自动同步下载 / 手动「从云端恢复」），
 * 两处文案都承诺"会留 `.bak`"。两份实现必然分叉，分叉的结果是其中一处说了假话——
 * v1.38 就是这么发现的：恢复页写着"会留 .bak"，`CloudPullService` 里根本没有备份。
 *
 * 落点规则：
 * - 普通同步根：`<root>/.savesync-bak/<相对路径>.bak-<时间戳>`，留在用户存储里，文件管理器找得回来。
 *   用 `.` 开头是刻意的：PPSSPP 只看 `SAVEDATA/`，RetroArch 跳过 `.` 开头的条目，两边都扫不到。
 * - **整目录自定义根**：绝对不能落在被同步的目录内——`.savesync-bak/` 会被当成存档内容一起上传，
 *   hash 每轮都变 → 无限重传、云端版本爆炸。调用方必须传应用私有目录当 `root`。
 */
object SaveBackup {

    /** 备份目录名（见类注释：必须让适配器扫不到）。 */
    const val DIR = ".savesync-bak"

    /**
     * 同一槽位默认保留几份（v1.40 起可由用户在设置页改，见 `SettingsStore.ALLOWED_BACKUP_KEEPS`）。
     *
     * 这里只是**默认值**：真正的份数由调用方从设置读出来传进 [of]，引擎不自己读偏好——
     * 否则单测要造一个设置存储，而"备份留几份"和"同步怎么做"无关。
     */
    const val KEEP = 3

    /**
     * 把 `custom:小霸王` 这类带分隔符的 id 压成一个安全的目录段。
     *
     * 中文保留（文件系统支持），只把路径分隔符与冒号之类换成 `_`。
     */
    fun segment(raw: String): String =
        raw.map { if (it.isLetterOrDigit() || it == '-' || it == '_' || it == '.') it else '_' }
            .joinToString("")

    /**
     * 把 [source] 备份到 `[root]/.savesync-bak/<relative>.bak-<stamp>`。
     *
     * @param keep 同一槽位保留几份（≥1）。0 或负数按 1 处理——"一份都不留"这个语义
     *             在本系统里不存在：覆盖前必须留得下东西，否则调用方就不许覆盖。
     * @return 备份落点；`null` = **没有备份成功**（源不存在 / 读不到 / 写不进）。
     *         调用方必须把 null 当成"不能覆盖"，而不是"不用备份"——覆盖是不可逆动作。
     */
    fun of(
        fs: FileOps,
        source: String,
        root: String,
        relative: String,
        stamp: Long,
        keep: Int = KEEP,
    ): String? {
        val rel = relative.trim('/')
        if (rel.isEmpty()) return null
        val base = "${root.trimEnd('/')}/$DIR"
        val dest = "$base/$rel.bak-$stamp"
        val ok = when (fs.kind(source)) {
            EntryKind.FILE -> {
                ensureDirs(fs, dest.substringBeforeLast('/'))
                fs.readBytes(source)?.let { fs.writeBytes(dest, it) } ?: false
            }
            // 半份备份比没有备份更坏：它叫 `<名字>.bak-<戳>`，用户会当成"能退回的那一份"。
            // 拷贝中途失败就清掉残骸，让调用方按"没备份成"处理。
            EntryKind.DIRECTORY -> copyTree(fs, source, dest).also { if (!it) deleteTree(fs, dest) }
            EntryKind.MISSING, EntryKind.UNREADABLE -> false
        }
        if (!ok) return null
        prune(fs, base, rel, keep.coerceAtLeast(1))
        return dest
    }

    /**
     * 只保留同一槽位最近 [keep] 份。
     *
     * 这里会删文件，但删的**只可能是自己刚写的备份**：名字严格匹配
     * `<文件名>.bak-<数字>`，用户的存档不在这个命名空间里。
     *
     * 必须走 [deleteTree] 而不是 `fs.delete`：目录槽位（PPSSPP 的 `SAVEDATA/<id>/`、
     * 整目录自定义根）的备份**本身是目录**，安卓的 `File.delete()` 删不掉非空目录——
     * 会静默失败，于是"只留 N 份"对目录槽位就是一句空话，旧备份无限累积。
     */
    private fun prune(fs: FileOps, base: String, rel: String, keep: Int) {
        val parent = "$base/${rel.substringBeforeLast('/', "")}".trimEnd('/')
        val prefix = rel.substringAfterLast('/') + ".bak-"
        val mine = fs.list(parent)?.filter { it.name.startsWith(prefix) } ?: return
        if (mine.size <= keep) return
        // 时间戳是毫秒，长度随年代变化，按数值排而不是字典序
        mine.sortedByDescending { it.name.removePrefix(prefix).toLongOrNull() ?: 0L }
            .drop(keep)
            .forEach { deleteTree(fs, it.path) }
    }

    /** 递归删除。`File.delete()` 只删空目录，备份目录必须先把子项清掉。 */
    private fun deleteTree(fs: FileOps, path: String): Boolean {
        if (fs.kind(path) == EntryKind.DIRECTORY) {
            for (e in fs.list(path).orEmpty()) deleteTree(fs, e.path)
        }
        return fs.delete(path)
    }

    /** `FileOps.mkdirs` 在安卓只建最后一级，这里逐级建（M2 踩过的坑）。 */
    private fun ensureDirs(fs: FileOps, dir: String) {
        if (dir.isBlank() || fs.kind(dir) == EntryKind.DIRECTORY) return
        var acc = ""
        for (part in dir.trim('/').split('/')) {
            acc += "/$part"
            if (fs.kind(acc) != EntryKind.DIRECTORY) fs.mkdirs(acc)
        }
    }

    private fun copyTree(fs: FileOps, from: String, to: String): Boolean {
        val entries = fs.list(from) ?: return false
        ensureDirs(fs, to)
        if (fs.kind(to) != EntryKind.DIRECTORY) return false
        var ok = true
        for (e in entries) {
            val dest = "$to/${e.name}"
            ok = if (e.isDirectory) copyTree(fs, e.path, dest)
            else fs.readBytes(e.path)?.let { fs.writeBytes(dest, it) } ?: false
            if (!ok) return false
        }
        return true
    }
}
