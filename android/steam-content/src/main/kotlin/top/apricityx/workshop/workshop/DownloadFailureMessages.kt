package top.apricityx.workshop.workshop

import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.UnknownHostException
import java.util.zip.ZipException
import javax.net.ssl.SSLException

// Request exceptions can contain signed URLs, response excerpts or the entire manifest path.
// Unwrap the transport, but never print an arbitrary message, even for an intermediate retry.
internal fun Throwable.transferFailureDetail(): String {
    var reason = "transfer failed"
    for (error in generateSequence(this) { it.cause }) {
        when (error) {
            is StationRequestFailure -> return error.message ?: "supply station request failed"
            is StationEndpointsChanged -> return "CDN endpoints changed"
            is CdnHttpFailure -> return "HTTP ${error.status}"
            is DirectHttpFailure -> return "HTTP ${error.status}"
            is InterruptedIOException -> return "timeout"
            is UnknownHostException -> return "DNS lookup failed"
            is ConnectException -> return "connection failed"
            is SSLException -> return "TLS failure"
            is ZipException, is IllegalArgumentException -> reason = "invalid data"
            is IOException -> reason = "I/O failure"
        }
    }
    return reason
}

internal fun Throwable.userVisibleDownloadFailureMessage(): String {
    val messages = generateSequence(this) { it.cause }
        .mapNotNull { throwable ->
            throwable.message
                ?.trim()
                ?.takeIf(String::isNotBlank)
        }
        .toList()

    return messages.lastOrNull(::isSteamAuthorizationFailure)
        ?: messages.firstOrNull()
        ?: (this::class.simpleName ?: "Download failed")
}

fun isSteamAuthorizationFailure(message: String?): Boolean {
    if (message.isNullOrBlank()) return false
    val normalized = message.lowercase()
    return normalized.contains("unauthorized") || normalized.contains("forbidden") ||
        normalized.contains("access denied") || normalized.contains("accessdenied") ||
        normalized.contains("no license") || normalized.contains("nolicense") ||
        normalized.contains("not logged") || normalized.contains("notloggedon") ||
        normalized.contains("login required") || normalized.contains("requires login") ||
        normalized.contains("does not own") || normalized.contains("insufficientprivilege") ||
        AUTHORIZATION_HTTP_STATUS.containsMatchIn(normalized)
}

private val AUTHORIZATION_HTTP_STATUS = Regex("(?:http|cdn request failed:|direct download failed:)\\s*(?:401|403)\\b")
