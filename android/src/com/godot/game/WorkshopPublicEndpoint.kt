package com.godot.game

import android.util.JsonReader
import android.util.JsonToken
import java.io.IOException
import java.net.ProtocolException
import okhttp3.FormBody
import okhttp3.Request
import okhttp3.Response
import okio.ByteString.Companion.encodeUtf8

internal class InvalidWorkshopResponse(endpoint: WorkshopPublicEndpoint) : ProtocolException("Invalid Workshop $endpoint response")

/** Only these anonymous reads may be retried after a relay error or a bogus HTTP 200. */
internal enum class WorkshopPublicEndpoint(private val arrayName: String? = null) {
    DETAILS("publishedfiledetails"),
    CM_DIRECTORY("serverlist"),
    CONTENT_DIRECTORY("servers"),
    BROWSE,
    ITEM;

    fun validate(response: Response) {
        // These callers already read the entire document. Keep it in OkHttp's buffer for the
        // caller and inspect it before committing to the route, including body timeouts.
        val source = response.body.source()
        if (source.request(MAX_BYTES + 1)) throw InvalidWorkshopResponse(this)
        val valid = when (this) {
            BROWSE -> browseMarkers.any { source.buffer.indexOf(it) >= 0 }
            ITEM -> itemMarkers.any { source.buffer.indexOf(it) >= 0 }
            else -> try {
                JsonReader(source.peek().inputStream().reader(Charsets.UTF_8)).use(::readEnvelope)
            } catch (_: IOException) {
                // MalformedJsonException can include part of the response. Never propagate it.
                false
            } catch (_: IllegalStateException) {
                false
            }
        }
        if (!valid) throw InvalidWorkshopResponse(this)
    }

    // Skip descriptions and other large fields without building a second response tree.
    private fun readEnvelope(reader: JsonReader): Boolean {
        var valid = false
        reader.fields { name ->
            if (name == "response") reader.fields { key ->
                if (key == arrayName && reader.peek() == JsonToken.BEGIN_ARRAY) {
                    reader.beginArray()
                    while (reader.hasNext()) {
                        if (reader.peek() != JsonToken.BEGIN_OBJECT) return false
                        val usable = readRow(reader)
                        if (!usable && this == DETAILS) return false
                        valid = valid || usable
                    }
                    reader.endArray()
                } else reader.skipValue()
            } else reader.skipValue()
        }
        return valid && reader.peek() == JsonToken.END_DOCUMENT
    }

    private fun readRow(reader: JsonReader): Boolean {
        var result: Int? = null
        var type: String? = null
        var endpoint = false
        var host = false
        var virtualHost = false
        var sourceId = false
        reader.fields { key ->
            when (key) {
                "result" -> result = reader.scalar()?.toIntOrNull()
                "type" -> type = reader.scalar()
                "endpoint" -> endpoint = !reader.scalar().isNullOrBlank()
                "host" -> host = !reader.scalar().isNullOrBlank()
                "source_id" -> sourceId = reader.scalar()?.toIntOrNull() != null
                "vhost" -> virtualHost = !reader.scalar().isNullOrBlank()
                else -> reader.skipValue()
            }
        }
        // Steam per-item errors (private, removed, etc.) are real answers, not route failures.
        return when (this) {
            DETAILS -> result != null
            CM_DIRECTORY -> endpoint && type == "websockets"
            CONTENT_DIRECTORY -> host && virtualHost && sourceId && !type.isNullOrBlank()
            else -> false
        }
    }

    private inline fun JsonReader.fields(read: (String) -> Unit) {
        beginObject()
        while (hasNext()) read(nextName())
        endObject()
    }

    private fun JsonReader.scalar(): String? = when (peek()) {
        JsonToken.NUMBER, JsonToken.STRING -> nextString()
        else -> { skipValue(); null }
    }

    companion object {
        private const val MAX_BYTES = 16L * 1024 * 1024
        private val browseMarkers = listOf("valve-ssr-data", "window.SSR.renderContext", "workshopItem",
            "workshopBrowsePagingInfo", "pagebtn").map { it.encodeUtf8() }
        private val itemMarkers = listOf("workshopItemTitle", "highlightContent").map { it.encodeUtf8() }

        fun of(request: Request): WorkshopPublicEndpoint? {
            val url = request.url
            val path = url.encodedPath
            if (url.host == "api.steampowered.com") {
                return when {
                    path == "/ISteamRemoteStorage/GetPublishedFileDetails/v1/" &&
                        request.method == "POST" && request.body is FormBody -> DETAILS
                    request.method != "GET" -> null
                    path == "/ISteamDirectory/GetCMListForConnect/v1/" -> CM_DIRECTORY
                    path == "/IContentServerDirectoryService/GetServersForSteamPipe/v1/" -> CONTENT_DIRECTORY
                    else -> null
                }
            }
            if (url.host != "steamcommunity.com" || request.method != "GET") return null
            return when {
                path == "/workshop/browse/" || path.startsWith("/profiles/") && path.endsWith("/myworkshopfiles/") -> BROWSE
                path == "/sharedfiles/filedetails/" -> ITEM
                else -> null
            }
        }
    }
}
