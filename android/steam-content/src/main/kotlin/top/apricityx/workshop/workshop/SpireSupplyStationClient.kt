package top.apricityx.workshop.workshop

import java.io.IOException
import java.io.InterruptedIOException
import java.net.UnknownHostException
import java.time.DateTimeException
import java.time.Instant
import java.util.Base64
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import top.apricityx.workshop.steam.protocol.CdnAuthToken
import top.apricityx.workshop.steam.protocol.CdnServer
import top.apricityx.workshop.workshop.StationRequestFailure.Reason
import top.apricityx.workshop.workshop.StationRequestFailure.Stage

/** Only these messages may leave the station API boundary. Never attach a raw response or cause. */
internal class StationRequestFailure(
    val stage: Stage,
    reason: Reason = Reason.INVALID_RESPONSE,
    val status: Int? = null,
) : IOException("$stage: ${if (status != null) "HTTP $status" else reason.label}") {
    enum class Stage { Versions, Descriptor, Token }

    enum class Reason(val label: String) {
        INVALID_RESPONSE("invalid response"),
        TOO_LARGE("response too large"),
        TIMEOUT("timeout"),
        DNS("DNS failure"),
        TLS("TLS failure"),
        NETWORK("network error"),
        ITEM("item mismatch"),
        BRANCH("branch mismatch"),
        CONTENT("content changed"),
        ORIGIN("origin mismatch"),
        EXPIRED("authorization expired"),
    }
}

/** The caller must restart its candidate loop, including manifest parsing, on the new list. */
internal class StationEndpointsChanged : IOException("Supply station CDN endpoints changed")

