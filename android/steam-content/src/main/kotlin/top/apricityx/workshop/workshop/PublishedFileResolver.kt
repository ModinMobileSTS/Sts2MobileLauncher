package top.apricityx.workshop.workshop

import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import top.apricityx.workshop.steam.protocol.SteamPublishedFileDetails
import top.apricityx.workshop.workshop.WorkshopVariantResolver.Companion.SOURCE_CM_HCONTENT_FILE
import top.apricityx.workshop.workshop.WorkshopVariantResolver.Companion.SOURCE_DIRECT_FILE_URL
import top.apricityx.workshop.workshop.WorkshopVariantResolver.Companion.SOURCE_WEBAPI_HCONTENT_FILE

// Carry only a classified reason across the public API boundary, not the original URL or body.
class PublishedFileWebApiUnavailable internal constructor(internal val detail: String) :
    IOException("Steam Workshop details unavailable: $detail")

internal class PublishedFileHttpFailure(val status: Int) : IOException("Steam Workshop detail request failed: HTTP $status")

// Shared by single downloads and batch update checks. Only transport failures are eligible
// for CM. An HTTP denial, an interrupted caller or a valid Steam item error is final.
fun Call.readPublishedFileResponse(): String {
    val response = try {
        execute()
    } catch (error: IOException) {
        throw detailsTransportFailure(error)
    }
    return response.use {
        if (it.code == 408 || it.code == 429 || it.code in 500..599) throw PublishedFileWebApiUnavailable("HTTP ${it.code}")
        if (!it.isSuccessful) throw PublishedFileHttpFailure(it.code)
        val body = try {
            it.body.string()
        } catch (error: IOException) {
            throw detailsTransportFailure(error)
        }
        if (body.firstOrNull { char -> !char.isWhitespace() } != '{') throw PublishedFileWebApiUnavailable("invalid response")
        body
    }
}

private fun Call.detailsTransportFailure(error: IOException): IOException {
    val callTimeout = error is InterruptedIOException && error.message == "timeout"
    if (Thread.currentThread().isInterrupted || error.cause is InterruptedException ||
        !callTimeout && (isCanceled() || error is InterruptedIOException && error !is SocketTimeoutException ||
            error.message.equals("Canceled", ignoreCase = true))) {
        return InterruptedIOException("Steam Workshop detail request cancelled")
    }
    return PublishedFileWebApiUnavailable(error.transferFailureDetail())
}

