package com.godot.game

import com.godot.game.steam.auth.SteamAuthStore
import java.io.IOException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.SerializationException
import top.apricityx.workshop.steam.protocol.SteamAccountSession
import top.apricityx.workshop.steam.protocol.SteamProtocolException
import top.apricityx.workshop.steam.protocol.SteamPublishedFileClient
import top.apricityx.workshop.steam.protocol.SteamPublishedFileDetails

internal fun SteamAuthStore.AuthSnapshot.requireWorkshopLogin(account: SteamAccountSession?) {
    if (account == null || account.steamId <= 0L || account.refreshToken.isBlank() || !isCurrentLogin ||
        !canVerify() || needsLogin() || accountName != account.accountName ||
        steamId64.isNotBlank() && steamId64.toLongOrNull() != account.steamId) {
        throw IOException("Steam Workshop details require the current Steam login")
    }
}

internal suspend fun SteamPublishedFileClient.workshopDetails(
    login: SteamAuthStore.AuthSnapshot,
    account: SteamAccountSession,
    ids: List<ULong>,
    language: Int,
): Map<ULong, SteamPublishedFileDetails> {
    currentCoroutineContext().ensureActive()
    login.requireWorkshopLogin(account)
    val rows = try {
        getDetails(account, SteamWorkshopPreferences.DEFAULT_APP_ID.toUInt(), ids, language)
    } catch (_: SteamProtocolException) {
        throw IOException("Steam Workshop CM detail request failed")
    } catch (_: SerializationException) {
        throw IOException("Invalid Steam Workshop CM directory")
    } catch (_: IOException) {
        currentCoroutineContext().ensureActive()
        throw IOException("Steam Workshop CM unavailable")
    }
    login.requireWorkshopLogin(account)
    return rows
}
