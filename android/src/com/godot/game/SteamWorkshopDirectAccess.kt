package com.godot.game

import android.content.Context
import android.util.Log
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ProtocolException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLSession
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.EventListener
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import top.apricityx.workshop.workshop.SteamContentRequest

internal enum class WorkshopHttpRouteMode {
    DEFAULT,
    ORIGINAL_ONLY,
    DIRECT_ONLY,
}

internal enum class WorkshopPreferredRoute {
    ORIGINAL,
    COMPATIBILITY,
}

internal object SteamWorkshopDirectAccess {
    private const val TAG = "STS2WorkshopDirect"
    private const val MAX_REDIRECTS = 10
    private const val HTTP_METHOD_GET = "GET"
    private const val HTTP_METHOD_HEAD = "HEAD"
    private const val HTTP_TEMP_REDIRECT = 307
    private const val HTTP_PERM_REDIRECT = 308
    private val REDIRECT_RESPONSE_CODES = setOf(300, 301, 302, 303, HTTP_TEMP_REDIRECT, HTTP_PERM_REDIRECT)

    private val COMMUNITY_ROUTE = RouteProfile(
        name = "steam-community",
        logicalHosts = setOf(
            "steamcommunity.com",
            "www.steamcommunity.com",
            "images.steamusercontent.com",
            "steamuserimages-a.akamaihd.net",
            "steamusercontent-a.akamaihd.net",
            "cdn.akamai.steamstatic.com",
            "shared.akamai.steamstatic.com",
            "cdn.cloudflare.steamstatic.com",
            "clan.cloudflare.steamstatic.com",
            "avatars.steamstatic.com",
        ),
        logicalHostSuffixes = setOf(
            ".steamusercontent.com",
            ".steamuserimages-a.akamaihd.net",
            ".steamusercontent-a.akamaihd.net",
            ".steamstatic.com",
        ),
        forwardHost = "steamcommunity.rmbgame.net",
        ignoreSslCertVerification = true,
    )
    private val STORE_ROUTE = RouteProfile(
        name = "steam-store",
        logicalHosts = setOf(
            "api.steampowered.com",
        ),
        forwardHost = "steamstore.rmbgame.net",
        ignoreSslCertVerification = true,
    )
    private val ROUTES = listOf(COMMUNITY_ROUTE, STORE_ROUTE)
    // Swap rather than clear: a slow response from the previous network must not train the new one.
    @Volatile private var preferences = ConcurrentHashMap<String, WorkshopPreferredRoute>()

    internal fun markWarmupResult(host: String, route: WorkshopPreferredRoute): Boolean {
        val group = requireNotNull(routeForLogicalHost(host))
        return preferences.putIfAbsent(group.name, route) == null
    }

    internal fun resetWarmup() {
        preferences = ConcurrentHashMap()
    }

    fun buildClient(
        context: Context,
        mode: WorkshopHttpRouteMode = WorkshopHttpRouteMode.DEFAULT,
        configure: OkHttpClient.Builder.() -> Unit,
    ): OkHttpClient {
        val appContext = context.applicationContext
        val hostnameVerifier = RouteHostnameVerifier(ROUTES)
        val baseClient = OkHttpClient.Builder()
            .hostnameVerifier(hostnameVerifier)
            .apply(configure)
            .build()
        val directClient = baseClient.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .hostnameVerifier(hostnameVerifier)
            .protocols(listOf(Protocol.HTTP_1_1))
            // Forwarded Steam hosts share the same logical route. Keep a small idle pool so
            // browsing, details and prerequisite checks do not pay a new TLS handshake each time.
            .connectionPool(ConnectionPool(4, 30, TimeUnit.SECONDS))
            .build()
        return baseClient.newBuilder()
            .eventListenerFactory { call ->
                DirectAccessCancellationListener + baseClient.eventListenerFactory.create(call)
            }
            .addInterceptor(DirectAccessInterceptor(appContext, mode, baseClient, directClient))
            .build()
    }

    private object DirectAccessCancellationListener : EventListener() {
        override fun canceled(call: Call) {
            call.tag(DirectAccessCallState::class.java)?.cancel()
        }
    }

    private class DirectAccessCallState {
        @Volatile private var child: Call? = null

