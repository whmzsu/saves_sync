package dev.savesync.mobile.data

import dev.savesync.mobile.domain.GameNames
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * 名称库缓存判据（0.3.37，`docs/设计-名称库加载性能.md` §2 #1–#4）。
 *
 * 不依赖 Android Context：直接驱动 [GameNamesCache]，假 reader 提供最小 TSV。
 */
class GameNamesCacheTest {

    private val tsv = buildString {
        appendLine("platform\tid\tnameKey\tnameZh\tnameEn\tnameJa")
        appendLine("psp\tULJM05440\t\t幻想高尔夫\tFantasy Golf\t")
        appendLine("nds\t\tpokemonblackversion\t口袋妖怪 - 黑\tPokemon - Black\t")
    }

    @Test
    fun `同语言重复取用只解析一次且返回同一实例`() {
        val cache = GameNamesCache()
        val reads = AtomicInteger()
        val read = {
            reads.incrementAndGet()
            tsv
        }
        val first = cache.get(GameNames.Language.ZH, read)
        val second = cache.get(GameNames.Language.ZH, read)
        assertEquals(1, reads.get(), "同语言第二次不应重读 TSV")
        assertSame(first, second)
        assertEquals("幻想高尔夫", first.of("psp:ULJM05440", "ULJM05440").title)
    }

    @Test
    fun `语言类别变化才重新解析并替换旧实例`() {
        val cache = GameNamesCache()
        val reads = AtomicInteger()
        val read = {
            reads.incrementAndGet()
            tsv
        }
        cache.get(GameNames.Language.ZH, read)
        assertEquals(1, reads.get())
        val en = cache.get(GameNames.Language.EN, read)
        assertEquals(2, reads.get(), "语言变了应重读一次")
        assertEquals("Fantasy Golf", en.of("psp:ULJM05440", "ULJM05440").title)
        // 回到旧语言：只缓存最近一种，所以仍会重读（而不是最多保留 4 份）
        val zhAgain = cache.get(GameNames.Language.ZH, read)
        assertEquals(3, reads.get())
        assertEquals("幻想高尔夫", zhAgain.of("psp:ULJM05440", "ULJM05440").title)
        // 再取同一语言不再读，并复用刚缓存的 zhAgain
        assertSame(zhAgain, cache.get(GameNames.Language.ZH, read))
        assertEquals(3, reads.get())
    }

    @Test
    fun `读取失败缓存为空表且不重复重试`() {
        val cache = GameNamesCache()
        val reads = AtomicInteger()
        val failing = {
            reads.incrementAndGet()
            error("asset missing")
        }
        val first = cache.get(GameNames.Language.ZH, failing)
        val second = cache.get(GameNames.Language.ZH, failing)
        assertEquals(1, reads.get(), "失败结果也要缓存，避免每次进页面重试")
        assertSame(GameNames.EMPTY, first)
        assertSame(GameNames.EMPTY, second)
        assertEquals("ULJM05440", first.of("psp:ULJM05440", "ULJM05440").title)
    }

    @Test
    fun `并发首次请求只解析一次并共享同一实例`() {
        val cache = GameNamesCache()
        val reads = AtomicInteger()
        val read = {
            reads.incrementAndGet()
            Thread.sleep(80)
            tsv
        }
        val threads = 4
        val pool = Executors.newFixedThreadPool(threads)
        val start = CountDownLatch(1)
        val done = CountDownLatch(threads)
        val results = arrayOfNulls<GameNames>(threads)
        try {
            val futures = (0 until threads).map { idx ->
                pool.submit {
                    start.await()
                    results[idx] = cache.get(GameNames.Language.EN, read)
                    done.countDown()
                }
            }
            start.countDown()
            assertTrue(done.await(5, TimeUnit.SECONDS), "并发请求应在超时前全部返回")
            futures.forEach { it.get(1, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
        assertEquals(1, reads.get(), "并发首次请求只应解析一次")
        val first = results[0]!!
        for (i in 1 until threads) {
            assertSame(first, results[i], "并发调用应拿到同一实例")
        }
        assertEquals("Fantasy Golf", first.of("psp:ULJM05440", "ULJM05440").title)
    }
}
