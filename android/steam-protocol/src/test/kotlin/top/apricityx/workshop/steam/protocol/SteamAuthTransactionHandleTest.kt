package top.apricityx.workshop.steam.protocol

import com.google.protobuf.ByteString
import com.google.protobuf.MessageLite
import com.google.protobuf.Parser
import java.io.IOException
import java.util.Base64
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Test
import top.apricityx.workshop.steam.proto.CAuthentication_BeginAuthSessionViaQR_Request
import top.apricityx.workshop.steam.proto.CAuthentication_BeginAuthSessionViaQR_Response
import top.apricityx.workshop.steam.proto.CAuthentication_PollAuthSessionStatus_Request
import top.apricityx.workshop.steam.proto.CAuthentication_PollAuthSessionStatus_Response
import top.apricityx.workshop.steam.proto.EAuthTokenPlatformType
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SteamAuthTransactionHandleTest {
    @Test
    fun jsonRoundTripPreservesResumeMaterialWithoutPassword() {
        val handle = createHandle(nowEpochMillis = 1_000L)
            .withSelectedChallenge(SteamGuardChallengeType.DeviceConfirmation)
            .withPollUpdate(44L, null)

        val encoded = handle.toJson()
        val decoded = SteamAuthTransactionHandle.fromJson(encoded)

        assertEquals(handle.transactionId, decoded.transactionId)
        assertEquals("test-account", decoded.accountName)
        assertEquals("remembered-guard", decoded.guardData)
        assertEquals(11L, decoded.clientId)
        assertEquals(44L, decoded.newClientId)
        assertEquals(44L, decoded.effectiveClientId)
        assertEquals(22L, decoded.steamId)
        assertEquals(1_500L, decoded.pollingIntervalMillis)
        assertContentEquals(byteArrayOf(1, 2, 3, 4), decoded.requestId)
        assertEquals(SteamGuardChallengeType.DeviceConfirmation, decoded.selectedChallengeType)
        assertEquals(SteamAuthTransactionPhase.AWAITING_REMOTE_CONFIRMATION, decoded.phase)
        assertEquals(SteamGuardChallengeType.DeviceConfirmation, decoded.preferredChallenge?.type)
        assertFalse(encoded.contains("password", ignoreCase = true))
        assertFalse(decoded.toString().contains("remembered-guard"))
    }

    @Test
    fun deadlineAndEmptyChallengeListRemainRecoverable() {
        val createdAt = 10_000L
        val empty = SteamAuthTransactionHandle.create(
            accountName = "test-account",
            guardData = null,
            steamId = 22L,
            clientId = 11L,
            requestId = byteArrayOf(9),
            pollingIntervalMillis = 1_000L,
            challenges = emptyList(),
            nowEpochMillis = createdAt,
        )
        val deadline = createdAt + SteamAuthTransactionHandle.DEFAULT_LIFETIME_MILLIS

        assertTrue(empty.challenges.isEmpty())
        assertFalse(empty.isExpired(deadline - 1L))
        assertTrue(empty.isExpired(deadline))
        assertEquals(1L, empty.remainingLifetimeMillis(deadline - 1L))
        assertEquals(0L, empty.remainingLifetimeMillis(deadline))
        assertTrue(SteamAuthTransactionHandle.fromJson(empty.toJson()).challenges.isEmpty())
    }

    @Test
    fun selectedChallengeControlsPersistedPhase() {
        val handle = createHandle()

        assertEquals(
            SteamAuthTransactionPhase.AWAITING_GUARD_CODE,
            handle.withSelectedChallenge(SteamGuardChallengeType.DeviceCode).phase,
        )
        assertEquals(
            SteamAuthTransactionPhase.AWAITING_REMOTE_CONFIRMATION,
            handle.withSelectedChallenge(SteamGuardChallengeType.DeviceConfirmation).phase,
        )
        assertEquals(
            SteamAuthTransactionPhase.POLLING,
            handle.withSelectedChallenge(SteamGuardChallengeType.None).phase,
        )
    }

    @Test
    fun pollPersistsServerRotatedClientIdAcrossExport() = runBlocking {
        val response = CAuthentication_PollAuthSessionStatus_Response.newBuilder()
            .setNewClientId(77L)
            .build()
        val cmSession = ResponseSession(response)
        val authSession = SteamCredentialAuthSession(
            session = cmSession,
            handle = createHandle(),
            connectionFactory = { cmSession },
        )

        assertNull(authSession.pollStatus())
        assertEquals(11L, cmSession.lastPollClientId)
        assertContentEquals(byteArrayOf(1, 2, 3, 4), cmSession.lastPollRequestId)
        assertEquals(77L, authSession.exportHandle().newClientId)
        assertEquals(77L, authSession.exportHandle().effectiveClientId)
        assertEquals(77L, SteamAuthTransactionHandle.fromJson(authSession.exportHandle().toJson()).effectiveClientId)
        assertNull(authSession.pollStatus())
        assertEquals(77L, cmSession.lastPollClientId)
        authSession.close()
        assertTrue(cmSession.closed)
    }

    @Test
    fun pollRebuildsConnectionAfterTransientTransportFailure() = runBlocking {
        val initial = FailingSession()
        val replacement = ResponseSession(CAuthentication_PollAuthSessionStatus_Response.getDefaultInstance())
        var reconnects = 0
        val authSession = SteamCredentialAuthSession(
            session = initial,
            handle = createHandle(),
            connectionFactory = {
                reconnects += 1
                replacement
            },
        )

        assertNull(authSession.pollStatus())
        assertEquals(1, reconnects)
        assertTrue(initial.closed)
        assertEquals(11L, replacement.lastPollClientId)
        assertContentEquals(byteArrayOf(1, 2, 3, 4), replacement.lastPollRequestId)
        authSession.close()
        assertTrue(replacement.closed)
    }

    @Test
    fun preQrCredentialHandleStillLoadsButCannotOmitItsIdentity() {
        val legacy = """{"schemaVersion":1,"transactionId":"old","accountName":"test-account",
            "clientId":11,"requestIdBase64":"AQIDBA==","steamId":22,"pollingIntervalMillis":1500,
            "challenges":[],"phase":"POLLING","createdAtEpochMillis":1000,"expiresAtEpochMillis":241000}"""
        val handle = SteamAuthTransactionHandle.fromJson(legacy)
        assertNull(handle.qrChallengeUrl)
        assertEquals(22L, handle.steamId)
        assertContentEquals(byteArrayOf(1, 2, 3, 4), handle.requestId)
        assertFailsWith<IllegalArgumentException> {
            SteamAuthTransactionHandle.fromJson(legacy.replace("\"steamId\":22", "\"steamId\":0"))
        }
    }

    @Test
    fun qrBeginRotatesAndResumesOnTheSameRequestWithoutAnotherBegin() = runBlocking {
        val events = mutableListOf<String>()
        val first = ScriptedSession { method, request ->
            when (method) {
                "Authentication.BeginAuthSessionViaQR#1" -> {
                    val begin = request as CAuthentication_BeginAuthSessionViaQR_Request
                    assertEquals(DEFAULT_WEBSITE_ID, begin.websiteId)
                    assertEquals("test device", begin.deviceDetails.deviceFriendlyName)
                    assertEquals(DEFAULT_CLIENT_OS_TYPE, begin.deviceDetails.osType)
                    assertEquals(EAuthTokenPlatformType.k_EAuthTokenPlatformType_SteamClient, begin.deviceDetails.platformType)
                    qrResponse().build()
                }
                "Authentication.PollAuthSessionStatus#1" -> {
                    assertEquals(11L, (request as CAuthentication_PollAuthSessionStatus_Request).clientId)
                    CAuthentication_PollAuthSessionStatus_Response.newBuilder()
                        .setNewClientId(77L).setNewChallengeUrl("https://s.team/q/1/77").build()
                }
                else -> error("Unexpected request")
            }
        }
        val token = refreshToken("""{"sub":"76561198000000001"}""")
        val resumed = ScriptedSession { method, request ->
            assertEquals("Authentication.PollAuthSessionStatus#1", method)
            val poll = request as CAuthentication_PollAuthSessionStatus_Request
            assertEquals(77L, poll.clientId)
            assertContentEquals(byteArrayOf(1, 2, 3, 4), poll.requestId.toByteArray())
            CAuthentication_PollAuthSessionStatus_Response.newBuilder()
                .setAccountName("authorized-account").setRefreshToken(token).setAccessToken("access").build()
        }
        val sessions = listOf(first, resumed).iterator()
        val client = SteamAuthenticationClient(directory) { sessions.next() }
        val handle = client.beginQrAuthSession("test device", events::add).use { auth ->
            val initial = auth.exportHandle()
            assertEquals(SteamAuthTransactionPhase.POLLING, initial.phase)
            assertEquals("https://s.team/q/1/11", initial.qrChallengeUrl)
            assertEquals(1_500L, initial.pollingIntervalMillis)
            assertEquals(0L, initial.steamId)
            assertEquals("", initial.accountName)
            assertNull(initial.selectedChallengeType)
            assertFailsWith<IllegalArgumentException> { auth.submitGuardCode(SteamGuardChallengeType.DeviceCode, "12345") }
            assertNull(auth.pollStatus())
            val decoded = SteamAuthTransactionHandle.fromJson(auth.exportHandle().toJson())
            assertEquals(initial.transactionId, decoded.transactionId)
            assertEquals(initial.expiresAtEpochMillis, decoded.expiresAtEpochMillis)
            assertEquals(11L, decoded.clientId)
            assertEquals(77L, decoded.effectiveClientId)
            assertEquals("https://s.team/q/1/77", decoded.qrChallengeUrl)
            assertFalse(decoded.toString().contains("s.team"))
            assertFalse(decoded.toString().contains(decoded.transactionId))
            decoded
        }
        assertTrue(first.closed)
        client.resumeAuthSession(handle, events::add).use { auth ->
            val result = assertNotNull(auth.pollStatus())
            assertEquals("authorized-account", result.accountName)
            assertEquals(76561198000000001L, result.steamId)
            assertEquals(token, result.refreshToken)
            assertFalse(result.toString().contains(token))
        }
        assertEquals(listOf("directory", "connect", "begin", "directory", "connect"), events)
        assertEquals(2, first.calls)
        assertEquals(1, resumed.calls)
    }

    @Test
    fun rejectsUnsafeChallengesAtBeginRestoreAndRotationWithoutPublishingHalfAnUpdate() = runBlocking {
        val original = qrHandle()
        for (url in listOf("", "http://s.team/q/1/11", "https://s.team.evil.invalid/q/1/11",
            "https://s.team@evil.invalid/q/1/11", "https://s.team/q/1/11#bad", "https://s.team/other",
            "https://s.team/q/1/11?x=" + "a".repeat(300))) {
            val cm = ScriptedSession { _, _ -> qrResponse().setChallengeUrl(url).build() }
            val client = SteamAuthenticationClient(directory) { cm }
            val failure = assertFailsWith<SteamAuthenticationException> { client.beginQrAuthSession("device") }
            assertFalse(failure.stackTraceToString().contains("s.team"))
            assertEquals(1, cm.calls)
            assertTrue(cm.closed)
            assertFailsWith<IllegalArgumentException> {
                SteamAuthTransactionHandle.fromJson(original.toJson().replace(original.qrChallengeUrl!!, url))
            }
        }
        val session = ResponseSession(CAuthentication_PollAuthSessionStatus_Response.newBuilder()
            .setNewClientId(77L).setNewChallengeUrl("https://evil.invalid/q/1/77").build())
        SteamCredentialAuthSession(session, original) { error("Not a transport failure") }.use { auth ->
            assertFailsWith<SteamAuthenticationException> { auth.pollStatus() }
            assertEquals(11L, auth.exportHandle().effectiveClientId)
            assertEquals(original.qrChallengeUrl, auth.exportHandle().qrChallengeUrl)
        }
    }

    @Test
    fun unusableBeginRoutingCannotBecomeAResumableQrTransaction() = runBlocking {
        for (reply in listOf(qrResponse().clearClientId(), qrResponse().clearRequestId(), qrResponse().setInterval(Float.NaN))) {
            val cm = ScriptedSession { _, _ -> reply.build() }
            val client = SteamAuthenticationClient(directory) { cm }
            assertFailsWith<SteamAuthenticationException> { client.beginQrAuthSession("device") }
            assertEquals(1, cm.calls)
            assertTrue(cm.closed)
        }
    }

    @Test
    fun passwordKeyFailureDoesNotStartLoginOrExposeTheAccount() = runBlocking {
        val details = SteamAuthSessionDetails("test-account", "test-password", "test-guard")
        val cm = ScriptedSession { method, _ ->
            assertEquals("Authentication.GetPasswordRSAPublicKey#1", method)
            throw SteamServiceMethodException(method, 9, details.username)
        }
        val events = mutableListOf<String>()
        val client = SteamAuthenticationClient(directory) { cm }
        val failure = assertFailsWith<SteamAuthenticationException> { client.beginAuthSession(details, events::add) }
        assertEquals(9, failure.resultCode)
        assertEquals(listOf("directory", "connect", "key"), events)
        assertEquals(1, cm.calls)
        assertTrue(cm.closed)
        assertFalse(failure.stackTraceToString().contains(details.username))
        assertFalse(details.toString().contains(details.password))
    }

    @Test
    fun qrNeedsBothAnAccountAndAnIndividualSteamIdFromTheIssuedRefreshToken() = runBlocking {
        val valid = refreshToken("""{"sub":"76561198000000001"}""")
        val invalid = listOf("bad-token", "a.invalid!-jwt.c", refreshToken("not-json"), refreshToken("{}"),
            refreshToken("""{"sub":"0"}"""), refreshToken("""{"sub":"-1"}"""), refreshToken("""{"sub":"42"}"""),
            refreshToken("""{"sub":"76561197960265728"}"""), refreshToken("""{"sub":"18446744073709551615"}"""))
        for (token in invalid + valid) {
            val response = CAuthentication_PollAuthSessionStatus_Response.newBuilder()
                .setRefreshToken(token).setAccessToken(valid)
                .setAccountName(if (token == valid) " " else "test-account").build()
            SteamCredentialAuthSession(ResponseSession(response), qrHandle()) { error("Not a transport failure") }.use { auth ->
                val failure = assertFailsWith<SteamAuthenticationException> { auth.pollStatus() }
                assertFalse(failure.stackTraceToString().contains(token))
            }
        }
    }

    @Test
    fun beginAndPollServerFailuresAreTerminalEvenForUnknownResults() = runBlocking {
        for (code in listOf(9, 20, 9999)) {
            val cm = ScriptedSession { method, _ -> throw SteamServiceMethodException(method, code, "private detail") }
            val events = mutableListOf<String>()
            val client = SteamAuthenticationClient(directory) { cm }
            val failure = assertFailsWith<SteamAuthenticationException> { client.beginQrAuthSession("device", events::add) }
            assertEquals(code, failure.resultCode)
            assertEquals(1, cm.calls)
            assertTrue(cm.closed)
            assertEquals(listOf("directory", "connect", "begin"), events)
            assertFalse(failure.stackTraceToString().contains("private detail"))
            val poll = ScriptedSession { method, _ -> throw SteamServiceMethodException(method, code, null) }
            SteamCredentialAuthSession(poll, qrHandle()) { error("Must not reconnect") }.use { auth ->
                assertEquals(code, assertFailsWith<SteamAuthenticationException> { auth.pollStatus() }.resultCode)
                assertEquals(1, poll.calls)
            }
        }
    }

    @Test
    fun lostBeginOrCodeResponseIsNeverReplayedAndDuplicateCodeMovesToPolling() = runBlocking {
        val begin = ScriptedSession { _, _ -> throw IOException("Response lost") }
        val client = SteamAuthenticationClient(directory) { begin }
        assertFailsWith<SteamAuthTransientException> { client.beginQrAuthSession("device") }
        assertEquals(1, begin.calls)
        assertTrue(begin.closed)
        for (duplicate in listOf(false, true)) {
            val cm = ScriptedSession { method, _ ->
                assertEquals("Authentication.UpdateAuthSessionWithSteamGuardCode#1", method)
                if (duplicate) throw SteamServiceMethodException(method, 29, null)
                throw IOException("Response lost")
            }
            SteamCredentialAuthSession(cm, createHandle()) { error("Must not replay code") }.use { auth ->
                if (duplicate) {
                    val handle = auth.submitGuardCode(SteamGuardChallengeType.DeviceCode, "12345")
                    assertEquals(SteamAuthTransactionPhase.POLLING, handle.phase)
                } else {
                    assertFailsWith<SteamAuthTransientException> { auth.submitGuardCode(SteamGuardChallengeType.DeviceCode, "12345") }
                    assertEquals(SteamAuthTransactionPhase.AWAITING_GUARD_CODE, auth.exportHandle().phase)
                }
                assertEquals(1, cm.calls)
            }
        }
    }

    private val directory by lazy {
        SteamDirectoryClient(OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body("""{"response":{"serverlist":[{"endpoint":"cm.invalid:443","type":"websockets"}]}}""".toResponseBody())
                .build()
        }.build())
    }

    private fun qrResponse() = CAuthentication_BeginAuthSessionViaQR_Response.newBuilder()
        .setClientId(11L).setRequestId(ByteString.copyFrom(byteArrayOf(1, 2, 3, 4)))
        .setInterval(1.5f).setChallengeUrl("https://s.team/q/1/11")

    private fun qrHandle() = SteamAuthTransactionHandle.create(
        accountName = "", guardData = null, steamId = 0L, clientId = 11L, requestId = byteArrayOf(1),
        pollingIntervalMillis = 1_000L, challenges = emptyList(), qrChallengeUrl = "https://s.team/q/1/11",
    )

    private fun refreshToken(payload: String): String =
        "e30.${Base64.getUrlEncoder().withoutPadding().encodeToString(payload.toByteArray())}.c2ln"

    private class ScriptedSession(private val reply: (String, MessageLite) -> MessageLite) : StubSession() {
        var calls = 0
            private set

        override suspend fun <T : MessageLite> callServiceMethod(methodName: String, request: MessageLite, parser: Parser<T>): T {
            calls++
            return parser.parseFrom(reply(methodName, request).toByteArray())
        }
    }

    private fun createHandle(nowEpochMillis: Long = System.currentTimeMillis()): SteamAuthTransactionHandle =
        SteamAuthTransactionHandle.create(
            accountName = "test-account",
            guardData = "remembered-guard",
            steamId = 22L,
            clientId = 11L,
            requestId = byteArrayOf(1, 2, 3, 4),
            pollingIntervalMillis = 1_500L,
            challenges = listOf(
                SteamGuardChallenge(SteamGuardChallengeType.DeviceConfirmation),
                SteamGuardChallenge(SteamGuardChallengeType.DeviceCode),
                SteamGuardChallenge(SteamGuardChallengeType.None),
            ),
            nowEpochMillis = nowEpochMillis,
        )

    private class ResponseSession(
        private val pollResponse: CAuthentication_PollAuthSessionStatus_Response,
    ) : StubSession() {
        var lastPollClientId: Long? = null
            private set
        var lastPollRequestId: ByteArray? = null
            private set

        override suspend fun <T : MessageLite> callServiceMethod(
            methodName: String,
            request: MessageLite,
            parser: Parser<T>,
        ): T {
            assertEquals("Authentication.PollAuthSessionStatus#1", methodName)
            val poll = request as CAuthentication_PollAuthSessionStatus_Request
            lastPollClientId = poll.clientId
            lastPollRequestId = poll.requestId.toByteArray()
            @Suppress("UNCHECKED_CAST")
            return pollResponse as T
        }
    }

    private class FailingSession : StubSession() {
        override suspend fun <T : MessageLite> callServiceMethod(
            methodName: String,
            request: MessageLite,
            parser: Parser<T>,
        ): T = throw IOException("disconnected for test")
    }

    private abstract class StubSession : SteamCmSession {
        private val state = MutableStateFlow<SessionContext?>(null)
        var closed: Boolean = false
            private set

        override val currentSession: StateFlow<SessionContext?> = state

        override suspend fun connect(servers: List<CmServer>) = Unit

        override suspend fun connectAnonymous(servers: List<CmServer>): SessionContext =
            error("Not used by auth transaction tests")

        override suspend fun connectWithRefreshToken(
            servers: List<CmServer>,
            account: SteamAccountSession,
        ): SessionContext = error("Not used by auth transaction tests")

        override suspend fun requestDepotDecryptionKey(appId: UInt, depotId: UInt): ByteArray =
            error("Not used by auth transaction tests")

        override suspend fun requestAppProductInfo(appId: UInt): SteamAppProductInfo =
            error("Not used by auth transaction tests")

        override fun close() {
            closed = true
        }
    }
}
