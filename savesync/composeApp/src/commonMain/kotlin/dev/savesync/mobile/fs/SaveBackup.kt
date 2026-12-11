package dev.savesync.mobile.fs

/**
 * 覆盖前的本地备份——**全系统唯一实现**（v1.38）。
 *
 * 为什么必须只有一份：覆盖本地存档只有两个入口（自动同步下载 / 手动「从云端恢复」），
 * 两处文案都承诺"会留 `.bak`"。两份实现必然分叉，分叉的结果是其中一处说了假话——
 * v1.38 就是这么发现的：恢复页写着"会留 .bak"，`CloudPullService` 里根本没有备份。
 *
 * 落点规则：
 * - 普通同步根：`<root>/savesync-bak/<相对路径>.bak-<时间戳>`，留在用户存储里，文件管理器找得回来。
 * - **整目录自定义根**：绝对不能落在被同步的目录内——`savesync-bak/` 会被当成存档内容一起上传，
 *   hash 每轮都变 → 无限重传、云端版本爆炸。调用方必须传应用私有目录当 `root`。
 *
 * **为什么不再用点开头的隐藏名**（v1.41）：`.savesync-bak` 靠"点开头 = 隐藏"换来适配器扫不到，
 * 代价是**用户也看不到、选不中、删不掉**——旧备份只能在应用内统计里看个数字，想自己清理没有入口。
 * 现在改成普通名字，代价转到我们这边：每个扫描入口必须显式跳过它（统一走 [isBackupDir]）。
 * 旧的隐藏目录由 [migrateLegacy] 搬过来，不让它变成看不见又删不掉的孤儿。
 */
object SaveBackup {

    /**
     * 备份目录名（v1.41 起不带点，用户能在文件管理器里看到并删除它）。
     *
     * **改名必须同时改扫描侧**：`isBackupDir` 是唯一判据，适配器、槽位哈希、上传都走它。
     * 直写字符串比较会漏掉某个扫描器，而漏掉的后果是把备份当存档传上云。
     */
    const val DIR = "savesync-bak"

    /** 旧版本的隐藏目录名（≤ v1.40）。只用于迁移与识别残骸，不再写入。 */
    const val LEGACY_DIR = ".savesync-bak"

