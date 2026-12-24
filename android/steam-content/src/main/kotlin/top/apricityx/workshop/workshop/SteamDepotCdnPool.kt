package top.apricityx.workshop.workshop

import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import top.apricityx.workshop.steam.protocol.CdnServer

/** Per-depot estimates: HEAD, manifests and unrelated Workshop requests must not outrank verified chunks. */
internal class SteamDepotCdnPool(
    rankedServers: List<CdnServer>,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    val servers = rankedServers.distinctBy { it.host.trim().lowercase(Locale.ROOT) }
    private val nodes = servers.map(::Node)

    private class Node(val server: CdnServer) {
        val health = SteamCdnHealthTracker.RouteHealth()
        var active = 0
        var lastSampleMs = 0L
    }

    @Synchronized
    fun manifestFailed(server: CdnServer) {
        nodes.first { it.server === server }.health.recordFailure(nowMs())
    }

    @Synchronized
    fun rankedForManifest(): List<CdnServer> {
        val now = nowMs()
        return nodes.sortedBy { it.health.cost(now, it.server.weightedLoad) }.map { it.server }
    }

    suspend fun fetchChunk(
        expectedBytes: Int,
        waitIfPaused: suspend () -> Unit,
        request: suspend (CdnServer) -> ByteArray,
        process: (ByteArray) -> ByteArray,
    ): ByteArray {
        var lastError: Exception? = null
        for (attempt in 1..MAX_ATTEMPTS) {
            var tried: MutableSet<Node>? = null
            repeat(minOf(nodes.size, MAX_CANDIDATES)) {
                currentCoroutineContext().ensureActive()
                waitIfPaused()
                val node = reserve(tried, expectedBytes >= MIN_RATE_BYTES)
                try {
                    val started = nowMs()
                    val raw = request(node.server)
                    val elapsed = nowMs() - started
                    val payload = process(raw)
                    synchronized(this) {
                        // Small files measure round-trip time, not sustained download speed.
                        val bytes = if (raw.size >= MIN_RATE_BYTES) raw.size.toLong() else 0L
                        node.health.recordSuccess(elapsed, bytes)
                        node.lastSampleMs = nowMs()
                    }
                    return payload
                } catch (error: Exception) {
                    rethrowDepotCancellation(error)
                    lastError = error
                    synchronized(this) { node.health.recordFailure(nowMs()) }
                    if (tried == null) tried = HashSet()
                    tried!!.add(node)
                } finally {
                    synchronized(this) { node.active-- }
                }
            }
            if (attempt < MAX_ATTEMPTS) delay(RETRY_DELAY_MS * attempt)
        }
        throw checkNotNull(lastError)
    }

    /** Reserve under the same lock as selection, never holding it across network or CPU work. */
    @Synchronized
    private fun reserve(tried: Set<Node>?, bulk: Boolean): Node {
        val now = nowMs()
        var best: Node? = null
        var bestRate = -1.0
        var fallback: Node? = null
        var eligible = 0
        for (node in nodes) {
            if (tried?.contains(node) == true) continue
            val health = node.health
            if (health.isCoolingDown(now)) {
                if (fallback == null || node.active < fallback.active) fallback = node
                continue
            }
            // Use different real chunks for sampling. Never race copies of a chunk or wait for probes.
            val unmeasured = if (bulk) health.bytesPerMs == 0.0 else health.latencyMs == 0.0
            if (node.active == 0 && (unmeasured || now - node.lastSampleMs >= RESAMPLE_MS)) {
                best = node
                break
            }
            val rate = when {
                unmeasured -> 0.0
                bulk -> health.bytesPerMs
                else -> 1.0 / health.latencyMs
            } / (node.active + 1)
            if (rate > bestRate) {
                bestRate = rate
                best = node
            }
            // Keep the working set small for connection/token reuse. Failed nodes free a slot.
            if (++eligible == ACTIVE_SERVERS) break
        }
        return checkNotNull(best ?: fallback).also { it.active++ }
    }

    private companion object {
        const val ACTIVE_SERVERS = 4
        const val MIN_RATE_BYTES = 64 * 1024
        const val RESAMPLE_MS = 30_000L
        const val MAX_ATTEMPTS = 3
        const val MAX_CANDIDATES = 8
        const val RETRY_DELAY_MS = 750L
    }
}

internal fun rethrowDepotCancellation(error: Throwable) {
    if (error is Error) throw error
    if (error is CancellationException) throw error
    if (error is InterruptedException) {
        Thread.currentThread().interrupt()
        throw error
    }
}
