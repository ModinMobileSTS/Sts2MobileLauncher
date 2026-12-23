package top.apricityx.workshop.workshop

import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.Test
import top.apricityx.workshop.steam.protocol.CdnServer
import kotlin.test.assertEquals
import kotlin.test.assertContentEquals

class SteamDepotCdnPoolTest {
    @Test
    fun samplesDistinctSteamNodesThenPrefersTheHigherThroughputNode() = runBlocking {
        var now = 0L
        val first = server("first.example")
        val second = server("second.example")
        val calls = mutableListOf<String>()
        val pool = SteamDepotCdnPool(listOf(first, second)) { now }

        suspend fun fetch() = pool.fetchChunk(
            expectedBytes = 64 * 1024,
            waitIfPaused = {},
            request = { node ->
                calls += node.host
                now += if (node.host == "first.example") 100L else 10L
                ByteArray(64 * 1024) { 7 }
            },
            process = { it },
        )

        val expected = ByteArray(64 * 1024) { 7 }
        assertContentEquals(expected, fetch())
        assertContentEquals(expected, fetch())
        assertContentEquals(expected, fetch())
        assertEquals(listOf("first.example", "second.example", "second.example"), calls)
    }

    @Test
    fun failedNodeFallsBackToAnotherNodeWithoutAbortingTheChunk() = runBlocking {
        val first = server("first.example")
        val second = server("second.example")
        val calls = mutableListOf<String>()
        val pool = SteamDepotCdnPool(listOf(first, second))

        val result = pool.fetchChunk(
            expectedBytes = 64 * 1024,
            waitIfPaused = {},
            request = { node ->
                calls += node.host
                if (node === first) throw IOException("regional CDN unavailable")
                ByteArray(3) { 9 }
            },
            process = { it },
        )

        assertContentEquals(ByteArray(3) { 9 }, result)
        assertEquals(listOf("first.example", "second.example"), calls)
    }

    private fun server(host: String) = CdnServer(
        type = "CDN",
        sourceId = 1,
        cellId = 1,
        load = 0,
        weightedLoad = 0f,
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