class PublishedFileResolver(
    private val client: OkHttpClient,
    private val json: Json = Json { ignoreUnknownKeys = true },
    private val baseUrl: HttpUrl = "https://api.steampowered.com/".toHttpUrl(),
    private val language: String? = null,
) {
    suspend fun resolve(
        appId: UInt,
        publishedFileId: ULong,
        branch: String = "public",
        selectedVariant: WorkshopResolvedVariant? = null,
        knownDetails: PublishedFileWebApiDetails? = null,
    ): ResolvedWorkshopItem = withContext(Dispatchers.IO) {
        val details = knownDetails ?: loadDetails(appId, publishedFileId)
        val title = details.title.takeIf(String::isNotBlank) ?: "Workshop $publishedFileId"
        val filename = details.filename.substringAfterLast('/').ifBlank { "${publishedFileId}.bin" }
        val requestedBranch = normalizeWorkshopBranch(selectedVariant?.branch ?: branch)

        selectedVariant?.manifestId?.let { selectedManifestId ->
            val depotId = selectedVariant.depotId ?: details.depotId(appId)
            val resolution = selectedVariant.toResolution(
                requestedBranch = requestedBranch,
                manifestId = selectedManifestId,
                depotId = depotId,
            )
            return@withContext ResolvedWorkshopItem.UgcManifestItem(
                manifestId = selectedManifestId,
                depotId = depotId,
                title = title,
                metadataJson = buildResolutionMetadata(appId, publishedFileId, details, resolution),
                resolution = resolution,
            )
        }

        if (!details.fileUrl.isNullOrBlank()) {
            val resolution = WorkshopItemResolution(
                requestedBranch = requestedBranch,
                source = selectedVariant?.source?.takeIf(String::isNotBlank) ?: SOURCE_DIRECT_FILE_URL,
                fallbackReason = selectedVariant?.fallbackReason.orEmpty(),
            )
            return@withContext ResolvedWorkshopItem.DirectUrlItem(
                fileName = filename,
                fileUrl = details.fileUrl,
                size = details.fileSize,
                title = title,
                metadataJson = buildResolutionMetadata(appId, publishedFileId, details, resolution),
                resolution = resolution,
            )
        }

        if (details.hcontentFile != null && details.hcontentFile > 0uL) {
            val manifestId = details.hcontentFile
            val depotId = details.depotId(appId)
            val resolution = WorkshopItemResolution(
                requestedBranch = requestedBranch,
                manifestId = manifestId,
                depotId = depotId,
                source = selectedVariant?.source?.takeIf(String::isNotBlank) ?: details.manifestSource,
                fallbackReason = selectedVariant?.fallbackReason.orEmpty(),
            )
            return@withContext ResolvedWorkshopItem.UgcManifestItem(
                manifestId = manifestId,
                depotId = depotId,
                title = title,
                metadataJson = buildResolutionMetadata(appId, publishedFileId, details, resolution),
                resolution = resolution,
            )
        }

        throw WorkshopDownloadException("Unable to resolve workshop file_url or hcontent_file")
    }

    suspend fun loadDetails(
        appId: UInt,
        publishedFileId: ULong,
        authenticatedLookup: (suspend () -> SteamPublishedFileDetails?)? = null,
    ): PublishedFileWebApiDetails {
        require(appId > 0u && publishedFileId > 0uL)
        val payload = try {
            withContext(Dispatchers.IO) { requestDetails(appId, publishedFileId) }
        } catch (failure: PublishedFileWebApiUnavailable) {
            currentCoroutineContext().ensureActive()
            if (authenticatedLookup == null || Thread.currentThread().isInterrupted) throw failure
            val row = authenticatedLookup() ?: throw WorkshopDownloadException("Steam did not return workshop details")
            if (row.item.publishedFileId != publishedFileId || row.item.appId != appId) {
                throw WorkshopDownloadException("Steam returned a different Workshop item")
            }
            checkFileType(row.fileType)
            if (row.fileUrl.isNotBlank() && row.fileUrl.toHttpUrlOrNull() == null) {
                throw WorkshopDownloadException("Invalid Steam Workshop file URL")
            }
            return PublishedFileWebApiDetails(
                title = row.item.title,
                filename = row.filename,
                fileUrl = row.fileUrl.takeIf(String::isNotBlank),
                fileSize = row.item.fileSizeBytes.takeIf { it > 0L },
                fileType = row.fileType,
                hcontentFile = row.hcontentFile.takeIf { it > 0uL && row.fileUrl.isBlank() },
                consumerAppId = appId.toLong(),
                timeUpdatedEpochSeconds = row.item.timeUpdatedEpochSeconds,
                fromAuthenticatedCm = true,
            )
        }
        val envelope = try {
            json.decodeFromString<GetPublishedFileDetailsEnvelope>(payload)
        } catch (_: SerializationException) {
            throw WorkshopDownloadException("Invalid Steam Workshop details")
        }
        if (envelope.response.result != null && envelope.response.result != 1) {
            throw WorkshopDownloadException("Steam returned result=${envelope.response.result} for published files")
        }
        val details = envelope.response.publishedFileDetails.singleOrNull()
            ?: throw WorkshopDownloadException("Steam did not return workshop details")
        if (details.result != 1) {
            throw WorkshopDownloadException("Steam returned result=${details.result} for published file")
        }
        if (details.visibility == 2 || details.banned?.content?.let { it != "0" && it != "false" } == true) {
            throw WorkshopDownloadException("Steam Workshop item is unavailable")
        }
        if (details.id != null && details.id != publishedFileId ||
            details.consumerAppId != null && details.consumerAppId != appId.toLong() ||
            details.consumerAppIdAlias != null && details.consumerAppIdAlias != appId.toLong()) {
            throw WorkshopDownloadException("Steam returned a different Workshop item")
        }
        val fileType = details.fileType ?: WORKSHOP_FILE_TYPE_COMMUNITY
        checkFileType(fileType)
        return PublishedFileWebApiDetails(
            title = details.title,
            filename = details.filename,
            fileUrl = details.fileUrl,
            fileSize = details.fileSize,
            fileType = fileType,
            hcontentFile = details.hcontentFile,
            consumerAppId = details.consumerAppId ?: details.consumerAppIdAlias,
            timeUpdatedEpochSeconds = details.timeUpdated.coerceAtLeast(0L),
        )
    }

    private fun checkFileType(fileType: Int) {
        if (fileType == WORKSHOP_FILE_TYPE_COLLECTION) throw WorkshopDownloadException("Workshop collections are not supported")
        if (fileType !in supportedFileTypes) throw WorkshopDownloadException("Unsupported workshop file type: $fileType")
    }

    private suspend fun requestDetails(appId: UInt, publishedFileId: ULong): String {
        val requestBody = FormBody.Builder()
            .add("itemcount", "1")
            .add("publishedfileids[0]", publishedFileId.toString())
            .add("includechildren", "true")
            .add("appid", appId.toString())
            .apply {
                language?.takeIf(String::isNotBlank)?.let { add("language", it) }
            }
            .build()

        val request = Request.Builder()
            .url(baseUrl.newBuilder().addPathSegments("ISteamRemoteStorage/GetPublishedFileDetails/v1/").build())
            .post(requestBody)
            .build()

        val call = client.newCall(request)
        return suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { call.cancel() }
            try {
                continuation.resume(call.readPublishedFileResponse())
            } catch (failure: IOException) {
                continuation.resumeWithException(failure)
            }
        }
    }

    private fun buildResolutionMetadata(
        appId: UInt,
        publishedFileId: ULong,
        details: PublishedFileWebApiDetails,
        resolution: WorkshopItemResolution,
    ): String {
        val metadata = buildJsonObject {
            put("schema", 2)
            put("published_file_id", publishedFileId.toString())
            put("app_id", appId.toString())
            put("requested_branch", resolution.requestedBranch)
            put("resolution_source", resolution.source)
            put("resolved_manifest_id", resolution.manifestId?.toString().orEmpty())
            put("resolved_depot_id", resolution.depotId?.toString().orEmpty())
            put("matched_branch_min", resolution.matchedBranchMin)
            put("matched_branch_max", resolution.matchedBranchMax)
            put("fallback_reason", resolution.fallbackReason)
            put("snapshot_timestamp", resolution.timestampEpochSeconds)
            put("time_updated", details.timeUpdatedEpochSeconds)
            if (!details.fromAuthenticatedCm) {
                put("webapi_hcontent_file", details.hcontentFile?.toString().orEmpty())
                put("webapi_consumer_app_id", details.consumerAppId?.toString().orEmpty())
            }
        }
        return json.encodeToString(metadata)
    }

    private fun WorkshopResolvedVariant.toResolution(
        requestedBranch: String,
        manifestId: ULong?,
        depotId: UInt?,
    ): WorkshopItemResolution = WorkshopItemResolution(
        requestedBranch = requestedBranch,
        matchedBranchMin = matchedBranchMin,
        matchedBranchMax = matchedBranchMax,
        manifestId = manifestId,
        depotId = depotId,
        source = source,
        fallbackReason = fallbackReason,
        timestampEpochSeconds = timestampEpochSeconds,
    )

    private companion object {
        const val WORKSHOP_FILE_TYPE_COMMUNITY = 0
        const val WORKSHOP_FILE_TYPE_COLLECTION = 2
        val supportedFileTypes = setOf(0, 3, 5, 10, 11, 12)
    }
}