        fun attach(parent: Call, child: Call) {
            this.child = child
            // Cancellation may have arrived while newCall was constructing the child.
            if (parent.isCanceled()) {
                child.cancel()
            }
        }

        fun cancel() {
            child?.cancel()
        }
    }

    private class DirectAccessInterceptor(
        private val context: Context,
        private val mode: WorkshopHttpRouteMode,
        private val originalClient: OkHttpClient,
        private val directClient: OkHttpClient,
    ) : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            val request = chain.request()
            if (request.tag(SteamContentRequest::class.java) != null || request.header("Authorization") != null ||
                request.header("Cookie") != null || request.header("Proxy-Authorization") != null ||
                request.url.username.isNotEmpty() || request.url.password.isNotEmpty()) return chain.proceed(request)
            val group = routeForLogicalHost(request.url.host) ?: return chain.proceed(request)
            if (mode == WorkshopHttpRouteMode.ORIGINAL_ONLY) return chain.proceed(request)
            if (!SteamWorkshopPreferences.isDirectAccessEnabled(context)) {
                if (mode == WorkshopHttpRouteMode.DIRECT_ONLY) throw IOException("Workshop compatible access disabled")
                return chain.proceed(request)
            }
            val endpoint = WorkshopPublicEndpoint.of(request)
            // No other WebAPI operation may be sent to a relay, especially a non-idempotent POST.
            if (group == STORE_ROUTE && endpoint == null) return chain.proceed(request)
            val routes = preferences
            val hint = routes[group.name]
            val first = if (mode == WorkshopHttpRouteMode.DIRECT_ONLY) WorkshopPreferredRoute.COMPATIBILITY
                else endpoint?.let { routes[it.name] } ?: hint ?: WorkshopPreferredRoute.COMPATIBILITY
            val parent = chain.call()
            val state = parent.tag(DirectAccessCallState::class.java) { DirectAccessCallState() }
            val canRetry = mode == WorkshopHttpRouteMode.DEFAULT && request.body?.isOneShot() != true
            val firstDeadline = if (canRetry && endpoint != null) primaryDeadline(parent) else null
            var choice = first
            while (true) {
                val retry = canRetry && choice == first
                val started = System.nanoTime()
                val deadline = if (retry) firstDeadline else null
                if (Thread.currentThread().isInterrupted) throw InterruptedIOException("Workshop request interrupted")
                if (parent.isCanceled()) throw IOException("Canceled")
                if (choice != first && choice == WorkshopPreferredRoute.COMPATIBILITY &&
                    !SteamWorkshopPreferences.isDirectAccessEnabled(context)) throw IOException("Workshop compatible access disabled")
                try {
                    val response = when {
                        choice == WorkshopPreferredRoute.COMPATIBILITY ->
                            executeDirectAccessRequest(request, directClient, parent, state, deadline)
                        deadline != null -> executeChild(request, originalClient, parent, state, deadline)
                        else -> chain.proceed(request)
                    }
                    val relayRejected = choice == WorkshopPreferredRoute.COMPATIBILITY && endpoint != null &&
                        (response.code == 403 || response.code == 429)
                    val switch = retry && (relayRejected || response.code == 408 || response.code in 502..504 ||
                        endpoint != null && response.code == 500)
                    if (response.isSuccessful && endpoint != null && mode == WorkshopHttpRouteMode.DEFAULT) {
                        try {
                            endpoint.validate(response)
                        } catch (error: IOException) {
                            response.close()
                            throw error
                        }
                        // A cold compatibility-first success must not override a faster warmup
                        // winner. A successful fallback, however, is evidence for this API only.
                        if (!parent.isCanceled() && (hint != null || choice != first)) routes[endpoint.name] = choice
                    }
                    if (endpoint != null) trace(endpoint, choice, started, "http_${response.code}", switch)
                    if (!switch) return response
                    response.close()
                } catch (error: InterruptedException) {
                    Thread.currentThread().interrupt()
                    state.cancel()
                    throw InterruptedIOException("Workshop direct-access request interrupted").apply { initCause(error) }
                } catch (error: IOException) {
                    if (Thread.currentThread().isInterrupted || parent.isCanceled()) {
                        state.cancel()
                        throw error
                    }
                    if (endpoint != null) {
                        val reason = when (error) {
                            is InvalidWorkshopResponse -> "invalid_response"
                            is InterruptedIOException -> "timeout"
                            else -> "io_error"
                        }
                        trace(endpoint, choice, started, reason, retry)
                    }
                    if (!retry) throw error
                }
                choice = if (choice == WorkshopPreferredRoute.ORIGINAL) WorkshopPreferredRoute.COMPATIBILITY
                    else WorkshopPreferredRoute.ORIGINAL
            }
        }

        // The parent still owns the total timeout. Limit only the first child, including
        // redirects and body reads; a slow first route cannot exhaust the fallback's time.
        private fun primaryDeadline(parent: Call): Long? {
            val timeout = parent.timeout()
            val now = System.nanoTime()
            var budget = timeout.timeoutNanos().takeIf { it > 0L } ?: Long.MAX_VALUE
            if (timeout.hasDeadline()) budget = minOf(budget, timeout.deadlineNanoTime() - now)
            if (budget == Long.MAX_VALUE) return null
            return now + budget - minOf(budget / 3, TimeUnit.SECONDS.toNanos(6))
        }

        private fun trace(endpoint: WorkshopPublicEndpoint, route: WorkshopPreferredRoute, started: Long, result: String, retry: Boolean) {
            val ms = (System.nanoTime() - started) / 1_000_000L
            Log.i(TAG, "stage=$endpoint route=$route result=$result elapsed_ms=$ms fallback=$retry")
        }
    }

    private fun executeChild(
        request: Request,
        client: OkHttpClient,
        parent: Call,
        state: DirectAccessCallState,
        deadline: Long?,
    ): Response {
        val child = client.newCall(request)
        if (deadline != null) child.timeout().deadlineNanoTime(deadline)
        state.attach(parent, child)
        return child.execute()
    }

    private fun executeDirectAccessRequest(
        initialLogicalRequest: Request,
        directClient: OkHttpClient,
        parentCall: Call,
        callState: DirectAccessCallState,
        deadline: Long?,
    ): Response {
        var logicalRequest = initialLogicalRequest
        var followUpCount = 0
        while (true) {
            if (Thread.currentThread().isInterrupted) {
                callState.cancel()
                throw InterruptedIOException("Workshop direct-access request interrupted")
            }
            if (parentCall.isCanceled()) {
                callState.cancel()
                throw IOException("Canceled")
            }
            val networkRequest = buildNetworkRequest(logicalRequest)
            val response = executeChild(networkRequest, directClient, parentCall, callState, deadline)
            val redirectTarget = response.redirectTarget(logicalRequest.url)
            if (redirectTarget == null) {
                // Keep the last child attached: execute() returns before its body is consumed.
                return response.newBuilder()
                    .request(logicalRequest)
                    .build()
            }
            val responseCode = response.code
            response.close()
            if (followUpCount >= MAX_REDIRECTS) {
                throw ProtocolException("Too many Workshop direct-access redirects: $MAX_REDIRECTS")
            }
            logicalRequest = buildRedirectRequest(logicalRequest, redirectTarget, responseCode)
            followUpCount++
        }
    }

    private fun buildNetworkRequest(logicalRequest: Request): Request {
        val logicalUrl = normalizeForwardedUrl(
            url = logicalRequest.url,
            fallbackLogicalHost = logicalRequest.url.host,
        )
        val route = routeForLogicalHost(logicalUrl.host)
        if (route == null) {
            return logicalRequest.newBuilder()
                .url(logicalUrl)
                .removeHeader("Host")
                .build()
        }
        val networkUrl = logicalUrl.newBuilder()
            .host(route.forwardHost)
            .build()
        return logicalRequest.newBuilder()
            .url(networkUrl)
            .header("Host", logicalUrl.host)
            .build()
    }

    private fun buildRedirectRequest(
        previousLogicalRequest: Request,
        redirectUrl: HttpUrl,
        responseCode: Int,
    ): Request {
        val preserveBody = responseCode == HTTP_TEMP_REDIRECT || responseCode == HTTP_PERM_REDIRECT
        val originalMethod = previousLogicalRequest.method
        val redirectMethod = when {
            preserveBody -> originalMethod
            originalMethod == HTTP_METHOD_GET || originalMethod == HTTP_METHOD_HEAD -> originalMethod
            else -> HTTP_METHOD_GET
        }
        val redirectBody: RequestBody? = if (redirectMethod == originalMethod) previousLogicalRequest.body else null
        return previousLogicalRequest.newBuilder()
            .url(redirectUrl)
            .method(redirectMethod, redirectBody)
            .apply {
                if (redirectBody == null) {
                    removeHeader("Transfer-Encoding")
                    removeHeader("Content-Length")
                    removeHeader("Content-Type")
                }
            }
            .build()
    }

    private fun Response.redirectTarget(logicalUrl: HttpUrl): HttpUrl? {
        if (code !in REDIRECT_RESPONSE_CODES) {
            return null
        }
        val location = header("Location")?.trim().orEmpty()
        if (location.isBlank()) {
            return null
        }
        val resolved = logicalUrl.resolve(location) ?: return null
        return normalizeForwardedUrl(
            url = resolved,
            fallbackLogicalHost = logicalUrl.host,
        )
    }

    private fun normalizeForwardedUrl(
        url: HttpUrl,
        fallbackLogicalHost: String,
    ): HttpUrl {
        val route = routeForForwardHost(url.host) ?: return url
        return url.newBuilder()
            .host(fallbackLogicalHost.takeIf { route.supports(it) } ?: route.primaryLogicalHost)
            .build()
    }

    // Image decoding can fail after HTTP success. Try each permitted path at most once,
    // rather than nesting original/direct retries around DEFAULT's own fallback.
    fun imageRoutes(context: Context, url: String): List<WorkshopHttpRouteMode> {
        val route = url.toHttpUrlOrNull()?.let { routeForLogicalHost(it.host) }
        if (route == null || !SteamWorkshopPreferences.isDirectAccessEnabled(context)) {
            return listOf(WorkshopHttpRouteMode.ORIGINAL_ONLY)
        }
        val routes = preferences
        val preferred = if (route == COMMUNITY_ROUTE) routes[WorkshopPublicEndpoint.BROWSE.name] ?: routes[route.name]
            else routes[route.name]
        return if (preferred == WorkshopPreferredRoute.ORIGINAL) {
            listOf(WorkshopHttpRouteMode.ORIGINAL_ONLY, WorkshopHttpRouteMode.DIRECT_ONLY)
        } else listOf(WorkshopHttpRouteMode.DIRECT_ONLY, WorkshopHttpRouteMode.ORIGINAL_ONLY)
    }

    private fun routeForLogicalHost(host: String): RouteProfile? {
        val normalized = host.lowercase()
        return ROUTES.firstOrNull { route -> route.supports(normalized) }
    }

    private fun routeForForwardHost(host: String): RouteProfile? {
        val normalized = host.lowercase()
        return ROUTES.firstOrNull { route -> normalized == route.forwardHost }
    }

    private data class RouteProfile(
        val name: String,
        val logicalHosts: Set<String>,
        val logicalHostSuffixes: Set<String> = emptySet(),
        val forwardHost: String,
        val ignoreSslCertVerification: Boolean,
    ) {
        val primaryLogicalHost: String = logicalHosts.first()

        fun supports(host: String): Boolean =
            host.lowercase().let { normalized ->
                normalized in logicalHosts || logicalHostSuffixes.any(normalized::endsWith)
            }
    }

    private class RouteHostnameVerifier(
        private val routes: List<RouteProfile>,
        private val defaultVerifier: HostnameVerifier = HttpsURLConnection.getDefaultHostnameVerifier(),
    ) : HostnameVerifier {
        override fun verify(hostname: String, session: SSLSession): Boolean {
            if (defaultVerifier.verify(hostname, session)) {
                return true
            }
            val route = routes.firstOrNull { candidate ->
                candidate.ignoreSslCertVerification && candidate.forwardHost == hostname.lowercase()
            }
            if (route != null) {
                Log.w(TAG, "Bypassed Workshop direct-access hostname verification for ${route.forwardHost}.")
                return true
            }
            return false
        }
    }
}
