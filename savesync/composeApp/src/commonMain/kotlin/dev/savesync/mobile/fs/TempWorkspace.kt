package dev.savesync.mobile.fs

import dev.savesync.mobile.domain.SlotKind

/**
 * 下载/恢复用的临时工作区（v1.54）。
 *
 * 为什么单独抽出来：临时目录的**回收**是这条链上最容易漏的一环。
 * 只靠"用完就删"永远会积残留——进程被杀、系统低内存杀 App 时 `finally` 不会执行；
 * 而残留的是**整份存档副本**（实测一台机器上积了 31 个目录 / 494 MB），
 * 落在应用私有缓存里：用户既看不见也删不掉，只有卸载才会清。
 *
 * 两条规则，缺一不可：
 * 1. 每次开始前 [sweep] 清掉**超龄**的旧目录（上一次被杀留下的）；
 * 2. 每次结束（成功 / 失败 / 异常）[remove] 掉自己那一个。
 *
 * 为什么按"年龄"而不是"清空整个目录"：同一个缓存目录可能被并发的恢复/同步用到，
 * 一律清空会把别人正在写的文件删掉，表现为"下载到一半内容凭空少了"。
 */
object TempWorkspace {

    /**
     * 一条下载链的临时区会话（v1.73）：管住"同一个前缀下每次新建的名字"。
     *
     * 两条链以前各自持有一个 `token` 计数器和一份 `prepareTemp()`，代码一模一样。
     * 序号必须随每次调用 +1——同一毫秒内连恢复两个存档时，光靠时间戳会撞名，
     * 后一个把前一个的临时文件当成自己的，校验通过却写回错档。
     */
    class Session(
        private val fs: FileOps,
        private val dir: String,
        private val prefix: String,
        private val now: () -> Long,
    ) {
        private var seq = 0

        fun prepare(kind: SlotKind): String =
            TempWorkspace.prepare(fs, dir, prefix, kind, now(), seq++)

        fun remove(path: String) = TempWorkspace.remove(fs, path)
    }

    /**
     * 超过这个年龄的目录视为上次残留。
     *
     * 一小时足够宽：文件型槽位几秒、400 MB 目录在实测中十几秒。宁可多留一会儿，
     * 也不能把正在用的工作区当垃圾删掉——那会让一次正常的恢复失败且原因莫名其妙。
     */
    const val STALE_AFTER_MS: Long = 60L * 60 * 1000

    /** 建一个工作区。目录型槽位要先建成目录（文件型由写入端自己创建）。 */
    fun prepare(fs: FileOps, tempDir: String, prefix: String, kind: SlotKind, now: Long, seq: Int): String {
        // 父目录先建好：`mkdirs` 只建最后一级，父不存在会返回 false
        fs.mkdirs(tempDir)
        val path = "$tempDir/$prefix-$now-$seq"
        if (kind == SlotKind.DIRECTORY) fs.mkdirs(path)
        return path
    }

    /**
     * 删掉一个工作区。**任何结果都不抛**：清理失败只是多占几 MB，
     * 不能反过来把一次成功的恢复标成失败（那才是界面说假话）。
     */
    fun remove(fs: FileOps, path: String) {
        runCatching { fs.removeTree(path) }
    }

    /**
     * 清掉超龄残留，返回删掉的个数。
     *
     * 名字里的时间戳是唯一可信的年龄依据：目录的 mtime 在"最后写入子文件"时才更新，
     * 刚建好还没写内容的目录与年前的残留看起来一样新。
     */
    fun sweep(
        fs: FileOps,
        tempDir: String,
        prefix: String,
        now: Long,
        staleAfter: Long = STALE_AFTER_MS,
    ): Int {
        val entries = fs.list(tempDir) ?: return 0
        var removed = 0
        for (e in entries) {
            if (!e.name.startsWith("$prefix-")) continue
            val stamp = e.name.removePrefix("$prefix-").substringBefore('-').toLongOrNull() ?: continue
            if (now - stamp < staleAfter) continue
            if (fs.removeTree(e.path)) removed++
        }
        return removed
    }
}
