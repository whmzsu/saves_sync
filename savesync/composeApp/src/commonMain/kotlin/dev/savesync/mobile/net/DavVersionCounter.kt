package dev.savesync.mobile.net

/**
 * 数云端一共有多少份「存档版本」（v1.56）。
 *
 * 为什么单独抽出来：这个数有两处用途——
 * 配置页「测试连接」要报「已发现 N 份云端存档版本」，同步成功后主页那一行也要把它刷新成
 * 真实值。两处必须**同一个口径**，否则用户先测一次、再同步一次，会看到同一个云端给出两个数，
 * 然后合理地以为其中一个是假的。
 *
 * 云端目录**不是固定层数**（上上版的错）：PSP 是 `games/<游戏>/SAVEDATA/<游戏ID>/v<key>/`，
 * RetroArch 是 `games/<游戏>/<槽位>.sav/v<key>.sav`。按写死两层去数，真机上 13 个游戏目录
 * 显示成「0 个云端存档」。所以判据只有一条：**名字能否解析成 versionKey**
 * （[DavProtocol.parseVersionKey]），命中即计数且不再往下钻——版本内部的文件属于同一个存档。
 */
object DavVersionCounter {

    /** 最多数几个游戏目录：云端正常规模几十个，给 50 已经够宽，又不会让计数变成一次大扫盘。 */
    const val MAX_GAMES = 50

    /** 槽位相对路径可以多级（`SAVEDATA/<游戏ID>`），留 5 层余量，同时挡住异常的自引用结构。 */
    const val MAX_SLOT_DEPTH = 5

    /** 计数的总请求预算：13 个游戏目录实测 34 次；给到 200 足够，又不会让预检卡太久。 */
    const val MAX_PROPFIND = 200

    /** 一次遍历顺手得到的两件事（v1.76）。 */
    data class Stats(
        /** 云端版本份数（与 [count] 同一个数）。 */
        val versions: Int,
        /**
         * 有 **2 份以上不同内容** 的槽位数（v1.76）。
         *
         * 口径与恢复页 `PullItem.hasParallelVersions` **完全一致**：同一槽位目录下，
         * 版本文件名里的 `checksum8` 去重后 ≥ 2。`list()` 填 `RemoteSlot.checksum` 用的
         * 就是这个 8 位段（`WebDavBackend.list`），所以主页的数与恢复页展开的条数对得上——
         * 这是"同一概念只能有一个判据源"那条硬规则的延续：两个数对不上就是新的主页 2 个、
         * 点进去 0 个。
         */
        val conflictingSlots: Int,
    )

    /**
     * @param propfind 拉一个目录的直接子项。**约定**：目录不存在（404）返回空表——
     *   刚装好还没传过档的云端就是这个样子，那不是失败；读不到（网络/权限/非 207）返回 null。
     * @return 份数；**null = 没数完**（有目录没读到、或预算/层数用光）。
     *   调用方绝不能把它当成 0：把"没数完"写成"0 份"，用户会以为云端是空的。
     */
    suspend fun count(propfind: suspend (path: String) -> List<DavEntry>?): Int? =
        stats(propfind)?.versions

    /**
     * 数份数 **顺便** 数"有几个槽位存在两份不同内容"（v1.76）。
     *
     * 冲突数不多花一次请求：`countUnder` 本来就走到了每个版本的文件名，
     * 而版本名自带 `checksum8`。按**版本条目所在的目录**（= 槽位目录）分组即可。
     *
     * @return null = 没数完，两个数都不可信（不能只信其中一个）。
     */
    suspend fun stats(propfind: suspend (path: String) -> List<DavEntry>?): Stats? {
        val gamesRoot = "${DavProtocol.ROOT}/${DavProtocol.GAMES}"
        val top = propfind(gamesRoot) ?: return null
        val games = top.filter { it.isCollection && !samePath(it.path, gamesRoot) }.take(MAX_GAMES)
        val budget = intArrayOf(MAX_PROPFIND)
        var total = 0
        // 槽位目录 → 该槽位出现过的 checksum 前 8 位（去重后 >1 就是"两份不同内容"）
        val bySlot = mutableMapOf<String, MutableSet<String>>()
        for (game in games) {
            // 预算耗尽 = 后面的游戏目录没数到，这时的数字只能偏小
            if (budget[0] <= 0) return null
            total += countUnder(propfind, game.path, 1, budget, bySlot) ?: return null
        }
        return Stats(versions = total, conflictingSlots = bySlot.count { it.value.size > 1 })
    }

    /** 递归数 [path] 下的版本条目；[depth] 从 1 起算。返回 null = 这一支没读完。 */
    private suspend fun countUnder(
        propfind: suspend (path: String) -> List<DavEntry>?,
        path: String,
        depth: Int,
        budget: IntArray,
        bySlot: MutableMap<String, MutableSet<String>>,
    ): Int? {
        if (depth > MAX_SLOT_DEPTH) return 0
        if (budget[0] <= 0) return null
        budget[0] -= 1
        val entries = propfind(path) ?: return null
        var n = 0
        for (e in entries) {
            if (samePath(e.path, path)) continue
            val key = DavProtocol.parseVersionKey(e.name)
            if (key != null) {
                n++
                // 版本条目的**父目录**就是这个存档的槽位；同一个槽位在不同设备/不同时间
                // 传上来的版本都落在同一个目录下，按 checksum8 去重即"内容不同的份数"
                bySlot.getOrPut(path.trimEnd('/')) { mutableSetOf() } += key.checksum8
                continue
            }
            if (!e.isCollection) continue
            // 旁路时间表目录（v0.3.44）不是槽位、更不是版本：不钻进去，也不占 PROPFIND 预算
            if (e.name == DavProtocol.META_DIR) continue
            n += countUnder(propfind, e.path, depth + 1, budget, bySlot) ?: return null
        }
        return n
    }

    private fun samePath(a: String, b: String): Boolean =
        DavProtocol.percentDecode(a).trimEnd('/') == DavProtocol.percentDecode(b).trimEnd('/')
}
