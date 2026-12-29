package top.apricityx.workshop.steam.protocol

/** Per-network route choices. It stores only endpoint names, never credentials or URLs with queries. */
class SteamNetworkRoutes private constructor() {
    val cm = SteamServerPreference()
    val content = SteamServerPreference()
    private var loginNetwork: Any? = null
    private var login = SteamLoginRoutes()

    @Synchronized
    internal fun loginRoutes(network: Any?): SteamLoginRoutes {
        if (network != loginNetwork) {
            loginNetwork = network
            login = SteamLoginRoutes()
        }
        return login
    }

    companion object {
        @Volatile var current = SteamNetworkRoutes()
            private set

        fun networkChanged() {
            current = SteamNetworkRoutes()
        }
    }
}

/** Orders only the caller-provided, Steam-authorized endpoint list. */
class SteamServerPreference {
    private val preferred = linkedSetOf<String>()
    private val unavailable = linkedSetOf<String>()

    @Synchronized
    fun reachable(key: String) {
        unavailable.remove(key)
        preferred.remove(key)
        preferred.add(key)
        trim()
    }

    @Synchronized
    fun promote(keys: List<String>) {
        keys.asReversed().forEach { key ->
            unavailable.remove(key)
            preferred.remove(key)
            preferred.add(key)
        }
        trim()
    }

    @Synchronized
    fun unavailable(key: String) {
        preferred.remove(key)
        unavailable.remove(key)
        unavailable.add(key)
        trim()
    }

    @Synchronized
    fun <T> order(servers: List<T>, keyOf: (T) -> String): List<T> {
        if (servers.size < 2 || (preferred.isEmpty() && unavailable.isEmpty())) return servers
        // Steam may repeat an endpoint for weighting. Reordering must not multiply it again.
        val candidates = servers.groupByTo(linkedMapOf(), keyOf)
        return buildList(servers.size) {
            preferred.toList().asReversed().forEach { key -> candidates.remove(key)?.let { addAll(it) } }
            candidates.forEach { (key, entries) -> if (key !in unavailable) addAll(entries) }
            candidates.forEach { (key, entries) -> if (key in unavailable) addAll(entries) }
        }
    }

    private fun trim() {
        while (preferred.size > MAX_ENDPOINTS) preferred.remove(preferred.first())
        while (unavailable.size > MAX_ENDPOINTS) unavailable.remove(unavailable.first())
    }

    private companion object {
        const val MAX_ENDPOINTS = 128
    }
}
