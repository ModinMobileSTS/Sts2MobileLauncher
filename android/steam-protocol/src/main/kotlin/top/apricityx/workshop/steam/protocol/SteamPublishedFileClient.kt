package top.apricityx.workshop.steam.protocol

import java.io.IOException
import kotlinx.coroutines.withTimeoutOrNull
import top.apricityx.workshop.steam.proto.CPlayer_GetPlayerLinkDetails_Request
import top.apricityx.workshop.steam.proto.CPlayer_GetPlayerLinkDetails_Response
import top.apricityx.workshop.steam.proto.CPublishedFile_GetChangeHistory_Request
import top.apricityx.workshop.steam.proto.CPublishedFile_GetChangeHistory_Response
import top.apricityx.workshop.steam.proto.CPublishedFile_GetUserFiles_Request
import top.apricityx.workshop.steam.proto.CPublishedFile_GetUserFiles_Response
import top.apricityx.workshop.steam.proto.CPublishedFile_GetItemInfo_Request
import top.apricityx.workshop.steam.proto.CPublishedFile_GetItemInfo_Response
import top.apricityx.workshop.steam.proto.CPublishedFile_QueryFiles_Request
import top.apricityx.workshop.steam.proto.CPublishedFile_QueryFiles_Response
import top.apricityx.workshop.steam.proto.EPublishedFileRevision
import top.apricityx.workshop.steam.proto.PublishedFileDetails

data class SteamPublishedFileQuery(
    val appId: UInt,
    val searchText: String,
    val page: Int = 1,
    val pageSize: Int = 30,
    val queryType: Int = STEAM_PUBLISHED_FILE_QUERY_TYPE_RANKED_BY_TEXT_SEARCH,
    val language: Int = STEAM_LANGUAGE_SIMPLIFIED_CHINESE,
)

data class SteamPublishedFileQueryResult(
    val total: Int,
    val items: List<SteamPublishedFileItem>,
    val nextCursor: String? = null,
)

data class SteamPublishedFileItem(
    val publishedFileId: ULong,
    val appId: UInt,
    val title: String,
    val description: String,
    val previewUrl: String,
    val creatorSteamId: Long,
    val fileSizeBytes: Long,
    val subscriptions: Int,
    val lifetimeSubscriptions: Int,
    val views: Int,
    val timeCreatedEpochSeconds: Long,
    val timeUpdatedEpochSeconds: Long,
    val authorName: String = "",
    val tags: List<String> = emptyList(),
    val metadata: String = "",
    val keyValueTags: Map<String, String> = emptyMap(),
)

data class SteamPublishedFileItemInfo(
    val publishedFileId: ULong,
    val timeUpdatedEpochSeconds: Long,
    val manifestId: ULong,
    val revision: Int,
    val authorSnapshots: List<SteamPublishedFileAuthorSnapshot>,
)

data class SteamPublishedFileAuthorSnapshot(
    val timestampEpochSeconds: Long,
    val gameBranchMin: String,
    val gameBranchMax: String,
    val manifestId: ULong,
)

data class SteamPublishedFileChangeLog(
    val timestampEpochSeconds: Long,
    val savedSnapshot: Boolean,
    val gameBranchMin: String,
    val gameBranchMax: String,
    val manifestId: ULong,
)

