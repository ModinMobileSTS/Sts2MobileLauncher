package top.apricityx.workshop.steam.protocol

import top.apricityx.workshop.steam.proto.CAuthentication_AccessToken_GenerateForApp_Request
import top.apricityx.workshop.steam.proto.CAuthentication_AccessToken_GenerateForApp_Response
import top.apricityx.workshop.steam.proto.CAuthentication_AllowedConfirmation
import top.apricityx.workshop.steam.proto.CAuthentication_BeginAuthSessionViaCredentials_Request
import top.apricityx.workshop.steam.proto.CAuthentication_BeginAuthSessionViaCredentials_Response
import top.apricityx.workshop.steam.proto.CAuthentication_BeginAuthSessionViaQR_Request
import top.apricityx.workshop.steam.proto.CAuthentication_BeginAuthSessionViaQR_Response
import top.apricityx.workshop.steam.proto.CAuthentication_DeviceDetails
import top.apricityx.workshop.steam.proto.CAuthentication_GetPasswordRSAPublicKey_Request
import top.apricityx.workshop.steam.proto.CAuthentication_GetPasswordRSAPublicKey_Response
import top.apricityx.workshop.steam.proto.CAuthentication_PollAuthSessionStatus_Request
import top.apricityx.workshop.steam.proto.CAuthentication_PollAuthSessionStatus_Response
import top.apricityx.workshop.steam.proto.CAuthentication_RefreshToken_Revoke_Request
import top.apricityx.workshop.steam.proto.CAuthentication_RefreshToken_Revoke_Response
import top.apricityx.workshop.steam.proto.CAuthentication_UpdateAuthSessionWithSteamGuardCode_Request
import top.apricityx.workshop.steam.proto.CAuthentication_UpdateAuthSessionWithSteamGuardCode_Response
import top.apricityx.workshop.steam.proto.EAuthSessionGuardType
import top.apricityx.workshop.steam.proto.EAuthTokenPlatformType
import top.apricityx.workshop.steam.proto.ESessionPersistence
import top.apricityx.workshop.steam.proto.ETokenRenewalType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.Closeable
import java.io.IOException
import java.math.BigInteger
import java.security.KeyFactory
import java.security.spec.RSAPublicKeySpec
import java.util.Base64
import java.util.UUID
import javax.crypto.Cipher