    /**
     * 名字是不是本系统的备份目录。
     *
     * 旧名也算：迁移可能还没跑（用户没覆盖过存档、也没进过设置页），那期间旧目录仍在
     * 存档根里，适配器绝不能把它当成存档去扫。
     */
    fun isBackupDir(name: String): Boolean = name == DIR || name == LEGACY_DIR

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
     * 把 [source] 备份到 `[root]/savesync-bak/<relative>.bak-<stamp>`。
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
        /**
         * 这一次清理时**不许删**的条目（v1.44，本地还原用）。
         *
         * 为什么需要：用户点「还原」的那一刻，我们会先把他当前的存档再备份一份；
         * 如果恰好 keep=1 且他选中的正是最旧的那份，清理就会把**还原源**删掉，
         * 紧接着的写回只能失败。保护一份的代价是这一次多留一份，下次清理自然收掉。
         */
        protect: String? = null,
    ): String? {
        val rel = relative.trim('/')
        if (rel.isEmpty()) return null
        // 顺手把旧版隐藏目录搬过来。迁移失败不阻断这次备份：备份本身照写，
        // 旧目录下次还有机会搬，总比"因为搬不动就不备份"安全。
        migrateLegacy(fs, root)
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
        prune(fs, base, rel, keep.coerceAtLeast(1), protect)
        return dest
    }

    /**
     * 把一份备份写回 [target]（v1.44 本地还原）。
     *
     * 语义与「从云端恢复」的写回保持一致：**同名覆盖、本地多出来的文件保留**——
     * 不做删除。退回旧档时顺手把用户后来生成的文件删掉，等于替用户执行删除，
     * 风险远大于"多留几个文件"。
     *
     * @return `false` = 没写成（备份读不到 / 目标写不进）。调用方必须当成失败报出来，
     *         不能因为"看起来写了一点"就说成功。
     */
    fun restoreTo(fs: FileOps, backup: String, target: String): Boolean {
        val dest = target.trimEnd('/')
        if (dest.isEmpty()) return false
        return when (fs.kind(backup)) {
            EntryKind.FILE -> {
                ensureDirs(fs, dest.substringBeforeLast('/', ""))
                fs.readBytes(backup)?.let { fs.writeBytes(dest, it) } ?: false
            }
            EntryKind.DIRECTORY -> {
                // 目标位置成了文件（槽位类型变过）：先删掉，否则目录建不出来
                if (fs.kind(dest) == EntryKind.FILE && !fs.delete(dest)) return false
                copyTree(fs, backup, dest)
            }
            EntryKind.MISSING, EntryKind.UNREADABLE -> false
        }
    }

    /**
     * 把旧版隐藏目录 `.savesync-bak/` 的内容搬进 [DIR]（v1.41）。
     *
     * 为什么必须搬：改名之后旧目录成了真正的孤儿——适配器扫不到、文件管理器默认不显示、
     * 应用也不再统计它，里面的备份既看不见也删不掉，却还实打实占着空间。
     * 搬过去它就是普通文件夹，用户能自己打开、自己删。
     *
     * 幂等：没有旧目录时只多一次 `stat`。目标位置已有同名条目时**保留目标那份**
     * （新目录里的只可能同样新或更新），只补缺的。全部搬完才删旧目录——中途失败两份都还在，
     * 下次重来，不会出现"一半搬走了、旧目录也没了"。
     *
     * @return `true` = 已经没有旧目录了（本来就没有，或已搬空并删除）
     */
    fun migrateLegacy(fs: FileOps, root: String): Boolean {
        val base = root.trimEnd('/')
        if (base.isEmpty()) return true
        val legacy = "$base/$LEGACY_DIR"
        if (fs.kind(legacy) != EntryKind.DIRECTORY) return true
        if (!mergeTree(fs, legacy, "$base/$DIR")) return false
        return deleteTree(fs, legacy)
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
    private fun prune(fs: FileOps, base: String, rel: String, keep: Int, protect: String?) {
        val parent = "$base/${rel.substringBeforeLast('/', "")}".trimEnd('/')
        val prefix = rel.substringAfterLast('/') + ".bak-"
        val mine = fs.list(parent)?.filter { it.name.startsWith(prefix) } ?: return
        if (mine.size <= keep) return
        // 时间戳是毫秒，长度随年代变化，按数值排而不是字典序
        mine.sortedByDescending { it.name.removePrefix(prefix).toLongOrNull() ?: 0L }
            .drop(keep)
            // 正在被还原的那一份不删：删了它，紧接着的写回就没有源了
            .filter { it.path != protect }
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

    /** 把 [from] 合并进 [to]：只补缺，不覆盖已有条目（与 [copyTree] 的区别就在这里）。 */
    private fun mergeTree(fs: FileOps, from: String, to: String): Boolean {
        val entries = fs.list(from) ?: return false
        ensureDirs(fs, to)
        if (fs.kind(to) != EntryKind.DIRECTORY) return false
        for (e in entries) {
            val dest = "$to/${e.name}"
            val ok = if (e.isDirectory) {
                // 同名位置已经是个文件：不覆盖（那可能是用户自己放的），也不静默丢，
                // 按"搬不动"处理——旧目录原样留着，用户还找得到它
                if (fs.kind(dest) == EntryKind.FILE) return false
                mergeTree(fs, e.path, dest)
            } else {
                when (fs.kind(dest)) {
                    EntryKind.MISSING -> fs.readBytes(e.path)?.let { fs.writeBytes(dest, it) } ?: false
                    // 目标已有同名：保留目标那份
                    else -> true
                }
            }
            if (!ok) return false
        }
        return true
    }
}