/** Native client for the public download protocol; never receives Steam account credentials. */
class SpireSupplyStationClient(private val client: OkHttpClient, metadataClient: OkHttpClient = client) {
    private val apiClient =
        metadataClient.newBuilder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .callTimeout(30, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun loadBranchOptions(appId: UInt, publishedFileId: ULong): List<WorkshopVariantCandidate> {
        val url = itemUrl("/api/workshop/versions", appId, publishedFileId).build()
        val versions = requestJson(Stage.Versions, url) { json.decodeFromString<BranchVersions>(it) }
        if (!versions.enabled) {
            return DEFAULT_FALLBACK_BRANCHES.map { branch ->
                WorkshopVariantCandidate(
                    branch = branch,
                    manifestId = null,
                    depotId = null,
                    title = "",
                    source = SOURCE,
                    fallbackReason = "no_branch_specific_snapshot_for_branch=$branch; using_station_default_content",
                )
            }
        }
        return versions.choices.mapNotNull { choice ->
            if (choice.status != "MATCH" || choice.gameBranch.isBlank() || choice.gameBranch == LEGACY_DEFAULT_BRANCH) {
                return@mapNotNull null
            }
            WorkshopVariantCandidate(
                branch = choice.gameBranch,
                manifestId = choice.manifestId?.toULongOrNull(),
                depotId = null,
                title = "",
                source = SOURCE,
                matchedBranchMin = choice.minBranch.orEmpty(),
                matchedBranchMax = choice.maxBranch.orEmpty(),
                timestampEpochSeconds = choice.publishedAt?.let {
                    runCatching { Instant.parse(it).epochSecond }.getOrNull()
                } ?: 0L,
            )
        }
    }

    internal suspend fun resolve(request: WorkshopDownloadRequest): Download {
        val initial = loadDescriptor(request)
        val refreshed = !initial.expiresAt.isAfter(Instant.now())
        val active = if (refreshed) loadDescriptor(request, initial) else initial
        return Download(request, active, refreshed)
    }

    internal class AuthorizedEndpoint(val server: CdnServer, val query: String?)

    /** A refresh replaces even same-host server instances and their host-scoped token cache. */
    internal inner class Authorization(val descriptor: Descriptor) {
        val expiresAt: Instant = Instant.parse(descriptor.expiresAt)
        val endpoints = descriptor.endpoints.associate { endpoint ->
            val host = checkedOrigin(endpoint.origin).host
            host to AuthorizedEndpoint(toServer(host), endpoint.query?.let(::checkedQuery))
        }
        val servers = endpoints.values.map { it.server }
        val tokens = SteamCdnAuthTokenCache()
        val depotKey: ByteArray?
        val directUrl: HttpUrl?

        init {
            when (descriptor.mode) {
                "UGC" -> {
                    require(servers.isNotEmpty() && descriptor.requestCode?.toULongOrNull() != null)
                    require(descriptor.manifestId?.toULongOrNull() != null && descriptor.depotId != null)
                    depotKey = Base64.getDecoder().decode(requireNotNull(descriptor.depotKeyBase64))
                    require(depotKey.size == 32)
                    directUrl = null
                }
                "DIRECT" -> {
                    // Fragments never reach the server and do not constitute a new authorization.
                    directUrl = requireNotNull(descriptor.directUrl).toHttpUrl().newBuilder().fragment(null).build()
                    require(directUrl.isHttps && directUrl.username.isEmpty() && directUrl.password.isEmpty())
                    depotKey = null
                }
                else -> throw StationRequestFailure(Stage.Descriptor)
            }
        }
    }

    internal inner class Download(
        private val request: WorkshopDownloadRequest,
        initial: Authorization,
        private var refreshed: Boolean,
    ) {
        @Volatile private var current = initial
        private val refreshLock = Mutex()
        private var refreshFailure: StationRequestFailure? = null
        private val transport = SteamCdnTransport.shared(client, supplyStation = true)
        val item: ResolvedWorkshopItem
        val directContentIdentity: String?

        init {
            val original = initial.descriptor
            val selected = request.selectedVariant?.takeIf { it.source == SOURCE }
            val resolution =
                WorkshopItemResolution(
                    requestedBranch = request.branch,
                    matchedBranchMin = selected?.matchedBranchMin.orEmpty(),
                    matchedBranchMax = selected?.matchedBranchMax.orEmpty(),
                    manifestId = original.manifestId?.toULongOrNull(),
                    depotId = original.depotId,
                    source = SOURCE,
                    fallbackReason = if (request.branch == LEGACY_DEFAULT_BRANCH) {
                        "site_default_content; game_branch_not_verified"
                    } else selected?.fallbackReason.orEmpty(),
                )
            // Persist identity only, never the key, request code, signed URLs or CDN tokens.
            val metadata =
                buildJsonObject {
                        put("source", SOURCE)
                        put("appId", request.appId.toLong())
                        put("publishedFileId", request.publishedFileId.toString())
                        put("contentVersion", original.contentVersion)
                        put("branch", request.branch)
                        put("manifestId", original.manifestId)
                        put("depotId", original.depotId?.toLong())
                    }
                    .toString()
            // The station content version, not the rotating URL, binds resumable bytes. Include
            // the optional version pin in the local digest without persisting it in metadata.
            directContentIdentity = if (original.mode == "DIRECT" && original.contentVersion.isNotBlank()) {
                "$metadata:${original.versionId.orEmpty()}"
            } else null
            item =
                when (original.mode) {
                    "UGC" -> {
                        ResolvedWorkshopItem.UgcManifestItem(
                            original.manifestId!!.toULong(),
                            original.depotId!!,
                            original.title,
                            metadata,
                            resolution,
                        )
                    }
                    "DIRECT" -> {
                        ResolvedWorkshopItem.DirectUrlItem(
                            original.fileName,
                            initial.directUrl.toString(),
                            original.fileSizeBytes,
                            original.title,
                            metadata,
                            resolution,
                        )
                    }
                    else -> error("Unsupported supply station download mode")
                }
        }

        suspend fun downloadDirect(
            downloader: DirectWorkshopDownloader,
            emit: suspend (DownloadEvent) -> Unit,
            log: suspend (String) -> Unit,
        ) {
            downloader.downloadAuthorized(
                request, item as ResolvedWorkshopItem.DirectUrlItem, emit, log,
                allowResume = directContentIdentity != null,
            ) { denial ->
                // DIRECT is single-writer. A denial spends the same one-refresh budget as
                // an expired initial descriptor; never replay an unchanged rejected URL.
                if (refreshed) throw denial
                refreshed = true
                val replacement = loadDescriptor(request, current)
                if (replacement.directUrl == current.directUrl) throw denial
                current = replacement
                requireNotNull(replacement.directUrl)
            }
        }

        suspend fun downloadUgc(
            downloader: UgcWorkshopDownloader,
            emit: suspend (DownloadEvent) -> Unit,
            log: suspend (String) -> Unit,
        ) {
            val ugc = item as ResolvedWorkshopItem.UgcManifestItem
            val active = current
            downloader.downloadAuthorized(
                request = request,
                item = ugc,
                servers = active.servers,
                depotKey = active.depotKey,
                manifestRequestCode = active.descriptor.requestCode!!.toULong(),
                serverRanker = { transport.rankServers(current.servers) },
                fetchBytes = ::fetchBytes,
                emit = emit,
                log = log,
            )
        }

        private suspend fun activeAuthorization(): Authorization = refreshLock.withLock {
            refreshFailure?.let { throw it }
            current
        }

        // One rejection-driven refresh per download, shared by all candidates and workers.
        // A genuine expiry during a long transfer can still renew the authorization.
        private suspend fun refreshDescriptor(observed: Authorization, denial: WorkshopDownloadException? = null): Nothing =
            refreshLock.withLock {
                refreshFailure?.let { throw it }
                if (current !== observed) throw StationEndpointsChanged()
                if (denial != null && refreshed) throw denial
                current = try {
                    loadDescriptor(request, observed)
                } catch (failure: StationRequestFailure) {
                    refreshFailure = failure
                    throw failure
                }
                refreshed = true
                throw StationEndpointsChanged()
            }

        private suspend fun fetchBytes(server: CdnServer, path: String, expectedLength: Long?): ByteArray {
            val active = activeAuthorization()
            val endpoint = active.endpoints[server.host]
            if (endpoint == null || endpoint.server !== server) throw StationEndpointsChanged()
            if (!active.expiresAt.isAfter(Instant.now())) refreshDescriptor(active)
            val descriptor = active.descriptor
            val actualPath = if (path.startsWith("depot/${descriptor.depotId}/manifest/")) {
                "depot/${descriptor.depotId}/manifest/${descriptor.manifestId}/5/${descriptor.requestCode}"
            } else path
            try {
                return transport.requestBytes(
                    server = server,
                    path = actualPath,
                    query = active.tokens.cached(server.host) ?: endpoint.query,
                    proxyServer = null,
                    expectedLength = expectedLength,
                    resolveRejectedAuthToken = { host, rejected -> resolveToken(active, host, rejected) },
                )
            } catch (error: WorkshopDownloadException) {
                if (current !== active) throw StationEndpointsChanged()
                val status = when (val cause = error.cause) {
                    is CdnHttpFailure -> cause.status
                    is StationRequestFailure -> cause.status.takeIf { cause.stage == Stage.Token }
                    else -> null
                }
                if (status != 401 && status != 403) throw error
                refreshDescriptor(active, error)
            }
        }

        private suspend fun resolveToken(active: Authorization, host: String, rejected: String?): String {
            val token = active.tokens.resolve(host, rejected) {
                if (activeAuthorization() !== active) throw StationEndpointsChanged()
                val url = browserApiUrl("cdn/token", request, active.descriptor.versionId)
                    .addQueryParameter("host", host)
                    .apply { if (rejected != null) addQueryParameter("refresh", "true") }
                    .build()
                requestJson(Stage.Token, url) { body ->
                    val response = json.decodeFromString<Token>(body)
                    val origin = checkedOrigin(response.origin)
                    if (origin.host != host) throw StationRequestFailure(Stage.Token, Reason.ORIGIN)
                    val query = requireNotNull(checkedQuery(response.query))
                    val expiration = origin.newBuilder().encodedQuery(query).build()
                        .queryParameter("expiration_time")?.toLong()?.let(Instant::ofEpochSecond)
                        ?: Instant.now().plusSeconds(300)
                    if (!expiration.isAfter(Instant.now())) throw StationRequestFailure(Stage.Token, Reason.EXPIRED)
                    CdnAuthToken(query, expiration)
                }
            }
            if (activeAuthorization() !== active) throw StationEndpointsChanged()
            return token
        }
    }

    private suspend fun loadDescriptor(request: WorkshopDownloadRequest, previous: Authorization? = null): Authorization {
        val original = previous?.descriptor
        val url = browserApiUrl("descriptor", request, original?.versionId)
            .apply { if (previous != null) addQueryParameter("refresh", "true") }
            .build()
        return requestJson(Stage.Descriptor, url) { body ->
            val descriptor = json.decodeFromString<Descriptor>(body)
            if (descriptor.appId != request.appId || descriptor.publishedFileId.toULongOrNull() != request.publishedFileId) {
                throw StationRequestFailure(Stage.Descriptor, Reason.ITEM)
            }
            if (descriptor.gameBranch != request.gameBranch()) {
                throw StationRequestFailure(Stage.Descriptor, Reason.BRANCH)
            }
            val selectedManifest = request.selectedVariant?.takeIf { it.source == SOURCE }?.manifestId
            if (selectedManifest != null && descriptor.manifestId?.toULongOrNull() != selectedManifest) {
                throw StationRequestFailure(Stage.Descriptor, Reason.CONTENT)
            }
            if (original != null && (descriptor.mode != original.mode ||
                    descriptor.manifestId != original.manifestId || descriptor.depotId != original.depotId ||
                    descriptor.contentVersion != original.contentVersion || descriptor.versionId != original.versionId ||
                    descriptor.depotKeyBase64 != original.depotKeyBase64 ||
                    (original.mode == "DIRECT" && (descriptor.fileName != original.fileName ||
                        descriptor.fileSizeBytes != original.fileSizeBytes)))) {
                throw StationRequestFailure(Stage.Descriptor, Reason.CONTENT)
            }
            val active = Authorization(descriptor)
            if (previous != null && !active.expiresAt.isAfter(Instant.now())) {
                throw StationRequestFailure(Stage.Descriptor, Reason.EXPIRED)
            }
            active
        }
    }

    private fun WorkshopDownloadRequest.gameBranch(): String? = branch.takeUnless { it == LEGACY_DEFAULT_BRANCH }

    private fun browserApiUrl(path: String, request: WorkshopDownloadRequest, versionId: String?): HttpUrl.Builder =
        itemUrl("/api/downloads/browser/$path", request.appId, request.publishedFileId).apply {
            request.gameBranch()?.let { addQueryParameter("gameBranch", it) }
            // Pin only an identity resolved by the station for this branch; versionId overrides branch matching.
            versionId?.let { addQueryParameter("versionId", it) }
        }

    private fun itemUrl(path: String, appId: UInt, publishedFileId: ULong): HttpUrl.Builder =
        "$BASE_URL$path"
            .toHttpUrl()
            .newBuilder()
            .addQueryParameter("appId", appId.toString())
            .addQueryParameter("publishedFileId", publishedFileId.toString())

    private suspend inline fun <T> requestJson(stage: Stage, url: HttpUrl, decode: (String) -> T): T = try {
        decode(getJson(stage, url))
    } catch (failure: StationRequestFailure) {
        throw failure
    } catch (error: IOException) {
        val reason = when (error) {
            is InterruptedIOException -> Reason.TIMEOUT
            is UnknownHostException -> Reason.DNS
            is SSLException -> Reason.TLS
            else -> Reason.NETWORK
        }
        throw StationRequestFailure(stage, reason)
    } catch (_: IllegalArgumentException) {
        // Includes JSON decoding, malformed URLs, numbers and Base64.
        throw StationRequestFailure(stage)
    } catch (_: DateTimeException) {
        throw StationRequestFailure(stage)
    }

    private suspend fun getJson(stage: Stage, url: HttpUrl): String =
        suspendCancellableCoroutine { continuation ->
            val call = apiClient.newCall(Request.Builder().url(url).build())
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(
                object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        if (!continuation.isCancelled) continuation.resumeWithException(e)
                    }

                    override fun onResponse(call: Call, response: Response) {
                        try {
                            val text =
                                response.use {
                                    if (!it.isSuccessful)
                                        throw StationRequestFailure(stage, status = it.code)
                                    val source = requireNotNull(it.body).source()
                                    if (source.request(MAX_JSON_BYTES + 1)) {
                                        throw StationRequestFailure(stage, Reason.TOO_LARGE)
                                    }
                                    source.readUtf8()
                                }
                            if (!continuation.isCancelled) continuation.resume(text)
                        } catch (error: Exception) {
                            if (!continuation.isCancelled) continuation.resumeWithException(error)
                        }
                    }
                }
            )
        }

    private fun checkedQuery(value: String): String? {
        require('\r' !in value && '\n' !in value)
        val query = value.trim().removePrefix("?").trim()
        require(!query.startsWith('?'))
        return query.takeIf(String::isNotEmpty)
    }

    private fun checkedOrigin(value: String): HttpUrl =
        value.toHttpUrl().let { origin ->
            require(
                origin.port == (if (origin.isHttps) 443 else 80) &&
                    origin.username.isEmpty() &&
                    origin.password.isEmpty() &&
                    origin.encodedPath == "/" &&
                    origin.query == null &&
                    origin.fragment == null
            ) {
                "Invalid supply station CDN origin"
            }
            // The station can advertise HTTP origins; authorization and content still use TLS.
            if (origin.isHttps) origin else origin.newBuilder().scheme("https").port(443).build()
        }

    private fun toServer(host: String): CdnServer {
        return CdnServer(
            "CDN",
            0,
            0,
            0,
            0f,
            1,
            false,
            host,
            host,
            false,
            null,
            "mandatory",
            emptyList(),
            0u,
        )
    }

    @Serializable
    private data class BranchVersions(val enabled: Boolean, val choices: List<BranchChoice> = emptyList())

    @Serializable
    private data class BranchChoice(
        val gameBranch: String,
        val status: String,
        val manifestId: String? = null,
        val publishedAt: String? = null,
        val minBranch: String? = null,
        val maxBranch: String? = null,
    )

    @Serializable
    internal data class Descriptor(
        val mode: String,
        val appId: UInt,
        val publishedFileId: String,
        val title: String,
        val fileName: String,
        val fileSizeBytes: Long? = null,
        val contentVersion: String,
        val gameBranch: String? = null,
        val versionId: String? = null,
        val directUrl: String? = null,
        val manifestId: String? = null,
        val depotId: UInt? = null,
        val requestCode: String? = null,
        val endpoints: List<Endpoint> = emptyList(),
        val depotKeyBase64: String? = null,
        val expiresAt: String,
    )

    @Serializable internal data class Endpoint(val origin: String, val query: String? = null)

    @Serializable private data class Token(val origin: String, val query: String)

    companion object {
        const val BASE_URL = "https://workshop.apricityx.top"
        const val SOURCE = "spire_supply_station"
        // Installed records made before branch matching retain their original namespace.
        const val LEGACY_DEFAULT_BRANCH = "supply-station-default"
        private val DEFAULT_FALLBACK_BRANCHES = listOf("public", "public-beta")
        private const val MAX_JSON_BYTES = 1024L * 1024L
    }
}