class SteamAuthenticationClient(
    private val directoryClient: SteamDirectoryClient,
    private val sessionFactory: () -> SteamCmSession,
) {
    suspend fun beginAuthSession(
        details: SteamAuthSessionDetails,
        debugLogger: ((String) -> Unit)? = null,
    ): SteamCredentialAuthSession = openAuthSession(debugLogger) { session ->
        debugLogger?.invoke("key")
        val publicKey = session.callServiceMethod(
            methodName = "Authentication.GetPasswordRSAPublicKey#1",
            request = CAuthentication_GetPasswordRSAPublicKey_Request.newBuilder()
                .setAccountName(details.username)
                .build(),
            parser = CAuthentication_GetPasswordRSAPublicKey_Response.parser(),
        )
        val request = buildBeginAuthSessionRequest(
            details = details,
            encryptedPassword = encryptPassword(details.password, publicKey),
            encryptionTimestamp = publicKey.timestamp,
        )
        debugLogger?.invoke("begin")
        val response = session.callServiceMethod(
            methodName = "Authentication.BeginAuthSessionViaCredentials#1",
            request = request,
            parser = CAuthentication_BeginAuthSessionViaCredentials_Response.parser(),
        )
        SteamAuthTransactionHandle.create(
            accountName = details.username,
            guardData = details.guardData,
            steamId = response.steamid,
            clientId = response.clientId,
            requestId = response.requestId.toByteArray(),
            pollingIntervalMillis = response.interval.toPollIntervalMillis(),
            challenges = response.allowedConfirmationsList.map(::mapChallenge).sortedBy(SteamGuardChallenge::sortOrder),
        )
    }

    suspend fun beginQrAuthSession(
        deviceFriendlyName: String,
        debugLogger: ((String) -> Unit)? = null,
    ): SteamCredentialAuthSession = openAuthSession(debugLogger) { session ->
        val request = CAuthentication_BeginAuthSessionViaQR_Request.newBuilder()
            .setWebsiteId(DEFAULT_WEBSITE_ID)
            .setDeviceDetails(deviceDetails(deviceFriendlyName, DEFAULT_CLIENT_OS_TYPE))
            .build()
        debugLogger?.invoke("begin")
        val response = session.callServiceMethod(
            methodName = "Authentication.BeginAuthSessionViaQR#1",
            request = request,
            parser = CAuthentication_BeginAuthSessionViaQR_Response.parser(),
        )
        SteamAuthTransactionHandle.create(
            accountName = "",
            guardData = null,
            steamId = 0L,
            clientId = response.clientId,
            requestId = response.requestId.toByteArray(),
            pollingIntervalMillis = response.interval.toPollIntervalMillis(),
            challenges = emptyList(),
            qrChallengeUrl = response.challengeUrl,
        )
    }

    /** Reopens only the transport. Neither credentials nor a second Begin are needed to resume. */
    suspend fun resumeAuthSession(
        handle: SteamAuthTransactionHandle,
        debugLogger: ((String) -> Unit)? = null,
    ): SteamCredentialAuthSession {
        handle.requireUnexpired()
        return openAuthSession(debugLogger) { handle }
    }

    private suspend fun openAuthSession(
        debugLogger: ((String) -> Unit)?,
        getHandle: suspend (SteamCmSession) -> SteamAuthTransactionHandle,
    ): SteamCredentialAuthSession {
        val session = connectFreshSession(debugLogger)
        try {
            val handle = getHandle(session)
            handle.requireUnexpired()
            return SteamCredentialAuthSession(
                session = session,
                handle = handle,
                connectionFactory = { connectFreshSession(debugLogger) },
            )
        } catch (error: Throwable) {
            session.close()
            throw error.asAuthenticationOperationException("Steam 登录失败")
        }
    }

    suspend fun generateAccessTokenForApp(
        account: SteamAccountSession,
        allowRenewal: Boolean,
        debugLogger: ((String) -> Unit)? = null,
    ): SteamWebAccessTokens {
        debugLogger?.invoke("directory")
        val cmServers = directoryClient.loadServers()
        return sessionFactory().use { session ->
            try {
                debugLogger?.invoke("connect")
                session.connectWithRefreshToken(cmServers, account)
                val response = session.callServiceMethod(
                    methodName = "Authentication.GenerateAccessTokenForApp#1",
                    request = CAuthentication_AccessToken_GenerateForApp_Request.newBuilder()
                        .setRefreshToken(account.refreshToken)
                        .setSteamid(account.steamId)
                        .setRenewalType(
                            if (allowRenewal) {
                                ETokenRenewalType.k_ETokenRenewalType_Allow
                            } else {
                                ETokenRenewalType.k_ETokenRenewalType_None
                            },
                        )
                        .build(),
                    parser = CAuthentication_AccessToken_GenerateForApp_Response.parser(),
                )
                SteamWebAccessTokens(
                    accessToken = response.accessToken,
                    refreshToken = response.refreshToken.takeIf(String::isNotBlank),
                )
            } catch (error: Throwable) {
                throw error.asAuthenticationException("生成 Steam Web Token 失败")
            }
        }
    }

    suspend fun revokeRefreshToken(
        account: SteamAccountSession,
        tokenId: ULong,
        debugLogger: ((String) -> Unit)? = null,
    ) {
        debugLogger?.invoke("directory")
        val cmServers = directoryClient.loadServers()
        sessionFactory().use { session ->
            try {
                debugLogger?.invoke("connect")
                session.connectWithRefreshToken(cmServers, account)
                session.callServiceMethod(
                    methodName = "Authentication.RevokeRefreshToken#1",
                    request = CAuthentication_RefreshToken_Revoke_Request.newBuilder()
                        .setTokenId(tokenId.toLong())
                        .setSteamid(account.steamId)
                        .build(),
                    parser = CAuthentication_RefreshToken_Revoke_Response.parser(),
                )
            } catch (error: Throwable) {
                throw error.asAuthenticationException("撤销 Steam Refresh Token 失败")
            }
        }
    }

    private suspend fun connectFreshSession(
        debugLogger: ((String) -> Unit)?,
    ): SteamCmSession {
        var session: SteamCmSession? = null
        try {
            debugLogger?.invoke("directory")
            val servers = directoryClient.loadServers()
            session = sessionFactory()
            debugLogger?.invoke("connect")
            session.connect(servers)
            return session
        } catch (error: Throwable) {
            session?.close()
            throw error.asAuthenticationOperationException("Steam 登录连接失败")
        }
    }
}

