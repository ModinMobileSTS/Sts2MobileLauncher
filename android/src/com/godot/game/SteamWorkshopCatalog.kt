package com.godot.game

import android.content.Context
import android.text.Html
import com.godot.game.steam.auth.SteamAuthStore
import com.godot.game.steam.auth.SteamLoginCoordinator
import com.godot.game.steam.core.SteamClientIdentity
import com.godot.game.steam.core.SteamNetworkClientFactory
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Protocol
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener
import top.apricityx.workshop.steam.protocol.STEAM_LANGUAGE_ENGLISH
import top.apricityx.workshop.steam.protocol.STEAM_LANGUAGE_SIMPLIFIED_CHINESE
import top.apricityx.workshop.steam.protocol.STEAM_LANGUAGE_TRADITIONAL_CHINESE
import top.apricityx.workshop.steam.protocol.SteamAccountSession
import top.apricityx.workshop.steam.protocol.SteamDirectoryClient
import top.apricityx.workshop.steam.protocol.SteamPublishedFileClient
import top.apricityx.workshop.steam.protocol.SteamPublishedFileItem
import top.apricityx.workshop.steam.protocol.SteamPublishedFileQuery
import top.apricityx.workshop.steam.protocol.SteamPublishedFileQueryResult

class SteamWorkshopCatalog internal constructor(
    private val context: Context,
    private val clients: (WorkshopHttpRouteMode, Boolean) -> Call.Factory,
) {
    constructor(context: Context) : this(context, { mode, detail ->
        SteamWorkshopDirectAccess.buildClient(context, mode) {
            connectTimeout(if (detail) 5 else 12, TimeUnit.SECONDS)
            readTimeout(if (detail) 8 else 18, TimeUnit.SECONDS)
            writeTimeout(if (detail) 8 else 12, TimeUnit.SECONDS)
            callTimeout(if (detail) 8 else 25, TimeUnit.SECONDS)
            protocols(listOf(Protocol.HTTP_1_1))
            connectionPool(ConnectionPool(0, 1, TimeUnit.MILLISECONDS))
            retryOnConnectionFailure(true)
        }
    })

    private val browseClient by lazy { clients(WorkshopHttpRouteMode.DEFAULT, false) }
    private val detailClient by lazy { clients(WorkshopHttpRouteMode.DEFAULT, true) }

    private enum class Language(val steamName: String, val code: Int, val header: String) {
        ENGLISH("english", STEAM_LANGUAGE_ENGLISH, "en-US,en;q=0.9"),
        SIMPLIFIED("schinese", STEAM_LANGUAGE_SIMPLIFIED_CHINESE, "zh-CN,zh;q=0.9,en;q=0.8"),
        TRADITIONAL("tchinese", STEAM_LANGUAGE_TRADITIONAL_CHINESE, "zh-TW,zh-Hant;q=0.9,zh;q=0.8,en;q=0.7"),
    }

    private fun language(): Language {
        val steamName = SteamWorkshopPreferences.getLanguage(context)
        return Language.entries.first { it.steamName == steamName }
    }

    enum class SortOption(
        val browseSortValue: String,
        val actualSortValue: String,
        val supportsTimeWindow: Boolean,
    ) {
        MOST_POPULAR("trend", "trend", true),
        MOST_RECENT("mostrecent", "mostrecent", true),
        LAST_UPDATED("lastupdated", "lastupdated", true),
        MOST_SUBSCRIBED("totaluniquesubscribers", "totaluniquesubscribers", true),
    }

    enum class TimeWindow(val daysValue: Int) {
        ONE_WEEK(7),
        THIRTY_DAYS(30),
        THREE_MONTHS(90),
        SIX_MONTHS(180),
        ONE_YEAR(365),
        ALL_TIME(-1),
    }

    data class SearchResult(
        val total: Int,
        val page: Int,
        val items: List<Item>,
    )

    data class Item @JvmOverloads constructor(
        val appId: Int,
        val publishedFileId: String,
        val title: String,
        val authorName: String,
        val description: String,
        val previewUrl: String,
        val creatorSteamId: Long,
        val fileSizeBytes: Long,
        val subscriptions: Int,
        val views: Int,
        val timeUpdatedEpochSeconds: Long,
        val timeCreatedEpochSeconds: Long = 0L,
        val tags: List<String> = emptyList(),
        val modVersion: String = "",
    )

    data class Detail(
        val item: Item,
        val description: String,
        val screenshotUrls: List<String>,
        val requiredItems: List<RequiredItem>,
    )

    data class RequiredItem(
        val appId: Int,
        val publishedFileId: String,
        val title: String,
        val description: String,
        val previewUrl: String,
        val creatorSteamId: Long,
        val fileSizeBytes: Long,
        val timeUpdatedEpochSeconds: Long,
        val workshopUrl: String,
    ) {
        fun toItem(): Item =
            Item(
                appId = appId,
                publishedFileId = publishedFileId,
                title = title.ifBlank { "Workshop $publishedFileId" },
                authorName = "",
                description = description,
                previewUrl = previewUrl,
                creatorSteamId = creatorSteamId,
                fileSizeBytes = fileSizeBytes,
                subscriptions = 0,
                views = 0,
                timeUpdatedEpochSeconds = timeUpdatedEpochSeconds,
            )
    }

    fun search(query: String, page: Int, pageSize: Int): SearchResult =
        search(query, page, pageSize, SortOption.MOST_POPULAR, TimeWindow.ONE_WEEK)

    fun search(
        query: String,
        page: Int,
        pageSize: Int,
        sortOption: SortOption,
        timeWindow: TimeWindow,
    ): SearchResult {
        if (query.isBlank() || sortOption != SortOption.MOST_POPULAR || timeWindow != TimeWindow.ONE_WEEK) {
            return searchPublic(query, page, pageSize, true, sortOption, timeWindow)
        }
        return runBlocking {
            searchWithAuthenticatedFallback(query, page, pageSize, sortOption, timeWindow)
        }
    }

    fun searchByAuthor(steamId: Long, page: Int, pageSize: Int): SearchResult {
        require(steamId > 0L)
        val language = language()
        val safePage = page.coerceAtLeast(1)
        val size = pageSize.coerceIn(1, 50)
        val offset = (safePage - 1L) * size
        // Steam profile pages only accept 9, 18 or 30; other values silently reset to 9.
        // Slice the requested window before filtering so page boundaries never move.
        var serverPage = offset / PROFILE_PAGE_SIZE + 1
        var skip = (offset % PROFILE_PAGE_SIZE).toInt()
        val items = ArrayList<Item>(size)
        var total: Int
        do {
            val url = "https://steamcommunity.com/profiles/$steamId/myworkshopfiles/".toHttpUrl().newBuilder()
                .addQueryParameter("appid", SteamWorkshopPreferences.DEFAULT_APP_ID.toString())
                .addQueryParameter("numperpage", PROFILE_PAGE_SIZE.toString())
                .addQueryParameter("p", serverPage.toString())
            val payload = communityPage(url, language)
            val result = parsePublicBrowsePage(payload, serverPage.toInt(), PROFILE_PAGE_SIZE)
            total = result.total
            if (result.page.toLong() != serverPage || skip >= result.items.size) break
            val author = profileNameRegex.find(payload)?.groupValues?.get(1)?.let(::stripTagsAndDecode).orEmpty()
            val end = minOf(result.items.size, skip + size - items.size)
            for (index in skip until end) {
                val item = result.items[index]
                items.add(item.copy(
                    creatorSteamId = item.creatorSteamId.takeIf { it > 0L } ?: steamId,
                    authorName = item.authorName.ifBlank { author },
                ))
            }
            skip = 0
            serverPage++
        } while (items.size < size && offset + items.size < total)
        val enriched = enrichPublicItems(items, language)
        return SearchResult(total, safePage, enriched.filter {
            it.appId == SteamWorkshopPreferences.DEFAULT_APP_ID && it.creatorSteamId == steamId
        })
    }

    fun loadChangeNotes(publishedFileId: String): String {
        val url = "https://steamcommunity.com/sharedfiles/filedetails/changelog/".toHttpUrl().newBuilder()
            .addPathSegment(publishedFileId)
        val payload = communityPage(url, language())
        return changeLogBlockRegex.findAll(payload).mapNotNull { opening ->
            val block = extractDivInnerHtml(payload, opening.range.last + 1) ?: return@mapNotNull null
            val body = changeLogBodyRegex.find(block)?.groupValues?.get(1)?.let(::decodeHtml)
                ?.takeUnless { it.isBlank() || it.equals("None", ignoreCase = true) } ?: return@mapNotNull null
            val date = changeLogHeadlineRegex.find(block)?.groupValues?.get(1)?.let(::stripTagsAndDecode).orEmpty()
            if (date.isBlank()) body else "$date\n$body"
        }.joinToString("\n\n")
    }

    fun loadSubscriptions(page: Int, pageSize: Int): SearchResult = runBlocking {
        val appContext = context.applicationContext
        val auth = SteamAuthStore.readAuthMaterial(appContext)
            ?: throw IOException(context.getString(R.string.workshop_subscriptions_login_required))
        val steamId = authSteamIdOrNull(appContext)?.takeIf { it > 0L }
            ?: SteamLoginCoordinator.verifyRefreshToken(appContext).trim().toLongOrNull()?.takeIf { it > 0L }
            ?: throw IOException(context.getString(R.string.workshop_subscriptions_login_required))
        val currentAuth = SteamAuthStore.readAuthMaterial(appContext)
        if (currentAuth == null || currentAuth.accountName != auth.accountName || currentAuth.refreshToken != auth.refreshToken) {
            throw IOException(context.getString(R.string.workshop_subscriptions_account_changed))
        }
        val identity = SteamClientIdentity(appContext)
        val client = SteamNetworkClientFactory.createDefaultClient()
        val publishedFileClient = SteamPublishedFileClient(
            directoryClient = SteamDirectoryClient(client),
            sessionFactory = { identity.createSession(client) },
        )
        publishedFileClient.querySubscriptions(
            account = SteamAccountSession(
                accountName = auth.accountName,
                steamId = steamId,
                refreshToken = auth.refreshToken,
                machineName = identity.machineName,
            ),
            appId = SteamWorkshopPreferences.DEFAULT_APP_ID.toUInt(),
            page = page,
            pageSize = pageSize,
            language = language().code,
        ).toSearchResult(page.coerceAtLeast(1))
    }

    fun runDiagnostics(query: String, page: Int, pageSize: Int): JSONObject {
        val diagnostics = JSONObject()
        diagnostics.put("query", query)
        diagnostics.put("page", page.coerceAtLeast(1))
        diagnostics.put("page_size", pageSize.coerceIn(1, 50))
        diagnostics.put("auth_configured", SteamAuthStore.readAuthMaterial(context.applicationContext) != null)

        diagnostics.put("direct_access_enabled", SteamWorkshopPreferences.isDirectAccessEnabled(context.applicationContext))

        val publicOriginalStep = JSONObject()
        diagnostics.put("public_browse_original", publicOriginalStep)
        val publicOriginalStarted = System.nanoTime()
        val publicOriginalResult = runCatching {
            searchPublic(query, page, pageSize, false, SortOption.MOST_POPULAR, TimeWindow.ONE_WEEK, WorkshopHttpRouteMode.ORIGINAL_ONLY)
        }
        publicOriginalStep.put("elapsed_ms", elapsedMs(publicOriginalStarted))
        publicOriginalStep.put("succeeded", publicOriginalResult.isSuccess)
        publicOriginalResult.onSuccess { result ->
            publicOriginalStep.put("total", result.total)
            publicOriginalStep.put("page", result.page)
            publicOriginalStep.put("item_count", result.items.size)
            publicOriginalStep.put("first_ids", JSONArray().apply {
                result.items.take(5).forEach { put(it.publishedFileId) }
            })
        }.onFailure { error ->
            publicOriginalStep.put("error", describe(error))
        }

        val publicDirectStep = JSONObject()
        diagnostics.put("public_browse_direct", publicDirectStep)
        val publicDirectStarted = System.nanoTime()
        val publicDirectResult = runCatching {
            searchPublic(query, page, pageSize, false, SortOption.MOST_POPULAR, TimeWindow.ONE_WEEK, WorkshopHttpRouteMode.DIRECT_ONLY)
        }
        publicDirectStep.put("elapsed_ms", elapsedMs(publicDirectStarted))
        publicDirectStep.put("succeeded", publicDirectResult.isSuccess)
        publicDirectResult.onSuccess { result ->
            publicDirectStep.put("total", result.total)
            publicDirectStep.put("page", result.page)
            publicDirectStep.put("item_count", result.items.size)
            publicDirectStep.put("first_ids", JSONArray().apply {
                result.items.take(5).forEach { put(it.publishedFileId) }
            })
        }.onFailure { error ->
            publicDirectStep.put("error", describe(error))
        }

        val publicStep = JSONObject()
        diagnostics.put("public_browse", publicStep)
        val publicStarted = System.nanoTime()
        val publicResult = runCatching { searchPublic(query, page, pageSize, false, SortOption.MOST_POPULAR, TimeWindow.ONE_WEEK) }
        publicStep.put("elapsed_ms", elapsedMs(publicStarted))
        publicStep.put("succeeded", publicResult.isSuccess)
        publicResult.onSuccess { result ->
            publicStep.put("total", result.total)
            publicStep.put("page", result.page)
            publicStep.put("item_count", result.items.size)
            publicStep.put("first_ids", JSONArray().apply {
                result.items.take(5).forEach { put(it.publishedFileId) }
            })

            val detailStep = JSONObject()
            diagnostics.put("details", detailStep)
            val detailStarted = System.nanoTime()
            val detailResult = runCatching { loadDetails(result.items.take(10).map { it.publishedFileId }) }
            detailStep.put("elapsed_ms", elapsedMs(detailStarted))
            detailStep.put("succeeded", detailResult.isSuccess)
            detailResult.onSuccess { details ->
                detailStep.put("item_count", details.size)
            }.onFailure { error ->
                detailStep.put("error", describe(error))
            }
        }.onFailure { error ->
            publicStep.put("error", describe(error))
        }

        if (query.isNotBlank()) {
            val authenticatedStep = JSONObject()
            diagnostics.put("authenticated_query", authenticatedStep)
            val authenticatedStarted = System.nanoTime()
            val authenticatedResult = runCatching {
                runBlocking {
                    val appContext = context.applicationContext
                    val auth = SteamAuthStore.readAuthMaterial(appContext) ?: throw IOException("Steam auth is not configured.")
                    val steamId = authSteamIdOrNull(appContext) ?: throw IOException("SteamID64 is missing.")
                    searchAuthenticated(auth.accountName, auth.refreshToken, steamId, query, page, pageSize)
                }
            }
            authenticatedStep.put("elapsed_ms", elapsedMs(authenticatedStarted))
            authenticatedStep.put("succeeded", authenticatedResult.isSuccess)
            authenticatedResult.onSuccess { result ->
                authenticatedStep.put("total", result.total)
                authenticatedStep.put("item_count", result.items.size)
            }.onFailure { error ->
                authenticatedStep.put("error", describe(error))
            }
        }

        val fullStep = JSONObject()
        diagnostics.put("catalog_search", fullStep)
        val fullStarted = System.nanoTime()
        val fullResult = runCatching { search(query, page, pageSize) }
        fullStep.put("elapsed_ms", elapsedMs(fullStarted))
        fullStep.put("succeeded", fullResult.isSuccess)
        fullResult.onSuccess { result ->
            fullStep.put("total", result.total)
            fullStep.put("item_count", result.items.size)
        }.onFailure { error ->
            fullStep.put("error", describe(error))
        }
        return diagnostics
    }

    private suspend fun searchWithAuthenticatedFallback(
        query: String,
        page: Int,
        pageSize: Int,
        sortOption: SortOption,
        timeWindow: TimeWindow,
    ): SearchResult {
        val appContext = context.applicationContext
        val auth = SteamAuthStore.readAuthMaterial(appContext)
        val steamId = auth?.let { authSteamIdOrResolve(appContext) }
        return if (auth != null && steamId != null && steamId > 0L) {
            runCatching {
                searchAuthenticated(
                    accountName = auth.accountName,
                    refreshToken = auth.refreshToken,
                    steamId = steamId,
                    query = query,
                    page = page,
                    pageSize = pageSize,
                )
            }.getOrElse {
                searchPublic(query, page, pageSize, true, sortOption, timeWindow)
            }
        } else {
            searchPublic(query, page, pageSize, true, sortOption, timeWindow)
        }
    }

    fun loadDetails(ids: Collection<String>): Map<String, Item> = loadDetails(ids, language())

    private fun loadDetails(ids: Collection<String>, language: Language): Map<String, Item> {
        if (ids.isEmpty()) return emptyMap()
        val details = linkedMapOf<String, Item>()
        val iterator = ids.iterator()
        var remaining = ids.size
        while (remaining > 0) {
            val count = minOf(remaining, MAX_DETAILS_PER_REQUEST)
            val body = FormBody.Builder()
                .add("itemcount", count.toString())
                .add("language", language.steamName)
                .add("appid", SteamWorkshopPreferences.DEFAULT_APP_ID.toString())
                .apply {
                    repeat(count) { index -> add("publishedfileids[$index]", iterator.next()) }
                }
                .build()
            val request = Request.Builder()
                .url("https://api.steampowered.com/ISteamRemoteStorage/GetPublishedFileDetails/v1/")
                .header("Accept-Language", language.header)
                .post(body)
                .build()
            detailClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    throw IOException("Steam workshop detail request failed: HTTP ${response.code}")
                }
                val root = JSONObject(response.body?.string().orEmpty())
                val array = root.optJSONObject("response")?.optJSONArray("publishedfiledetails") ?: JSONArray()
                for (index in 0 until array.length()) {
                    val item = parseDetail(array.optJSONObject(index) ?: continue) ?: continue
                    details[item.publishedFileId] = item
                }
            }
            remaining -= count
        }
        return details
    }

    // A public page is still useful when the legacy WebAPI is unavailable. Explicit
    // library update checks use loadDetails directly so transport failures propagate.
    private fun availableDetails(ids: List<String>, language: Language): Map<String, Item> = try {
        loadDetails(ids, language)
    } catch (_: IOException) {
        emptyMap()
    } catch (_: JSONException) {
        emptyMap()
    }

    fun loadDetail(item: Item): Detail {
        val language = language()
        val api = if (item.needsDetails()) {
            availableDetails(listOf(item.publishedFileId), language)[item.publishedFileId]
        } else null
        val merged = if (api == null) item else item.mergeDetails(api)
        val community = try {
            loadCommunityDetail(merged, language)
        } catch (failure: IOException) {
            if (api == null && item.needsDetails()) throw failure
            CommunityDetail()
        }
        // The legacy WebAPI can return English regardless of the requested locale.
        // Expand a localized listing only with matching text, never a different translation.
        val fromList = item.creatorSteamId > 0L || item.authorName.isNotBlank()
        val preview = if (fromList) item.description else ""
        val description = when {
            preview.isBlank() -> community.description.ifBlank { merged.description }
            community.description.length > preview.length && matchesPreview(preview, community.description) -> community.description
            else -> preview
        }
        val title = if (fromList) merged.title else community.title.ifBlank { api?.title ?: item.title }
        val screenshots = community.screenshotUrls.ifEmpty { listOfNotNull(merged.previewUrl.takeIf(String::isNotBlank)) }
        return Detail(
            item = merged.copy(
                title = title,
                description = description,
                creatorSteamId = merged.creatorSteamId.takeIf { it > 0L } ?: community.creatorSteamId,
                authorName = community.authorName.ifBlank { merged.authorName },
            ),
            description = description,
            screenshotUrls = screenshots,
            requiredItems = enrichRequiredItems(merged.appId, community.requiredItems, language),
        )
    }

    private fun matchesPreview(preview: String, description: String): Boolean {
        val prefix = preview.trim().removeSuffix("...").removeSuffix("…").trimEnd()
        if (prefix.isEmpty()) return false
        if (description.startsWith(prefix)) return true
        // Steam flattens paragraphs and drops formatting when producing short_description.
        return description.replace(whitespaceRegex, " ").startsWith(prefix.replace(whitespaceRegex, " "))
    }

    private suspend fun searchAuthenticated(
        accountName: String,
        refreshToken: String,
        steamId: Long,
        query: String,
        page: Int,
        pageSize: Int,
    ): SearchResult {
        val appContext = context.applicationContext
        val identity = SteamClientIdentity(appContext)
        val client = SteamNetworkClientFactory.createDefaultClient()
        val account = SteamAccountSession(
            accountName = accountName,
            steamId = steamId,
            refreshToken = refreshToken,
            machineName = identity.machineName,
        )
        val publishedFileClient = SteamPublishedFileClient(
            directoryClient = SteamDirectoryClient(client),
            sessionFactory = { identity.createSession(client) },
        )
        val result = publishedFileClient.queryFiles(
            account = account,
            query = SteamPublishedFileQuery(
                appId = SteamWorkshopPreferences.DEFAULT_APP_ID.toUInt(),
                searchText = query.trim(),
                page = page.coerceAtLeast(1),
                pageSize = pageSize.coerceIn(1, 50),
                language = language().code,
            ),
        )
        return result.toSearchResult(page.coerceAtLeast(1))
    }

    private fun searchPublic(
        query: String,
        page: Int,
        pageSize: Int,
        enrichDetails: Boolean,
        sortOption: SortOption,
        timeWindow: TimeWindow,
        routeMode: WorkshopHttpRouteMode = WorkshopHttpRouteMode.DEFAULT,
    ): SearchResult {
        val safePage = page.coerceAtLeast(1)
        val safePageSize = pageSize.coerceIn(1, 50)
        val language = language()
        val url = "https://steamcommunity.com/workshop/browse/".toHttpUrl().newBuilder()
            .addQueryParameter("appid", SteamWorkshopPreferences.DEFAULT_APP_ID.toString())
            .addQueryParameter("searchtext", query.trim())
            .addQueryParameter("childpublishedfileid", "0")
            .addQueryParameter("browsesort", sortOption.browseSortValue)
            .addQueryParameter("section", "readytouseitems")
            .addQueryParameter("actualsort", sortOption.actualSortValue)
            .addQueryParameter("p", safePage.toString())
            .addQueryParameter("numperpage", safePageSize.toString())
            .apply {
                if (sortOption.supportsTimeWindow) {
                    addQueryParameter("days", timeWindow.daysValue.toString())
                }
            }
        val pageResult = parsePublicBrowsePage(communityPage(url, language, routeMode), safePage, safePageSize)
        return SearchResult(
            total = pageResult.total,
            page = pageResult.page,
            items = if (enrichDetails && pageResult.needsDetails) enrichPublicItems(pageResult.items, language) else pageResult.items,
        )
    }

    private fun communityPage(
        url: HttpUrl.Builder,
        language: Language,
        routeMode: WorkshopHttpRouteMode = WorkshopHttpRouteMode.DEFAULT,
    ): String {
        val request = Request.Builder()
            .url(url.addQueryParameter("l", language.steamName).build())
            .header("User-Agent", USER_AGENT)
            .header("Accept-Language", language.header)
            .build()
        val client = if (routeMode == WorkshopHttpRouteMode.DEFAULT) browseClient else clients(routeMode, false)
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("Steam workshop page failed: HTTP ${response.code}")
            return response.body?.string().orEmpty()
        }
    }

    private fun parsePublicBrowsePage(payload: String, page: Int, pageSize: Int): PublicBrowsePage {
        val descriptions = hoverRegex.findAll(payload)
            .mapNotNull { match ->
                val fileId = match.groupValues[1].takeIf(String::isNotBlank) ?: return@mapNotNull null
                val description = runCatching {
                    JSONObject(match.groupValues[2]).optString("description", "")
                }.getOrDefault("")
                fileId to stripTagsAndDecode(description)
            }
            .toMap()
        val items = itemBlockRegex.findAll(payload)
            .mapNotNull { match ->
                val block = extractDivInnerHtml(payload, match.range.last + 1) ?: return@mapNotNull null
                parseLegacyWorkshopItem(block, descriptions)
            }
            .toList()
        val paging = pagingInfoRegex.find(payload)?.groupValues?.get(1)
        val hasNextPage = nextPageRegex.findAll(payload).any { it.groupValues[1].toIntOrNull() == page + 1 }
        if (items.isNotEmpty() || hasNextPage || paging != null) {
            val total = paging?.let { pagingNumberRegex.findAll(it).lastOrNull()?.value?.replace(",", "")?.toIntOrNull() }
            val currentPage = currentPageRegex.find(payload)?.groupValues?.get(1)?.toIntOrNull() ?: page
            return PublicBrowsePage(
                page = currentPage,
                total = total ?: estimatedTotal(currentPage, pageSize, items.size, hasNextPage),
                items = items,
            )
        }
        return parseSsrBrowsePage(payload, page, pageSize)
            ?: PublicBrowsePage(page = page, total = estimatedTotal(page, pageSize, 0, false), items = emptyList())
    }

    private fun parseLegacyWorkshopItem(block: String, descriptions: Map<String, String>): Item? {
        val publishedFileId = legacyPublishedFileIdRegex.find(block)
            ?.groupValues
            ?.getOrNull(1)
            ?.takeIf(String::isNotBlank)
            ?: return null
        val appId = legacyAppIdRegex.find(block)
            ?.groupValues
            ?.getOrNull(1)
            ?.toIntOrNull()
            ?: SteamWorkshopPreferences.DEFAULT_APP_ID
        val previewUrl = itemPreviewRegex.find(block)?.groupValues?.getOrNull(1).orEmpty()
        val title = itemTitleRegex.find(block)?.groupValues?.getOrNull(1)?.let(::stripTagsAndDecode).orEmpty()
        val author = itemAuthorRegex.find(block)
        val authorName = author?.groupValues?.get(1)?.let(::stripTagsAndDecode).orEmpty()
        return Item(
            appId = appId,
            publishedFileId = publishedFileId,
            title = title.ifBlank { "Workshop $publishedFileId" },
            authorName = authorName,
            description = descriptions[publishedFileId].orEmpty(),
            previewUrl = previewUrl,
            creatorSteamId = author?.let { creatorId(it.value) } ?: 0L,
            fileSizeBytes = 0L,
            subscriptions = 0,
            views = 0,
            timeUpdatedEpochSeconds = 0L,
        )
    }

    private fun parseSsrBrowsePage(payload: String, page: Int, pageSize: Int): PublicBrowsePage? {
        // The data script contains JSON, not an HTML-encoded or escaped JavaScript string.
        val renderContext = ssrDataScriptRegex.find(payload)?.groupValues?.getOrNull(1)
            ?.let { runCatching { JSONObject(it).optJSONObject("renderContext") }.getOrNull() }
            ?: ssrRenderContextRegex.find(payload)?.groupValues?.getOrNull(1)
                ?.let(::decodeJsonStringLiteral)
                ?.let { runCatching { JSONObject(it) }.getOrNull() }
            ?: return null
        val queryData = renderContext.optString("queryData", "")
        if (queryData.isBlank()) {
            return null
        }
        val queries = runCatching {
            JSONObject(queryData).optJSONArray("queries") ?: JSONArray()
        }.getOrDefault(JSONArray())
        val creatorNames = mutableMapOf<String, String>()
        for (index in 0 until queries.length()) {
            val queryObject = queries.optJSONObject(index) ?: continue
            val queryKey = queryObject.optJSONArray("queryKey") ?: continue
            if (queryKey.optString(0) != "PlayerLinkDetails") {
                continue
            }
            val steamId = queryKey.optString(1, "")
            val personaName = queryObject
                .optJSONObject("state")
                ?.optJSONObject("data")
                ?.optJSONObject("public_data")
                ?.optString("persona_name", "")
                .orEmpty()
            if (steamId.isNotBlank() && personaName.isNotBlank()) {
                creatorNames[steamId] = personaName
            }
        }
        for (index in 0 until queries.length()) {
            val data = queries.optJSONObject(index)
                ?.optJSONObject("state")
                ?.optJSONObject("data")
                ?: continue
            val results = data.optJSONArray("results") ?: continue
            if (!data.has("current_page") || !data.has("total_pages")) {
                continue
            }
            val currentPage = data.optInt("current_page", page).coerceAtLeast(1)
            val totalPages = data.optInt("total_pages", currentPage).coerceAtLeast(currentPage)
            val totalCount = data.optInt("total_count", 0)
            val creators = data.optJSONArray("creator_player_link_details")
            if (creators != null) {
                for (creatorIndex in 0 until creators.length()) {
                    val profile = creators.optJSONObject(creatorIndex)?.optJSONObject("public_data") ?: continue
                    val name = profile.optString("persona_name", "")
                    if (name.isNotBlank()) creatorNames[profile.optString("steamid")] = name
                }
            }
            val items = ArrayList<Item>(results.length())
            var needsDetails = false
            for (resultIndex in 0 until results.length()) {
                val entry = results.optJSONObject(resultIndex) ?: continue
                val item = parseSsrWorkshopItem(entry, creatorNames) ?: continue
                items.add(item)
                if (item.needsDetails() || entry.isNull("tags")) needsDetails = true
            }
            return PublicBrowsePage(
                page = currentPage,
                total = if (totalCount > 0) totalCount else estimatedTotal(currentPage, pageSize, items.size, currentPage < totalPages),
                items = items,
                needsDetails = needsDetails,
            )
        }
        return null
    }

    private fun parseSsrWorkshopItem(objectValue: JSONObject, creatorNames: Map<String, String>): Item? {
        val publishedFileId = objectValue.optString("publishedfileid", "").takeIf(String::isNotBlank) ?: return null
        val creator = objectValue.optString("creator", "0")
        return Item(
            appId = objectValue.optInt("consumer_appid", SteamWorkshopPreferences.DEFAULT_APP_ID),
            publishedFileId = publishedFileId,
            title = objectValue.optString("title", "").ifBlank { "Workshop $publishedFileId" },
            authorName = creatorNames[creator] ?: firstNonBlank(objectValue, "creator_name", "author_name"),
            description = stripTagsAndDecode(firstNonBlank(objectValue, "short_description", "description", "file_description")),
            previewUrl = objectValue.optString("preview_url", ""),
            creatorSteamId = creator.toLongOrNull() ?: 0L,
            fileSizeBytes = objectValue.optLong("file_size", 0L),
            subscriptions = objectValue.optInt("subscriptions", 0),
            views = objectValue.optInt("views", 0),
            timeUpdatedEpochSeconds = objectValue.optLong("time_updated", 0L),
            timeCreatedEpochSeconds = objectValue.optLong("time_created", 0L),
            tags = tags(objectValue),
            modVersion = modVersion(objectValue),
        )
    }

    private fun Item.needsDetails() = creatorSteamId <= 0L || timeCreatedEpochSeconds <= 0L || timeUpdatedEpochSeconds <= 0L

    private fun enrichPublicItems(items: List<Item>, language: Language): List<Item> {
        if (items.isEmpty()) return items
        val details = availableDetails(items.map { it.publishedFileId }, language)
        if (details.isEmpty()) return items
        return items.map { item -> details[item.publishedFileId]?.let { item.mergeDetails(it) } ?: item }
    }

    private fun Item.mergeDetails(detail: Item): Item = copy(
        appId = detail.appId.takeIf { it > 0 } ?: appId,
        title = title.ifBlank { detail.title },
        authorName = detail.authorName.ifBlank { authorName },
        description = description.ifBlank { detail.description },
        previewUrl = detail.previewUrl.ifBlank { previewUrl },
        creatorSteamId = detail.creatorSteamId.takeIf { it > 0L } ?: creatorSteamId,
        fileSizeBytes = detail.fileSizeBytes.takeIf { it > 0L } ?: fileSizeBytes,
        subscriptions = detail.subscriptions.takeIf { it > 0 } ?: subscriptions,
        views = detail.views.takeIf { it > 0 } ?: views,
        timeUpdatedEpochSeconds = detail.timeUpdatedEpochSeconds.takeIf { it > 0L } ?: timeUpdatedEpochSeconds,
        timeCreatedEpochSeconds = detail.timeCreatedEpochSeconds.takeIf { it > 0L } ?: timeCreatedEpochSeconds,
        tags = detail.tags.ifEmpty { tags },
        modVersion = detail.modVersion.ifBlank { modVersion },
    )

    private fun SteamPublishedFileQueryResult.toSearchResult(page: Int): SearchResult =
        SearchResult(
            total = total,
            page = page,
            items = items.map { item -> item.toCatalogItem() },
        )

    private fun SteamPublishedFileItem.toCatalogItem(): Item =
        Item(
            appId = appId.toInt(),
            publishedFileId = publishedFileId.toString(),
            title = title.ifBlank { "Workshop $publishedFileId" },
            authorName = authorName,
            description = description,
            previewUrl = previewUrl,
            creatorSteamId = creatorSteamId,
            fileSizeBytes = fileSizeBytes,
            subscriptions = subscriptions,
            views = views,
            timeUpdatedEpochSeconds = timeUpdatedEpochSeconds,
            timeCreatedEpochSeconds = timeCreatedEpochSeconds,
            tags = tags,
            modVersion = keyValueTags.entries.firstOrNull { isVersionKey(it.key) }?.value?.trim()
                .orEmpty().ifBlank { metadataVersion(metadata) },
        )

    private fun parseDetail(objectValue: JSONObject): Item? {
        val result = objectValue.optInt("result", 0)
        val publishedFileId = objectValue.optString("publishedfileid", "").toULongOrNull() ?: return null
        if (result != 1) {
            return null
        }
        return Item(
            appId = firstPositiveInt(
                objectValue,
                "consumer_app_id",
                "consumer_appid",
                "appid",
                fallback = SteamWorkshopPreferences.DEFAULT_APP_ID,
            ),
            publishedFileId = publishedFileId.toString(),
            title = objectValue.optString("title", "").ifBlank { "Workshop $publishedFileId" },
            authorName = firstNonBlank(objectValue, "creator_name", "author_name", "persona_name"),
            description = firstNonBlank(objectValue, "description", "file_description", "short_description"),
            previewUrl = firstNonBlank(objectValue, "preview_url", "previewUrl"),
            creatorSteamId = objectValue.optString("creator", "0").toLongOrNull() ?: 0L,
            fileSizeBytes = firstPositiveLong(objectValue, "file_size", "file_size_bytes", fallback = 0L),
            subscriptions = firstPositiveInt(objectValue, "subscriptions", "lifetime_subscriptions", fallback = 0),
            views = objectValue.optInt("views", 0),
            timeUpdatedEpochSeconds = firstPositiveLong(objectValue, "time_updated", "rtime32_last_modified", fallback = 0L),
            timeCreatedEpochSeconds = firstPositiveLong(objectValue, "time_created", "rtime32_created", fallback = 0L),
            tags = tags(objectValue),
            modVersion = modVersion(objectValue),
        )
    }

    private fun tags(data: JSONObject): List<String> {
        val tags = data.optJSONArray("tags") ?: return emptyList()
        if (tags.length() == 0) return emptyList()
        val names = linkedSetOf<String>()
        for (index in 0 until tags.length()) {
            val name = when (val value = tags.opt(index)) {
                is String -> value
                is JSONObject -> firstNonBlank(value, "tag", "display_name")
                else -> continue
            }.trim()
            if (name.isNotEmpty()) names.add(name)
        }
        return names.toList()
    }

    private fun isVersionKey(key: String) = key.equals("version", true) || key.equals("mod_version", true) || key.equals("modVersion", true)

    private fun explicitVersion(data: JSONObject): String {
        for (key in data.keys()) {
            if (!isVersionKey(key)) continue
            val value = data.opt(key)
            if (value is String || value is Number) return value.toString().trim()
        }
        return ""
    }

    private fun metadataVersion(metadata: String): String {
        val value = metadata.trim()
        if (value.isEmpty()) return ""
        if (versionTokenRegex.matches(value)) return value
        if (!value.startsWith('{')) return ""
        return try {
            explicitVersion(JSONObject(value))
        } catch (_: JSONException) {
            ""
        }
    }

    private fun modVersion(data: JSONObject): String {
        val explicit = explicitVersion(data)
        if (explicit.isNotBlank()) return explicit
        val kv = data.optJSONArray("kvtags")
        if (kv != null) {
            for (index in 0 until kv.length()) {
                val pair = kv.optJSONObject(index) ?: continue
                if (isVersionKey(pair.optString("key"))) return firstNonBlank(pair, "value").trim()
            }
        }
        return when (val metadata = data.opt("metadata")) {
            is JSONObject -> explicitVersion(metadata)
            is String -> metadataVersion(metadata)
            else -> ""
        }
    }

    private fun firstNonBlank(objectValue: JSONObject, vararg keys: String): String {
        for (key in keys) {
            if (objectValue.isNull(key)) continue
            val value = objectValue.optString(key, "")
            if (value.isNotBlank()) {
                return value
            }
        }
        return ""
    }

    private fun firstPositiveInt(objectValue: JSONObject, vararg keys: String, fallback: Int): Int {
        for (key in keys) {
            val value = objectValue.optInt(key, 0)
            if (value > 0) {
                return value
            }
        }
        return fallback
    }

    private fun firstPositiveLong(objectValue: JSONObject, vararg keys: String, fallback: Long): Long {
        for (key in keys) {
            val value = objectValue.optLong(key, 0L)
            if (value > 0L) {
                return value
            }
        }
        return fallback
    }

    private fun loadCommunityDetail(item: Item, language: Language): CommunityDetail {
        val url = "https://steamcommunity.com/sharedfiles/filedetails/".toHttpUrl().newBuilder()
            .addQueryParameter("id", item.publishedFileId)
        val payload = communityPage(url, language)
        val creatorId = item.creatorSteamId.takeIf { it > 0L }
            ?: threadOwnerRegex.find(payload)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        val creator = extractCreator(payload, creatorId)
        return CommunityDetail(
            title = detailTitleRegex.find(payload)?.groupValues?.get(1)?.let(::stripTagsAndDecode).orEmpty(),
            creatorSteamId = creator?.first ?: creatorId,
            authorName = creator?.second.orEmpty(),
            description = extractDivInnerHtmlById(payload, "highlightContent")?.let(::decodeHtml).orEmpty(),
            screenshotUrls = extractScreenshotUrls(payload),
            requiredItems = extractRequiredItems(payload),
        )
    }

    private fun creatorId(block: String): Long {
        profileIdRegex.find(block)?.groupValues?.get(1)?.toLongOrNull()?.let { return it }
        // Vanity profile URLs have no SteamID64, but data-miniprofile is the account ID.
        val accountId = miniProfileRegex.find(block)?.groupValues?.get(1)?.toUIntOrNull() ?: return 0L
        return if (accountId == 0u) 0L else STEAM_INDIVIDUAL_BASE + accountId.toLong()
    }

    private fun extractCreator(payload: String, owner: Long): Pair<Long, String>? {
        val opening = creatorsBlockRegex.find(payload) ?: return null
        val creators = extractDivInnerHtml(payload, opening.range.last + 1) ?: return null
        for (match in friendBlockRegex.findAll(creators)) {
            val content = extractDivInnerHtml(creators, match.range.last + 1) ?: continue
            val id = creatorId(match.value).takeIf { it > 0L } ?: creatorId(content)
            if (id == 0L || (owner > 0L && owner != id)) continue
            val name = friendNameRegex.find(content)?.groupValues?.get(1)?.let(::stripTagsAndDecode).orEmpty()
            return id to name
        }
        return null
    }

    private fun extractScreenshotUrls(payload: String): List<String> {
        val urls = mutableListOf<String>()
        extractFullScreenshotUrlBlock(payload)?.let { block ->
            fullScreenshotUrlRegex.findAll(block).forEach { match ->
                match.groupValues.getOrNull(1)
                    ?.let { addScreenshotUrl(urls, it) }
            }
        }
        if (urls.isEmpty()) {
            extractScreenshotUrlMapBlock(payload)?.let { block ->
                mappedScreenshotUrlRegex.findAll(block).forEach { match ->
                    match.groupValues.getOrNull(1)
                        ?.let { addScreenshotUrl(urls, it) }
                }
            }
        }
        if (urls.isEmpty()) {
            extractDivInnerHtmlById(payload, "highlight_strip_scroll")?.let { block ->
                screenshotAttributeRegex.findAll(block).forEach { match ->
                    match.groupValues.getOrNull(1)
                        ?.let { addScreenshotUrl(urls, it) }
                }
            }
        }
        if (urls.isEmpty()) {
            enlargedImageRegex.findAll(payload).forEach { match ->
                match.groupValues.getOrNull(1)
                    ?.let { addScreenshotUrl(urls, it) }
                match.groupValues.getOrNull(2)
                    ?.let { addScreenshotUrl(urls, it) }
            }
            enlargedImageFunctionRegex.findAll(payload).forEach { match ->
                match.groupValues.getOrNull(1)
                    ?.let { addScreenshotUrl(urls, it) }
            }
            screenshotAttributeRegex.findAll(payload).forEach { match ->
                match.groupValues.getOrNull(1)
                    ?.let { addScreenshotUrl(urls, it) }
            }
            screenshotSrcsetRegex.findAll(payload).forEach { match ->
                match.groupValues.getOrNull(1)
                    ?.let { addScreenshotUrl(urls, it) }
            }
            quotedSteamImageUrlRegex.findAll(payload).forEach { match ->
                match.groupValues.getOrNull(1)
                    ?.let { addScreenshotUrl(urls, it) }
            }
        }
        if (urls.isEmpty()) {
            previewImageRegex.find(payload)
                ?.groupValues
                ?.getOrNull(1)
                ?.let { addScreenshotUrl(urls, it) }
            ogImageRegex.find(payload)
                ?.groupValues
                ?.getOrNull(1)
                ?.let { addScreenshotUrl(urls, it) }
        }
        return urls.distinctBy(::canonicalImageIdentity)
    }

    private fun addScreenshotUrl(urls: MutableList<String>, rawValue: String) {
        decodeSteamImageUrl(rawValue)
            .split(',')
            .asSequence()
            .map { it.trim().substringBefore(' ').trim() }
            .map(::normalizeSteamImageUrl)
            .filter(::isSteamImageUrl)
            .forEach(urls::add)
    }

    private fun normalizeSteamImageUrl(value: String): String {
        var normalized = value
            .trim()
            .trim('"', '\'', '`')
            .replace("\\/", "/")
            .replace("\\u0026", "&")
            .replace("\\x26", "&")
            .replace("&amp;", "&")
        if (normalized.startsWith("//")) {
            normalized = "https:$normalized"
        }
        return normalized
    }

    private fun decodeSteamImageUrl(value: String): String {
        val decodedHtml = decodeHtml(value)
        return decodeJsonStringLiteral(decodedHtml)?.takeIf(String::isNotBlank) ?: decodedHtml
    }

    private fun isSteamImageUrl(value: String): Boolean {
        val lower = value.lowercase()
        if (!lower.startsWith("https://") && !lower.startsWith("http://")) {
            return false
        }
        if (lower.contains("/public/css/") ||
            lower.contains("/public/shared/css/") ||
            lower.contains("/public/javascript/") ||
            lower.contains("/javascript/") ||
            lower.endsWith(".css") ||
            lower.contains(".css?") ||
            lower.endsWith(".js") ||
            lower.contains(".js?")
        ) {
            return false
        }
        return lower.contains("images.steamusercontent.com/ugc/") ||
            lower.contains("steamuserimages") ||
            lower.contains("images.akamai.steamusercontent.com/ugc/") ||
            lower.contains("/community_assets/images/apps/") ||
            lower.contains("/store_item_assets/steam/apps/")
    }

    private fun canonicalImageIdentity(value: String): String =
        value.substringBefore('?')
            .lowercase()
            .removeSuffix("/")

    private fun extractFullScreenshotUrlBlock(payload: String): String? =
        fullScreenshotUrlBlockRegex.find(payload)
            ?.groupValues
            ?.getOrNull(1)

    private fun extractScreenshotUrlMapBlock(payload: String): String? =
        screenshotUrlMapBlockRegex.find(payload)
            ?.groupValues
            ?.getOrNull(1)

    private fun extractRequiredItems(payload: String): List<ParsedRequiredItem> {
        val container = extractDivInnerHtmlById(payload, "RequiredItems") ?: return emptyList()
        return requiredItemLinkRegex.findAll(container)
            .mapNotNull { match ->
                val publishedFileId = match.groupValues.getOrNull(2)?.takeIf(String::isNotBlank) ?: return@mapNotNull null
                val title = match.groupValues.getOrNull(3)?.let(::stripTagsAndDecode).orEmpty()
                ParsedRequiredItem(
                    publishedFileId = publishedFileId,
                    title = title.ifBlank { "Workshop $publishedFileId" },
                    workshopUrl = match.groupValues.getOrNull(1)?.let(::decodeHtml).orEmpty(),
                )
            }
            .distinctBy { it.publishedFileId }
            .toList()
    }

    private fun enrichRequiredItems(fallbackAppId: Int, items: List<ParsedRequiredItem>, language: Language): List<RequiredItem> {
        if (items.isEmpty()) {
            return emptyList()
        }
        val details = availableDetails(items.map { it.publishedFileId }, language)
        return items.map { item ->
            val detail = details[item.publishedFileId]
            RequiredItem(
                appId = detail?.appId?.takeIf { it > 0 } ?: fallbackAppId,
                publishedFileId = item.publishedFileId,
                title = detail?.title?.ifBlank { item.title } ?: item.title,
                description = detail?.description.orEmpty(),
                previewUrl = detail?.previewUrl.orEmpty(),
                creatorSteamId = detail?.creatorSteamId ?: 0L,
                fileSizeBytes = detail?.fileSizeBytes ?: 0L,
                timeUpdatedEpochSeconds = detail?.timeUpdatedEpochSeconds ?: 0L,
                workshopUrl = item.workshopUrl.ifBlank { "https://steamcommunity.com/sharedfiles/filedetails/?id=${item.publishedFileId}" },
            )
        }
    }

    private fun extractDivInnerHtmlById(payload: String, id: String): String? {
        val openingTag = Regex(
            """<div\b[^>]*\bid="${Regex.escape(id)}"[^>]*>""",
            RegexOption.IGNORE_CASE,
        ).find(payload) ?: return null
        return extractDivInnerHtml(payload, openingTag.range.last + 1)
    }

    private fun extractDivInnerHtml(payload: String, start: Int): String? {
        var depth = 1
        for (match in divRegex.findAll(payload, start)) {
            depth += if (payload[match.range.first + 1] == '/') -1 else 1
            if (depth == 0) return payload.substring(start, match.range.first)
        }
        return null
    }

    private fun authSteamIdOrNull(context: android.content.Context): Long? =
        SteamAuthStore.readSnapshot(context).steamId64.trim().toLongOrNull()

    private fun authSteamIdOrResolve(context: android.content.Context): Long? {
        authSteamIdOrNull(context)?.takeIf { it > 0L }?.let { return it }
        return runCatching {
            SteamLoginCoordinator.verifyRefreshToken(context).trim().toLongOrNull()
        }.getOrNull()
    }

    private fun decodeJsonStringLiteral(encoded: String): String? =
        runCatching {
            JSONTokener("\"$encoded\"").nextValue() as? String
        }.getOrNull()

    private fun stripTagsAndDecode(value: String): String =
        Html.fromHtml(value, Html.FROM_HTML_MODE_LEGACY)
            .toString()
            .replace(whitespaceRegex, " ")
            .trim()

    private fun decodeHtml(value: String): String =
        Html.fromHtml(value, Html.FROM_HTML_MODE_LEGACY).toString().trim()

    private fun estimatedTotal(page: Int, pageSize: Int, count: Int, hasNextPage: Boolean): Int =
        if (hasNextPage) {
            page * pageSize + 1
        } else {
            (page - 1).coerceAtLeast(0) * pageSize + count
        }.coerceAtLeast(count)

    private data class PublicBrowsePage(
        val page: Int,
        val total: Int,
        val items: List<Item>,
        val needsDetails: Boolean = true,
    )

    private data class CommunityDetail(
        val title: String = "",
        val creatorSteamId: Long = 0L,
        val authorName: String = "",
        val description: String = "",
        val screenshotUrls: List<String> = emptyList(),
        val requiredItems: List<ParsedRequiredItem> = emptyList(),
    )

    private data class ParsedRequiredItem(
        val publishedFileId: String,
        val title: String,
        val workshopUrl: String,
    )

    private fun elapsedMs(startedNs: Long): Long =
        TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNs)

    private fun describe(error: Throwable): String =
        error::class.java.simpleName + ": " + (error.message ?: error.toString())

    private companion object {
        const val USER_AGENT = "WorkshopOnAndroid/1.0"
        const val PROFILE_PAGE_SIZE = 30
        const val MAX_DETAILS_PER_REQUEST = 100
        const val STEAM_INDIVIDUAL_BASE = 76561197960265728L
        val htmlOptions = setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)
        val whitespaceRegex = Regex("""\s+""")
        val divRegex = Regex("""</?div\b""", RegexOption.IGNORE_CASE)
        val versionTokenRegex = Regex("""[vV]?\d+(?:\.\d+){1,3}(?:[-+][\w.+-]+)?""")
        val profileNameRegex = Regex("""<span\b[^>]*\bid=["']HeaderUserInfoName["'][^>]*>(.*?)</span>""", htmlOptions)
        val pagingInfoRegex = Regex("""<div\b[^>]*class=["']workshopBrowsePagingInfo["'][^>]*>(.*?)</div>""", htmlOptions)
        val pagingNumberRegex = Regex("""\d[\d,]*""")
        val currentPageRegex = Regex("""<span\b[^>]*class=["']page_current["'][^>]*>\s*(\d+)""", RegexOption.IGNORE_CASE)
        val nextPageRegex = Regex("""<a\b(?=[^>]*class=["']pagebtn["'])[^>]*(?:\?|&amp;|&)p=(\d+)""", RegexOption.IGNORE_CASE)
        val itemBlockRegex = Regex("""<div\b[^>]*class=["']workshopItem["'][^>]*>""", RegexOption.IGNORE_CASE)
        val profileIdRegex = Regex("""/profiles/(\d+)""", RegexOption.IGNORE_CASE)
        val miniProfileRegex = Regex("""data-miniprofile=["'](\d+)["']""", RegexOption.IGNORE_CASE)
        val threadOwnerRegex = Regex("""PublishedFile_Public_(\d+)_\d+""")
        val creatorsBlockRegex = Regex("""<div\b[^>]*class=["']creatorsBlock["'][^>]*>""", RegexOption.IGNORE_CASE)
        val friendBlockRegex = Regex("""<div\b[^>]*class=["']friendBlock\b[^>]*>""", RegexOption.IGNORE_CASE)
        val friendNameRegex = Regex("""<div\b[^>]*class=["']friendBlockContent["'][^>]*>(.*?)(?:<br\b|</div>)""", htmlOptions)
        val changeLogBlockRegex = Regex("""<div\b[^>]*class=["'][^"']*\bchangeLogCtn\b[^"']*["'][^>]*>""", RegexOption.IGNORE_CASE)
        val changeLogHeadlineRegex = Regex("""<div\b[^>]*class=["']changelog\s+headline["'][^>]*>(.*?)</div>""", htmlOptions)
        val changeLogBodyRegex = Regex("""<p\b[^>]*\bid=["']\d+["'][^>]*>(.*?)</p>""", htmlOptions)
        val legacyPublishedFileIdRegex = Regex(
            """(?:\?|&amp;|&)id=(\d+)""",
            setOf(RegexOption.IGNORE_CASE),
        )
        val legacyAppIdRegex = Regex(
            """data-appid="(\d+)"""",
            setOf(RegexOption.IGNORE_CASE),
        )
        val itemPreviewRegex = Regex(
            """class="workshopItemPreviewImage[^"]*"\s+src="([^"]+)"""",
            setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
        )
        val itemTitleRegex = Regex(
            """class="workshopItemTitle ellipsis">(.*?)</div>""",
            setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
        )
        val itemAuthorRegex = Regex(
            """class="workshopItemAuthorName ellipsis">.*?<a\b[^>]*>(.*?)</a>""",
            setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
        )
        val hoverRegex = Regex(
            """SharedFileBindMouseHover\(\s*"sharedfile_(\d+)"\s*,\s*false\s*,\s*(\{.*?\})\s*\);""",
            setOf(RegexOption.DOT_MATCHES_ALL),
        )
        val ssrDataScriptRegex = Regex(
            """<script\b[^>]*\sid\s*=\s*(?:"valve-ssr-data"|'valve-ssr-data')[^>]*>(.*?)</script\s*>""",
            setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
        )
        val ssrRenderContextRegex = Regex(
            """window\.SSR\.renderContext=JSON\.parse\("(.+?)"\);""",
            setOf(RegexOption.DOT_MATCHES_ALL),
        )
        val detailTitleRegex = Regex("""<div\b[^>]*class=["']workshopItemTitle["'][^>]*>(.*?)</div>""", htmlOptions)
        val enlargedImageRegex = Regex(
            """ShowEnlargedImagePreview\(\s*'([^']+)'\s*\).*?<img\b[^>]*\bsrc="([^"]+)"""",
            setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
        )
        val fullScreenshotUrlBlockRegex = Regex(
            """var\s+rgFullScreenshotURLs\s*=\s*\[(.*?)\];""",
            setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
        )
        val fullScreenshotUrlRegex = Regex(
            """['"]url['"]\s*:\s*['"]([^'"]+)['"]""",
            setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
        )
        val screenshotUrlMapBlockRegex = Regex(
            """var\s+rgScreenshotURLs\s*=\s*\{(.*?)\};""",
            setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
        )
        val mappedScreenshotUrlRegex = Regex(
            """['"]\d+['"]\s*:\s*['"]([^'"]+)['"]""",
            setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
        )
        val enlargedImageFunctionRegex = Regex(
            """ShowEnlargedImagePreview\(\s*['"]([^'"]+)['"]""",
            setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
        )
        val screenshotAttributeRegex = Regex(
            """\b(?:data-fullsrc|data-screenshot|data-image|data-preview|data-src|src|href)=["']([^"']*(?:steamusercontent|steamuserimages|steamstatic|akamai|akamaihd)[^"']+)["']""",
            setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
        )
        val screenshotSrcsetRegex = Regex(
            """\bsrcset=["']([^"']*(?:steamusercontent|steamuserimages|steamstatic|akamai|akamaihd)[^"']+)["']""",
            setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
        )
        val quotedSteamImageUrlRegex = Regex(
            """['"]((?:https?:)?\\?/\\?/[^'"]*(?:steamusercontent|steamuserimages|steamstatic|akamai|akamaihd)[^'"]*)['"]""",
            setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
        )
        val previewImageRegex = Regex(
            """<img\b[^>]*id="previewImage"[^>]*\bsrc="([^"]+)"""",
            setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
        )
        val ogImageRegex = Regex(
            """<meta\b[^>]*property="og:image"[^>]*content="([^"]+)"""",
            setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
        )
        val requiredItemLinkRegex = Regex(
            """<a\b[^>]*href="([^"]*filedetails/\?[^"]*\bid=(\d+)[^"]*)"[^>]*>\s*<div\b[^>]*class="requiredItem"[^>]*>(.*?)</div>\s*</a>""",
            setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
        )
    }
}
