package com.godot.game.steam.auth

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.SystemClock
import com.godot.game.BuildConfig
import top.apricityx.workshop.steam.protocol.SteamGuardChallengeType

/** One attempt, never an exception dump. The only strings accepted from the wire are mapped to enums. */
internal class SteamAuthDiagnostics(private val context: Context) {
    enum class Phase { DIRECTORY, CONNECT, KEY, BEGIN, RESTORE, GUARD, SUBMIT, POLL, RECONNECT, STORE }

    private val times = LongArray(Phase.entries.size)
    private var phase = Phase.DIRECTORY
    private var since = 0L
    private var running = false
    private var qr = false
    private var dials = 0
    private var polls = 0
    private var challenge: SteamGuardChallengeType? = null
    private var result: Int? = null
    private var network = "unknown"

    @Synchronized fun start(isQr: Boolean, restoring: Boolean = false) {
        times.fill(0L)
        running = true
        since = SystemClock.elapsedRealtime()
        phase = if (restoring) Phase.RESTORE else Phase.DIRECTORY
        qr = isQr
        dials = 0
        polls = 0
        challenge = null
        result = null
        network = networkType()
    }

    @Synchronized fun dial() { dials++ }
    @Synchronized fun selected(type: SteamGuardChallengeType?) { challenge = type }
    @Synchronized fun rejected(code: Int?) { result = code }
    @Synchronized fun currentPhase(): Phase = phase

    fun protocol(event: String) {
        when (event) {
            "directory" -> step(Phase.DIRECTORY)
            "connect" -> step(Phase.CONNECT)
            "key" -> step(Phase.KEY)
            "begin" -> step(Phase.BEGIN)
        }
    }

    @Synchronized fun step(next: Phase) {
        if (!running) return
        if (next == Phase.POLL) polls++
        if (next == phase) return
        val now = SystemClock.elapsedRealtime()
        times[phase.ordinal] += now - since
        phase = next
        since = now
    }

    @Synchronized fun finish(stage: SteamAuthForegroundService.Stage) {
        if (!running) return
        val report = report(stage)
        running = false
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(LAST, report).apply()
    }

    @Synchronized fun report(stage: SteamAuthForegroundService.Stage): String {
        if (!running) return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(LAST, "").orEmpty()
        val elapsed = SystemClock.elapsedRealtime() - since
        return buildString {
            appendLine("Steam ${BuildConfig.VERSION_NAME} Android ${Build.VERSION.SDK_INT}")
            appendLine("mode=${if (qr) "qr" else "password"} stage=$stage phase=$phase EResult=${result ?: "-"}")
            appendLine("guard=${challenge ?: "-"} network=$network→${networkType()} connections=$dials polls=$polls")
            append("total=${times.sum() + elapsed}ms")
            for (step in Phase.entries) {
                val duration = times[step.ordinal] + if (phase == step) elapsed else 0L
                if (duration > 0) append(" ${step.name}=${duration}ms")
            }
        }
    }

    private fun networkType(): String {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return "unknown"
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return "offline"
        return when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "vpn"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "mobile"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
            else -> "other"
        }
    }

    private companion object {
        const val PREFS = "sts2_steam_login_diagnostics"
        const val LAST = "last"
    }
}
