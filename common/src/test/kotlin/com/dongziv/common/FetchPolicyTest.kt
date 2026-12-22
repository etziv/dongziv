package com.dongziv.common

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class FetchPolicyTest {
    private class Site(vararg answers: Attempt<String>, val alive: Boolean = true, val refreshes: Boolean = true) {
        private val queue = ArrayDeque(answers.toList())
        var requests = 0
        var aliveChecks = 0
        var refreshCalls = 0

        fun run(): Attempt<String> = runBlocking {
            recover(
                request = { requests++; queue.removeFirst() },
                isDomainAlive = { aliveChecks++; alive },
                refresh = { refreshCalls++; refreshes },
            )
        }
    }

    private val page = Attempt.Page("doc")
    private val quickFailure = Attempt.Unreachable(timedOut = false)
    private val timeout = Attempt.Unreachable(timedOut = true)

    @Test
    fun pageReturnsAtOnce() {
        val site = Site(page)
        assertEquals(page, site.run())
        assertEquals(listOf(1, 0, 0), listOf(site.requests, site.aliveChecks, site.refreshCalls))
    }

    @Test
    fun notFoundOnRealSitePageFailsFastWithoutRefresh() {
        val notFound = Attempt.Rejected(404, isSitePage = true)
        val site = Site(notFound)
        assertEquals(notFound, site.run())
        assertEquals(listOf(1, 0, 0), listOf(site.requests, site.aliveChecks, site.refreshCalls))
    }

    @Test
    fun foreignErrorPageWhileDomainAliveFailsAfterOneCheck() {
        val forbidden = Attempt.Rejected(403, isSitePage = false)
        val site = Site(forbidden, alive = true)
        assertEquals(forbidden, site.run())
        assertEquals(listOf(1, 1, 0), listOf(site.requests, site.aliveChecks, site.refreshCalls))
    }

    @Test
    fun foreignPageOnDeadDomainRefreshesAndRetriesOnce() {
        val site = Site(Attempt.Rejected(200, isSitePage = false), page, alive = false)
        assertEquals(page, site.run())
        assertEquals(listOf(2, 1, 1), listOf(site.requests, site.aliveChecks, site.refreshCalls))
    }

    @Test
    fun quickNetworkFailureIsRetriedBeforeRefresh() {
        val site = Site(quickFailure, page)
        assertEquals(page, site.run())
        assertEquals(listOf(2, 0, 0), listOf(site.requests, site.aliveChecks, site.refreshCalls))
    }

    @Test
    fun repeatedNetworkFailureRefreshesDomain() {
        val site = Site(quickFailure, quickFailure, page)
        assertEquals(page, site.run())
        assertEquals(listOf(3, 0, 1), listOf(site.requests, site.aliveChecks, site.refreshCalls))
    }

    @Test
    fun timeoutIsNotRetriedOnTheSameDomain() {
        val site = Site(timeout, page)
        assertEquals(page, site.run())
        assertEquals(listOf(2, 0, 1), listOf(site.requests, site.aliveChecks, site.refreshCalls))
    }

    @Test
    fun failedRefreshReturnsLastFailureWithoutAnotherRequest() {
        val site = Site(timeout, refreshes = false)
        assertEquals(timeout, site.run())
        assertEquals(listOf(1, 0, 1), listOf(site.requests, site.aliveChecks, site.refreshCalls))
    }
}
