package top.apricityx.workshop.steam.protocol

import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.junit.Test
import top.apricityx.workshop.steam.proto.CAuthentication_PollAuthSessionStatus_Request
import top.apricityx.workshop.steam.proto.CAuthentication_PollAuthSessionStatus_Response
import top.apricityx.workshop.steam.proto.CMsgProtoBufHeader

class SteamLoginCmTest {
    private val primary = CmServer("cmp1-test.steamserver.net:443", "websockets")
    private val alternate = CmServer("cmp2-test.steamserver.net:27018", "websockets")
    private val routes = SteamLoginRoutes()
    private var now = 0L
    private var dials = 0
    private val login = SteamLoginCm({ routes }, { dials++ }, { now })

    @Test fun lostResponseNeverReplaysBeginOrGuardEvenOnTimeout() = runBlocking {
        for (method in listOf(
            "Authentication.BeginAuthSessionViaCredentials#1",
            "Authentication.BeginAuthSessionViaQR#1",
            "Authentication.UpdateAuthSessionWithSteamGuardCode#1",
        )) {
            for (outcome in listOf(Outcome.DISCONNECT, Outcome.SILENT)) {
                val wire = Wire(this, outcome)
                OkHttpSteamCmSession(wire, connectBudgetMs = 10L).use { session ->
                    session.connect(login.discover { listOf(primary.endpoint) })
                    val failure = assertFailsWith<IOException> { session.call(method) }
                    if (outcome == Outcome.SILENT) assertTrue(failure is SocketTimeoutException)
                    assertEquals(listOf(method), wire.sent)
                    assertEquals(1, wire.opened)
                }
            }
        }
    }

    @Test fun disconnectedPollReplaysOnceOnFreshConnection() = runBlocking {
        val wire = Wire(this, Outcome.DISCONNECT, Outcome.REPLY)
        OkHttpSteamCmSession(wire).use { session ->
            session.connect(login.discover { listOf(primary.endpoint, alternate.endpoint) })
            val poll = "Authentication.PollAuthSessionStatus#1"
            assertEquals(7L, session.call(poll).newClientId)
            assertEquals(listOf(poll, poll), wire.sent)
            assertEquals(listOf(primary.endpoint, alternate.endpoint), wire.endpoints)
            assertEquals(2, dials)
        }
    }

    @Test fun changedNetworkReconnectsBeforeTheOnlyGuardSubmission() = runBlocking {
        var network = routes
        val policy = SteamLoginCm({ network }, { dials++ }, { now })
        val wire = Wire(this, Outcome.REPLY, Outcome.REPLY)
        OkHttpSteamCmSession(wire).use { session ->
            session.connect(policy.discover {
                listOf(if (network === routes) primary.endpoint else alternate.endpoint)
            })
            network = SteamLoginRoutes()
            val method = "Authentication.UpdateAuthSessionWithSteamGuardCode#1"
            session.call(method)
            assertEquals(listOf(primary.endpoint, alternate.endpoint), wire.endpoints)
            assertEquals(listOf(method), wire.sent)
            assertEquals(1, wire.cancelled)
        }
    }

    @Test fun cancellationAbortsBothOpeningSocketAndPendingResponse() = runBlocking {
        for (outcome in listOf(Outcome.OPENING, Outcome.SILENT)) {
            val wire = Wire(this, outcome)
            OkHttpSteamCmSession(wire).use { session ->
                val task = launch {
                    session.connect(login.discover { listOf(primary.endpoint) })
                    session.call("Authentication.PollAuthSessionStatus#1")
                }
                withTimeout(2_000L) { wire.waiting.await() }
                task.cancelAndJoin()
                assertEquals(1, wire.cancelled)
                assertEquals(1, wire.opened)
            }
        }
    }

    @Test fun discoveryAndAllHandshakesShareOneDeadline() = runBlocking {
        val plan = login.discover {
            now += 4_500
            listOf(primary.endpoint, alternate.endpoint)
        }
        assertEquals(5_000L, plan.remainingMs())
        now += 20_000
        assertEquals(500L, plan.remainingMs())
        now += 500
        val wire = Wire(this, Outcome.REPLY)
        OkHttpSteamCmSession(wire).use { session ->
            assertFailsWith<SteamProtocolException> { session.connect(plan) }
            assertEquals(0, dials)
            assertEquals(0, wire.opened)
        }
    }