class SteamCredentialAuthSession internal constructor(
    session: SteamCmSession,
    handle: SteamAuthTransactionHandle,
    private val connectionFactory: suspend () -> SteamCmSession,
) : Closeable {
    private val operationMutex = Mutex()
    private val stateLock = Any()

    @Volatile
    private var session: SteamCmSession = session

    @Volatile
    private var handle: SteamAuthTransactionHandle = handle

    @Volatile
    private var closed = false

    val steamId: Long
        get() = exportHandle().steamId

    val pollingIntervalMillis: Long
        get() = exportHandle().pollingIntervalMillis

    val challenges: List<SteamGuardChallenge>
        get() = exportHandle().challenges.map(SteamAuthChallengeSnapshot::toChallenge)

    /** Returns a persistence-safe snapshot. It intentionally never contains the account password. */
    fun exportHandle(): SteamAuthTransactionHandle = synchronized(stateLock) { handle }

    /**
     * Records which challenge the caller selected before prompting or starting remote-confirmation polling.
     * Persist the returned handle so a recreated UI/service can restore the correct phase.
     */
    fun selectChallenge(type: SteamGuardChallengeType): SteamAuthTransactionHandle = synchronized(stateLock) {
        ensureOpenLocked()
        val available = handle.challenges.any { it.type == type }
        require(available) { "Steam Guard challenge ${type.name} is not available for this transaction" }
        handle = handle.withSelectedChallenge(type)
        handle
    }

    suspend fun submitGuardCode(
        type: SteamGuardChallengeType,
        code: String,
    ): SteamAuthTransactionHandle = operationMutex.withLock {
        requireActiveTransaction()
        require(type == SteamGuardChallengeType.DeviceCode || type == SteamGuardChallengeType.EmailCode) {
            "Challenge ${type.name} does not accept a Steam Guard code"
        }
        if (exportHandle().selectedChallengeType != type) {
            selectChallenge(type)
        }
        val current = exportHandle()
        try {
            // A lost response does not mean the code was not consumed. Reconcile by polling, never by replaying it.
            session.callServiceMethod(
                methodName = "Authentication.UpdateAuthSessionWithSteamGuardCode#1",
                request = CAuthentication_UpdateAuthSessionWithSteamGuardCode_Request.newBuilder()
                    .setClientId(current.effectiveClientId)
                    .setSteamid(current.steamId)
                    .setCode(code)
                    .setCodeType(type.toProto())
                    .build(),
                parser = CAuthentication_UpdateAuthSessionWithSteamGuardCode_Response.parser(),
            )
        } catch (error: Throwable) {
            // DuplicateRequest: mobile approval won the race with the code. Poll as on success.
            if (error !is SteamServiceMethodException || error.resultCode != STEAM_RESULT_DUPLICATE_REQUEST) {
                throw error.asAuthenticationOperationException("提交 Steam Guard 验证码失败", current)
            }
        }
        requireActiveTransaction()
        synchronized(stateLock) {
            handle = handle.withPhase(SteamAuthTransactionPhase.POLLING)
            handle
        }
    }

    suspend fun pollStatus(): SteamAuthPollResult? = operationMutex.withLock {
        requireActiveTransaction()
        val current = exportHandle()
        try {
            val request = CAuthentication_PollAuthSessionStatus_Request.newBuilder()
                .setClientId(current.effectiveClientId)
                .setRequestId(com.google.protobuf.ByteString.copyFrom(current.requestId))
                .build()
            val response = pollWithConnectionRecovery(request)
            requireActiveTransaction()
            val qr = current.qrChallengeUrl != null
            val rotatedUrl = response.newChallengeUrl.takeIf { qr && it.isNotEmpty() }
            if (response.newClientId != 0L || rotatedUrl != null) {
                synchronized(stateLock) {
                    handle = handle.withPollUpdate(response.newClientId, rotatedUrl)
                }
            }
            if (response.refreshToken.isEmpty()) return null
            require(response.refreshToken.isNotBlank())
            val account = response.accountName.trim().ifEmpty { current.accountName }
            require(account.isNotBlank() && account.none(Char::isISOControl))
            return SteamAuthPollResult(
                steamId = if (qr) qrSteamId(response.refreshToken) else current.steamId,
                accountName = account,
                refreshToken = response.refreshToken,
                accessToken = response.accessToken,
                newGuardData = response.newGuardData.takeIf(String::isNotBlank),
            )
        } catch (error: Throwable) {
            throw error.asAuthenticationOperationException("轮询 Steam 登录状态失败", current)
        }
    }

    suspend fun awaitResult(): SteamAuthPollResult {
        while (true) {
            pollStatus()?.let { return it }
            delay(pollingIntervalMillis.coerceAtMost(exportHandle().remainingLifetimeMillis()))
        }
    }

    override fun close() {
        val toClose = synchronized(stateLock) {
            if (closed) {
                null
            } else {
                closed = true
                session
            }
        }
        toClose?.close()
    }

    private fun requireActiveTransaction() {
        val current = synchronized(stateLock) {
            ensureOpenLocked()
            handle
        }
        if (current.isExpired()) {
            close()
            throw SteamAuthTransactionExpiredException(current.transactionId, current.expiresAtEpochMillis)
        }
    }

    private fun ensureOpenLocked() {
        check(!closed) { "Steam auth transaction is closed" }
    }

    private suspend fun pollWithConnectionRecovery(
        request: CAuthentication_PollAuthSessionStatus_Request,
    ): CAuthentication_PollAuthSessionStatus_Response {
        var attempt = 0
        while (true) {
            try {
                if (attempt > 0) {
                    delay(CONNECTION_RECOVERY_BACKOFF_MILLIS * attempt)
                    requireActiveTransaction()
                    val replacement = connectionFactory()
                    try {
                        replaceSession(replacement)
                    } catch (error: Throwable) {
                        replacement.close()
                        throw error
                    }
                    requireActiveTransaction()
                }
                return session.callServiceMethod(
                    methodName = "Authentication.PollAuthSessionStatus#1",
                    request = request,
                    parser = CAuthentication_PollAuthSessionStatus_Response.parser(),
                )
            } catch (error: Throwable) {
                if (attempt >= MAX_CONNECTION_RECOVERY_ATTEMPTS || !error.isRecoverableAuthTransportFailure()) {
                    throw error
                }
                attempt++
            }
        }
    }

    private fun replaceSession(replacement: SteamCmSession) {
        val previous = synchronized(stateLock) {
            ensureOpenLocked()
            val old = session
            session = replacement
            old
        }
        previous.close()
    }

    private companion object {
        private const val MAX_CONNECTION_RECOVERY_ATTEMPTS = 2
        private const val CONNECTION_RECOVERY_BACKOFF_MILLIS = 500L
    }
}

