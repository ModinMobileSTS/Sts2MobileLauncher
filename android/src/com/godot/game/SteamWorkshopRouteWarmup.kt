package com.godot.game

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import top.apricityx.workshop.steam.protocol.OkHttpSteamCmSession
import top.apricityx.workshop.steam.protocol.SteamDirectoryClient
import top.apricityx.workshop.steam.protocol.SteamNetworkRoutes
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
                if (enabled) launch { probeLogicalRoutes(appContext, fingerprint) }
                if (networkChanged) warmup(appContext)
            }
        }, "sts2-workshop-route-warmup").apply { isDaemon = true }.start()
    }

    private suspend fun warmup(context: Context) = coroutineScope {
        val client = buildClient(context)
        val content = async {
            runCatching { SteamCdnWarmup.warmup(client, SteamWorkshopPreferences.DEFAULT_APP_ID.toUInt()) }
        }
        val cm = async {
            runCatching {
                val servers = SteamDirectoryClient(client).loadServers()
                OkHttpSteamCmSession(client, connectBudgetMs = WORKSHOP_CM_CONNECT_MS).use { session -> session.connect(servers) }
            }
        }
        awaitAll(content, cm)
        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
    }

    private suspend fun probeLogicalRoutes(context: Context, fingerprint: String) = coroutineScope {
        SteamWorkshopDirectAccess.routeNames().map { routeName ->
            async {
                val host = SteamWorkshopDirectAccess.routeProbeHost(routeName) ?: return@async
                val results = listOf(
                    WorkshopPreferredRoute.COMPATIBILITY,
                    WorkshopPreferredRoute.ORIGINAL,
                ).map { route ->
                    async(Dispatchers.IO) { route to probe(context, host, route) }
                }.awaitAll().filter { it.second != null }.sortedBy { it.second }
                val winner = results.firstOrNull()?.first ?: return@async
                synchronized(this@SteamWorkshopRouteWarmup) {
                    if (warmedFingerprint == fingerprint) SteamWorkshopDirectAccess.markWarmupResult(routeName, winner)
                }
            }
        }.awaitAll()
    }

    private fun probe(
        context: Context,
        host: String,
        route: WorkshopPreferredRoute,
    ): Long? {
        if (route == WorkshopPreferredRoute.COMPATIBILITY &&
            !SteamWorkshopPreferences.isDirectAccessEnabled(context)) return null
        val mode = if (route == WorkshopPreferredRoute.COMPATIBILITY) {
            WorkshopHttpRouteMode.DIRECT_ONLY
        } else {
            WorkshopHttpRouteMode.ORIGINAL_ONLY
        }
        val client = SteamWorkshopDirectAccess.buildClient(context, mode) {
            connectTimeout(WARMUP_CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            readTimeout(WARMUP_READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            writeTimeout(WARMUP_READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            callTimeout(WARMUP_CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            protocols(listOf(Protocol.HTTP_1_1))
            connectionPool(ConnectionPool(1, 10, TimeUnit.SECONDS))
            retryOnConnectionFailure(false)
        }
        return try {
            val started = System.nanoTime()
            val request = Request.Builder()
                .url("https://$host/")
                .head()
                .build()
            client.newCall(request).execute().use { response ->
                if (response.code < 500) elapsedMillis(started) else null
            }
        } catch (_: Exception) {
            null
        } finally {
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }

    private fun buildClient(context: Context): OkHttpClient =
        SteamWorkshopDirectAccess.buildClient(context) {
            connectTimeout(WARMUP_CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            readTimeout(WARMUP_READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            callTimeout(WARMUP_CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            protocols(listOf(Protocol.HTTP_1_1))
            connectionPool(ConnectionPool(4, 30, TimeUnit.SECONDS))
            retryOnConnectionFailure(true)
        }

    private fun elapsedMillis(started: Long): Long =
        ((System.nanoTime() - started) / 1_000_000L).coerceAtLeast(1L)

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
