package top.apricityx.workshop.steam.protocol

import java.io.IOException
import java.net.Proxy
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient

/** The directory and every WebSocket use the same direct, TLS-only client. */
fun createSteamLoginClient(
    network: () -> Any?,
    onConnect: () -> Unit,
    sessionFactory: (OkHttpClient) -> OkHttpSteamCmSession,
): SteamAuthenticationClient {
    val login = SteamLoginCm({ SteamNetworkRoutes.current.loginRoutes(network()) }, onConnect)
    return SteamAuthenticationClient(
        directoryClient = SteamDirectoryClient(loginHttp, login),
        sessionFactory = { sessionFactory(loginHttp) },
    )
}

private const val DIRECTORY_MS = 5_000L
private const val HANDSHAKE_MS = 5_000L
private const val CONNECT_MS = 25_000L
private val loginHttp by lazy {
    OkHttpClient.Builder()
        .applyDefaultHttpTimeouts()
        .applySteamHttpCompatibility()
        .proxy(Proxy.NO_PROXY)
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .fastFallback(true)
        .connectTimeout(HANDSHAKE_MS, TimeUnit.MILLISECONDS)
        .build()
}

/** Only literal CM host:port authorities from the official directory can enter login routing. */
private val cmAuthority = Regex(
    """(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+(?:steamserver\.net|steampowered\.com):(?:443|270[0-9]{2})""",
)

internal class SteamLoginCm(
    private val routes: () -> SteamLoginRoutes,
    private val onConnect: () -> Unit,
    private val now: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    suspend fun discover(directory: suspend () -> List<String>): Candidates {
        val started = now()
        val fresh = try {
            withTimeoutOrNull(DIRECTORY_MS) { directory() }.orEmpty()
        } catch (_: IOException) {
            emptyList()
        }
        currentCoroutineContext().ensureActive()
        val network = routes()
        val ordered = network.order(fresh, now())
        if (ordered.isEmpty()) throw SteamProtocolException("Steam login directory unavailable")
        return Candidates(ordered, network, started, directory)
    }

    // Carry the deadline with this immutable directory result, not in client-wide mutable state:
    // a cancelled login and its replacement can overlap. A reconnect gets a fresh discovery budget.
    inner class Candidates(
        private val servers: List<CmServer>,
        val network: SteamLoginRoutes,
        private val started: Long,
        private val directory: suspend () -> List<String>,
    ) : AbstractList<CmServer>() {
        override val size get() = servers.size
        override fun get(index: Int) = servers[index]
        fun nowMs(): Long = now()
        fun remainingMs(at: Long = now()): Long = (CONNECT_MS - (at - started)).coerceAtMost(HANDSHAKE_MS)
        fun isCurrent(): Boolean = network === routes()
        fun dialing() = onConnect()
        fun reachable(server: CmServer, dialStarted: Long) {
            val timestamp = now()
            network.record(server.endpoint, timestamp, timestamp - dialStarted)
        }
        fun unavailable(server: CmServer) = network.record(server.endpoint, now(), null)
        suspend fun refresh(): Candidates = discover(directory)
    }
}

/** A short, process-local history of real login handshakes. Never seeded from Workshop or Cloud. */
internal class SteamLoginRoutes {
    private enum class Tier { REACHABLE, UNKNOWN, COOLDOWN }
    private class Handshake(val sampledAt: Long, val latencyMs: Long?) {
        val tier get() = if (latencyMs != null) Tier.REACHABLE else Tier.COOLDOWN
        fun expired(now: Long): Boolean = now - sampledAt >= (if (latencyMs != null) HEALTH_MS else COOLDOWN_MS)
    }
    private val history = linkedMapOf<String, Handshake>()

    @Synchronized
    fun record(endpoint: String, now: Long, latencyMs: Long?) {
        if (!cmAuthority.matches(endpoint)) return
        history.remove(endpoint)
        history[endpoint] = Handshake(now, latencyMs)
        while (history.size > MAX_HISTORY) history.remove(history.keys.first())
    }

    @Synchronized
    fun order(fresh: List<String>, now: Long): List<CmServer> {
        history.values.removeAll { it.expired(now) }
        val candidates = linkedSetOf<String>()
        for (authority in fresh) {
            if (authority.length > 259) continue
            val endpoint = authority.lowercase()
            if (cmAuthority.matches(endpoint)) candidates.add(endpoint)
            if (candidates.size == MAX_DIRECTORY) break
        }
        history.forEach { (endpoint, sample) -> if (sample.latencyMs != null) candidates.add(endpoint) }
        // Recent fast handshakes beat untested routes. Within a tier prefer standard HTTPS;
        // keep directory order for ties, and move recent failures behind all other candidates.
        return candidates.sortedWith(
            compareBy<String> { history[it]?.tier ?: Tier.UNKNOWN }
                .thenBy { history[it]?.latencyMs }
                .thenBy { !it.endsWith(":443") },
        ).map { CmServer(it, "websockets") }
    }

    private companion object {
        const val MAX_DIRECTORY = 20
        const val MAX_HISTORY = 8
        const val HEALTH_MS = 15 * 60_000L
        const val COOLDOWN_MS = 60_000L
    }
}