    @Test fun directoryRejectsUntrustedAuthoritiesAndFallsBackOnlyToRecentSuccess() = runBlocking {
        var body = """{"response":{"serverlist":[
            {"type":"websockets","endpoint":"cmp1-test.steamserver.net.evil.invalid:443"},
            {"type":"websockets","endpoint":"evil.invalid@cmp1-test.steamserver.net:443"},
            {"type":"websockets","endpoint":"evil.invalid/#cmp1-test.steamserver.net:443"},
            {"type":"websockets","endpoint":"127.0.0.1:443"},
            {"type":"websockets","endpoint":"cmp1-test.steamserver.net:80"},
            {"type":"netfilter","endpoint":"cmp3-test.steamserver.net:443"},
            {"type":"websockets","endpoint":"${alternate.endpoint}"},
            {"type":"websockets","endpoint":"${primary.endpoint}"},
            {"type":"websockets","endpoint":"${primary.endpoint}"}
        ]}}"""
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body(body.toResponseBody()).build()
        }.build()
        try {
            val directory = SteamDirectoryClient(http, login)
            val result = directory.loadServers()
            assertEquals(listOf(primary, alternate), result)
            val wire = Wire(this, Outcome.REPLY)
            OkHttpSteamCmSession(wire).use { it.connect(result) }
            body += " ".repeat(128 * 1024)
            assertEquals(listOf(primary), directory.loadServers())
            body = "not JSON"
            assertEquals(listOf(primary), directory.loadServers())
            now += 16 * 60_000L
            assertFailsWith<SteamProtocolException> { directory.loadServers() }
            assertEquals(1, dials)
        } finally {
            http.dispatcher.executorService.shutdown()
        }
    }

    @Test fun failedOrOldNetworkRoutesNeverBecomeFallbacks() = runBlocking {
        var network = SteamLoginRoutes()
        val policy = SteamLoginCm({ network }, { dials++ }, { now })
        val plan = policy.discover { listOf(primary.endpoint, alternate.endpoint) }
        plan.network.record("untrusted.invalid:443", now, 1L)
        plan.network.record(primary.endpoint, now, 200L)
        plan.network.record(alternate.endpoint, now, 100L)
        assertEquals(listOf(alternate, primary), policy.discover { throw IOException() })
        plan.network.record(alternate.endpoint, now, null)
        assertEquals(listOf(primary), policy.discover { throw IOException() })
        network = SteamLoginRoutes()
        assertFalse(plan.isCurrent())
        plan.network.record(alternate.endpoint, now, 10L)
        assertFailsWith<SteamProtocolException> { policy.discover { throw IOException() } }
        assertEquals(listOf(primary, alternate), policy.discover { listOf(alternate.endpoint, primary.endpoint) })
    }

    @Test fun cancellingDiscoveryCancelsOkHttpWithoutTryingTheCache() = runBlocking {
        routes.record(primary.endpoint, now, 100L)
        val entered = CompletableDeferred<Unit>()
        val cancelled = CountDownLatch(1)
        val http = OkHttpClient.Builder().eventListener(object : EventListener() {
            override fun canceled(call: Call) { cancelled.countDown() }
        }).addInterceptor {
            entered.complete(Unit)
            cancelled.await(3, TimeUnit.SECONDS)
            throw IOException("Directory interrupted")
        }.build()
        try {
            val task = launch {
                SteamDirectoryClient(http, login).loadServers()
                error("A cancelled directory request must not return cached servers")
            }
            withTimeout(2_000L) { entered.await() }
            task.cancelAndJoin()
            assertEquals(0L, cancelled.count)
        } finally {
            cancelled.countDown()
            http.dispatcher.executorService.shutdown()
        }
    }

    // Use empty protobuf payloads: the transport's replay policy is keyed by the on-wire method.
    private suspend fun OkHttpSteamCmSession.call(method: String) = callServiceMethod(
        method,
        CAuthentication_PollAuthSessionStatus_Request.getDefaultInstance(),
        CAuthentication_PollAuthSessionStatus_Response.parser(),
    )

    private enum class Outcome { OPENING, SILENT, DISCONNECT, REPLY }

    private class Wire(private val scope: CoroutineScope, vararg outcomes: Outcome) : WebSocket.Factory {
        private val script = outcomes.toList()
        val endpoints = mutableListOf<String>()
        val opened get() = endpoints.size
        val sent = mutableListOf<String>()
        val waiting = CompletableDeferred<Unit>()
        var cancelled = 0

        override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket {
            val outcome = script.getOrElse(opened) { Outcome.REPLY }
            endpoints += "${request.url.host}:${request.url.port}"
            val socket = object : WebSocket {
                override fun request() = request
                override fun queueSize() = 0L
                override fun send(text: String): Boolean = error("Unexpected text frame")
                override fun close(code: Int, reason: String?) = true
                override fun cancel() { cancelled++ }
                override fun send(bytes: ByteString): Boolean {
                    val packet = SteamPacketCodec.decode(bytes.toByteArray())
                    if (packet.emsg == SteamPacketCodec.emsgClientHello) return true
                    sent += packet.header.targetJobName
                    when (outcome) {
                        Outcome.OPENING -> error("Sent before handshake")
                        Outcome.SILENT -> waiting.complete(Unit)
                        Outcome.DISCONNECT -> listener.onFailure(this, IOException("Response lost"), null)
                        Outcome.REPLY -> listener.onMessage(this, SteamPacketCodec.encode(
                            SteamPacketCodec.emsgServiceMethodResponse,
                            CMsgProtoBufHeader.newBuilder().setJobidTarget(packet.header.jobidSource).build(),
                            CAuthentication_PollAuthSessionStatus_Response.newBuilder().setNewClientId(7L).build(),
                        ).toByteString())
                    }
                    return true
                }
            }
            if (outcome == Outcome.OPENING) waiting.complete(Unit) else scope.launch {
                listener.onOpen(socket, Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                    .code(101).message("Switching Protocols").build())
            }
            return socket
        }
    }
}