/** A persistence-safe description of one allowed Steam Guard route. */
class SteamAuthChallengeSnapshot @JvmOverloads constructor(
    val type: SteamGuardChallengeType,
    val message: String? = null,
) {
    internal fun toChallenge(): SteamGuardChallenge = SteamGuardChallenge(type, message)
}

enum class SteamAuthTransactionPhase {
    STARTED,
    AWAITING_GUARD_CODE,
    AWAITING_REMOTE_CONFIRMATION,
    POLLING,
}

/**
 * Short-lived, sensitive transaction handle. Store its JSON only in the encrypted pending slot.
 * QR transactions have no account identity until Steam returns the tokens at completion.
 */
class SteamAuthTransactionHandle private constructor(
    val transactionId: String,
    val accountName: String,
    val guardData: String?,
    val clientId: Long,
    val requestIdBase64: String,
    val steamId: Long,
    val pollingIntervalMillis: Long,
    challenges: List<SteamAuthChallengeSnapshot>,
    val newClientId: Long?,
    val selectedChallengeType: SteamGuardChallengeType?,
    val phase: SteamAuthTransactionPhase,
    val createdAtEpochMillis: Long,
    val expiresAtEpochMillis: Long,
    val qrChallengeUrl: String?,
) {
    init {
        require(clientId != 0L) { "Steam auth client ID is empty" }
        if (qrChallengeUrl == null) {
            require(accountName.isNotBlank() && steamId > 0L) { "Missing Steam credential identity" }
        } else {
            require(qrChallengeUrl.length <= 256 && QR_CHALLENGE.matches(qrChallengeUrl)) {
                "Invalid Steam QR challenge"
            }
            require(accountName.isEmpty() && steamId == 0L && guardData == null && challenges.isEmpty() &&
                selectedChallengeType == null && phase == SteamAuthTransactionPhase.POLLING) {
                "Invalid Steam QR transaction"
            }
        }
    }

    val challenges: List<SteamAuthChallengeSnapshot> = challenges.toList()

    val effectiveClientId: Long
        get() = newClientId?.takeIf { it != 0L } ?: clientId

    val requestId: ByteArray
        get() = Base64.getDecoder().decode(requestIdBase64)

    val preferredChallenge: SteamAuthChallengeSnapshot?
        get() = challenges.firstOrNull()

    @JvmOverloads
    fun isExpired(nowEpochMillis: Long = System.currentTimeMillis()): Boolean =
        nowEpochMillis >= expiresAtEpochMillis

    @JvmOverloads
    fun remainingLifetimeMillis(nowEpochMillis: Long = System.currentTimeMillis()): Long =
        (expiresAtEpochMillis - nowEpochMillis).coerceAtLeast(0L)

    internal fun requireUnexpired() {
        if (isExpired()) throw SteamAuthTransactionExpiredException(transactionId, expiresAtEpochMillis)
    }

    fun toJson(): String = HANDLE_JSON.encodeToString(
        PersistedSteamAuthTransaction.serializer(),
        PersistedSteamAuthTransaction(
            schemaVersion = HANDLE_SCHEMA_VERSION,
            transactionId = transactionId,
            accountName = accountName,
            guardData = guardData,
            clientId = clientId,
            requestIdBase64 = requestIdBase64,
            steamId = steamId,
            pollingIntervalMillis = pollingIntervalMillis,
            challenges = challenges.map {
                PersistedSteamAuthChallenge(type = it.type.name, message = it.message)
            },
            newClientId = newClientId,
            selectedChallengeType = selectedChallengeType?.name,
            phase = phase.name,
            createdAtEpochMillis = createdAtEpochMillis,
            expiresAtEpochMillis = expiresAtEpochMillis,
            qrChallengeUrl = qrChallengeUrl,
        ),
    )

    internal fun withSelectedChallenge(type: SteamGuardChallengeType): SteamAuthTransactionHandle = copy(
        selectedChallengeType = type,
        phase = when (type) {
            SteamGuardChallengeType.DeviceCode,
            SteamGuardChallengeType.EmailCode,
            -> SteamAuthTransactionPhase.AWAITING_GUARD_CODE

            SteamGuardChallengeType.DeviceConfirmation,
            SteamGuardChallengeType.EmailConfirmation,
            -> SteamAuthTransactionPhase.AWAITING_REMOTE_CONFIRMATION

            else -> SteamAuthTransactionPhase.POLLING
        },
    )

    internal fun withPhase(value: SteamAuthTransactionPhase): SteamAuthTransactionHandle = copy(phase = value)

    internal fun withPollUpdate(clientId: Long, challengeUrl: String?): SteamAuthTransactionHandle = copy(
        newClientId = clientId.takeIf { it != 0L } ?: newClientId,
        qrChallengeUrl = challengeUrl ?: qrChallengeUrl,
    )

    private fun copy(
        newClientId: Long? = this.newClientId,
        selectedChallengeType: SteamGuardChallengeType? = this.selectedChallengeType,
        phase: SteamAuthTransactionPhase = this.phase,
        qrChallengeUrl: String? = this.qrChallengeUrl,
    ): SteamAuthTransactionHandle = SteamAuthTransactionHandle(
        transactionId = transactionId,
        accountName = accountName,
        guardData = guardData,
        clientId = clientId,
        requestIdBase64 = requestIdBase64,
        steamId = steamId,
        pollingIntervalMillis = pollingIntervalMillis,
        challenges = challenges,
        newClientId = newClientId,
        selectedChallengeType = selectedChallengeType,
        phase = phase,
        createdAtEpochMillis = createdAtEpochMillis,
        expiresAtEpochMillis = expiresAtEpochMillis,
        qrChallengeUrl = qrChallengeUrl,
    )

    override fun toString(): String = "SteamAuthTransactionHandle(phase=$phase)"

    companion object {
        const val DEFAULT_LIFETIME_MILLIS: Long = 4L * 60L * 1_000L
        private const val HANDLE_SCHEMA_VERSION = 1
        private val QR_CHALLENGE = Regex("""https://s\.team/q/[1-9][0-9]{0,9}/[1-9][0-9]{0,19}(?:\?[a-zA-Z0-9_=&.~-]+)?""")
        private val HANDLE_JSON = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }

        @JvmStatic
        fun fromJson(value: String): SteamAuthTransactionHandle {
            val persisted = try {
                HANDLE_JSON.decodeFromString(PersistedSteamAuthTransaction.serializer(), value)
            } catch (_: IllegalArgumentException) {
                // Serialization failures may quote the original handle, including the QR challenge.
                throw IllegalArgumentException("Invalid Steam auth transaction")
            }
            require(persisted.schemaVersion == HANDLE_SCHEMA_VERSION) { "Unsupported Steam auth transaction schema" }
            val challenges = persisted.challenges.map { challenge ->
                SteamAuthChallengeSnapshot(
                    type = enumValueOrUnknown(challenge.type),
                    message = challenge.message,
                )
            }
            val selected = persisted.selectedChallengeType?.let(::enumValueOrUnknown)
            val phase = runCatching { SteamAuthTransactionPhase.valueOf(persisted.phase) }
                .getOrDefault(SteamAuthTransactionPhase.STARTED)
            val decodedRequestId = Base64.getDecoder().decode(persisted.requestIdBase64)
            require(decodedRequestId.isNotEmpty()) { "Steam auth request ID is empty" }
            require(persisted.transactionId.isNotBlank()) { "Steam auth transaction ID is empty" }
            require(persisted.pollingIntervalMillis > 0L) { "Steam auth poll interval is invalid" }
            require(persisted.expiresAtEpochMillis > persisted.createdAtEpochMillis) {
                "Steam auth transaction deadline is invalid"
            }
            return SteamAuthTransactionHandle(
                transactionId = persisted.transactionId,
                accountName = persisted.accountName,
                guardData = persisted.guardData?.takeIf(String::isNotBlank),
                clientId = persisted.clientId,
                requestIdBase64 = persisted.requestIdBase64,
                steamId = persisted.steamId,
                pollingIntervalMillis = persisted.pollingIntervalMillis,
                challenges = challenges,
                newClientId = persisted.newClientId?.takeIf { it != 0L },
                selectedChallengeType = selected,
                phase = phase,
                createdAtEpochMillis = persisted.createdAtEpochMillis,
                expiresAtEpochMillis = persisted.expiresAtEpochMillis,
                qrChallengeUrl = persisted.qrChallengeUrl,
            )
        }

        internal fun create(
            accountName: String,
            guardData: String?,
            steamId: Long,
            clientId: Long,
            requestId: ByteArray,
            pollingIntervalMillis: Long,
            challenges: List<SteamGuardChallenge>,
            nowEpochMillis: Long = System.currentTimeMillis(),
            qrChallengeUrl: String? = null,
        ): SteamAuthTransactionHandle {
            require(requestId.isNotEmpty()) { "Steam auth request ID is empty" }
            return SteamAuthTransactionHandle(
                transactionId = UUID.randomUUID().toString(),
                accountName = accountName.trim(),
                guardData = guardData?.takeIf(String::isNotBlank),
                clientId = clientId,
                requestIdBase64 = Base64.getEncoder().encodeToString(requestId),
                steamId = steamId,
                pollingIntervalMillis = pollingIntervalMillis.coerceAtLeast(1_000L),
                challenges = challenges.map { SteamAuthChallengeSnapshot(it.type, it.message) },
                newClientId = null,
                selectedChallengeType = null,
                phase = if (qrChallengeUrl == null) SteamAuthTransactionPhase.STARTED else SteamAuthTransactionPhase.POLLING,
                createdAtEpochMillis = nowEpochMillis,
                expiresAtEpochMillis = nowEpochMillis + DEFAULT_LIFETIME_MILLIS,
                qrChallengeUrl = qrChallengeUrl,
            )
        }

        private fun enumValueOrUnknown(value: String): SteamGuardChallengeType =
            runCatching { SteamGuardChallengeType.valueOf(value) }.getOrDefault(SteamGuardChallengeType.Unknown)
    }
}

