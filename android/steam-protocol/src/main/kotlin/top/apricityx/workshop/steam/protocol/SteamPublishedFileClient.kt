package top.apricityx.workshop.steam.protocol

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import top.apricityx.workshop.steam.proto.CPlayer_GetPlayerLinkDetails_Request
import top.apricityx.workshop.steam.proto.CPlayer_GetPlayerLinkDetails_Response
import top.apricityx.workshop.steam.proto.CPublishedFile_GetChangeHistory_Request
import top.apricityx.workshop.steam.proto.CPublishedFile_GetChangeHistory_Response
import top.apricityx.workshop.steam.proto.CPublishedFile_GetDetails_Request
import top.apricityx.workshop.steam.proto.CPublishedFile_GetDetails_Response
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
    val children: WorkshopChildren? = null,
)

/** A count is not an enumeration: Steam commonly returns num_children > 0 and no IDs. */
class WorkshopChildren private constructor(val count: Int, val ids: List<String>?) {
    companion object {
        fun from(parentId: String, count: Int, ids: List<String>): WorkshopChildren? {
            if (count < 0 || (count == 0 && ids.isNotEmpty())) return null
            if (count == 0) return WorkshopChildren(0, emptyList())
            val complete = ids.size == count && ids.all { id ->
                val value = id.toULongOrNull()
                value != null && value > 0uL && id == value.toString() && id != parentId
            } && ids.toSet().size == count
            return WorkshopChildren(count, ids.takeIf { complete })
        }
    }
}

private fun PublishedFileDetails.workshopChildren(): WorkshopChildren? {
    if (!hasNumChildren() || !hasFileType() || fileType != 0) return null
    return WorkshopChildren.from(publishedfileid.toULong().toString(), numChildren,
        childrenList.map { it.publishedfileid.toULong().toString() })
}

// Keep potentially signed file URLs out of general catalog results and their toString().
class SteamPublishedFileDetails(
    val item: SteamPublishedFileItem,
    val fileType: Int,
    val filename: String,
    val fileUrl: String,
    val hcontentFile: ULong,
)

