package dev.savesync.mobile

import java.io.File
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 架构守护（v1.72）——只在 JVM 单测里跑，不进 APK。
 *
 * 守两条已经腐化过一次的边界：
 * ① 引擎不许替适配器判版本段（`CloudPullService` 曾经 `when(adapter.id)` 四家分支，
 *    判据漂移后 RetroArch 电池档被误当成"不同核心"）；
 * ② 具体适配器 ID 的跨层引用不许无声扩散——`WholeDirAdapter` 是已知特例，基线 42 处（出现次数；
 *    v1.73 备份落点判据从 binding 取，消掉 1 处；v1.79 加 `EmulatorNames` 的 PS2 一行，加回 1 处；
 *    v1.80 加 DuckStation：`EmulatorNames` 一行 + `SyncEngineFactory` 注册两处，36→39；
 *    v1.81 加 Vita3K：同样是 `EmulatorNames` 一行 + `SyncEngineFactory` 注册两处，39→42），
 *    新增类似特例必须先写进架构 §10 的例外清单，再更新这个数字。
 */
class ArchitectureGuardTest {

    private val root: File
        get() {
            val fromModule = File("src/commonMain/kotlin/dev/savesync/mobile")
            if (fromModule.isDirectory) return fromModule
            val fromRepo = File("savesync/composeApp/src/commonMain/kotlin/dev/savesync/mobile")
            check(fromRepo.isDirectory) { "找不到 commonMain 源码目录：${fromModule.absolutePath}" }
            return fromRepo
        }

    @Test
    fun `恢复引擎不硬编码具体适配器 ID`() {
        // 注释里会解释"以前这里有 when(adapter.id)"，只检查真正的代码行
        val code = File(root, "sync/CloudPullService.kt").readLines()
            .filterNot { line ->
                line.trimStart().let { it.startsWith("*") || it.startsWith("//") || it.startsWith("/*") }
            }
            .joinToString("\n")
        listOf("RetroArchAdapter.ID", "PpssppAdapter.ID", "DrasticAdapter.ID", "MelonDsAdapter.ID")
            .forEach { assertFalse(it in code, "CloudPullService 不得出现 $it，判据应走 SaveVariantResolver") }
        assertFalse(
            Regex("when\\s*\\(\\s*adapter\\.id").containsMatchIn(code),
            "引擎不得再用 when(adapter.id) 重算适配器规则",
        )
    }

    @Test
    fun `具体适配器 ID 的跨层引用不扩散`() {
        val hits = root.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .sumOf { file -> Regex("Adapter\\.ID|isCustomEmulatorId|emulatorId ==").findAll(file.readText()).count() }
        assertTrue(
            hits <= 42,
            "具体 ID 引用从基线 42 涨到 $hits；新增跨层特例须先登记到架构 §10 并更新基线",
        )
    }
}