class SteamAuthTransactionExpiredException(
    val transactionId: String,
    val deadlineEpochMillis: Long,
) : SteamProtocolException("Steam auth transaction expired at $deadlineEpochMillis")

class SteamAuthTransientException(
    message: String,
    cause: Throwable? = null,
) : SteamProtocolException(message, cause)

@Serializable
private class PersistedSteamAuthTransaction(
    val schemaVersion: Int,
    val transactionId: String,
    val accountName: String,
    val guardData: String? = null,
    val clientId: Long,
    val requestIdBase64: String,
    val steamId: Long,
    val pollingIntervalMillis: Long,
    val challenges: List<PersistedSteamAuthChallenge>,
    val newClientId: Long? = null,
    val selectedChallengeType: String? = null,
    val phase: String,
    val createdAtEpochMillis: Long,
    val expiresAtEpochMillis: Long,
    val qrChallengeUrl: String? = null,
)

@Serializable
private class PersistedSteamAuthChallenge(
    val type: String,
    val message: String? = null,
)

private fun SteamGuardChallenge.sortOrder(): Int =
    when (type) {
        SteamGuardChallengeType.None -> 0
        SteamGuardChallengeType.DeviceConfirmation -> 1
        SteamGuardChallengeType.DeviceCode -> 2
        SteamGuardChallengeType.EmailCode -> 3
        SteamGuardChallengeType.EmailConfirmation -> 4
        SteamGuardChallengeType.MachineToken -> 5
        SteamGuardChallengeType.LegacyMachineAuth -> 6
        SteamGuardChallengeType.Unknown -> 7
    }

