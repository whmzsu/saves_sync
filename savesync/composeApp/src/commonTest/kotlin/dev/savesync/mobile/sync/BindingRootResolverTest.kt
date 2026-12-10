package dev.savesync.mobile.sync

import dev.savesync.mobile.domain.SyncScope
import dev.savesync.mobile.testing.binding
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * `SyncScope` → root 解析（§5.1.6）。
 *
 * 这里的核心契约只有一条：**scope 只收窄扫哪些 root**，不改变合并/落库逻辑。
 * 尤其 `All` 必须一次取回全部 ACTIVE——单模拟器成功绝不能顺带写 `'*'` 行（§9.1.1）。
 */
class BindingRootResolverTest {

    private class FakeStore(
        private val all: List<dev.savesync.mobile.domain.RootBinding>,
    ) : RootBindingStore {
        override suspend fun activeAll() = all
        override suspend fun activeByEmulator(emulatorId: String) = all.filter { it.emulatorId == emulatorId }
    }

    @Test
    fun `All 返回全部 ACTIVE`() = runBlocking {
        val store = FakeStore(
            listOf(
                binding("ppsspp", path = "/psp"),
                binding("retroarch", path = "/ra"),
            )
        )
        val roots = BindingRootResolver(store).resolve(SyncScope.All)
        assertEquals(2, roots.size)
    }

    @Test
    fun `Emulator 只返回该模拟器的 root`() = runBlocking {
        val store = FakeStore(
            listOf(
                binding("ppsspp", path = "/psp"),
                binding("retroarch", path = "/ra"),
            )
        )
        val roots = BindingRootResolver(store).resolve(SyncScope.Emulator("ppsspp"))
        assertEquals(1, roots.size)
        assertEquals("ppsspp", roots[0].emulatorId)
    }

    @Test
    fun `Emulator 未知 id 返回空`() = runBlocking {
        val store = FakeStore(listOf(binding("ppsspp", path = "/psp")))
        assertEquals(0, BindingRootResolver(store).resolve(SyncScope.Emulator("nope")).size)
    }

    @Test
    fun `Game 维度返回全部 ACTIVE 由合并阶段精确匹配`() = runBlocking {
        val store = FakeStore(
            listOf(
                binding("ppsspp", path = "/psp"),
                binding("retroarch", path = "/ra"),
            )
        )
        val roots = BindingRootResolver(store).resolve(SyncScope.Game("psp:ULJM05440", "SAVEDATA/ULJM05440"))
        assertEquals(2, roots.size, "M2 无反向索引，返回全部由对账按 (gameId,slot) 精确过滤")
    }
}