class SteamPrivateItemException : SteamProtocolException("Steam Workshop item is private")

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
                        .apply { if (query.queryType == STEAM_PUBLISHED_FILE_QUERY_TYPE_RANKED_BY_TREND) setDays(7) }
                        .setPage(query.page.coerceAtLeast(1))
                        .setNumperpage(query.pageSize.coerceIn(1, 50))
                        .setAppid(query.appId.toInt())
                        .setSearchText(query.searchText)
                        .setLanguage(query.language)
                        .setReturnDetails(true)
                        .setReturnChildren(true)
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
                    is CancellationException -> error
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
                    .setReturnChildren(true)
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

    /** Only for signed-in Steam downloads and update checks. No anonymous session or profile lookup. */
    suspend fun getDetails(
        account: SteamAccountSession,
        appId: UInt,
        ids: List<ULong>,
        language: Int = STEAM_LANGUAGE_SIMPLIFIED_CHINESE,
    ): Map<ULong, SteamPublishedFileDetails> {
        require(appId > 0u && ids.size in 1..100 && ids.all { it > 0uL })
        if (account.steamId <= 0 || account.accountName.isBlank() || account.refreshToken.isBlank()) {
            throw SteamProtocolException("Steam Workshop details require a signed-in account")
        }
        val servers = directoryClient.loadServers()
        if (servers.isEmpty()) throw SteamProtocolException("No Steam Workshop CM servers available")
        return sessionFactory().use { session ->
            if (session.connectWithRefreshToken(servers, account).steamId != account.steamId) {
                throw SteamProtocolException("Steam Workshop account changed")
            }
            val result = session.callServiceMethod(
                methodName = "PublishedFile.GetDetails#1",
                request = CPublishedFile_GetDetails_Request.newBuilder()
                    .setAppid(appId.toInt()).setLanguage(language).setShortDescription(true)
                    .setIncludemetadata(true).setIncludekvtags(true)
                    .addAllPublishedfileids(ids.map { it.toLong() }).build(),
                parser = CPublishedFile_GetDetails_Response.parser(),
            )
            val seen = mutableSetOf<ULong>()
            buildMap {
                for (row in result.publishedfiledetailsList) {
                    val id = row.publishedfileid.toULong()
                    if (id !in ids) continue
                    // A second row (even a denial) makes this identity ambiguous.
                    if (!seen.add(id)) {
                        remove(id)
                        continue
                    }
                    if (row.result != 1 || row.consumerAppid.toUInt() != appId || row.visibility == 2 ||
                        row.banned || row.fileSize < 0L) continue
                    put(id, SteamPublishedFileDetails(row.toItem(), row.fileType, row.filename, row.fileUrl, row.hcontentFile.toULong()))
                }
            }
        }
    }

    /** Public metadata only. Do not open the user's Steam account to check a station download. */
    suspend fun publicChildren(appId: UInt, ids: List<ULong>): Map<String, WorkshopChildren> {
        require(ids.size in 1..100)
        val servers = directoryClient.loadServers()
        if (servers.isEmpty()) return emptyMap()
        return sessionFactory().use { session ->
            session.connectAnonymous(servers)
            val result = session.callServiceMethod(
                methodName = "PublishedFile.GetDetails#1",
                request = CPublishedFile_GetDetails_Request.newBuilder()
                    .setAppid(appId.toInt()).setIncludechildren(true).setShortDescription(true)
                    .addAllPublishedfileids(ids.map { it.toLong() }).build(),
                parser = CPublishedFile_GetDetails_Response.parser(),
            )
            buildMap {
                for (row in result.publishedfiledetailsList) {
                    val id = row.publishedfileid.toULong()
                    if (row.result != 1 || row.consumerAppid.toUInt() != appId || id !in ids) continue
                    val children = row.workshopChildren() ?: continue
                    if (children.ids != null) put(id.toString(), children)
                }
            }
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
                if (response.privateItemsList.any { it.toULong() in ids }) throw SteamPrivateItemException()
                response.workshopItemsList.mapNotNull(::toPublishedFileItemInfo)
            } catch (error: Throwable) {
                throw when (error) {
                    is SteamProtocolException, is CancellationException -> error
                    else -> SteamProtocolException("Failed to get Steam published file item info", error)
                }
            }
        }
    }

    private fun toPublishedFileItemInfo(
        item: CPublishedFile_GetItemInfo_Response.WorkshopItemInfo,
    ): SteamPublishedFileItemInfo? =
        item.publishedFileId.takeIf { it != 0L }?.toULong()?.let { publishedFileId ->
            SteamPublishedFileItemInfo(
                publishedFileId = publishedFileId,
                timeUpdatedEpochSeconds = item.timeUpdated.toUInt().toLong(),
                manifestId = item.manifestId.toULong(),
                revision = item.revision.number,
                authorSnapshots = item.authorSnapshotsList.mapNotNull { snapshot ->
                    snapshot.manifestId.toULong().takeIf { it > 0uL }?.let { manifestId ->
                        SteamPublishedFileAuthorSnapshot(
                            timestampEpochSeconds = snapshot.timestamp.toUInt().toLong(),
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
                    is SteamProtocolException, is CancellationException -> error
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
                timestampEpochSeconds = change.timestamp.toUInt().toLong(),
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
            detail.toItem(names[detail.creator].orEmpty())
        }
    }

    private fun PublishedFileDetails.toItem(authorName: String = "") = SteamPublishedFileItem(
        publishedFileId = publishedfileid.toULong(),
        appId = consumerAppid.toUInt(),
        title = title,
        description = fileDescription.ifBlank { shortDescription },
        previewUrl = previewUrl,
        creatorSteamId = creator,
        fileSizeBytes = fileSize,
        subscriptions = subscriptions,
        lifetimeSubscriptions = lifetimeSubscriptions,
        views = views,
        timeCreatedEpochSeconds = timeCreated.toUInt().toLong(),
        timeUpdatedEpochSeconds = timeUpdated.toUInt().toLong(),
        authorName = authorName,
        tags = tagsList.mapNotNull { tag ->
            tag.tag.ifBlank { tag.displayName }.trim().takeIf(String::isNotEmpty)
        }.distinct(),
        metadata = metadata,
        keyValueTags = if (kvtagsCount == 0) emptyMap() else kvtagsList.associate { it.key to it.value },
        children = workshopChildren(),
    )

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
const val STEAM_PUBLISHED_FILE_QUERY_TYPE_RANKED_BY_TREND = 3
const val STEAM_PUBLISHED_FILE_QUERY_TYPE_RANKED_BY_TEXT_SEARCH = 12
