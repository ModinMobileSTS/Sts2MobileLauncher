package top.apricityx.workshop.workshop

import okhttp3.OkHttpClient
import top.apricityx.workshop.steam.protocol.SteamDirectoryClient

/** Background-only CDN warmup. It probes Steam-authorized hosts without auth tokens. */
object SteamCdnWarmup {
    fun reset() {
        SteamCdnTransport.resetSharedHealth()
    }

    suspend fun warmup(
        client: OkHttpClient,
        appId: UInt,
        maxServers: UInt = 20u,
    ): List<String> {
        val directory = SteamDirectoryClient(client)
        val servers = directory.loadContentServers(maxCount = maxServers)
        return SteamCdnTransport.shared(client)
            .probeServers(appId, servers)
            .map { it.host }
    }
}
