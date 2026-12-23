package com.slickstream.data.tmdb

import com.slickstream.core.model.DataResult
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ResultCacheTest {

    private var calls = 0
    private var clock = 0L

    private fun TestScope.cache(max: Int = 10) =
        ResultCache<String, Int>(max, ttlMs = 1_000, scope = backgroundScope, now = { clock })

    private suspend fun slowAnswer(): DataResult<Int> {
        calls++
        delay(100)
        return DataResult.Success(calls)
    }

    @Test
    fun `callers at the same time share one request`() = runTest {
        val cache = cache()
        val a = async { cache.get("k") { slowAnswer() } }
        val b = async { cache.get("k") { slowAnswer() } }
        assertEquals(DataResult.Success(1), a.await())
        assertEquals(DataResult.Success(1), b.await())
        assertEquals(1, calls)
    }

    @Test
    fun `an answer is reused until it is too old`() = runTest {
        val cache = cache()
        cache.get("k") { slowAnswer() }
        clock = 999
        cache.get("k") { slowAnswer() }
        assertEquals(1, calls)
        clock = 1_000
        cache.get("k") { slowAnswer() }
        assertEquals(2, calls)
    }

    @Test
    fun `errors are not kept`() = runTest {
        val cache = cache()
        cache.get("k") { DataResult.Error("offline") }
        assertEquals(DataResult.Success(1), cache.get("k") { slowAnswer() })
    }

    @Test
    fun `one caller giving up does not cost the others`() = runTest {
        val cache = cache()
        val quitter = launch { cache.get("k") { slowAnswer() } }
        val other = async { cache.get("k") { slowAnswer() } }
        runCurrent()
        quitter.cancel()
        assertEquals(DataResult.Success(1), other.await())
        advanceUntilIdle()
        assertEquals(1, calls)
    }

    @Test
    fun `the least recently used answer goes first`() = runTest {
        val cache = cache(max = 2)
        cache.get("a") { slowAnswer() }
        cache.get("b") { slowAnswer() }
        cache.get("a") { slowAnswer() }
        cache.get("c") { slowAnswer() }
        assertEquals(3, calls)
        cache.get("a") { slowAnswer() }
        assertEquals(3, calls)
        cache.get("b") { slowAnswer() }
        assertEquals(4, calls)
    }
}
