package com.godot.game.steam.auth

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import com.godot.game.R
import com.godot.game.SteamAccountActivity
import com.godot.game.steam.auth.SteamAuthDiagnostics.Phase
import java.io.IOException
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import top.apricityx.workshop.steam.protocol.SteamAuthChallengeSnapshot
import top.apricityx.workshop.steam.protocol.SteamAuthTransactionHandle
import top.apricityx.workshop.steam.protocol.SteamAuthTransactionPhase
import top.apricityx.workshop.steam.protocol.SteamAuthenticationException
import top.apricityx.workshop.steam.protocol.SteamGuardChallengeType

/**
 * Owns an in-flight Steam credential authentication transaction independently of the Activity.
 *
 * Passwords and Steam Guard codes are accepted only through the local binder and live only in the
 * worker call that consumes them. Intents and persistent storage contain no credentials. Once Steam
 * returns a resumable handle, the encrypted [SteamAuthStore] becomes the source of truth and this
 * service can rebuild the CM connection after an Activity or process restart.
 */
class SteamAuthForegroundService : Service() {
    enum class Stage {
        IDLE,
        PREPARING,
        STARTING,
        RESUMING,
        WAITING_CONFIRMATION,
        WAITING_CODE,
        POLLING,
        RECONNECTING,
        SUBMITTING_CODE,
        SUCCESS,
        FAILED,
        CANCELLED,
        EXPIRED,
        NEEDS_CREDENTIALS,
    }

    class Snapshot internal constructor(
        val revision: Long,
        val stage: Stage,
        val transactionId: String?,
        val challengeType: SteamGuardChallengeType?,
        val challengeMessage: String?,
        val deadlineEpochMillis: Long,
        val message: String,
        val previousCodeRejected: Boolean,
        val availableChallenges: List<SteamGuardChallengeType> = emptyList(),
        val qrChallengeUrl: String? = null,
    ) {
        val isActive: Boolean
            get() = stage in ACTIVE_STAGES

        companion object {
            private val ACTIVE_STAGES = setOf(
                Stage.PREPARING,
                Stage.STARTING,
                Stage.RESUMING,
                Stage.WAITING_CONFIRMATION,
                Stage.WAITING_CODE,
                Stage.POLLING,
                Stage.RECONNECTING,
                Stage.SUBMITTING_CODE,
            )
        }
    }

    fun interface Listener {
        fun onAuthStateChanged(snapshot: Snapshot)
    }

    inner class LocalBinder : Binder() {
        fun getSnapshot(): Snapshot = snapshot

        fun registerListener(listener: Listener) {
            listeners.add(listener)
            mainHandler.post {
                if (listeners.contains(listener)) {
                    listener.onAuthStateChanged(snapshot)
                }
            }
        }

        fun unregisterListener(listener: Listener) {
            listeners.remove(listener)
        }

        fun begin(accountName: String, password: String) = beginFromBinder(accountName.trim(), password, qr = false)

        fun beginQr() = beginFromBinder("", "", qr = true)

        fun selectChallenge(transactionId: String, type: SteamGuardChallengeType) = switchChallenge(transactionId, type)

        fun diagnostics(): String = diagnostics.report(snapshot.stage)

        fun submitGuardCode(transactionId: String, type: SteamGuardChallengeType, code: String) {
            submitCodeFromBinder(transactionId, type, code)
        }

        fun cancel() {
            cancelAuthentication()
        }
    }

    private val binder = LocalBinder()
    private val listeners = CopyOnWriteArraySet<Listener>()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val revision = AtomicLong(0L)
    private val generation = AtomicLong(0L)
    private val deadlineLock = Any()
    private var deadlineTask: Runnable? = null
    private lateinit var worker: ScheduledExecutorService
    private lateinit var manager: SteamAuthTransactionManager
    private lateinit var diagnostics: SteamAuthDiagnostics
    private var scheduled: ScheduledFuture<*>? = null // only changed on the serial worker

    @Volatile
    private var snapshot = Snapshot(
        revision = 0L,
        stage = Stage.IDLE,
        transactionId = null,
        challengeType = null,
        challengeMessage = null,
        deadlineEpochMillis = 0L,
        message = "",
        previousCodeRejected = false,
    )

