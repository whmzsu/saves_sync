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

    /**
     * @param propfind 拉一个目录的直接子项。**约定**：目录不存在（404）返回空表——
     *   刚装好还没传过档的云端就是这个样子，那不是失败；读不到（网络/权限/非 207）返回 null。
     * @return 份数；**null = 没数完**（有目录没读到、或预算/层数用光）。
     *   调用方绝不能把它当成 0：把"没数完"写成"0 份"，用户会以为云端是空的。
     */
    suspend fun count(propfind: suspend (path: String) -> List<DavEntry>?): Int? {
        val gamesRoot = "${DavProtocol.ROOT}/${DavProtocol.GAMES}"
        val top = propfind(gamesRoot) ?: return null
        val games = top.filter { it.isCollection && !samePath(it.path, gamesRoot) }.take(MAX_GAMES)
        val budget = intArrayOf(MAX_PROPFIND)
        var total = 0
        for (game in games) {
            // 预算耗尽 = 后面的游戏目录没数到，这时的数字只能偏小
            if (budget[0] <= 0) return null
            total += countUnder(propfind, game.path, 1, budget) ?: return null
        }
        return total
    }

    /** 递归数 [path] 下的版本条目；[depth] 从 1 起算。返回 null = 这一支没读完。 */
    private suspend fun countUnder(
        propfind: suspend (path: String) -> List<DavEntry>?,
        path: String,
        depth: Int,
        budget: IntArray,
    ): Int? {
        if (depth > MAX_SLOT_DEPTH) return 0
        if (budget[0] <= 0) return null
        budget[0] -= 1
        val entries = propfind(path) ?: return null
        var n = 0
        for (e in entries) {
            if (samePath(e.path, path)) continue
            if (DavProtocol.parseVersionKey(e.name) != null) {
                n++
                continue
            }
            if (!e.isCollection) continue
            n += countUnder(propfind, e.path, depth + 1, budget) ?: return null
        }
        return n
    }

    private fun samePath(a: String, b: String): Boolean =
        DavProtocol.percentDecode(a).trimEnd('/') == DavProtocol.percentDecode(b).trimEnd('/')
}
