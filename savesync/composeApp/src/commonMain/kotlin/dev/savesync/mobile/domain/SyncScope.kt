package dev.savesync.mobile.domain

/**
 * 同步范围（架构 §5.1.6）。
 *
 * 引擎唯一入口是 `run(scope)`——**只允许收窄「先扫哪些 root」，禁止为手动单个写简化路径**，
 * 否则会绕开三向合并 / 冲突 / 写回保护 / checksum 校验（§13）。
 */
sealed interface SyncScope {

    /** 所有已确认的模拟器（底部「同步存档」）。 */
    data object All : SyncScope

    /** 单个模拟器的全部 root（行尾「同步」）。 */
    data class Emulator(val emulatorId: String) : SyncScope

    /**
     * 单个同步单元 `(gameId, slot)`，用于单版本回滚。
     * `slot` 是相对存档根目录的路径；目录 slot 传入目录本身。
     */
    data class Game(val gameId: String, val slot: String) : SyncScope
}