    @Volatile
    private var foregroundStarted = false

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        worker = ScheduledThreadPoolExecutor(1) { runnable ->
            Thread(runnable, "sts2-steam-auth").apply { priority = Thread.NORM_PRIORITY - 1 }
        }.apply {
            executeExistingDelayedTasksAfterShutdownPolicy = false
            removeOnCancelPolicy = true
        }
        diagnostics = SteamAuthDiagnostics(this)
        manager = SteamAuthTransactionManager(this, diagnostics)
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureForeground()
        when (intent?.action ?: ACTION_RESUME) {
            ACTION_CANCEL -> cancelAuthentication(intent?.getStringExtra(EXTRA_TRANSACTION_ID))
            ACTION_PREPARE -> {
                val pending = SteamAuthStore.readPendingAuthTransaction(this)
                when {
                    snapshot.isActive && snapshot.stage != Stage.PREPARING -> Unit
                    pending != null -> resumePendingTransaction(pending)
                    flags and START_FLAG_REDELIVERY != 0 -> finishNeedsCredentials()
                    else -> {
                        publish(
                            stage = Stage.PREPARING,
                            message = getString(R.string.steam_status_auth_preparing),
                        )
                        scheduleMissingCredentialsGuard(generation.get())
                    }
                }
            }
            ACTION_RESUME -> {
                val pending = SteamAuthStore.readPendingAuthTransaction(this)
                if (pending != null) {
                    resumePendingTransaction(pending)
                } else if (!snapshot.isActive) {
                    // The last poll can commit between Activity.onStart and delivery of this Intent.
                    stopForegroundAndSelf(generation.get())
                }
            }
        }
        return START_REDELIVER_INTENT
    }

    override fun onDestroy() {
        generation.incrementAndGet()
        cancelDeadline()
        listeners.clear()
        manager.interrupt()
        manager.close()
        worker.shutdown()
        super.onDestroy()
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        snapshot.transactionId?.let { finishExpired(it) } ?: cancelAuthentication()
    }

    private fun beginFromBinder(accountName: String, password: String, qr: Boolean) {
        if (snapshot.isActive && snapshot.stage != Stage.PREPARING) return
        if (!qr && (accountName.isEmpty() || password.isEmpty())) {
            finishNeedsCredentials()
            return
        }
        SteamAuthStore.readPendingAuthTransaction(this)?.takeUnless { it.isExpired() }?.let {
            resumePendingTransaction(it)
            return
        }
        ensureForeground()
        val operation = generation.incrementAndGet()
        cancelDeadline()
        diagnostics.start(qr)
        publish(stage = Stage.STARTING, message = getString(R.string.steam_status_auth_starting))
        worker.execute {
            if (!isCurrent(operation)) return@execute
            try {
                manager.close()
                // A lost reply is not proof that Steam never received Begin. Never replay it.
                val handle = manager.begin(accountName, password, qr) { isCurrent(operation) }
                if (isCurrent(operation)) restoreChallengeAndContinue(operation, handle)
            } catch (error: Exception) {
                if (isCurrent(operation)) finishFatal(operation, error)
            }
        }
    }

    private fun resumePendingTransaction(pending: SteamAuthTransactionHandle) {
        if (pending.isExpired()) {
            finishExpired(pending.transactionId)
            return
        }
        val current = snapshot
        if (current.isActive && (current.transactionId == pending.transactionId || current.stage == Stage.STARTING)) return
        ensureForeground()
        val operationGeneration = generation.incrementAndGet()
        diagnostics.start(pending.qrChallengeUrl != null, restoring = true)
        publishForHandle(
            stage = Stage.RESUMING,
            handle = pending,
            message = getString(R.string.steam_status_auth_resuming),
        )
        scheduleDeadline(operationGeneration, pending)
        worker.execute { resumeAndContinue(operationGeneration, pending.transactionId, 0) }
    }

    private fun resumeAndContinue(operationGeneration: Long, transactionId: String, attempt: Int) {
        if (!isCurrent(operationGeneration)) {
            return
        }
        val pending = SteamAuthStore.readPendingAuthTransaction(this)
        if (pending == null || pending.transactionId != transactionId) {
            finishSupersededOrMissing(operationGeneration)
            return
        }
        if (pending.isExpired()) {
            finishExpired(transactionId, operationGeneration)
            return
        }
        try {
            manager.close()
            val handle = manager.resume()
            if (handle == null) {
                finishSupersededOrMissing(operationGeneration)
                return
            }
            restoreChallengeAndContinue(operationGeneration, handle)
        } catch (error: Throwable) {
            if (!isCurrent(operationGeneration)) {
                return
            }
            when {
                SteamAuthTransactionManager.isExpiredFailure(error) -> finishExpired(transactionId, operationGeneration)
                isTransient(error) -> {
                    publishForHandle(
                        stage = Stage.RECONNECTING,
                        handle = pending,
                        message = getString(R.string.steam_status_auth_reconnecting),
                    )
                    scheduleResume(operationGeneration, transactionId, attempt + 1)
                }
                else -> finishFatal(operationGeneration, error)
            }
        }
    }

    private fun restoreChallengeAndContinue(
        operationGeneration: Long,
        initialHandle: SteamAuthTransactionHandle,
    ) {
        if (!isCurrent(operationGeneration)) {
            return
        }
        var handle = initialHandle
        var selected = handle.selectedChallengeType
        if (selected == null) {
            selected = chooseChallenge(handle.challenges)
            if (selected != null) {
                handle = manager.selectChallenge(selected)
            }
        }

        diagnostics.selected(selected)
        diagnostics.step(Phase.GUARD)
        when {
            handle.phase == SteamAuthTransactionPhase.AWAITING_GUARD_CODE &&
                (selected == SteamGuardChallengeType.DeviceCode || selected == SteamGuardChallengeType.EmailCode) -> {
                publishCodeRequired(handle, selected, previousCodeRejected = false)
            }
            selected == SteamGuardChallengeType.MachineToken ||
                selected == SteamGuardChallengeType.LegacyMachineAuth ||
                selected == SteamGuardChallengeType.Unknown -> {
                finishFatal(operationGeneration, UnsupportedChallenge())
                return
            }
            else -> {
                publishWaiting(handle)
                schedulePoll(operationGeneration, handle.transactionId, 0L)
            }
        }
        scheduleDeadline(operationGeneration, handle)
    }

    private fun publishWaiting(handle: SteamAuthTransactionHandle) {
        val type = handle.selectedChallengeType
        val message = when {
            handle.qrChallengeUrl != null -> R.string.steam_signin_qr_instructions
            type == SteamGuardChallengeType.DeviceConfirmation -> R.string.steam_guard_confirmation_message
            type == SteamGuardChallengeType.EmailConfirmation -> R.string.steam_signin_email_confirmation
            else -> R.string.steam_status_auth_polling
        }
        val stage = if (message == R.string.steam_status_auth_polling) Stage.POLLING else Stage.WAITING_CONFIRMATION
        if (stage == Stage.WAITING_CONFIRMATION) diagnostics.step(Phase.GUARD)
        val current = snapshot
        if (current.stage == stage && current.challengeType == type && current.transactionId == handle.transactionId &&
            current.qrChallengeUrl == handle.qrChallengeUrl) return
        publishForHandle(stage, handle, getString(message), challengeMessage = type?.let { findChallengeMessage(handle, it) })
    }

    private fun switchChallenge(transactionId: String, type: SteamGuardChallengeType) {
        val operation = generation.get()
        worker.execute {
            val current = snapshot
            if (!isCurrent(operation) || current.transactionId != transactionId ||
                type == current.challengeType || type !in current.availableChallenges) return@execute
            // Serialize behind any active poll: an approval that already succeeded must win.
            scheduled?.cancel(false)
            try {
                val updated = manager.selectChallenge(type)
                restoreChallengeAndContinue(operation, updated)
            } catch (error: Exception) {
                if (!isCurrent(operation)) return@execute
                if (SteamAuthTransactionManager.isExpiredFailure(error)) finishExpired(transactionId, operation)
                else finishFatal(operation, error)
            }
        }
    }

    private fun submitCodeFromBinder(
        transactionId: String,
        type: SteamGuardChallengeType,
        code: String,
    ) {
        if (snapshot.stage != Stage.WAITING_CODE) return
        val normalizedCode = code.trim()
        val handle = manager.getPendingHandle()
        if (handle == null) {
            finishNeedsCredentials()
            return
        }
        if (
            normalizedCode.isEmpty() ||
            handle.transactionId != transactionId ||
            handle.selectedChallengeType != type ||
            handle.phase != SteamAuthTransactionPhase.AWAITING_GUARD_CODE
        ) {
            // Ignore a late dialog submission rather than applying a code to a newer transaction.
            return
        }
        ensureForeground()
        val operationGeneration = generation.get()
        publishForHandle(
            stage = Stage.SUBMITTING_CODE,
            handle = handle,
            message = getString(R.string.steam_status_auth_submitting_code),
            challengeType = type,
            challengeMessage = findChallengeMessage(handle, type),
        )
        worker.execute { submitCode(operationGeneration, handle.transactionId, type, normalizedCode) }
    }

    private fun submitCode(
        operationGeneration: Long,
        transactionId: String,
        type: SteamGuardChallengeType,
        code: String,
    ) {
        if (!isCurrent(operationGeneration) || manager.getCurrentHandle()?.selectedChallengeType != type) {
            return
        }
        try {
            val updated = manager.submitGuardCode(type, code)
            if (!isCurrent(operationGeneration)) {
                return
            }
            diagnostics.rejected(null)
            publishForHandle(
                stage = Stage.POLLING,
                handle = updated,
                message = getString(R.string.steam_status_auth_polling),
                challengeType = type,
                challengeMessage = findChallengeMessage(updated, type),
            )
            schedulePoll(operationGeneration, transactionId, 0L)
        } catch (error: Throwable) {
            if (!isCurrent(operationGeneration)) {
                return
            }
            val authError = error.findCause<SteamAuthenticationException>()
            diagnostics.rejected(authError?.resultCode)
            when {
                authError?.resultCode == RESULT_INVALID_EMAIL_CODE || authError?.resultCode == 71 ||
                    authError?.resultCode == RESULT_INVALID_DEVICE_CODE -> {
                    val pending = manager.getPendingHandle()
                    if (pending == null) {
                        finishSupersededOrMissing(operationGeneration)
                    } else {
                        publishCodeRequired(pending, type, previousCodeRejected = true)
                    }
                }
                SteamAuthTransactionManager.isExpiredFailure(error) -> finishExpired(transactionId, operationGeneration)
                isTransient(error) -> {
                    val pending = manager.getPendingHandle()
                    publishForHandle(
                        stage = Stage.RECONNECTING,
                        handle = pending,
                        message = getString(R.string.steam_status_auth_reconnecting),
                        challengeType = type,
                    )
                    // The server may have accepted the code. Query the same transaction, never replay the OTP.
                    schedulePoll(operationGeneration, transactionId, 0L)
                }
                else -> finishFatal(operationGeneration, error)
            }
        }
    }

    private fun pollOnce(operationGeneration: Long, transactionId: String) {
        if (!isCurrent(operationGeneration)) {
            return
        }
        val pending = manager.getPendingHandle()
        if (pending == null || pending.transactionId != transactionId) {
            finishSupersededOrMissing(operationGeneration)
            return
        }
        if (pending.isExpired()) {
            finishExpired(transactionId, operationGeneration)
            return
        }
        try {
            val completion = manager.pollOnce()
            if (!isCurrent(operationGeneration)) {
                return
            }
            if (completion != null) {
                if (!generation.compareAndSet(operationGeneration, operationGeneration + 1L)) {
                    return
                }
                publish(
                    stage = Stage.SUCCESS,
                    message = getString(
                        R.string.steam_login_done,
                        completion.accountName,
                        completion.steamId64,
                    ),
                )
                stopForegroundAndSelf(operationGeneration + 1L)
                return
            }
            val updated = manager.getCurrentHandle() ?: pending
            if (updated.phase == SteamAuthTransactionPhase.AWAITING_GUARD_CODE) {
                publishCodeRequired(updated, updated.selectedChallengeType!!, previousCodeRejected = false)
                return
            }
            publishWaiting(updated)
            schedulePoll(operationGeneration, transactionId, updated.pollingIntervalMillis)
        } catch (error: Throwable) {
            if (!isCurrent(operationGeneration)) {
                return
            }
            when {
                SteamAuthTransactionManager.isExpiredFailure(error) -> finishExpired(transactionId, operationGeneration)
                isTransient(error) -> {
                    publishForHandle(
                        stage = Stage.RECONNECTING,
                        handle = pending,
                        message = getString(R.string.steam_status_auth_reconnecting),
                        challengeType = pending.selectedChallengeType,
                    )
                    scheduleResume(operationGeneration, transactionId, 1)
                }
                else -> finishFatal(operationGeneration, error)
            }
        }
    }

    private fun schedulePoll(operationGeneration: Long, transactionId: String, delayMillis: Long) {
        if (!isCurrent(operationGeneration) || worker.isShutdown) {
            return
        }
        scheduled = worker.schedule(
            { pollOnce(operationGeneration, transactionId) },
            delayMillis.coerceAtLeast(0L),
            TimeUnit.MILLISECONDS,
        )
    }

    private fun scheduleResume(operationGeneration: Long, transactionId: String, attempt: Int) {
        if (!isCurrent(operationGeneration) || worker.isShutdown) {
            return
        }
        val delay = reconnectBackoffMillis(attempt)
        scheduled = worker.schedule(
            { resumeAndContinue(operationGeneration, transactionId, attempt) },
            delay,
            TimeUnit.MILLISECONDS,
        )
    }

    private fun scheduleDeadline(operationGeneration: Long, handle: SteamAuthTransactionHandle) {
        synchronized(deadlineLock) {
            if (!isCurrent(operationGeneration)) {
                return
            }
            deadlineTask?.let(mainHandler::removeCallbacks)
            val task = object : Runnable {
                override fun run() {
                    synchronized(deadlineLock) {
                        if (deadlineTask !== this) {
                            return
                        }
                        deadlineTask = null
                    }
                    if (
                        isCurrent(operationGeneration) && snapshot.isActive &&
                        snapshot.transactionId == handle.transactionId
                    ) {
                        finishExpired(handle.transactionId, operationGeneration)
                    }
                }
            }
            deadlineTask = task
            // This runs on the main looper, independently of polling or a pending network call.
            mainHandler.postDelayed(task, handle.remainingLifetimeMillis())
        }
    }

    private fun cancelDeadline() {
        synchronized(deadlineLock) {
            deadlineTask?.let(mainHandler::removeCallbacks)
            deadlineTask = null
        }
    }

    private fun publishCodeRequired(
        handle: SteamAuthTransactionHandle,
        type: SteamGuardChallengeType,
        previousCodeRejected: Boolean,
    ) {
        diagnostics.step(Phase.GUARD)
        val associatedMessage = findChallengeMessage(handle, type).orEmpty()
        val message = when (type) {
            SteamGuardChallengeType.EmailCode -> getString(
                if (previousCodeRejected) R.string.steam_guard_email_code_retry else R.string.steam_guard_email_code,
                associatedMessage,
            )
            else -> getString(
                if (previousCodeRejected) R.string.steam_guard_device_code_retry else R.string.steam_guard_device_code,
            )
        }
        publishForHandle(
            stage = Stage.WAITING_CODE,
            handle = handle,
            message = message,
            challengeType = type,
            challengeMessage = associatedMessage,
            previousCodeRejected = previousCodeRejected,
        )
    }

    private fun finishExpired(transactionId: String, operationGeneration: Long? = null) {
        val expectedGeneration = operationGeneration ?: generation.get()
        if (!isCurrent(expectedGeneration)) {
            return
        }
        try {
            // A successful token CAS must still be published as SUCCESS, not EXPIRED.
            if (!SteamAuthStore.cancelPendingAuthTransaction(this, transactionId)) return
        } catch (error: SteamAuthStore.StorageException) {
            finishFatal(expectedGeneration, error)
            return
        }
        if (!claimTerminalGeneration(expectedGeneration)) {
            return
        }
        val terminalGeneration = generation.get()
        manager.interrupt()
        manager.close()
        val message = getString(R.string.steam_error_session_expired)
        SteamAuthStore.recordFailure(this, message)
        publish(stage = Stage.EXPIRED, message = message)
        stopForegroundAndSelf(terminalGeneration)
    }

    private fun finishFatal(operationGeneration: Long, error: Throwable) {
        if (!claimTerminalGeneration(operationGeneration)) {
            return
        }
        val terminalGeneration = generation.get()
        manager.interrupt()
        val message = try {
            manager.cancel()
            describeFatalError(error)
        } catch (_: SteamAuthStore.StorageException) {
            getString(R.string.steam_signin_storage_failure)
        }
        SteamAuthStore.recordFailure(this, message)
        publish(stage = Stage.FAILED, message = message)
        stopForegroundAndSelf(terminalGeneration)
    }

    private fun finishSupersededOrMissing(operationGeneration: Long) {
        if (!claimTerminalGeneration(operationGeneration)) {
            return
        }
        val terminalGeneration = generation.get()
        manager.close()
        publish(
            stage = Stage.NEEDS_CREDENTIALS,
            message = getString(R.string.steam_auth_error_missing_credentials),
        )
        stopForegroundAndSelf(terminalGeneration)
    }

    private fun finishNeedsCredentials() {
        val terminalGeneration = generation.incrementAndGet()
        if (::manager.isInitialized) {
            manager.close()
        }
        publish(
            stage = Stage.NEEDS_CREDENTIALS,
            message = getString(R.string.steam_auth_error_missing_credentials),
        )
        stopForegroundAndSelf(terminalGeneration)
    }

    private fun cancelAuthentication(expectedTransactionId: String? = null) {
        val expected = expectedTransactionId?.trim()?.takeIf(String::isNotEmpty)
        val persisted = SteamAuthStore.readPendingAuthTransaction(this)
        val current = snapshot
        if (
            expected != null &&
            ((persisted != null && persisted.transactionId != expected) ||
                (current.isActive && current.transactionId != expected))
        ) {
            // A delayed notification action from an older generation must not cancel the new one.
            return
        }
        val targetTransactionId = expected
            ?: current.transactionId
            ?: persisted?.transactionId
        try {
            if (targetTransactionId != null && !SteamAuthStore.cancelPendingAuthTransaction(this, targetTransactionId)) {
                if (!current.isActive) stopForegroundAndSelf(generation.get())
                return
            }
        } catch (error: SteamAuthStore.StorageException) {
            finishFatal(generation.get(), error)
            return
        }
        val cancelledGeneration = generation.incrementAndGet()
        manager.interrupt()
        publish(
            stage = Stage.CANCELLED,
            message = getString(R.string.steam_login_cancelled),
        )
        if (::worker.isInitialized && !worker.isShutdown) {
            worker.execute {
                if (generation.get() == cancelledGeneration) {
                    // Cancellation may have raced the very first save, before the UI knew its ID.
                    if (targetTransactionId == null) {
                        try {
                            manager.cancel()
                        } catch (error: SteamAuthStore.StorageException) {
                            finishFatal(cancelledGeneration, error)
                            return@execute
                        }
                    } else manager.close()
                    stopForegroundAndSelf(cancelledGeneration)
                }
            }
        } else {
            stopForegroundAndSelf(cancelledGeneration)
        }
    }

    private fun scheduleMissingCredentialsGuard(operationGeneration: Long) {
        worker.schedule({
            if (
                generation.get() == operationGeneration &&
                snapshot.stage == Stage.PREPARING &&
                SteamAuthStore.readPendingAuthTransaction(this) == null
            ) {
                finishNeedsCredentials()
            }
        }, PREPARE_BIND_TIMEOUT_SECONDS, TimeUnit.SECONDS)
    }

    private fun publishForHandle(
        stage: Stage,
        handle: SteamAuthTransactionHandle?,
        message: String,
        challengeType: SteamGuardChallengeType? = handle?.selectedChallengeType,
        challengeMessage: String? = null,
        previousCodeRejected: Boolean = false,
    ) {
        val waiting = stage == Stage.WAITING_CONFIRMATION || stage == Stage.WAITING_CODE
        if (stage == Stage.RECONNECTING) diagnostics.step(Phase.RECONNECT)
        publish(
            stage = stage,
            transactionId = handle?.transactionId,
            challengeType = challengeType,
            challengeMessage = challengeMessage,
            deadlineEpochMillis = handle?.expiresAtEpochMillis ?: 0L,
            message = message,
            previousCodeRejected = previousCodeRejected,
            availableChallenges = if (waiting && handle != null && handle.qrChallengeUrl == null) {
                handle.challenges.map { it.type }.filter { it in SWITCHABLE }.distinct()
            } else emptyList(),
            qrChallengeUrl = if (stage == Stage.WAITING_CONFIRMATION) handle?.qrChallengeUrl else null,
        )
    }

    private fun publish(
        stage: Stage,
        transactionId: String? = null,
        challengeType: SteamGuardChallengeType? = null,
        challengeMessage: String? = null,
        deadlineEpochMillis: Long = 0L,
        message: String,
        previousCodeRejected: Boolean = false,
        availableChallenges: List<SteamGuardChallengeType> = emptyList(),
        qrChallengeUrl: String? = null,
    ) {
        val next = Snapshot(
            revision = revision.incrementAndGet(),
            stage = stage,
            transactionId = transactionId,
            challengeType = challengeType,
            challengeMessage = challengeMessage,
            deadlineEpochMillis = deadlineEpochMillis,
            message = message,
            previousCodeRejected = previousCodeRejected,
            availableChallenges = availableChallenges,
            qrChallengeUrl = qrChallengeUrl,
        )
        snapshot = next
        if (!next.isActive) {
            diagnostics.finish(stage)
            cancelDeadline()
        }
        if (foregroundStarted && next.isActive) {
            updateForegroundNotification(next)
        }
        mainHandler.post {
            listeners.forEach { listener ->
                runCatching { listener.onAuthStateChanged(next) }
                    .onFailure { Log.w(TAG, "Steam auth listener failed.", it) }
            }
        }
    }

    private fun ensureForeground() {
        val notification = buildNotification(snapshot)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        foregroundStarted = true
    }

    private fun updateForegroundNotification(value: Snapshot) {
        val notifications = getSystemService(NotificationManager::class.java) ?: return
        notifications.notify(NOTIFICATION_ID, buildNotification(value))
    }

    private fun buildNotification(value: Snapshot): Notification {
        val openIntent = Intent(this, SteamAccountActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val openPendingIntent = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val cancelIntent = Intent(this, SteamAuthForegroundService::class.java)
            .setAction(ACTION_CANCEL)
            .putExtra(EXTRA_TRANSACTION_ID, value.transactionId.orEmpty())
        val cancelPendingIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            PendingIntent.getForegroundService(
                this,
                1,
                cancelIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        } else {
            PendingIntent.getService(
                this,
                1,
                cancelIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }
        val body = when (value.stage) {
            Stage.WAITING_CONFIRMATION -> getString(when {
                value.qrChallengeUrl != null -> R.string.steam_signin_qr_notification
                value.challengeType == SteamGuardChallengeType.EmailConfirmation -> R.string.steam_signin_email_confirmation
                else -> R.string.steam_auth_notification_waiting_confirmation
            })
            Stage.WAITING_CODE -> getString(R.string.steam_auth_notification_waiting_code)
            Stage.RECONNECTING, Stage.RESUMING -> getString(R.string.steam_auth_notification_reconnecting)
            else -> getString(R.string.steam_auth_notification_preparing)
        }
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, NOTIFICATION_CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setSmallIcon(R.drawable.ic_steam_24)
            .setContentTitle(getString(R.string.steam_auth_notification_title))
            .setContentText(body)
            .setContentIntent(openPendingIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_PROGRESS)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .addAction(
                Notification.Action.Builder(
                    R.drawable.ic_close_24,
                    getString(R.string.steam_auth_notification_cancel),
                    cancelPendingIntent,
                ).build(),
            )
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return
        }
        val notifications = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            NOTIFICATION_CHANNEL_ID,
            getString(R.string.steam_auth_notification_channel),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            setShowBadge(false)
            lockscreenVisibility = Notification.VISIBILITY_PRIVATE
        }
        notifications.createNotificationChannel(channel)
    }

    private fun stopForegroundAndSelf(expectedGeneration: Long) {
        mainHandler.post {
            if (generation.get() != expectedGeneration) {
                return@post
            }
            if (foregroundStarted) {
                stopForeground(STOP_FOREGROUND_REMOVE)
                foregroundStarted = false
            }
            stopSelf()
        }
    }

    private fun chooseChallenge(challenges: List<SteamAuthChallengeSnapshot>): SteamGuardChallengeType? {
        val types = challenges.map { it.type }.toSet()
        return CHALLENGE_PREFERENCE.firstOrNull(types::contains)
    }

    private fun findChallengeMessage(
        handle: SteamAuthTransactionHandle,
        type: SteamGuardChallengeType,
    ): String? = handle.challenges.firstOrNull { it.type == type }?.message

    private fun isCurrent(operationGeneration: Long): Boolean =
        generation.get() == operationGeneration && !worker.isShutdown

    private fun claimTerminalGeneration(operationGeneration: Long?): Boolean =
        if (operationGeneration == null) {
            generation.incrementAndGet()
            true
        } else {
            generation.compareAndSet(operationGeneration, operationGeneration + 1L)
        }

    private fun reconnectBackoffMillis(attempt: Int): Long =
        when (attempt.coerceAtLeast(1)) {
            1 -> 1_000L
            2 -> 2_000L
            else -> 5_000L
        }

    private fun isTransient(error: Throwable): Boolean {
        if (error is SteamAuthStore.StorageException) return false
        return SteamAuthTransactionManager.isTransientFailure(error) ||
            error.findCause<IOException>() != null ||
            error.anyCauseNameContains("Timeout") ||
            error.anyCauseNameContains("NoConnection") ||
            error.anyCauseNameContains("RemoteDisconnect")
    }

    private class UnsupportedChallenge : Exception()

    private fun describeFatalError(error: Throwable): String {
        val result = error.findCause<SteamAuthenticationException>()?.resultCode
        diagnostics.rejected(result)
        return getString(when {
            error is SteamAuthStore.StorageException -> R.string.steam_signin_storage_failure
            error is UnsupportedChallenge -> R.string.steam_auth_error_unsupported_challenge
            result == 5 || result == 18 -> R.string.steam_error_invalid_password
            result == 9 || result == 15 -> R.string.steam_signin_not_accepted
            result == 20 -> R.string.steam_error_service_busy
            result == 63 || result == 85 -> R.string.steam_error_guard_required
            result == 65 || result == 71 || result == 88 -> R.string.steam_error_guard_code
            result == 84 || result == 87 -> R.string.steam_error_rate_limited
            result == RESULT_EXPIRED -> R.string.steam_error_session_expired
            isTransient(error) && diagnostics.currentPhase() == Phase.BEGIN -> R.string.steam_signin_uncertain
            error.anyCauseNameContains("Timeout") -> R.string.steam_error_timeout
            isTransient(error) || diagnostics.currentPhase() in setOf(Phase.CONNECT, Phase.DIRECTORY) -> R.string.steam_error_cm_unreachable
            else -> R.string.steam_signin_failed
        })
    }

    companion object {
        private const val TAG = "Sts2SteamAuthService"
        private const val NOTIFICATION_CHANNEL_ID = "steam_auth"
        private const val NOTIFICATION_ID = 0x5354
        private const val PREPARE_BIND_TIMEOUT_SECONDS = 20L
        private const val RESULT_INVALID_EMAIL_CODE = 65
        private const val RESULT_EXPIRED = 27
        private const val RESULT_INVALID_DEVICE_CODE = 88
        private const val ACTION_PREPARE = "com.godot.game.steam.auth.PREPARE"
        private const val ACTION_RESUME = "com.godot.game.steam.auth.RESUME"
        private const val ACTION_CANCEL = "com.godot.game.steam.auth.CANCEL"
        private const val EXTRA_TRANSACTION_ID = "steam_auth_transaction_id"

        private val SWITCHABLE = listOf(
            SteamGuardChallengeType.DeviceConfirmation,
            SteamGuardChallengeType.DeviceCode,
            SteamGuardChallengeType.EmailCode,
            SteamGuardChallengeType.EmailConfirmation,
        )
        private val CHALLENGE_PREFERENCE = listOf(SteamGuardChallengeType.None) + SWITCHABLE + listOf(
            SteamGuardChallengeType.MachineToken,
            SteamGuardChallengeType.LegacyMachineAuth,
            SteamGuardChallengeType.Unknown,
        )

        @JvmStatic
        fun prepare(context: Context) {
            start(context, ACTION_PREPARE)
        }

        @JvmStatic
        fun resumePending(context: Context) {
            start(context, ACTION_RESUME)
        }

        @JvmStatic
        fun cancelPending(context: Context) {
            start(context, ACTION_CANCEL)
        }

        private fun start(context: Context, action: String) {
            val app = context.applicationContext
            val intent = Intent(app, SteamAuthForegroundService::class.java).setAction(action)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                app.startForegroundService(intent)
            } else {
                app.startService(intent)
            }
        }
    }
}

private inline fun <reified T : Throwable> Throwable?.findCause(): T? {
    var current = this
    var depth = 0
    while (current != null && depth < 20) {
        if (current is T) {
            return current
        }
        val next = current.cause
        if (next === current) {
            return null
        }
        current = next
        depth += 1
    }
    return null
}

private fun Throwable.anyCauseNameContains(value: String): Boolean {
    var current: Throwable? = this
    var depth = 0
    while (current != null && depth < 20) {
        if (current::class.java.simpleName.contains(value, ignoreCase = true)) {
            return true
        }
        val next = current.cause
        if (next === current) {
            return false
        }
        current = next
        depth += 1
    }
    return false
}
