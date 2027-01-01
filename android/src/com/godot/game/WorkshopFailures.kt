package com.godot.game

import android.util.Log
import java.io.IOException
import java.util.concurrent.CancellationException
import top.apricityx.workshop.workshop.userVisibleDownloadFailureMessage

/** Diagnostics outside engine staging also reach the launcher's live sts2.log. */
internal object WorkshopFailures {
    @JvmStatic
    fun report(stage: String, item: SteamWorkshopCatalog.Item?, station: Boolean, error: Throwable?) {
        if (error is CancellationException || error is InterruptedException) return
        val id = item?.publishedFileId?.toULongOrNull()?.toString() ?: "batch"
        val source = if (station) "station" else "steam"
        val reason = if (error == null) "no choices" else detail(error)
        Log.w("STS2Workshop", "stage=$stage source=$source item=$id reason=$reason")
    }

    /** Network exceptions may include a signed URL, even in their localized message. */
    @JvmStatic
    fun forNetworkUi(error: Exception): Exception = when (error) {
        is SteamWorkshopDownloader.SupplyStationDownloadException, is SteamWorkshopDownloader.TransferFailure,
        is CancellationException, is InterruptedException -> error
        else -> IOException(detail(error))
    }

    @JvmStatic
    fun detail(error: Throwable): String = when (error) {
        is SteamWorkshopDownloader.SupplyStationDownloadException -> error.detail
        is SteamWorkshopDownloader.TransferFailure -> error.message.orEmpty()
        else -> error.userVisibleDownloadFailureMessage()
    }
}