data class PublishedFileWebApiDetails(
    val title: String,
    val filename: String,
    val fileUrl: String?,
    val fileSize: Long?,
    val fileType: Int,
    val hcontentFile: ULong?,
    val consumerAppId: Long?,
    val timeUpdatedEpochSeconds: Long = 0L,
    val fromAuthenticatedCm: Boolean = false,
) {
    internal val manifestSource get() = if (fromAuthenticatedCm) SOURCE_CM_HCONTENT_FILE else SOURCE_WEBAPI_HCONTENT_FILE
    override fun toString(): String = "PublishedFileWebApiDetails(redacted)"
    fun depotId(fallbackAppId: UInt): UInt = (consumerAppId?.takeIf { it > 0 } ?: fallbackAppId.toLong()).toUInt()
}

fun normalizeWorkshopBranch(branch: String?): String {
    val normalized = branch?.trim().orEmpty()
    return if (normalized.isEmpty()) "public" else normalized
}

@Serializable
private data class GetPublishedFileDetailsEnvelope(
    val response: GetPublishedFileDetailsResponse,
)

@Serializable
private data class GetPublishedFileDetailsResponse(
    val result: Int? = null,
    @SerialName("publishedfiledetails")
    val publishedFileDetails: List<PublishedFileDetailsDto> = emptyList(),
)

@Serializable
private data class PublishedFileDetailsDto(
    val result: Int = 0,
    @SerialName("publishedfileid")
    val id: ULong? = null,
    val visibility: Int? = null,
    val banned: JsonPrimitive? = null,
    @SerialName("time_updated")
    val timeUpdated: Long = 0L,
    @SerialName("consumer_appid")
    val consumerAppIdAlias: Long? = null,
    val title: String = "",
    val filename: String = "",
    @SerialName("file_url")
    val fileUrl: String? = null,
    @SerialName("file_size")
    val fileSize: Long? = null,
    @SerialName("file_type")
    val fileType: Int? = null,
    @SerialName("hcontent_file")
    val hcontentFile: ULong? = null,
    @SerialName("consumer_app_id")
    val consumerAppId: Long? = null,
)
