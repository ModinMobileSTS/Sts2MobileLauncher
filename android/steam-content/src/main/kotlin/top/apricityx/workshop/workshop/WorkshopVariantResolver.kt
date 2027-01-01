package top.apricityx.workshop.workshop

import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.SerializationException
import top.apricityx.workshop.steam.protocol.SteamAuthenticationException
import top.apricityx.workshop.steam.protocol.SteamPrivateItemException
import top.apricityx.workshop.steam.protocol.SteamProtocolException
import top.apricityx.workshop.steam.protocol.SteamServiceMethodException
import top.apricityx.workshop.steam.protocol.SteamPublishedFileAuthorSnapshot
import top.apricityx.workshop.steam.protocol.SteamPublishedFileChangeLog
import top.apricityx.workshop.steam.protocol.SteamPublishedFileItemInfo

fun interface PublishedFileItemInfoProvider {
    suspend fun getItemInfo(appId: UInt, publishedFileId: ULong): SteamPublishedFileItemInfo?
}

fun interface PublishedFileChangeHistoryProvider {
    suspend fun getChangeHistory(publishedFileId: ULong): List<SteamPublishedFileChangeLog>
}

class WorkshopVariantResolver(
    private val publishedFileResolver: PublishedFileResolver,
    private val itemInfoProvider: PublishedFileItemInfoProvider? = null,
    private val changeHistoryProvider: PublishedFileChangeHistoryProvider? = null,
) {
    suspend fun resolveCandidates(
        appId: UInt,
        publishedFileId: ULong,
        knownDetails: PublishedFileWebApiDetails? = null,
    ): List<WorkshopVariantCandidate> {
        val webApiDetails = knownDetails ?: publishedFileResolver.loadDetails(appId, publishedFileId)
        val title = webApiDetails.title.ifBlank { "Workshop $publishedFileId" }
        val depotId = webApiDetails.depotId(appId)
        val candidates = LinkedHashMap<String, WorkshopVariantCandidate>()

        val itemInfoResult = optionalSnapshot { itemInfoProvider?.getItemInfo(appId, publishedFileId) }
        val itemInfo = itemInfoResult.getOrNull()
        if (itemInfo != null && itemInfo.publishedFileId != publishedFileId) {
            throw WorkshopDownloadException("Steam returned a different Workshop item")
        }
        if (itemInfo != null) {
            itemInfo.authorSnapshots
                .filter { it.manifestId > 0uL }
                .sortedWith(compareByDescending<SteamPublishedFileAuthorSnapshot> { it.timestampEpochSeconds }
                    .thenBy { branchLabel(it.gameBranchMin, it.gameBranchMax) })
                .forEach { snapshot ->
                    val candidate = WorkshopVariantCandidate(
                        branch = branchForSnapshot(snapshot),
                        manifestId = snapshot.manifestId,
                        depotId = depotId,
                        title = title,
                        source = SOURCE_AUTHOR_SNAPSHOT,
                        matchedBranchMin = snapshot.gameBranchMin,
                        matchedBranchMax = snapshot.gameBranchMax,
                        timestampEpochSeconds = snapshot.timestampEpochSeconds,
                        fileSizeBytes = webApiDetails.fileSize,
                    )
                    candidates.putIfAbsent(candidateKey(candidate), candidate)
                }

            if (itemInfo.manifestId > 0uL) {
                val candidate = WorkshopVariantCandidate(
                    branch = "public",
                    manifestId = itemInfo.manifestId,
                    depotId = depotId,
                    title = title,
                    source = SOURCE_CM_MANIFEST_ID,
                    fallbackReason = if (itemInfo.authorSnapshots.isEmpty()) {
                        "cm_get_item_info_returned_no_author_snapshots"
                    } else {
                        "cm_get_item_info_manifest_id_fallback"
                    },
                    timestampEpochSeconds = itemInfo.timeUpdatedEpochSeconds,
                    fileSizeBytes = webApiDetails.fileSize,
                )
                candidates.putIfAbsent(candidateKey(candidate), candidate)
            }
        }

        val changeHistoryResult = if (candidates.values.none { it.source == SOURCE_AUTHOR_SNAPSHOT }) {
            optionalSnapshot { changeHistoryProvider?.getChangeHistory(publishedFileId).orEmpty() }
        } else {
            Result.success(emptyList())
        }
        changeHistoryResult.getOrNull()
            .orEmpty()
            .filter { it.savedSnapshot && it.manifestId > 0uL }
            .sortedWith(compareByDescending<SteamPublishedFileChangeLog> { it.timestampEpochSeconds }
                .thenBy { branchLabel(it.gameBranchMin, it.gameBranchMax) })
            .forEach { change ->
                val candidate = WorkshopVariantCandidate(
                    branch = branchForChangeLog(change),
                    manifestId = change.manifestId,
                    depotId = depotId,
                    title = title,
                    source = SOURCE_CHANGE_HISTORY_SNAPSHOT,
                    matchedBranchMin = change.gameBranchMin,
                    matchedBranchMax = change.gameBranchMax,
                    timestampEpochSeconds = change.timestampEpochSeconds,
                    fileSizeBytes = webApiDetails.fileSize,
                )
                candidates.putIfAbsent(candidateKey(candidate), candidate)
            }

        val cmFailure = itemInfoResult.isFailure || changeHistoryResult.isFailure
        if (webApiDetails.hcontentFile != null && webApiDetails.hcontentFile > 0uL) {
            val fallbackReason = when {
                cmFailure -> "cm_snapshot_lookup_failed"
                itemInfo == null -> "cm_get_item_info_unavailable"
                candidates.isEmpty() -> "no_cm_manifest_candidate"
                else -> "${webApiDetails.manifestSource}_fallback"
            }
            val candidate = WorkshopVariantCandidate(
                branch = "public",
                manifestId = webApiDetails.hcontentFile,
                depotId = depotId,
                title = title,
                source = webApiDetails.manifestSource,
                fallbackReason = fallbackReason,
                fileSizeBytes = webApiDetails.fileSize,
            )
            candidates.putIfAbsent(candidateKey(candidate), candidate)
        }

        if (!webApiDetails.fileUrl.isNullOrBlank()) {
            val fallbackReason = when {
                cmFailure -> "cm_snapshot_lookup_failed"
                else -> "direct_file_url_fallback"
            }
            val candidate = WorkshopVariantCandidate(
                branch = "public",
                manifestId = null,
                depotId = null,
                title = title,
                source = SOURCE_DIRECT_FILE_URL,
                fallbackReason = fallbackReason,
                fileSizeBytes = webApiDetails.fileSize,
            )
            candidates.putIfAbsent(candidateKey(candidate), candidate)
        }

        return candidates.values.sortedWith(
            compareBy<WorkshopVariantCandidate> { sourceRank(it.source) }
                .thenBy { branchSortKey(it.branch) }
                .thenByDescending { it.timestampEpochSeconds }
                .thenBy { it.manifestId?.toString().orEmpty() },
        )
    }

    // Optional network failure may leave the verified default content usable. Steam explicitly
    // denying the item or account is different; never persist service text as a fallback reason.
    private suspend inline fun <T> optionalSnapshot(lookup: () -> T): Result<T> = try {
        currentCoroutineContext().ensureActive()
        Result.success(lookup())
    } catch (error: SteamProtocolException) {
        if (error is SteamAuthenticationException || error is SteamPrivateItemException ||
            error is SteamServiceMethodException && error.resultCode in deniedResults) {
            throw WorkshopDownloadException("Steam Workshop snapshot unavailable for this account")
        }
        snapshotFailure(error)
    } catch (error: IOException) {
        snapshotFailure(error)
    } catch (error: SerializationException) {
        snapshotFailure(error)
    }

    private suspend fun <T> snapshotFailure(error: Exception): Result<T> {
        currentCoroutineContext().ensureActive()
        for (cause in generateSequence<Throwable>(error) { it.cause }) {
            if (cause is CancellationException) throw cause
            if (Thread.currentThread().isInterrupted || cause is InterruptedException ||
                cause is InterruptedIOException && cause !is SocketTimeoutException && cause.message != "timeout" ||
                cause is IOException && cause.message.equals("Canceled", ignoreCase = true)) {
                throw CancellationException("Steam snapshot lookup cancelled")
            }
        }
        return Result.failure(error)
    }

    private fun branchForSnapshot(snapshot: SteamPublishedFileAuthorSnapshot): String =
        branchFromRange(snapshot.gameBranchMin, snapshot.gameBranchMax)

    private fun branchForChangeLog(change: SteamPublishedFileChangeLog): String =
        branchFromRange(change.gameBranchMin, change.gameBranchMax)

    private fun branchFromRange(minBranch: String, maxBranch: String): String {
        val min = normalizeWorkshopBranch(minBranch).takeIf { it != "public" || minBranch.isNotBlank() }
        val max = normalizeWorkshopBranch(maxBranch).takeIf { it != "public" || maxBranch.isNotBlank() }
        return when {
            !min.isNullOrBlank() && min == max -> min
            !min.isNullOrBlank() -> min
            !max.isNullOrBlank() -> max
            else -> "public"
        }
    }

    private fun branchLabel(min: String, max: String): String = listOf(min, max)
        .map { normalizeWorkshopBranch(it) }
        .distinct()
        .joinToString("..")

    private fun candidateKey(candidate: WorkshopVariantCandidate): String = listOf(
        candidate.branch,
        candidate.manifestId?.toString().orEmpty(),
        candidate.source,
        candidate.matchedBranchMin,
        candidate.matchedBranchMax,
    ).joinToString("|")

    private fun sourceRank(source: String): Int = when (source) {
        SOURCE_AUTHOR_SNAPSHOT -> 0
        SOURCE_CHANGE_HISTORY_SNAPSHOT -> 1
        SOURCE_CM_MANIFEST_ID -> 2
        SOURCE_CM_HCONTENT_FILE, SOURCE_WEBAPI_HCONTENT_FILE -> 3
        SOURCE_DIRECT_FILE_URL -> 4
        else -> 9
    }

    private fun branchSortKey(branch: String): Int = when (normalizeWorkshopBranch(branch)) {
        "public" -> 0
        "public-beta" -> 1
        else -> 2
    }

    companion object {
        private val deniedResults = setOf(9, 15, 17, 21, 24, 40)
        const val SOURCE_CM_HCONTENT_FILE = "cm_get_details_hcontent_file"
        const val SOURCE_AUTHOR_SNAPSHOT = "cm_get_item_info_author_snapshot"
        const val SOURCE_CHANGE_HISTORY_SNAPSHOT = "cm_get_change_history_snapshot"
        const val SOURCE_CM_MANIFEST_ID = "cm_get_item_info_manifest_id"
        const val SOURCE_WEBAPI_HCONTENT_FILE = "webapi_hcontent_file"
        const val SOURCE_DIRECT_FILE_URL = "direct_file_url"
    }
}
