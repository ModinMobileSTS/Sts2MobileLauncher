package top.apricityx.workshop.workshop

import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import okio.BufferedSource
import okio.ForwardingSource
import okio.buffer
import org.junit.Test
import top.apricityx.workshop.steam.protocol.CdnServer
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class SteamCdnTransportTest {
    @Test
    fun buildsExplicitProxyAndOriginRoutesEvenWhenEndpointsMatch() {
        val transport = SteamCdnTransport(OkHttpClient())
        val origin = server(host = "origin.example", type = "CDN", httpsSupport = "optional")
        val proxy = server(
            host = "proxy.example",
            type = "SteamCache",
            httpsSupport = "optional",
            useAsProxy = true,
            proxyTemplate = "/proxy/%host%%path%",
        )

        val routes = transport.buildRequestRoutes(origin, proxy)

        assertEquals(
            listOf(
                SteamCdnRouteKind.PROXY,
                SteamCdnRouteKind.PROXY,
                SteamCdnRouteKind.ORIGIN,
                SteamCdnRouteKind.ORIGIN,
            ),
            routes.map(SteamCdnRequestRoute::kind),
        )
        assertEquals(listOf("https", "http", "https", "http"), routes.map { it.endpoint.scheme })
        assertEquals(
            "https://proxy.example/proxy/origin.example/depot/file?token=one",
            transport.buildRequestUrl(origin, routes[0], "depot/file", "?token=one").toString(),
        )
        assertEquals(
            "https://origin.example/depot/file?token=one",
            transport.buildRequestUrl(origin, routes[2], "depot/file", "token=one").toString(),
        )
    }

    @Test
    fun httpOnlyProxyIsTriedBeforeHttpsOrigin() {
        val transport = SteamCdnTransport(OkHttpClient())
        val origin = server(host = "origin.example", type = "CDN", httpsSupport = "mandatory")
        val proxy = server(
            host = "proxy.example",
            type = "SteamCache",
            httpsSupport = "unavailable",
            useAsProxy = true,
            proxyTemplate = "/proxy/%host%%path%",
        )

        val routes = transport.buildRequestRoutes(origin, proxy)

        assertEquals(
            listOf(SteamCdnRouteKind.PROXY, SteamCdnRouteKind.ORIGIN),
            routes.map(SteamCdnRequestRoute::kind),
        )
        assertEquals(listOf("http", "https"), routes.map { it.endpoint.scheme })
    }

    @Test
    fun proxyTypedAsCdnRemainsAnEligibleDownloadEntry() {
        val transport = SteamCdnTransport(OkHttpClient())
        val proxy = server(
            host = "proxy.example",
            type = "CDN",
            useAsProxy = true,
            proxyTemplate = "/proxy/%host%%path%",
        )

        val pool = transport.buildServerPool(1u, listOf(proxy))

        assertEquals(listOf("proxy.example"), pool.downloadServers.map(CdnServer::host))
    }

    @Test
    fun directCdnIsPreferredOverProxyTypedAsCdn() {
        val transport = SteamCdnTransport(OkHttpClient())
        val proxy = server(
            host = "proxy.example",
            type = "CDN",
            useAsProxy = true,
            proxyTemplate = "/proxy/%host%%path%",
        )
        val origin = server(host = "origin.example", type = "CDN")

        val pool = transport.buildServerPool(1u, listOf(proxy, origin))

        assertEquals(listOf("origin.example"), pool.downloadServers.map(CdnServer::host))
    }

    @Test
    fun followsSteamCdnRedirectsBeforeReturningBytes() = runBlocking {
        MockWebServer().use { proxyServer ->
            proxyServer.enqueue(
                MockResponse()
                    .setResponseCode(302)
                    .addHeader("Location", "http://origin.example/redirected"),
            )
            proxyServer.enqueue(MockResponse().setBody("data"))
            proxyServer.start()
            val client = OkHttpClient.Builder()
                .proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress(proxyServer.hostName, proxyServer.port)))
                .build()
            val transport = SteamCdnTransport(client)

            val bytes = transport.requestBytes(
                server = server(host = "origin.example", type = "CDN", httpsSupport = "unavailable"),
                path = "chunk",
                query = null,
                proxyServer = null,
                expectedLength = 4L,
            )

            assertContentEquals("data".encodeToByteArray(), bytes)
            assertEquals(2, proxyServer.requestCount)
        }
    }

    @Test
    fun refreshesAuthAfterRedirectTargetRejectsTheInitialRequest() = runBlocking {
        MockWebServer().use { proxyServer ->
            proxyServer.enqueue(
                MockResponse()
                    .setResponseCode(302)
                    .addHeader("Location", "http://origin.example/redirected"),
            )
            proxyServer.enqueue(MockResponse().setResponseCode(403))
            proxyServer.enqueue(
                MockResponse()
                    .setResponseCode(302)
                    .addHeader("Location", "http://origin.example/redirected?new-token"),
            )
            proxyServer.enqueue(MockResponse().setBody("data"))
            proxyServer.start()
            val client = OkHttpClient.Builder()
                .proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress(proxyServer.hostName, proxyServer.port)))
                .build()
            val transport = SteamCdnTransport(client)
            var rejectedToken: String? = "not-called"

            val bytes = transport.requestBytes(
                server = server(host = "origin.example", type = "CDN", httpsSupport = "unavailable"),
                path = "chunk",
                query = null,
                proxyServer = null,
                expectedLength = 4L,
                resolveRejectedAuthToken = { _, rejected ->
                    rejectedToken = rejected
                    "new-token"
                },
            )

            assertContentEquals("data".encodeToByteArray(), bytes)
            assertEquals(null, rejectedToken)
            assertEquals(4, proxyServer.requestCount)
        }
    }

    @Test
    fun ordinarySteam401DoesNotTriggerATokenRefresh() = runBlocking {
        val client = OkHttpClient.Builder().addInterceptor { response(it, 401, "denied") }.build()
        var refreshes = 0
        val failure = assertFailsWith<WorkshopDownloadException> {
            SteamCdnTransport(client).requestBytes(
                server("ordinary.example", "CDN"), "manifest", null, null,
                resolveRejectedAuthToken = { _, _ -> refreshes++; "token=not-authorized" },
            )
        }
        assertEquals(401, (failure.cause as CdnHttpFailure).status)
        assertEquals(0, refreshes)
    }

    @Test
    fun stationRedirectsStayOnTheAuthorizedTlsOrigin() = runBlocking {
        val requests = mutableListOf<String>()
        var target = "/regional?token=bound"
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val url = chain.request().url
            requests += url.toString()
            if (url.encodedPath == "/manifest") {
                response(chain, 302, "").newBuilder().header("Location", target).build()
            } else response(chain, 200, "data")
        }.build()
        val transport = SteamCdnTransport(client, supplyStation = true)
        val server = server("bound.example", "CDN")
        val bytes = transport.requestBytes(server, "manifest", "token=bound", null)
        assertContentEquals("data".encodeToByteArray(), bytes)
        assertEquals("https://bound.example/regional?token=bound", requests.last())
        for (authority in listOf("https://other.example", "http://bound.example", "https://bound.example:8443", "https://user@bound.example")) {
            requests.clear()
            target = "$authority/regional?token=bound"
            val failure = assertFailsWith<WorkshopDownloadException> {
                transport.requestBytes(server, "manifest", "token=bound", null)
            }
            assertEquals(302, (failure.cause as CdnHttpFailure).status)
            assertEquals(listOf("https://bound.example/manifest?token=bound"), requests)
        }
    }

    @Test
    fun bypassProxyTypeUsesOnlyOriginRoutes() {
        val transport = SteamCdnTransport(OkHttpClient())
        val origin = server(
            host = "origin.example",
            type = "CDN",
            bypassProxiesOfType = listOf("steamcache"),
        )
        val proxy = server(
            host = "proxy.example",
            type = "SteamCache",
            useAsProxy = true,
            proxyTemplate = "/proxy/%host%%path%",
        )

        assertEquals(
            listOf(SteamCdnRouteKind.ORIGIN),
            transport.buildRequestRoutes(origin, proxy).map(SteamCdnRequestRoute::kind),
        )
    }

    @Test
    fun proxyFailureFallsBackToOriginInRouteOrder() = runBlocking {
        val hosts = CopyOnWriteArrayList<String>()
        val client = OkHttpClient.Builder()
            .addInterceptor(
                Interceptor { chain ->
                    val host = chain.request().url.host
                    hosts += host
                    response(chain, if (host == "proxy.example") 502 else 200, if (host == "proxy.example") "" else "data")
                },
            )
            .build()
        val transport = SteamCdnTransport(client)
        val origin = server(host = "origin.example", type = "CDN")
        val proxy = server(
            host = "proxy.example",
            type = "SteamCache",
            useAsProxy = true,
            proxyTemplate = "/proxy/%host%%path%",
        )

        val bytes = transport.requestBytes(
            server = origin,
            path = "chunk",
            query = null,
            proxyServer = proxy,
            expectedLength = 4L,
        )

        assertContentEquals("data".encodeToByteArray(), bytes)
        assertEquals(listOf("proxy.example", "origin.example"), hosts.toList())
    }

    @Test
    fun failedOriginIsCooledAndHealthyOriginIsSelectedNext() = runBlocking {
        val tracker = SteamCdnHealthTracker()
        val client = OkHttpClient.Builder()
            .addInterceptor(
                Interceptor { chain ->
                    val host = chain.request().url.host
                    response(chain, if (host == "bad.example") 503 else 200, if (host == "bad.example") "" else "data")
                },
            )
            .build()
        val transport = SteamCdnTransport(client, healthTracker = tracker)
        val bad = server(host = "bad.example", type = "CDN")
        val healthy = server(host = "healthy.example", type = "CDN")

        assertFailsWith<WorkshopDownloadException> {
            transport.requestBytes(
                server = bad,
                path = "chunk",
                query = null,
                proxyServer = null,
                expectedLength = 4L,
            )
        }
        assertEquals(healthy, transport.rankServers(listOf(bad, healthy)).first())
        assertContentEquals(
            "data".encodeToByteArray(),
            transport.requestBytes(
                server = healthy,
                path = "chunk",
                query = null,
                proxyServer = null,
                expectedLength = 4L,
            ),
        )
    }

    @Test
    fun startupProbePromotesReachableSteamServersWithoutCredentials() = runBlocking {
        val probes = CopyOnWriteArrayList<okhttp3.Request>()
        val preference = top.apricityx.workshop.steam.protocol.SteamServerPreference()
        val client = OkHttpClient.Builder()
            .addInterceptor(
                Interceptor { chain ->
                    probes += chain.request()
                    response(chain, 404, "")
                },
            )
            .build()
        val transport = SteamCdnTransport(
            client,
            healthTracker = SteamCdnHealthTracker(),
            localPreference = preference,
        )
        val first = server(host = "first.example", type = "CDN")
        val second = server(host = "second.example", type = "CDN")

        val probed = transport.probeServers(1u, listOf(first, second))

        assertEquals(setOf(first, second), probed.toSet())
        assertEquals(probed, transport.rankServers(probed.reversed()))
        assertEquals(setOf("first.example", "second.example"), probes.map { it.url.host }.toSet())
        for (probe in probes) {
            assertEquals("HEAD", probe.method)
            assertEquals("/", probe.url.encodedPath)
            assertEquals(null, probe.url.query)
            assertEquals(null, probe.header("Authorization"))
            assertEquals(null, probe.header("Cookie"))
        }
    }

    @Test
    fun rejectsDeclaredOversizeBeforeOpeningResponseBody() = runBlocking {
        val readCalls = AtomicInteger()
        val oversizedBody = object : ResponseBody() {
            override fun contentType() = "application/octet-stream".toMediaType()

            override fun contentLength(): Long = 1_024L

            override fun source(): BufferedSource {
                return object : ForwardingSource(Buffer()) {
                    override fun read(sink: Buffer, byteCount: Long): Long {
                        readCalls.incrementAndGet()
                        return super.read(sink, byteCount)
                    }
                }.buffer()
            }
        }
        val client = OkHttpClient.Builder()
            .addInterceptor(
                Interceptor { chain ->
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(oversizedBody)
                        .build()
                },
            )
            .build()

        assertFailsWith<WorkshopDownloadException> {
            SteamCdnTransport(client).requestBytes(
                server = server(host = "origin.example", type = "CDN"),
                path = "chunk",
                query = null,
                proxyServer = null,
                expectedLength = 4L,
            )
        }
        assertEquals(0, readCalls.get())
        Unit
    }

    @Test
    fun passesRejectedTokenToRefreshCallbackAndChecksLength() = runBlocking {
        val queries = CopyOnWriteArrayList<String?>()
        val calls = AtomicInteger()
        val client = OkHttpClient.Builder()
            .addInterceptor(
                Interceptor { chain ->
                    queries += chain.request().url.encodedQuery
                    val call = calls.incrementAndGet()
                    response(chain, if (call == 1) 403 else 200, if (call == 1) "" else "data")
                },
            )
            .build()
        val transport = SteamCdnTransport(client)
        var rejected: String? = null

        val bytes = transport.requestBytes(
            server = server(host = "origin.example", type = "CDN"),
            path = "chunk",
            query = "old-token",
            proxyServer = null,
            expectedLength = 4L,
            resolveRejectedAuthToken = { _, rejectedToken ->
                rejected = rejectedToken
                "new-token"
            },
        )

        assertContentEquals("data".encodeToByteArray(), bytes)
        assertEquals("old-token", rejected)
        assertEquals(listOf<String?>("old-token", "new-token"), queries.toList())

        assertFailsWith<WorkshopDownloadException> {
            transport.requestBytes(
                server = server(host = "origin.example", type = "CDN"),
                path = "chunk",
                query = null,
                proxyServer = null,
                expectedLength = 5L,
            )
        }
        Unit
    }

    @Test
    fun coroutineCancellationCancelsInFlightCall() = runBlocking {
        val entered = AtomicInteger()
        val client = OkHttpClient.Builder()
            .addInterceptor(
                Interceptor { chain ->
                    entered.incrementAndGet()
                    while (!chain.call().isCanceled()) Thread.sleep(5L)
                    throw IOException("cancelled for test")
                },
            )
            .build()
        val transport = SteamCdnTransport(client)
        val job = launch {
            transport.requestBytes(
                server = server(host = "origin.example", type = "CDN"),
                path = "chunk",
                query = null,
                proxyServer = null,
            )
        }
        withTimeout(1_000L) {
            while (entered.get() == 0) delay(5L)
            job.cancelAndJoin()
        }
        assertTrue(job.isCancelled)
    }

    private fun response(chain: Interceptor.Chain, code: Int, body: String): Response = Response.Builder()
        .request(chain.request())
        .protocol(Protocol.HTTP_1_1)
        .code(code)
        .message(if (code == 200) "OK" else "Forbidden")
        .body(body.toResponseBody("application/octet-stream".toMediaType()))
        .build()

    private fun server(
        host: String,
        type: String,
        httpsSupport: String = "mandatory",
        useAsProxy: Boolean = false,
        proxyTemplate: String? = null,
        bypassProxiesOfType: List<String> = emptyList(),
    ) = CdnServer(
        type = type,
        sourceId = 1,
        cellId = 1,
        load = 0,
        weightedLoad = 0f,
        numEntriesInClientList = 1,
        steamChinaOnly = false,
        host = host,
        vHost = host,
        useAsProxy = useAsProxy,
        proxyRequestPathTemplate = proxyTemplate,
        httpsSupport = httpsSupport,
        allowedAppIds = emptyList(),
        priorityClass = 0u,
        bypassProxiesOfType = bypassProxiesOfType,
    )
}
