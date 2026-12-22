package com.dongziv.common

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class ConcurrencyTest {
    // ---------- firstInOrder

    @Test
    fun firstInOrderKeepsRankingWhenLaterCandidateIsFaster() = runBlocking {
        val winner = firstInOrder(listOf("first", "second")) {
            if (it == "first") delay(100)
            it
        }
        assertEquals("first", winner)
    }

    @Test
    fun firstInOrderSkipsFailedCandidates() = runBlocking {
        val winner = firstInOrder(listOf("broken", "empty", "good")) {
            when (it) {
                "broken" -> error("boom")
                "empty" -> null
                else -> it
            }
        }
        assertEquals("good", winner)
    }

    @Test
    fun firstInOrderDoesNotWaitForLowerRankedCandidates() = runBlocking {
        val winner = withTimeout(2_000) {
            firstInOrder(listOf("first", "hanging")) {
                if (it == "hanging") awaitCancellation()
                it
            }
        }
        assertEquals("first", winner)
    }

    // ---------- fastest

    @Test
    fun fastestReturnsQuickestUsableResult() = runBlocking {
        val winner = withTimeout(2_000) {
            fastest(listOf("slow", "broken", "quick")) {
                when (it) {
                    "slow" -> awaitCancellation()
                    "broken" -> error("boom")
                    else -> it
                }
            }
        }
        assertEquals("quick", winner)
    }

    @Test
    fun fastestIsNullWhenNothingWorks() = runBlocking {
        assertNull(fastest(listOf(1, 2)) { null })
    }

    // ---------- SharedSearch

    @Test
    fun concurrentCallersShareOneSearch() = runBlocking {
        val search = SharedSearch(retryAfterMs = 60_000)
        val runs = AtomicInteger()
        val gate = CompletableDeferred<Unit>()
        val callers = List(5) { async(Dispatchers.Default) { search.run { runs.incrementAndGet(); gate.await(); true } } }
        delay(100)
        gate.complete(Unit)
        assertEquals(List(5) { true }, callers.awaitAll())
        assertEquals(1, runs.get())
    }

    @Test
    fun failedSearchIsRememberedUntilRetryTime() = runBlocking {
        var now = 0L
        val search = SharedSearch(retryAfterMs = 300_000, clock = { now })
        var runs = 0
        assertFalse(search.run { runs++; false })
        now = 299_000
        assertFalse(search.run { runs++; true })
        assertEquals(1, runs)
        now = 300_000
        assertTrue(search.run { runs++; true })
        assertEquals(2, runs)
    }

    @Test
    fun searchSurvivesCancelledCaller() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val search = SharedSearch(retryAfterMs = 60_000, scope = scope)
        val finished = CompletableDeferred<Unit>()
        val impatient = withTimeoutOrNull(50) { search.run { delay(200); finished.complete(Unit); true } }
        assertNull(impatient)
        withTimeout(2_000) { finished.await() }
    }

    // ---------- ExpiringCache

    @Test
    fun cachedValueIsReusedUntilItExpires() = runBlocking {
        var now = 0L
        val cache = ExpiringCache<String>(ttlMs = 1_000, maxEntries = 4, clock = { now })
        var loads = 0
        assertEquals("v1", cache.getOrLoad("k") { loads++; "v$loads" })
        now = 999
        assertEquals("v1", cache.getOrLoad("k") { loads++; "v$loads" })
        now = 1_000
        assertEquals("v2", cache.getOrLoad("k") { loads++; "v$loads" })
    }

    @Test
    fun concurrentCallersShareOneLoad() = runBlocking {
        val cache = ExpiringCache<Int>(ttlMs = 60_000, maxEntries = 4)
        val loads = AtomicInteger()
        val gate = CompletableDeferred<Unit>()
        val callers = List(5) { async(Dispatchers.Default) { cache.getOrLoad("page") { loads.incrementAndGet(); gate.await(); 7 } } }
        delay(100)
        gate.complete(Unit)
        assertEquals(List(5) { 7 }, callers.awaitAll())
        assertEquals(1, loads.get())
    }

    @Test
    fun failureIsNotCached() = runBlocking {
        val cache = ExpiringCache<String>(ttlMs = 60_000, maxEntries = 4)
        val failed = runCatching { cache.getOrLoad("k") { error("down") } }
        assertTrue(failed.isFailure)
        assertEquals("up", cache.getOrLoad("k") { "up" })
    }

    @Test
    fun waiterLoadsItselfWhenOwnerIsCancelled() = runBlocking {
        val cache = ExpiringCache<String>(ttlMs = 60_000, maxEntries = 4)
        val owner = launch(Dispatchers.Default) { cache.getOrLoad("k") { awaitCancellation() } }
        delay(100)
        val waiter = async(Dispatchers.Default) { cache.getOrLoad("k") { "fresh" } }
        delay(100)
        owner.cancel()
        assertEquals("fresh", withTimeout(2_000) { waiter.await() })
    }

    @Test
    fun oldestEntryIsEvictedWhenFull() = runBlocking {
        val cache = ExpiringCache<String>(ttlMs = 60_000, maxEntries = 2)
        var loads = 0
        cache.getOrLoad("a") { loads++; "a" }
        cache.getOrLoad("b") { loads++; "b" }
        cache.getOrLoad("c") { loads++; "c" }
        cache.getOrLoad("b") { loads++; "b" }
        assertEquals(3, loads)
        cache.getOrLoad("a") { loads++; "a" }
        assertEquals(4, loads)
    }
}