private fun mapChallenge(source: CAuthentication_AllowedConfirmation): SteamGuardChallenge =
    SteamGuardChallenge(
        type = when (source.confirmationType) {
            EAuthSessionGuardType.k_EAuthSessionGuardType_None -> SteamGuardChallengeType.None
            EAuthSessionGuardType.k_EAuthSessionGuardType_EmailCode -> SteamGuardChallengeType.EmailCode
            EAuthSessionGuardType.k_EAuthSessionGuardType_DeviceCode -> SteamGuardChallengeType.DeviceCode
            EAuthSessionGuardType.k_EAuthSessionGuardType_DeviceConfirmation -> SteamGuardChallengeType.DeviceConfirmation
            EAuthSessionGuardType.k_EAuthSessionGuardType_EmailConfirmation -> SteamGuardChallengeType.EmailConfirmation
            EAuthSessionGuardType.k_EAuthSessionGuardType_MachineToken -> SteamGuardChallengeType.MachineToken
            EAuthSessionGuardType.k_EAuthSessionGuardType_LegacyMachineAuth -> SteamGuardChallengeType.LegacyMachineAuth
            else -> SteamGuardChallengeType.Unknown
        },
        message = source.associatedMessage.takeIf(String::isNotBlank),
    )

private fun SteamGuardChallengeType.toProto(): EAuthSessionGuardType =
    when (this) {
        SteamGuardChallengeType.None -> EAuthSessionGuardType.k_EAuthSessionGuardType_None
        SteamGuardChallengeType.EmailCode -> EAuthSessionGuardType.k_EAuthSessionGuardType_EmailCode
        SteamGuardChallengeType.DeviceCode -> EAuthSessionGuardType.k_EAuthSessionGuardType_DeviceCode
        SteamGuardChallengeType.DeviceConfirmation -> EAuthSessionGuardType.k_EAuthSessionGuardType_DeviceConfirmation
        SteamGuardChallengeType.EmailConfirmation -> EAuthSessionGuardType.k_EAuthSessionGuardType_EmailConfirmation
        SteamGuardChallengeType.MachineToken -> EAuthSessionGuardType.k_EAuthSessionGuardType_MachineToken
        SteamGuardChallengeType.LegacyMachineAuth -> EAuthSessionGuardType.k_EAuthSessionGuardType_LegacyMachineAuth
        SteamGuardChallengeType.Unknown -> EAuthSessionGuardType.k_EAuthSessionGuardType_Unknown
    }

