package com.godot.game.steam.auth

import android.content.Context
import com.godot.game.steam.auth.SteamAuthDiagnostics.Phase
import com.godot.game.steam.core.SteamClientIdentity
import java.io.Closeable
import kotlinx.coroutines.Job
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import top.apricityx.workshop.steam.protocol.SteamAuthPollResult
import top.apricityx.workshop.steam.protocol.SteamAuthSessionDetails
import top.apricityx.workshop.steam.protocol.SteamAuthTransactionExpiredException
import top.apricityx.workshop.steam.protocol.SteamAuthTransactionHandle
import top.apricityx.workshop.steam.protocol.SteamAuthTransientException
import top.apricityx.workshop.steam.protocol.SteamAuthenticationException
import top.apricityx.workshop.steam.protocol.SteamCredentialAuthSession
import top.apricityx.workshop.steam.protocol.SteamGuardChallengeType

/**
 * Java-friendly, blocking facade around the resumable protocol transaction. Call its network
 * methods from a worker/service thread. Closing releases the current CM connection but deliberately
 * preserves the encrypted pending handle; only [cancel] clears it.
 */
internal class SteamAuthTransactionManager(
    context: Context,
    private val diagnostics: SteamAuthDiagnostics,
) : Closeable {
    private val appContext = context.applicationContext
    private val stateLock = Any()
    private val identity = SteamClientIdentity(appContext)
    private val protocolClient = SteamAuthNetwork.createClient(appContext, identity, diagnostics::dial)
    private var inFlight: Job? = null

    // The service serializes calls. Cancellation must also reach a dial before a handle exists.
    private fun <T> request(generation: Long, block: suspend () -> T): T = runBlocking {
        synchronized(stateLock) {
            check(localGeneration == generation)
            inFlight = coroutineContext.job
        }
        try {
            block()
        } finally {
            synchronized(stateLock) { inFlight = null }
        }
    }

    fun interrupt() {
        val job = synchronized(stateLock) {
            localGeneration++
            inFlight
        }
        job?.cancel()
    }

    @Volatile
    private var activeSession: SteamCredentialAuthSession? = null

    @Volatile
    private var localGeneration: Long = 0L

    fun begin(username: String, password: String, qr: Boolean, current: () -> Boolean): SteamAuthTransactionHandle {
        require(qr || (username.isNotBlank() && password.isNotEmpty()))
        val generation = synchronized(stateLock) { ++localGeneration }
        check(current())
        SteamAuthStore.clearPendingAuthTransaction(appContext)
        val saved = if (qr) null else SteamAuthStore.readAuthMaterial(appContext)
        val created = request(generation) {
            withTimeout(45_000L) {
                if (qr) {
                    protocolClient.beginQrAuthSession(identity.machineName, diagnostics::protocol)
                } else {
                    protocolClient.beginAuthSession(
                        SteamAuthSessionDetails(
                            username = username,
                            password = password,
                            guardData = saved?.takeIf { it.accountName.equals(username, ignoreCase = true) }
                                ?.guardData?.takeIf(String::isNotBlank),
                            deviceFriendlyName = identity.machineName,
                        ),
                        diagnostics::protocol,
                    )
                }
            }
        }
        val handle = created.exportHandle()
        try {
            synchronized(stateLock) {
                if (generation != localGeneration || !current()) {
                    throw SteamAuthTransactionSupersededException(handle.transactionId)
                }
                diagnostics.step(Phase.STORE)
                SteamAuthStore.savePendingAuthTransaction(appContext, handle)
                activeSession = created
            }
        } catch (error: Exception) {
            created.close()
            throw error
        }
        return handle
    }

    /** Recreates the protocol session on a fresh CM connection, or returns null when none is pending. */
    fun resume(): SteamAuthTransactionHandle? {
        val persisted = SteamAuthStore.readPendingAuthTransaction(appContext) ?: return null
        synchronized(stateLock) {
            activeSession
                ?.takeIf {
                    val active = it.exportHandle()
                    active.transactionId == persisted.transactionId &&
                        active.effectiveClientId == persisted.effectiveClientId
                }
                ?.let { return it.exportHandle() }
        }

        val generation = synchronized(stateLock) { localGeneration }
        val resumed = try {
            request(generation) { protocolClient.resumeAuthSession(persisted, diagnostics::protocol) }
        } catch (error: SteamAuthTransactionExpiredException) {
            SteamAuthStore.clearPendingAuthTransaction(appContext, persisted.transactionId)
            throw error
        }

        synchronized(stateLock) {
            val stillPending = SteamAuthStore.readPendingAuthTransaction(appContext)
            if (
                generation != localGeneration ||
                stillPending == null ||
                stillPending.transactionId != persisted.transactionId
            ) {
                resumed.close()
                throw SteamAuthTransactionSupersededException(persisted.transactionId)
            }
            activeSession?.close()
            activeSession = resumed
        }
        return resumed.exportHandle()
    }

    /** Persists the selected challenge and resumable phase before UI leaves the foreground. */
    fun selectChallenge(type: SteamGuardChallengeType): SteamAuthTransactionHandle {
        val generation = synchronized(stateLock) { localGeneration }
        val session = requireActiveSession()
        val updated = session.selectChallenge(type)
        persistUpdatedGeneration(updated, generation)
        return updated
    }

    /** Submits a device/email code and persists the transition to POLLING. */
    fun submitGuardCode(type: SteamGuardChallengeType, code: String?): SteamAuthTransactionHandle {
        val normalizedCode = code.orEmpty().trim()
        require(normalizedCode.isNotEmpty()) { "Steam Guard code is required." }
        val generation = synchronized(stateLock) { localGeneration }
        val session = requireActiveSession()
        return try {
            diagnostics.step(Phase.SUBMIT)
            val updated = request(generation) { session.submitGuardCode(type, normalizedCode) }
            persistUpdatedGeneration(updated, generation)
            updated
        } catch (error: SteamAuthTransactionExpiredException) {
            expireGeneration(session.exportHandle())
            throw error
        } catch (error: Throwable) {
            // Preserve AWAITING_GUARD_CODE after a rejected code so a recreated UI can retry.
            persistUpdatedGeneration(session.exportHandle(), generation)
            throw error
        }
    }

    /**
     * Polls once. A null result means the transaction is still pending. The method persists any
     * server-supplied new_client_id before returning, so callers do not need to save it separately.
     */
    fun pollOnce(): Completion? {
        val generation = synchronized(stateLock) { localGeneration }
        val session = requireActiveSession()
        val before = session.exportHandle()
        val result = try {
            diagnostics.step(Phase.POLL)
            request(generation) { session.pollStatus() }
        } catch (error: SteamAuthTransactionExpiredException) {
            expireGeneration(session.exportHandle())
            throw error
        }
        val updated = session.exportHandle()
        if (result == null) {
            // Only a rotation changes the immutable handle during a pending poll.
            if (updated !== before) persistUpdatedGeneration(updated, generation)
            return null
        }
        return commitCompletion(updated, result, generation)
    }

    fun getPendingHandle(): SteamAuthTransactionHandle? = SteamAuthStore.readPendingAuthTransaction(appContext)

    fun getCurrentHandle(): SteamAuthTransactionHandle? =
        activeSession?.exportHandle() ?: getPendingHandle()

    /** Explicit user cancellation. This never deletes an already saved refresh token. */
    fun cancel() {
        val session = synchronized(stateLock) {
            localGeneration += 1L
            val current = activeSession
            activeSession = null
            current
        }
        val handle = session?.exportHandle() ?: SteamAuthStore.readPendingAuthTransaction(appContext)
        session?.close()
        if (handle != null) SteamAuthStore.clearPendingAuthTransaction(appContext, handle.transactionId)
    }

    /** Releases sockets while keeping the pending transaction available to a new service/UI owner. */
    override fun close() {
        val session = synchronized(stateLock) {
            val current = activeSession
            activeSession = null
            current
        }
        session?.close()
    }

    private fun requireActiveSession(): SteamCredentialAuthSession {
        activeSession?.let { session ->
            val persisted = SteamAuthStore.readPendingAuthTransaction(appContext)
            if (persisted != null && persisted.transactionId == session.exportHandle().transactionId) {
                return session
            }
            session.close()
            synchronized(stateLock) {
                if (activeSession === session) {
                    activeSession = null
                }
            }
        }
        resume()
        return activeSession ?: throw IllegalStateException("No resumable Steam authentication transaction is pending.")
    }

    private fun persistUpdatedGeneration(handle: SteamAuthTransactionHandle, expectedLocalGeneration: Long) {
        if (handle.isExpired()) {
            expireGeneration(handle)
            throw SteamAuthTransactionExpiredException(handle.transactionId, handle.expiresAtEpochMillis)
        }
        if (synchronized(stateLock) { localGeneration != expectedLocalGeneration }) {
            throw SteamAuthTransactionSupersededException(handle.transactionId)
        }
        if (!SteamAuthStore.updatePendingAuthTransaction(appContext, handle)) {
            closeGeneration(handle.transactionId)
            throw SteamAuthTransactionSupersededException(handle.transactionId)
        }
    }

    private fun commitCompletion(
        handle: SteamAuthTransactionHandle,
        result: SteamAuthPollResult,
        expectedLocalGeneration: Long,
    ): Completion {
        if (handle.isExpired()) {
            expireGeneration(handle)
            throw SteamAuthTransactionExpiredException(handle.transactionId, handle.expiresAtEpochMillis)
        }
        if (synchronized(stateLock) { localGeneration != expectedLocalGeneration }) {
            closeGeneration(handle.transactionId)
            throw SteamAuthTransactionSupersededException(handle.transactionId)
        }
        val effectiveGuardData = result.newGuardData ?: handle.guardData.orEmpty()
        val steamId64 = result.steamId.toString()
        diagnostics.step(Phase.STORE)
        val committed = SteamAuthStore.recordAuthSuccessIfPendingMatches(
            appContext,
            handle.transactionId,
            result.accountName,
            result.refreshToken,
            effectiveGuardData,
            steamId64,
        )
        closeGeneration(handle.transactionId)
        if (!committed) {
            throw SteamAuthTransactionSupersededException(handle.transactionId)
        }
        return Completion(
            accountName = result.accountName,
            steamId64 = steamId64,
            guardDataUpdated = result.newGuardData != null,
        )
    }

    private fun expireGeneration(handle: SteamAuthTransactionHandle) {
        SteamAuthStore.clearPendingAuthTransaction(appContext, handle.transactionId)
        closeGeneration(handle.transactionId)
    }

    private fun closeGeneration(transactionId: String) {
        val session = synchronized(stateLock) {
            val current = activeSession
            if (current?.exportHandle()?.transactionId == transactionId) {
                activeSession = null
                current
            } else {
                null
            }
        }
        session?.close()
    }


    class Completion internal constructor(
        val accountName: String,
        val steamId64: String,
        val guardDataUpdated: Boolean,
    )

    companion object {

        @JvmStatic
        fun isExpiredFailure(error: Throwable?): Boolean =
            error.findCause<SteamAuthTransactionExpiredException>() != null

        @JvmStatic
        fun isTransientFailure(error: Throwable?): Boolean {
            if (error.findCause<SteamAuthTransientException>() != null) {
                return true
            }
            val authentication = error.findCause<SteamAuthenticationException>() ?: return false
            return authentication.resultCode == 20
        }

        @JvmStatic
        fun isSupersededFailure(error: Throwable?): Boolean =
            error.findCause<SteamAuthTransactionSupersededException>() != null
    }
}

class SteamAuthTransactionSupersededException(
    val transactionId: String,
) : IllegalStateException("Steam auth transaction was cancelled or replaced")

private inline fun <reified T : Throwable> Throwable?.findCause(): T? {
    var current = this
    while (current != null) {
        if (current is T) {
            return current
        }
        val next = current.cause
        if (next === current) {
            return null
        }
        current = next
    }
    return null
}
