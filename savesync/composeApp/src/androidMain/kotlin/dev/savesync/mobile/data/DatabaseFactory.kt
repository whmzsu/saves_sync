package dev.savesync.mobile.data

import android.content.Context
import app.cash.sqldelight.driver.android.AndroidSqliteDriver
import dev.savesync.mobile.db.SaveSyncDb

/**
 * SQLDelight 建库入口（架构 §9.1）。
 *
 * `savesync.db` 与包名解耦，便于整库导出排障；schema 版本从 1 起，
 * 首次变更表结构时加 `.sqm` 迁移文件，**不允许删库重建**——`sync_state` / `root_binding`
 * 是事实表，重建等于「从未同步」和「路径未确认」（§9.1.4）。
 */
object DatabaseFactory {

    const val NAME = "savesync.db"

    fun create(context: Context): SaveSyncDb {
        val driver = AndroidSqliteDriver(
            schema = SaveSyncDb.Schema,
            context = context.applicationContext,
            name = NAME,
        )
        return SaveSyncDb(driver)
    }
}