private fun encryptPassword(
    password: String,
    publicKey: CAuthentication_GetPasswordRSAPublicKey_Response,
): String {
    val modulus = BigInteger(1, decodeHex(publicKey.publickeyMod))
    val exponent = BigInteger(1, decodeHex(publicKey.publickeyExp))
    val keySpec = RSAPublicKeySpec(modulus, exponent)
    val cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding")
    cipher.init(Cipher.ENCRYPT_MODE, KeyFactory.getInstance("RSA").generatePublic(keySpec))
    return Base64.getEncoder().encodeToString(cipher.doFinal(password.toByteArray(Charsets.UTF_8)))
}

private fun decodeHex(value: String): ByteArray {
    require(value.length % 2 == 0) { "Invalid hex input length" }
    return ByteArray(value.length / 2) { index ->
        val offset = index * 2
        value.substring(offset, offset + 2).toInt(16).toByte()
    }
}

private fun Float.toPollIntervalMillis(): Long {
    require(isFinite() && this >= 0f)
    return (this * 1_000f).toLong()
}

/** Extract only the identifier from a refresh token just returned by Steam over the trusted CM.
 * Decoding a subject does not authenticate a token supplied by a caller. */
private fun qrSteamId(refreshToken: String): Long {
    val parts = refreshToken.split('.', limit = 4)
    require(parts.size == 3 && parts.all { it.isNotEmpty() && JWT_SEGMENT.matches(it) })
    val payload = Base64.getUrlDecoder().decode(parts[1]).decodeToString()
    val claims = Json.parseToJsonElement(payload) as? JsonObject
    val subject = claims?.get("sub") as? JsonPrimitive
    require(subject != null && subject.isString)
    val steamId = subject.content.toLongOrNull()
    // Public universe, individual account, desktop instance, nonzero 32-bit account ID.
    require(steamId != null && steamId in 0x01100001_00000001L..0x01100001_FFFFFFFFL &&
        subject.content == steamId.toString())
    return steamId
}

