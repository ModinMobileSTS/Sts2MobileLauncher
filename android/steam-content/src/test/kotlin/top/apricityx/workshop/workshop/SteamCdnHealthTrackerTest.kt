package top.apricityx.workshop.workshop

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Test
import top.apricityx.workshop.steam.protocol.CdnServer
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SteamCdnHealthTrackerTest {
    @Test
    fun retainsUnknownOrderAndWeightedDuplicatesWhilePromotingOnlyTheMeasuredRoute() {
        val tracker = SteamCdnHealthTracker()
        val first = server("first.example", weightedLoad = 80f)
        val second = server("second.example")
        val third = server("third.example")
        val servers = listOf(first, second, third, first, second)

        tracker.recordSuccess("proxy:${second.host}", elapsedMs = 80L, bytes = 100_000L)

        assertEquals(servers, tracker.rankServers(servers) { "origin:${it.host}" })
        assertEquals(
            listOf(second, second, first, third, first),
            tracker.rankServers(servers) { "proxy:${it.host}" },
        )
    }

    @Test
    fun ranksMeasuredServersByLoadThroughputAndLatency() {
        val tracker = SteamCdnHealthTracker()
        val best = server("best.example")
        val busy = server("busy.example", weightedLoad = 70f)
        val lowRate = server("low-rate.example", weightedLoad = 70f)
        val highLatency = server("high-latency.example", weightedLoad = 70f)
        tracker.recordSuccess(best.host, elapsedMs = 100L, bytes = 100_000L)
        tracker.recordSuccess(busy.host, elapsedMs = 100L, bytes = 100_000L)
        tracker.recordSuccess(lowRate.host, elapsedMs = 100L, bytes = 10_000L)
        tracker.recordSuccess(highLatency.host, elapsedMs = 200L, bytes = 20_000L)

        assertEquals(
            listOf(best, busy, lowRate, highLatency),
            tracker.rankServers(listOf(highLatency, lowRate, busy, best)),
        )
    }

    @Test
    fun smoothsAnOutlierButAdaptsToSustainedSlowTransfers() {
        val tracker = SteamCdnHealthTracker()
        val fast = server("fast.example")
        val other = server("other.example")
        val servers = listOf(other, fast)
        tracker.recordSuccess(other.host, elapsedMs = 200L, bytes = 100_000L)
        tracker.recordSuccess(fast.host, elapsedMs = 50L, bytes = 100_000L)
        tracker.recordSuccess(fast.host, elapsedMs = 300L, bytes = 100_000L)
        assertEquals(fast, tracker.rankServers(servers).first())

        repeat(20) { tracker.recordSuccess(fast.host, elapsedMs = 300L, bytes = 100_000L) }
        assertEquals(other, tracker.rankServers(servers).first())
    }

    @Test
    fun keepsCoolingRoutesAsFallbackAndResetsBackoffOnSuccess() {
        var now = 0L
        val tracker = SteamCdnHealthTracker(nowMs = { now })
        val first = server("first.example")
        val other = server("other.example")
        val servers = listOf(first, other)

        tracker.recordFailure(first.host)
        assertEquals(listOf(other, first), tracker.rankServers(servers))
        now += 3_000L
        assertFalse(tracker.isCoolingDown(first.host))
        assertEquals(servers, tracker.rankServers(servers))

        tracker.recordFailure(first.host)
        now += 3_000L
        assertTrue(tracker.isCoolingDown(first.host))
        tracker.recordSuccess(first.host, elapsedMs = 0L, bytes = 100L)
        assertFalse(tracker.isCoolingDown(first.host))
        assertEquals(first, tracker.rankServers(listOf(other, first)).first())
        tracker.recordFailure(first.host)
        now += 3_000L
        assertFalse(tracker.isCoolingDown(first.host))
    }

    @Test
    fun concurrentFailuresAccumulateButCooldownRemainsBounded() = runBlocking {
        var now = 0L
        val tracker = SteamCdnHealthTracker(nowMs = { now })
        val key = "cdn.example"
        List(4) {
            async(Dispatchers.Default) { tracker.recordFailure(key) }
        }.awaitAll()
        now += 10_000L
        assertTrue(tracker.isCoolingDown(key))

        repeat(100) { tracker.recordFailure(key) }
        now += 60_000L
        assertFalse(tracker.isCoolingDown(key))
    }

    private fun server(host: String, weightedLoad: Float = 0f) = CdnServer(
        type = "CDN",
        sourceId = 1,
        cellId = 1,
        load = 0,
        weightedLoad = weightedLoad,
        numEntriesInClientList = 1,
        steamChinaOnly = false,
        host = host,
        vHost = host,
        useAsProxy = false,
        proxyRequestPathTemplate = null,
        httpsSupport = "mandatory",
        allowedAppIds = emptyList(),
        priorityClass = 0u,
        bypassProxiesOfType = emptyList(),
    )
}
