package top.apricityx.workshop.workshop

import top.apricityx.workshop.steam.protocol.CdnServer

/** Route keys identify hosts and endpoints only, never request paths, queries or tokens. */
internal class SteamCdnHealthTracker(
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private val routes = mutableMapOf<String, RouteHealth>()

    fun rankServers(
        servers: List<CdnServer>,
        keyOf: (CdnServer) -> String = CdnServer::host,
    ): List<CdnServer> {
        if (servers.size < 2) return servers
        // Snapshot once so concurrent chunk completions cannot change the ordering mid-sort.
        val ranked = synchronized(this) {
            if (routes.isEmpty()) return servers
            val now = nowMs()
            servers.mapTo(ArrayList(servers.size)) { server ->
                val cost = routes[keyOf(server)]?.cost(now, server.weightedLoad) ?: UNKNOWN_COST_MS
                RankedServer(server, cost)
            }
        }
        // Stable sort retains the caller's rotation and Steam's repeated entries on ties.
        ranked.sortWith { left, right -> left.cost.compareTo(right.cost) }
        return ranked.map { it.server }
    }

    @Synchronized
    fun recordSuccess(key: String, elapsedMs: Long, bytes: Long) {
        val route = routes.getOrPut(key) { RouteHealth() }
        val duration = elapsedMs.coerceAtLeast(1L).toDouble()
        route.latencyMs = smooth(route.latencyMs, duration)
        if (bytes > 0L) route.bytesPerMs = smooth(route.bytesPerMs, bytes / duration)
        route.cooldownMs = 0L
    }

    @Synchronized
    fun recordFailure(key: String) {
        val route = routes.getOrPut(key) { RouteHealth() }
        route.lastFailureMs = nowMs()
        route.cooldownMs = (route.cooldownMs * 2L).coerceIn(INITIAL_COOLDOWN_MS, MAX_COOLDOWN_MS)
    }

    @Synchronized
    fun isCoolingDown(key: String): Boolean = routes[key]?.isCoolingDown(nowMs()) == true

    @Synchronized
    fun reset() {
        routes.clear()
    }

    private fun smooth(previous: Double, sample: Double): Double =
        if (previous == 0.0) sample else previous + SMOOTHING * (sample - previous)

    private class RankedServer(val server: CdnServer, val cost: Double)

    private class RouteHealth {
        var latencyMs = 0.0
        var bytesPerMs = 0.0
        var lastFailureMs = 0L
        var cooldownMs = 0L

        fun isCoolingDown(now: Long): Boolean = cooldownMs > 0L && now - lastFailureMs < cooldownMs

        fun cost(now: Long, weightedLoad: Float): Double {
            if (isCoolingDown(now)) return Double.POSITIVE_INFINITY
            if (latencyMs == 0.0) return UNKNOWN_COST_MS
            // Bound the influence of tiny responses and directory load. A slow measured
            // route can still yield to an untried one instead of monopolizing all chunks.
            val throughputPenaltyMs = 500.0 / (1.0 + bytesPerMs / 1_024.0)
            return latencyMs + throughputPenaltyMs + weightedLoad.coerceIn(0f, 100f)
        }
    }

    private companion object {
        const val UNKNOWN_COST_MS = 1_000.0
        const val SMOOTHING = 0.2
        const val INITIAL_COOLDOWN_MS = 2_000L
        const val MAX_COOLDOWN_MS = 60_000L
    }
}