private val JWT_SEGMENT = Regex("[a-zA-Z0-9_-]+")

private fun deviceDetails(name: String, osType: Int): CAuthentication_DeviceDetails =
    CAuthentication_DeviceDetails.newBuilder()
        .setDeviceFriendlyName(name)
        .setPlatformType(EAuthTokenPlatformType.k_EAuthTokenPlatformType_SteamClient)
        .setOsType(osType)
        .build()

internal fun buildBeginAuthSessionRequest(
    details: SteamAuthSessionDetails,
    encryptedPassword: String,
    encryptionTimestamp: Long,
): CAuthentication_BeginAuthSessionViaCredentials_Request {
    val builder = CAuthentication_BeginAuthSessionViaCredentials_Request.newBuilder()
        .setAccountName(details.username)
        .setEncryptedPassword(encryptedPassword)
        .setEncryptionTimestamp(encryptionTimestamp)
        .setPersistence(
            if (details.isPersistentSession) {
                ESessionPersistence.k_ESessionPersistence_Persistent
            } else {
                ESessionPersistence.k_ESessionPersistence_Ephemeral
            },
        )
        .setWebsiteId(details.websiteId)
        .setDeviceDetails(deviceDetails(details.deviceFriendlyName, details.clientOsType))

    details.guardData
        ?.takeIf(String::isNotBlank)
        ?.let(builder::setGuardData)

    return builder.build()
}

private fun Throwable.asAuthenticationException(prefix: String): Throwable =
    when (this) {
        is CancellationException, is Error -> this
        is SteamAuthenticationException -> this
        is SteamServiceMethodException -> SteamAuthenticationException(
            resultCode = resultCode,
            message = buildSteamAuthenticationErrorMessage(prefix, resultCode),
        )
        // Server details and decoder exceptions may quote account data or token payloads.
        else -> SteamAuthenticationException(resultCode = 2, message = prefix)
    }

private fun Throwable.asAuthenticationOperationException(
    prefix: String,
    handle: SteamAuthTransactionHandle? = null,
): Throwable = when {
    this is SteamAuthTransactionExpiredException || this is SteamAuthTransientException -> this
    this is SteamServiceMethodException && resultCode == STEAM_RESULT_EXPIRED && handle != null ->
        SteamAuthTransactionExpiredException(handle.transactionId, handle.expiresAtEpochMillis)
    isRecoverableAuthTransportFailure() -> SteamAuthTransientException(prefix, this)
    else -> asAuthenticationException(prefix)
}

private fun Throwable.isRecoverableAuthTransportFailure(): Boolean =
    when (this) {
        is SteamServiceMethodException -> false
        is SteamAuthenticationException -> false
        is SteamAuthTransactionExpiredException -> false
        is TimeoutCancellationException -> true
        is CancellationException, is com.google.protobuf.InvalidProtocolBufferException -> false
        is IOException -> true
        is SteamProtocolException -> cause?.isRecoverableAuthTransportFailure() ?: true
        else -> cause?.isRecoverableAuthTransportFailure() ?: false
    }

private const val STEAM_RESULT_EXPIRED = 27
private const val STEAM_RESULT_DUPLICATE_REQUEST = 29
