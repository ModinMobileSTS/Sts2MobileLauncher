package com.godot.game

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.Log
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.SerializationException
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import top.apricityx.workshop.steam.protocol.CmServer
import top.apricityx.workshop.steam.protocol.OkHttpSteamCmSession
import top.apricityx.workshop.steam.protocol.SteamDirectoryClient
import top.apricityx.workshop.steam.protocol.SteamNetworkRoutes
import top.apricityx.workshop.steam.protocol.SteamProtocolException
import top.apricityx.workshop.workshop.SteamCdnWarmup

internal const val WORKSHOP_CM_CONNECT_MS = 7_000L

/** Transport-only WebSocket and public HEAD probes, never account logon or signed downloads. */
internal object SteamWorkshopRouteWarmup {
    private const val WARMUP_CONNECT_TIMEOUT_SECONDS = 4L
    private const val WARMUP_READ_TIMEOUT_SECONDS = 6L
    private const val WARMUP_CALL_TIMEOUT_SECONDS = 8L

    @Volatile private var warmedFingerprint: String? = null
    private var warmedNetwork: String? = null

    fun start(context: Context) {
        val appContext = context.applicationContext
        val network = networkFingerprint(appContext)
        if (network == "offline") return
        val enabled = SteamWorkshopPreferences.isDirectAccessEnabled(appContext)
        val fingerprint = "$network:$enabled"
        val networkChanged = synchronized(this) {
            if (warmedFingerprint == fingerprint) return
            val changed = network != warmedNetwork
            if (changed && warmedNetwork != null) {
                SteamNetworkRoutes.networkChanged()
                SteamCdnWarmup.reset()
            }
            SteamWorkshopDirectAccess.resetWarmup()
            warmedNetwork = network
            warmedFingerprint = fingerprint
            changed
        }
        if (!enabled && !networkChanged) return
        Thread({
            runBlocking {
                if (networkChanged) launch(Dispatchers.IO) {
                    val client = buildClient(appContext, WorkshopHttpRouteMode.DEFAULT)
                    try {
                        runCatching { SteamCdnWarmup.warmup(client, SteamWorkshopPreferences.DEFAULT_APP_ID.toUInt()) }
                    } finally {
                        release(client)
                    }
                }
                for (route in WorkshopPreferredRoute.entries) {
                    if (!enabled && route == WorkshopPreferredRoute.COMPATIBILITY) continue
                    launch(Dispatchers.IO) {
                        probe(appContext, route, fingerprint, enabled, networkChanged)
                    }
                }
            }
        }, "sts2-workshop-route-warmup").apply { isDaemon = true }.start()
    }

    private suspend fun probe(
        context: Context,
        route: WorkshopPreferredRoute,
        fingerprint: String,
        enabled: Boolean,
        networkChanged: Boolean,
    ) {
        val mode = if (route == WorkshopPreferredRoute.ORIGINAL) WorkshopHttpRouteMode.ORIGINAL_ONLY
            else WorkshopHttpRouteMode.DIRECT_ONLY
        val client = buildClient(context, mode)
        try {
            coroutineScope {
                if (enabled) launch(Dispatchers.IO) {
                    if (communityAvailable(client)) publish(fingerprint, "steamcommunity.com", route)
                }
                // Reuse the directory needed for CM warmup instead of timing HEAD on the API root.
                val servers = directory(client)
                if (servers.isNotEmpty() && publish(fingerprint, "api.steampowered.com", route) && networkChanged) {
                    runCatching {
                        OkHttpSteamCmSession(client, connectBudgetMs = WORKSHOP_CM_CONNECT_MS).use { it.connect(servers) }
                    }
                }
            }
        } finally {
            release(client)
        }
    }

    // Publish the first usable response immediately, even if the other route hangs.
    @Synchronized
    private fun publish(fingerprint: String, host: String, route: WorkshopPreferredRoute): Boolean {
        if (warmedFingerprint !== fingerprint || !SteamWorkshopDirectAccess.markWarmupResult(host, route)) return false
        Log.i("STS2WorkshopDirect", "stage=warmup group=${if (host == "steamcommunity.com") "community" else "api"} route=$route")
        return true
    }

    internal fun communityAvailable(client: OkHttpClient): Boolean = try {
        val request = Request.Builder().url("https://steamcommunity.com/").head().build()
        client.newCall(request).execute().use { it.isSuccessful }
    } catch (_: IOException) {
        false
    }

    internal suspend fun directory(client: OkHttpClient): List<CmServer> = try {
        SteamDirectoryClient(client).loadServers().takeIf { rows -> rows.all { it.endpoint.isNotBlank() } }.orEmpty()
    } catch (_: IOException) {
        emptyList()
    } catch (_: SteamProtocolException) {
        emptyList()
    } catch (_: SerializationException) {
        emptyList()
    }

    private fun release(client: OkHttpClient) {
        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
    }

    private fun buildClient(context: Context, mode: WorkshopHttpRouteMode): OkHttpClient =
        SteamWorkshopDirectAccess.buildClient(context, mode) {
            connectTimeout(WARMUP_CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            readTimeout(WARMUP_READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            callTimeout(WARMUP_CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            protocols(listOf(Protocol.HTTP_1_1))
            connectionPool(ConnectionPool(4, 30, TimeUnit.SECONDS))
            retryOnConnectionFailure(mode == WorkshopHttpRouteMode.DEFAULT)
        }

    private fun networkFingerprint(context: Context): String {
        val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return "unknown"
        val network = manager.activeNetwork ?: return "offline"
        val capabilities = manager.getNetworkCapabilities(network)
        val transport = listOf(
            NetworkCapabilities.TRANSPORT_WIFI to "wifi",
            NetworkCapabilities.TRANSPORT_CELLULAR to "cell",
            NetworkCapabilities.TRANSPORT_ETHERNET to "ethernet",
            NetworkCapabilities.TRANSPORT_VPN to "vpn",
        ).firstOrNull { capabilities?.hasTransport(it.first) == true }?.second ?: "other"
        return "$network:$transport"
    }
}
