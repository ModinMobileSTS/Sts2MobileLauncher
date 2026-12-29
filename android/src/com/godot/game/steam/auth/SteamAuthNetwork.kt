package com.godot.game.steam.auth

import android.content.Context
import android.net.ConnectivityManager
import com.godot.game.steam.core.SteamClientIdentity
import top.apricityx.workshop.steam.protocol.SteamAuthenticationClient
import top.apricityx.workshop.steam.protocol.createSteamLoginClient

object SteamAuthNetwork {
    fun createClient(
        context: Context,
        identity: SteamClientIdentity,
        onConnect: () -> Unit,
    ): SteamAuthenticationClient {
        val connectivity = context.applicationContext.getSystemService(ConnectivityManager::class.java)
        return createSteamLoginClient(
            // Also catch changes while the launcher/Workshop network monitor is not running.
            network = { connectivity?.activeNetwork },
            onConnect = onConnect,
            sessionFactory = { identity.createSession(it) },
        )
    }
}
