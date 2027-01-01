package top.apricityx.workshop.workshop

import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.ProtocolException
import java.net.UnknownHostException
import java.util.zip.ZipException
import javax.net.ssl.SSLException

// Request exceptions can contain signed URLs, response excerpts or the entire manifest path.
// Unwrap the transport, but never print an arbitrary message, even for an intermediate retry.
fun Throwable.transferFailureDetail(): String {
    var reason = "transfer failed"
    for (error in generateSequence(this) { it.cause }) {
        when (error) {
            is StationRequestFailure -> return error.message ?: "supply station request failed"
            is StationEndpointsChanged -> return "CDN endpoints changed"
            is CdnHttpFailure -> return "HTTP ${error.status}"
            is DirectHttpFailure -> return "HTTP ${error.status}"
            is DirectIntegrityFailure -> return "file size or range mismatch"
            is PublishedFileWebApiUnavailable -> return error.detail
            is PublishedFileHttpFailure -> return "HTTP ${error.status}"
            is ProtocolException -> return "invalid response"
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

fun Throwable.userVisibleDownloadFailureMessage(): String {
    val detail = transferFailureDetail()
    if (detail.startsWith("HTTP ")) return detail
    // The protocol may wrap an authorization failure. Classify it without copying its text.
    if (generateSequence(this) { it.cause }.any { isSteamAuthorizationFailure(it.message) }) return "Steam access denied"
    return detail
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