class SteamPublishedFileClient(
    private val directoryClient: SteamDirectoryClient,
    private val sessionFactory: () -> SteamCmSession,
) {
    suspend fun queryFiles(
        account: SteamAccountSession,
        query: SteamPublishedFileQuery,
    ): SteamPublishedFileQueryResult {
        val cmServers = directoryClient.loadServers()
        return sessionFactory().use { session ->
            try {
                session.connectWithRefreshToken(cmServers, account)
                val response = session.callServiceMethod(
                    methodName = "PublishedFile.QueryFiles#1",
                    request = CPublishedFile_QueryFiles_Request.newBuilder()
                        .setQueryType(query.queryType)
                        .setPage(query.page.coerceAtLeast(1))
                        .setNumperpage(query.pageSize.coerceIn(1, 50))
                        .setAppid(query.appId.toInt())
                        .setSearchText(query.searchText)
                        .setLanguage(query.language)
                        .setReturnDetails(true)
                        .setReturnTags(true)
                        .setReturnKvTags(true)
                        .setReturnMetadata(true)
                        .setReturnShortDescription(false)
                        .setStripDescriptionBbcode(true)
                        .build(),
                    parser = CPublishedFile_QueryFiles_Response.parser(),
                )
                SteamPublishedFileQueryResult(
                    total = response.total,
                    items = session.publishedItems(response.publishedfiledetailsList),
                    nextCursor = response.nextCursor.takeIf(String::isNotBlank),
                )
            } catch (error: Throwable) {
                throw when (error) {
                    is SteamProtocolException -> error
                    else -> SteamProtocolException("Failed to query Steam published files", error)
                }
            }
        }
    }

    suspend fun querySubscriptions(
        account: SteamAccountSession,
        appId: UInt,
        page: Int,
        pageSize: Int,
        language: Int = STEAM_LANGUAGE_SIMPLIFIED_CHINESE,
    ): SteamPublishedFileQueryResult {
        val cmServers = directoryClient.loadServers()
        return sessionFactory().use { session ->
            session.connectWithRefreshToken(cmServers, account)
            val response = session.callServiceMethod(
                methodName = "PublishedFile.GetUserFiles#1",
                request = CPublishedFile_GetUserFiles_Request.newBuilder()
                    .setSteamid(account.steamId)
                    .setAppid(appId.toInt())
                    .setType("mysubscriptions")
                    .setPage(page.coerceAtLeast(1))
                    .setNumperpage(pageSize.coerceIn(1, 50))
                    .setSortmethod("subscriptiondate")
                    .setLanguage(language)
                    .setReturnTags(true)
                    .setReturnKvTags(true)
                    .setReturnMetadata(true)
                    .setReturnShortDescription(false)
                    .setStripDescriptionBbcode(true)
                    .build(),
                parser = CPublishedFile_GetUserFiles_Response.parser(),
            )
            SteamPublishedFileQueryResult(
                total = response.total,
                items = session.publishedItems(response.publishedfiledetailsList),
            )
        }
    }

    suspend fun getItemInfo(
        account: SteamAccountSession?,
        appId: UInt,
        publishedFileIds: List<ULong>,
        desiredRevision: EPublishedFileRevision = EPublishedFileRevision.k_EPublishedFileRevision_AuthorSnapshot,
    ): List<SteamPublishedFileItemInfo> {
        val ids = publishedFileIds
            .filter { it > 0uL }
            .distinct()
            .take(100)
        if (ids.isEmpty()) {
            return emptyList()
        }
        val cmServers = directoryClient.loadServers()
        return sessionFactory().use { session ->
            try {
                if (account != null && account.steamId > 0L && account.refreshToken.isNotBlank()) {
                    session.connectWithRefreshToken(cmServers, account)
                } else {
                    session.connectAnonymous(cmServers)
                }
                val request = CPublishedFile_GetItemInfo_Request.newBuilder()
                    .setAppid(appId.toInt())
                    .setDesiredRevision(desiredRevision)
                    .apply {
                        ids.forEach { id ->
                            addWorkshopItems(
                                CPublishedFile_GetItemInfo_Request.WorkshopItem.newBuilder()
                                    .setPublishedFileId(id.toLong())
                                    .setDesiredRevision(desiredRevision)
                                    .build(),
                            )
                        }
                    }
                    .build()
                val response = session.callServiceMethod(
                    methodName = "PublishedFile.GetItemInfo#1",
                    request = request,
                    parser = CPublishedFile_GetItemInfo_Response.parser(),
                )
                response.workshopItemsList.mapNotNull(::toPublishedFileItemInfo)
            } catch (error: Throwable) {
                throw when (error) {
                    is SteamProtocolException -> error
                    else -> SteamProtocolException("Failed to get Steam published file item info", error)
                }
            }
        }
    }

    private fun toPublishedFileItemInfo(
        item: CPublishedFile_GetItemInfo_Response.WorkshopItemInfo,
    ): SteamPublishedFileItemInfo? =
        item.publishedFileId.takeIf { it > 0L }?.toULong()?.let { publishedFileId ->
            SteamPublishedFileItemInfo(
                publishedFileId = publishedFileId,
                timeUpdatedEpochSeconds = item.timeUpdated.toLong(),
                manifestId = item.manifestId.toULong(),
                revision = item.revision.number,
                authorSnapshots = item.authorSnapshotsList.mapNotNull { snapshot ->
                    snapshot.manifestId.toULong().takeIf { it > 0uL }?.let { manifestId ->
                        SteamPublishedFileAuthorSnapshot(
                            timestampEpochSeconds = snapshot.timestamp.toLong(),
                            gameBranchMin = snapshot.gameBranchMin,
                            gameBranchMax = snapshot.gameBranchMax,
                            manifestId = manifestId,
                        )
                    }
                },
            )
        }

    suspend fun getChangeHistory(
        account: SteamAccountSession?,
        publishedFileId: ULong,
        count: Int = 50,
        language: Int = STEAM_LANGUAGE_SIMPLIFIED_CHINESE,
    ): List<SteamPublishedFileChangeLog> {
        if (publishedFileId <= 0uL) {
            return emptyList()
        }
        val cmServers = directoryClient.loadServers()
        return sessionFactory().use { session ->
            try {
                if (account != null && account.steamId > 0L && account.refreshToken.isNotBlank()) {
                    session.connectWithRefreshToken(cmServers, account)
                } else {
                    session.connectAnonymous(cmServers)
                }
                val request = CPublishedFile_GetChangeHistory_Request.newBuilder()
                    .setPublishedfileid(publishedFileId.toLong())
                    .setStartindex(0)
                    .setCount(count.coerceIn(1, 100))
                    .setLanguage(language)
                    .build()
                val response = session.callServiceMethod(
                    methodName = "PublishedFile.GetChangeHistory#1",
                    request = request,
                    parser = CPublishedFile_GetChangeHistory_Response.parser(),
                )
                response.changesList.mapNotNull(::toPublishedFileChangeLog)
            } catch (error: Throwable) {
                throw when (error) {
                    is SteamProtocolException -> error
                    else -> SteamProtocolException("Failed to get Steam published file change history", error)
                }
            }
        }
    }

    private fun toPublishedFileChangeLog(
        change: CPublishedFile_GetChangeHistory_Response.ChangeLog,
    ): SteamPublishedFileChangeLog? =
        change.manifestId.toULong().takeIf { it > 0uL }?.let { manifestId ->
            SteamPublishedFileChangeLog(
                timestampEpochSeconds = change.timestamp.toLong(),
                savedSnapshot = change.savedSnapshot,
                gameBranchMin = change.snapshotGameBranchMin,
                gameBranchMax = change.snapshotGameBranchMax,
                manifestId = manifestId,
            )
        }

    private suspend fun SteamCmSession.publishedItems(details: List<PublishedFileDetails>): List<SteamPublishedFileItem> {
        val creators = details.mapNotNullTo(linkedSetOf()) { it.creator.takeIf { id -> id > 0L } }
        val names = if (creators.isEmpty()) emptyMap() else creatorNames(creators)
        return details.mapNotNull { detail ->
            if (detail.publishedfileid == 0L || (detail.hasResult() && detail.result != 1)) return@mapNotNull null
            SteamPublishedFileItem(
                publishedFileId = detail.publishedfileid.toULong(),
                appId = detail.consumerAppid.toUInt(),
                title = detail.title,
                description = detail.fileDescription.ifBlank { detail.shortDescription },
                previewUrl = detail.previewUrl,
                creatorSteamId = detail.creator,
                fileSizeBytes = detail.fileSize,
                subscriptions = detail.subscriptions,
                lifetimeSubscriptions = detail.lifetimeSubscriptions,
                views = detail.views,
                timeCreatedEpochSeconds = detail.timeCreated.toUInt().toLong(),
                timeUpdatedEpochSeconds = detail.timeUpdated.toUInt().toLong(),
                authorName = names[detail.creator].orEmpty(),
                tags = detail.tagsList.mapNotNull { tag ->
                    tag.tag.ifBlank { tag.displayName }.trim().takeIf(String::isNotEmpty)
                }.distinct(),
                metadata = detail.metadata,
                keyValueTags = if (detail.kvtagsCount == 0) emptyMap() else detail.kvtagsList.associate { it.key to it.value },
            )
        }
    }

    // PublishedFileDetails has IDs but no persona names. Resolve one page on the same
    // account session; an unavailable profile service must not hide subscriptions.
    private suspend fun SteamCmSession.creatorNames(ids: Set<Long>): Map<Long, String> {
        val response = try {
            withTimeoutOrNull(3_000L) {
                callServiceMethod(
                    methodName = "Player.GetPlayerLinkDetails#1",
                    request = CPlayer_GetPlayerLinkDetails_Request.newBuilder().addAllSteamids(ids).build(),
                    parser = CPlayer_GetPlayerLinkDetails_Response.parser(),
                )
            }
        } catch (_: SteamProtocolException) {
            null
        } catch (_: IOException) {
            null
        } ?: return emptyMap()
        return response.accountsList.associate { it.publicData.steamid to it.publicData.personaName }
    }
}

const val STEAM_LANGUAGE_ENGLISH = 0
const val STEAM_LANGUAGE_SIMPLIFIED_CHINESE = 6
const val STEAM_LANGUAGE_TRADITIONAL_CHINESE = 7
const val STEAM_PUBLISHED_FILE_QUERY_TYPE_RANKED_BY_TEXT_SEARCH = 12
