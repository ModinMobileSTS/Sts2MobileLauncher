package top.apricityx.workshop.steam.protocol

import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

class SteamDirectoryClient(
    private val client: OkHttpClient = newDefaultOkHttpClient(),
    private val json: Json = Json { ignoreUnknownKeys = true },
    private val apiBaseUrl: HttpUrl = "https://api.steampowered.com/".toHttpUrl(),
) {
    private var login: SteamLoginCm? = null

    internal constructor(client: OkHttpClient, login: SteamLoginCm) : this(client) {
        this.login = login
    }

    suspend fun loadServers(cellId: UInt = 0u, maxCount: UInt = 20u): List<CmServer> = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(
                apiBaseUrl.newBuilder()
                    .addPathSegments("ISteamDirectory/GetCMListForConnect/v1/")
                    .addQueryParameter("format", "json")
                    .addQueryParameter("cellid", cellId.toString())
                    .addQueryParameter("maxcount", maxCount.toString())
                    .build(),
            )
            .build()

        login?.let { policy ->
            return@withContext policy.discover {
                val payload = client.newCall(request).loginDirectoryBody()
                try {
                    json.decodeFromString<CmDirectoryEnvelope>(payload).response.serverList
                        .mapNotNull { if (it.type == "websockets") it.endpoint else null }
                } catch (_: SerializationException) {
                    throw IOException("Invalid Steam login directory")
                }
            }
        }

        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw SteamProtocolException("Steam directory request failed: ${response.code}")
            }
            val payload = response.body?.string().orEmpty()
            val parsed = json.decodeFromString<CmDirectoryEnvelope>(payload)
            val servers = parsed.response.serverList
                .filter { it.type == "websockets" }
                .map { CmServer(endpoint = it.endpoint, type = it.type) }
                .distinctBy(CmServer::websocketUri)
            SteamNetworkRoutes.current.cm.order(servers, CmServer::endpoint)
        }
    }

    suspend fun loadContentServers(cellId: UInt = 0u, maxCount: UInt = 20u): List<CdnServer> = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(
                apiBaseUrl.newBuilder()
                    .addPathSegments("IContentServerDirectoryService/GetServersForSteamPipe/v1/")
                    .addQueryParameter("cell_id", cellId.toString())
                    .addQueryParameter("max_servers", maxCount.toString())
                    .build(),
            )
            .build()

        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw SteamProtocolException("Steam content directory request failed: ${response.code}")
            }
            val payload = response.body?.string().orEmpty()
            val parsed = json.decodeFromString<ContentServerEnvelope>(payload)
            parsed.response.servers.map {
                CdnServer(
                    type = it.type,
                    sourceId = it.sourceId,
                    cellId = it.cellId ?: cellId.toInt(),
                    load = it.load,
                    weightedLoad = it.weightedLoad,
                    numEntriesInClientList = it.numEntriesInClientList,
                    steamChinaOnly = it.steamChinaOnly,
                    host = it.host,
                    vHost = it.vHost,
                    useAsProxy = it.useAsProxy,
                    proxyRequestPathTemplate = it.proxyRequestPathTemplate,
                    httpsSupport = it.httpsSupport,
                    allowedAppIds = it.allowedAppIds.map(Int::toUInt),
                    priorityClass = it.priorityClass.toUInt(),
                    bypassProxiesOfType = it.bypassProxiesOfType,
                )
            }
        }
    }
}

// Keep cancellation attached until the bounded body has been read, not only until headers arrive.
private suspend fun Call.loginDirectoryBody(): String = suspendCancellableCoroutine { continuation ->
    continuation.invokeOnCancellation { cancel() }
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) {
            continuation.resumeWithException(e)
        }

        override fun onResponse(call: Call, response: Response) {
            try {
                val payload = response.use {
                    if (!it.isSuccessful) throw IOException("Steam login directory unavailable")
                    val source = it.body?.source() ?: throw IOException("Empty Steam login directory")
                    if (source.request(128 * 1024L + 1)) throw IOException("Oversized Steam login directory")
                    source.readUtf8()
                }
                continuation.resume(payload)
            } catch (error: IOException) {
                continuation.resumeWithException(error)
            }
        }
    })
}

@Serializable
private data class CmDirectoryEnvelope(
    val response: CmDirectoryResponse,
)

@Serializable
private data class CmDirectoryResponse(
    @SerialName("serverlist")
    val serverList: List<CmServerDto>,
)

@Serializable
private data class CmServerDto(
    val endpoint: String,
    val type: String,
)

@Serializable
private data class ContentServerEnvelope(
    val response: ContentServerResponse,
)

@Serializable
private data class ContentServerResponse(
    val servers: List<CdnServerDto>,
)

@Serializable
private data class CdnServerDto(
    val type: String,
    @SerialName("source_id")
    val sourceId: Int,
    @SerialName("cell_id")
    val cellId: Int? = null,
    val load: Int = 0,
    @SerialName("weighted_load")
    val weightedLoad: Float = 0f,
    @SerialName("num_entries_in_client_list")
    val numEntriesInClientList: Int = 0,
    @SerialName("steam_china_only")
    val steamChinaOnly: Boolean = false,
    val host: String,
    val vhost: String,
    @SerialName("use_as_proxy")
    val useAsProxy: Boolean = false,
    @SerialName("proxy_request_path_template")
    val proxyRequestPathTemplate: String? = null,
    @SerialName("https_support")
    val httpsSupport: String = "",
    @SerialName("allowed_app_ids")
    val allowedAppIds: List<Int> = emptyList(),
    @SerialName("priority_class")
    val priorityClass: Int = 0,
    @SerialName("bypass_proxies_of_type")
    val bypassProxiesOfType: List<String> = emptyList(),
) {
    val vHost: String get() = vhost
}
