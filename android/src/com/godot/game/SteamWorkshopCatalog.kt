package com.godot.game

import android.content.Context
import android.text.Html
import android.os.SystemClock
import android.util.AtomicFile
import android.util.Log
import android.util.LruCache
import com.godot.game.steam.auth.SteamAuthStore
import com.godot.game.steam.auth.SteamLoginCoordinator
import com.godot.game.steam.core.SteamClientIdentity
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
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
import top.apricityx.workshop.steam.protocol.STEAM_PUBLISHED_FILE_QUERY_TYPE_RANKED_BY_TEXT_SEARCH
import top.apricityx.workshop.steam.protocol.STEAM_PUBLISHED_FILE_QUERY_TYPE_RANKED_BY_TREND
import top.apricityx.workshop.steam.protocol.SteamAccountSession
import top.apricityx.workshop.steam.protocol.SteamDirectoryClient
import top.apricityx.workshop.steam.protocol.SteamPublishedFileClient
import top.apricityx.workshop.steam.protocol.SteamPublishedFileDetails
import top.apricityx.workshop.steam.protocol.SteamPublishedFileItem
import top.apricityx.workshop.steam.protocol.SteamPublishedFileQuery
import top.apricityx.workshop.steam.protocol.SteamPublishedFileQueryResult
import top.apricityx.workshop.steam.protocol.SteamProtocolException
import top.apricityx.workshop.steam.protocol.WorkshopChildren
import top.apricityx.workshop.workshop.PublishedFileWebApiUnavailable
import top.apricityx.workshop.workshop.readPublishedFileResponse

class SteamWorkshopCatalog internal constructor(
    private val context: Context,
    private val lookupChildren: suspend (List<ULong>) -> Map<String, WorkshopChildren>,
    private val lookupUpdates: (suspend (List<ULong>, Int) -> Map<ULong, SteamPublishedFileDetails>)? = null,
    private val clients: (WorkshopHttpRouteMode, Boolean) -> Call.Factory,
) {
    constructor(context: Context) : this(context, publicChildLookup(context.applicationContext), clients = { mode, detail ->
        SteamWorkshopDirectAccess.buildClient(context, mode) {
            connectTimeout(3, TimeUnit.SECONDS)
            readTimeout(if (detail) 8 else 18, TimeUnit.SECONDS)
            writeTimeout(if (detail) 8 else 12, TimeUnit.SECONDS)
            // Detail requests retain their original 8 seconds even when a backup is available.
            callTimeout(if (detail) 12 else 25, TimeUnit.SECONDS)
            protocols(listOf(Protocol.HTTP_1_1))
            connectionPool(ConnectionPool(4, 30, TimeUnit.SECONDS))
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

    private val directoryClient by lazy {
        SteamWorkshopDirectAccess.buildClient(context) {
            connectTimeout(3, TimeUnit.SECONDS)
            callTimeout(6, TimeUnit.SECONDS)
            protocols(listOf(Protocol.HTTP_1_1))
        }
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

    data class FrontPage(val result: SearchResult, val stale: Boolean)

    data class ChildReport(val children: WorkshopChildren, val updated: Long, val checkedAtMs: Long)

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
        val childReport: ChildReport? = null,
        val contentManifestId: String = "",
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
        val weekly = sortOption == SortOption.MOST_POPULAR && timeWindow == TimeWindow.ONE_WEEK
        if (weekly && query.isNotBlank()) {
            return runBlocking { searchWithAuthenticatedFallback(query, page, pageSize, sortOption, timeWindow) }
        }
        val language = language()
        val result = try {
            searchPublic(query, page, pageSize, true, sortOption, timeWindow, language = language)
        } catch (failure: IOException) {
            // Only the unfiltered weekly trend has an equivalent CM request. Do not silently
            // change the selected filter, or persist account-dependent results in the public cache.
            if (!weekly || query.isNotBlank()) throw failure
            val app = context.applicationContext
            val steamId = authSteamIdOrNull(app)?.takeIf { it > 0 } ?: throw failure
            val auth = SteamAuthStore.readAuthMaterial(app) ?: throw failure
            return runBlocking { searchAuthenticated(auth.accountName, auth.refreshToken, steamId, "", page, pageSize) }
        }
        if (page == 1 && result.page == 1 && query.isBlank() && result.items.isNotEmpty()) {
            saveFrontPage(frontPageKey(pageSize, sortOption, timeWindow, language), result)
        }
        return result
    }

    // A single, short-lived public page. Never write raw HTML, search terms, account results,
    // file URLs or download credentials. The Activity reads it only on initial navigation.
    private fun frontPageKey(size: Int, sort: SortOption, window: TimeWindow, language: Language = language()) =
        "${language.steamName}:$size:$sort:$window"

    private fun frontPageFile() = AtomicFile(File(context.cacheDir, "workshop-front-v1.json"))

    fun cachedFrontPage(size: Int, sort: SortOption, window: TimeWindow): FrontPage? {
        val text = synchronized(frontPageLock) {
            val cache = frontPageFile()
            if (cache.baseFile.length() !in 1L..MAX_PAGE_BYTES) return null
            try { cache.readFully().decodeToString() } catch (_: IOException) { return null }
        }
        return try {
            val data = JSONObject(text)
            val saved = data.getLong("saved")
            val age = System.currentTimeMillis() - saved
            if (data.getString("key") != frontPageKey(size, sort, window) || age !in 0L..MAX_PREVIEW_AGE_MS) return null
            val stale = age > FRONT_PAGE_TTL_MS
            val rows = data.getJSONArray("items")
            if (rows.length() !in 1..50) return null
            val items = List(rows.length()) {
                val row = rows.getJSONObject(it)
                val item = parseDetail(row) ?: return null
                if (stale) item else item.copy(childReport = childReport(row, saved))
            }
            FrontPage(SearchResult(data.getInt("total"), 1, items), stale)
        } catch (_: JSONException) { null }
    }

    private fun saveFrontPage(key: String, page: SearchResult) {
        val rows = JSONArray()
        for (item in page.items) {
            rows.put(JSONObject().put("result", 1).put("publishedfileid", item.publishedFileId)
                .put("consumer_appid", item.appId).put("title", item.title).put("author_name", item.authorName)
                .put("description", item.description).put("preview_url", item.previewUrl)
                .put("creator", item.creatorSteamId).put("file_size", item.fileSizeBytes)
                .put("subscriptions", item.subscriptions).put("views", item.views)
                .put("time_created", item.timeCreatedEpochSeconds).put("time_updated", item.timeUpdatedEpochSeconds)
                .put("tags", JSONArray(item.tags)).put("mod_version", item.modVersion).apply {
                    item.freshChildren()?.let { children ->
                        put("file_type", 0).put("num_children", children.count)
                        children.ids?.let { put("children", JSONArray(it)) }
                    }
                })
        }
        val bytes = JSONObject().put("key", key).put("saved", System.currentTimeMillis())
            .put("total", page.total).put("items", rows).toString().encodeToByteArray()
        if (bytes.size > MAX_PAGE_BYTES) return
        synchronized(frontPageLock) {
            val file = frontPageFile()
            val stream = try { file.startWrite() } catch (_: IOException) { return }
            try {
                stream.write(bytes)
                file.finishWrite(stream)
            } catch (_: IOException) { file.failWrite(stream) }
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
        val client = directoryClient
        val publishedFileClient = SteamPublishedFileClient(
            directoryClient = SteamDirectoryClient(client),
            sessionFactory = { identity.createSession(client, WORKSHOP_CM_CONNECT_MS) },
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

    /** Browsing and prerequisites never opt into this account-bound path. */
    fun loadUpdateDetails(ids: Collection<String>, steamIds: Collection<String>): Map<String, Item> =
        loadDetails(ids, language(), steamIds = steamIds.toSet())

    private suspend fun authenticatedUpdates(ids: List<ULong>, language: Int): Map<ULong, SteamPublishedFileDetails>? {
        val app = context.applicationContext
        val login = SteamAuthStore.readSnapshot(app)
        if (login.needsLogin() || !login.canVerify()) return null
        val auth = SteamAuthStore.readAuthMaterial(app) ?: return null
        val steamId = auth.steamId64.toLongOrNull()?.takeIf { it > 0L } ?: return null
        val identity = SteamClientIdentity(app)
        val account = SteamAccountSession(auth.accountName, steamId, auth.refreshToken, machineName = identity.machineName)
        val api = SteamPublishedFileClient(SteamDirectoryClient(directoryClient)) {
            identity.createSession(directoryClient, WORKSHOP_CM_CONNECT_MS)
        }
        return api.workshopDetails(login, account, ids, language)
    }

    private fun loadDetails(
        ids: Collection<String>,
        language: Language,
        optional: Boolean = false,
        steamIds: Set<String> = emptySet(),
    ): Map<String, Item> {
        if (ids.isEmpty()) return emptyMap()
        val details = linkedMapOf<String, Item>()
        for (batch in ids.chunked(MAX_DETAILS_PER_REQUEST)) {
            val body = FormBody.Builder()
                .add("itemcount", batch.size.toString())
                .add("language", language.steamName)
                .add("appid", SteamWorkshopPreferences.DEFAULT_APP_ID.toString())
                .apply {
                    batch.forEachIndexed { index, id -> add("publishedfileids[$index]", id) }
                }
                .build()
            val request = Request.Builder()
                .url("https://api.steampowered.com/ISteamRemoteStorage/GetPublishedFileDetails/v1/")
                .header("Accept-Language", language.header)
                .post(body)
                .build()
            val call = detailClient.newCall(request)
            if (optional) call.timeout().timeout(2, TimeUnit.SECONDS)
            val payload = try {
                call.readPublishedFileResponse()
            } catch (failure: PublishedFileWebApiUnavailable) {
                val eligible = batch.mapNotNull { id ->
                    if (id !in steamIds) null else id.toULongOrNull()?.takeIf { it > 0uL && it.toString() == id }
                }
                if (steamIds.isEmpty() || Thread.currentThread().isInterrupted) throw failure
                // A failed station-only batch must not discard other batches in a mixed library.
                if (eligible.isEmpty()) continue
                val rows = runBlocking {
                    withTimeoutOrNull(8_000L) {
                        (lookupUpdates ?: ::authenticatedUpdates)(eligible, language.code)
                    } ?: throw failure
                }
                for (id in eligible) {
                    val row = rows[id] ?: continue
                    if (row.item.publishedFileId != id || row.item.appId.toInt() != SteamWorkshopPreferences.DEFAULT_APP_ID) continue
                    details[id.toString()] = row.item.toCatalogItem(
                        contentManifestId = if (row.fileUrl.isBlank() && row.hcontentFile > 0uL) row.hcontentFile.toString() else "",
                    )
                }
                continue
            }
            val response = try {
                JSONObject(payload).optJSONObject("response") ?: continue
            } catch (_: JSONException) {
                throw IOException("Invalid Steam Workshop details")
            }
            if (response.has("result") && response.optInt("result") != 1) continue
            val array = response.optJSONArray("publishedfiledetails") ?: continue
            for (index in 0 until array.length()) {
                val item = parseDetail(array.optJSONObject(index) ?: continue) ?: continue
                if (item.publishedFileId in batch) details[item.publishedFileId] = item
            }
        }
        return details
    }

    // A public page is still useful when the legacy WebAPI is unavailable. Explicit
    // library update checks handle transport failures separately from item denials.
    private fun availableDetails(ids: List<String>, language: Language, optional: Boolean = false): Map<String, Item> = try {
        loadDetails(ids, language, optional)
    } catch (_: IOException) {
        emptyMap()
    } catch (_: JSONException) {
        emptyMap()
    }

    private data class RequirementKey(val app: Int, val id: String, val updated: Long, val language: Language)
    private data class Requirements(val checkedAt: Long, val items: List<RequiredItem>)
    private val requirements = LruCache<RequirementKey, Requirements>(64)

    private fun Item.freshChildren(): WorkshopChildren? = childReport?.takeIf {
        it.updated > 0 && it.updated == timeUpdatedEpochSeconds &&
            System.currentTimeMillis() - it.checkedAtMs in 0L..FRONT_PAGE_TTL_MS
    }?.children

    private fun childReport(row: JSONObject, timestamp: Long): ChildReport? {
        if (row.optString("file_type") != "0" || row.optInt("consumer_appid") != SteamWorkshopPreferences.DEFAULT_APP_ID) return null
        val count = row.optString("num_children").toIntOrNull() ?: return null
        val children = row.optJSONArray("children")
        if (children == null && !row.isNull("children")) return null
        val ids = if (children == null) emptyList() else List(children.length()) { index ->
            children.optJSONObject(index)?.optString("publishedfileid") ?: children.optString(index)
        }
        val report = WorkshopChildren.from(row.optString("publishedfileid"), count, ids) ?: return null
        return ChildReport(report, row.optLong("time_updated"), timestamp)
    }

    private fun Item.requirementKey(language: Language) = RequirementKey(appId, publishedFileId, timeUpdatedEpochSeconds, language)

    private fun knownRequirements(item: Item, language: Language): List<RequiredItem>? {
        val report = item.freshChildren()
        val cached = requirements.get(item.requirementKey(language))
        if (cached != null && SystemClock.elapsedRealtime() - cached.checkedAt in 0L..60_000L &&
            (report == null || report.count == 0 && cached.items.isNotEmpty() || report.count == cached.items.size &&
                (report.ids == null || report.ids == cached.items.map { it.publishedFileId }))) {
            Log.i("STS2WorkshopPerf", "dependencies source=detail count=${cached.items.size}")
            return cached.items
        }
        // Steam SSR often returns children=[] even for items with multiple dependencies.
        // Only an explicit zero or a complete, distinct list of IDs proves the dependency set.
        return report?.ids?.let { ids ->
            Log.i("STS2WorkshopPerf", "dependencies source=listing count=${ids.size}")
            ids.map { requiredItem(item.appId, it) }
        }
    }

    private fun resolvedRequirements(item: Item, language: Language, list: List<RequiredItem>): List<RequiredItem> {
        requirements.put(item.requirementKey(language), Requirements(SystemClock.elapsedRealtime(), list))
        return list
    }

    private fun publicChildren(items: List<Item>): Map<String, WorkshopChildren> = try {
        runBlocking {
            withTimeoutOrNull(4_500L) { lookupChildren(items.map { it.publishedFileId.toULong() }) }.orEmpty()
        }
    } catch (_: IOException) {
        emptyMap()
    } catch (_: SteamProtocolException) {
        emptyMap()
    } catch (_: kotlinx.serialization.SerializationException) {
        emptyMap()
    }

    private fun cmRequirements(item: Item, rows: Map<String, WorkshopChildren>): List<RequiredItem>? {
        val ids = rows[item.publishedFileId]?.ids ?: return null
        if (item.freshChildren()?.count?.let { it != ids.size } == true) return null
        Log.i("STS2WorkshopPerf", "dependencies source=cm count=${ids.size}")
        return ids.map { requiredItem(item.appId, it) }
    }

    fun loadPrerequisites(item: Item): List<RequiredItem> {
        val language = language()
        knownRequirements(item, language)?.let { return it }
        val required = try {
            pageRequirements(item, communityItemPage(item, language))
        } catch (error: IOException) {
            // A blocked Community route need not also block the public Steam protocol.
            cmRequirements(item, publicChildren(listOf(item))) ?: throw error
        }
        return resolvedRequirements(item, language, required)
    }

    fun interface SessionCheck {
        @Throws(IOException::class) fun check()
    }

    fun loadPrerequisiteBatch(items: List<Item>, session: SessionCheck): Map<String, List<RequiredItem>> {
        session.check()
        if (items.size == 1) return mapOf(items.first().publishedFileId to loadPrerequisites(items.first()))
        val language = language()
        val result = linkedMapOf<String, List<RequiredItem>>()
        val pending = ArrayList<Item>()
        for (item in items) {
            val known = knownRequirements(item, language)
            if (known == null) pending.add(item) else result[item.publishedFileId] = known
        }
        for (batch in pending.chunked(MAX_DETAILS_PER_REQUEST)) {
            session.check()
            val rows = publicChildren(batch)
            val incomplete = ArrayList<Item>()
            for (item in batch) {
                val required = cmRequirements(item, rows)
                if (required == null) incomplete.add(item)
                else result[item.publishedFileId] = resolvedRequirements(item, language, required)
            }
            // Only unresolved rows need HTML. Bound the fan-out and keep selection order.
            for (group in incomplete.chunked(3)) {
                session.check()
                val lists = runBlocking {
                    group.map { item -> async(Dispatchers.IO) {
                        val required = pageRequirements(item, communityItemPage(item, language))
                        resolvedRequirements(item, language, required)
                    } }.awaitAll()
                }
                group.forEachIndexed { index, item -> result[item.publishedFileId] = lists[index] }
            }
        }
        return result
    }

    fun loadDetail(item: Item): Detail {
        val language = language()
        val api = if (item.needsDetails()) {
            availableDetails(listOf(item.publishedFileId), language)[item.publishedFileId]
        } else null
        val merged = if (api == null) item else item.mergeDetails(api)
        val loaded = try {
            loadCommunityDetail(merged, language)
        } catch (failure: IOException) {
            if (api == null && item.needsDetails()) throw failure
            null
        }
        val community = loaded ?: CommunityDetail()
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
            requiredItems = loaded?.requiredItems?.let {
                resolvedRequirements(merged, language, enrichRequiredItems(it, language))
            } ?: knownRequirements(merged, language).orEmpty(),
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
        val client = directoryClient
        val account = SteamAccountSession(
            accountName = accountName,
            steamId = steamId,
            refreshToken = refreshToken,
            machineName = identity.machineName,
        )
        val publishedFileClient = SteamPublishedFileClient(
            directoryClient = SteamDirectoryClient(client),
            sessionFactory = { identity.createSession(client, WORKSHOP_CM_CONNECT_MS) },
        )
        val result = withTimeoutOrNull(8_000L) {
            publishedFileClient.queryFiles(
                account = account,
                query = SteamPublishedFileQuery(
                    appId = SteamWorkshopPreferences.DEFAULT_APP_ID.toUInt(),
                    searchText = query.trim(),
                    queryType = if (query.isBlank()) STEAM_PUBLISHED_FILE_QUERY_TYPE_RANKED_BY_TREND
                        else STEAM_PUBLISHED_FILE_QUERY_TYPE_RANKED_BY_TEXT_SEARCH,
                    page = page.coerceAtLeast(1),
                    pageSize = pageSize.coerceIn(1, 50),
                    language = language().code,
                ),
            )
        } ?: throw IOException("Steam Workshop query timed out")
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
        language: Language = language(),
    ): SearchResult {
        val safePage = page.coerceAtLeast(1)
        val safePageSize = pageSize.coerceIn(1, 50)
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
        val started = System.nanoTime()
        val html = communityPage(url, language, routeMode)
        val loaded = System.nanoTime()
        val pageResult = parsePublicBrowsePage(html, safePage, safePageSize)
        val parsed = System.nanoTime()
        val items = if (enrichDetails && pageResult.needsDetails) enrichPublicItems(pageResult.items, language) else pageResult.items
        Log.i("STS2WorkshopPerf", "browse http_ms=${(loaded - started) / 1_000_000} parse_ms=${(parsed - loaded) / 1_000_000} enrich_ms=${elapsedMs(parsed)} rows=${items.size}")
        return SearchResult(pageResult.total, pageResult.page, items)
    }

    private fun communityPage(
        url: HttpUrl.Builder,
        language: Language,
        routeMode: WorkshopHttpRouteMode = WorkshopHttpRouteMode.DEFAULT,
        itemPage: Boolean = false,
    ): String {
        val request = Request.Builder()
            .url(url.addQueryParameter("l", language.steamName).build())
            .header("User-Agent", USER_AGENT)
            .header("Accept-Language", language.header)
            .build()
        val client = if (routeMode == WorkshopHttpRouteMode.DEFAULT) browseClient else clients(routeMode, false)
        val call = client.newCall(request)
        if (itemPage) call.timeout().timeout(12, TimeUnit.SECONDS)
        call.execute().use { response ->
            if (!response.isSuccessful) throw IOException("Steam workshop page failed: HTTP ${response.code}")
            return response.body?.string().orEmpty()
        }
    }

    private fun parsePublicBrowsePage(payload: String, page: Int, pageSize: Int): PublicBrowsePage {
        parseSsrBrowsePage(payload, page, pageSize)?.let { return it }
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
        // Steam also serves rate-limit and error pages with HTTP 200. They are not a
        // successful empty result and must not replace a previously usable listing.
        throw IOException("Steam did not return a Workshop browse page")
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
            childReport = childReport(objectValue, System.currentTimeMillis()),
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

    private fun SteamPublishedFileItem.toCatalogItem(contentManifestId: String = ""): Item =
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
            childReport = children?.let { ChildReport(it, timeUpdatedEpochSeconds, System.currentTimeMillis()) },
            contentManifestId = contentManifestId,
        )

    private fun parseDetail(objectValue: JSONObject): Item? {
        val result = objectValue.optInt("result", 0)
        val publishedFileId = objectValue.optString("publishedfileid", "").toULongOrNull() ?: return null
        if (result != 1 || objectValue.optInt("visibility") == 2 || objectValue.optBoolean("banned") || objectValue.optInt("banned") != 0) {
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
            contentManifestId = contentManifestId(objectValue),
        )
    }

    private fun contentManifestId(row: JSONObject): String {
        if (!row.isNull("file_url") && row.optString("file_url").isNotBlank()) return ""
        val expected = SteamWorkshopPreferences.DEFAULT_APP_ID.toString()
        val consumer = row.optString("consumer_app_id", "")
        val alias = row.optString("consumer_appid", "")
        if (consumer != expected && alias != expected ||
            row.has("consumer_app_id") && consumer != expected || row.has("consumer_appid") && alias != expected) return ""
        val manifest = row.optString("hcontent_file", "")
        return manifest.takeIf { value -> value.toULongOrNull()?.let { it > 0uL && it.toString() == value } == true }.orEmpty()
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

    private fun communityItemPage(item: Item, language: Language): String {
        val url = "https://steamcommunity.com/sharedfiles/filedetails/".toHttpUrl().newBuilder()
            .addQueryParameter("id", item.publishedFileId)
        val payload = communityPage(url, language, itemPage = true)
        if (!detailTitleRegex.containsMatchIn(payload) && !payload.contains("id=\"highlightContent\"")) {
            throw IOException("Steam did not return a Workshop details page")
        }
        val id = publishedIdRegex.find(payload)?.groupValues?.get(1)
        if (id != null && id != item.publishedFileId) throw IOException("Steam returned a different Workshop item")
        return payload
    }

    private fun loadCommunityDetail(item: Item, language: Language): CommunityDetail {
        val payload = communityItemPage(item, language)
        val creatorId = item.creatorSteamId.takeIf { it > 0L }
            ?: threadOwnerRegex.find(payload)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        val creator = extractCreator(payload, creatorId)
        return CommunityDetail(
            title = detailTitleRegex.find(payload)?.groupValues?.get(1)?.let(::stripTagsAndDecode).orEmpty(),
            creatorSteamId = creator?.first ?: creatorId,
            authorName = creator?.second.orEmpty(),
            description = extractDivInnerHtmlById(payload, "highlightContent")?.let(::decodeHtml).orEmpty(),
            screenshotUrls = extractScreenshotUrls(payload),
            // A partial page may still have useful text. Never cache it as a dependency check.
            requiredItems = try { pageRequirements(item, payload) } catch (_: IOException) { null },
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

    private fun requiredItem(appId: Int, id: String, title: String = ""): RequiredItem = RequiredItem(
        appId, id, title.ifBlank { "Workshop $id" }, "", "", 0L, 0L, 0L,
        "https://steamcommunity.com/sharedfiles/filedetails/?id=$id",
    )

    private fun pageRequirements(item: Item, payload: String): List<RequiredItem> {
        val expected = item.freshChildren()?.count
        if (!publishedIdRegex.containsMatchIn(payload) || !payload.contains("id=\"rightContents\"") ||
            !payload.contains("</html>", ignoreCase = true)) {
            throw IOException("Incomplete Steam Workshop dependency page")
        }
        val opening = requiredContainerRegex.find(payload)
        if (opening == null) {
            if (expected != null && expected > 0 || payload.contains("requiredItem", ignoreCase = true)) {
                throw IOException("Steam Workshop dependency list missing")
            }
            Log.i("STS2WorkshopPerf", "dependencies source=community count=0")
            return emptyList()
        }
        val block = extractDivInnerHtml(payload, opening.range.last + 1)
            ?: throw IOException("Incomplete Steam Workshop dependency list")
        val items = requiredItemLinkRegex.findAll(block).map { match ->
            requiredItem(item.appId, match.groupValues[2], stripTagsAndDecode(match.groupValues[3]))
        }.toList()
        val count = requiredEntryRegex.findAll(block).count()
        if (count == 0 || expected != null && expected > 0 && expected != count ||
            WorkshopChildren.from(item.publishedFileId, count, items.map { it.publishedFileId })?.ids == null) {
            throw IOException("Incomplete Steam Workshop dependency IDs")
        }
        Log.i("STS2WorkshopPerf", "dependencies source=community count=$count")
        return items
    }

    // Display metadata is not evidence of a dependency. Query only missing entries, in one batch,
    // after checking their real install directories; preserve the exact IDs if the API is down.
    fun enrichRequiredItems(items: List<RequiredItem>): List<RequiredItem> = enrichRequiredItems(items, language())

    private fun enrichRequiredItems(items: List<RequiredItem>, language: Language): List<RequiredItem> {
        val ids = items.mapNotNull { if (it.timeUpdatedEpochSeconds <= 0) it.publishedFileId else null }
        if (ids.isEmpty()) return items
        val details = availableDetails(ids, language, optional = true)
        if (details.isEmpty()) return items
        return items.map { item ->
            val detail = details[item.publishedFileId] ?: return@map item
            item.copy(
                appId = detail.appId.takeIf { it > 0 } ?: item.appId,
                title = detail.title.ifBlank { item.title },
                description = detail.description,
                previewUrl = detail.previewUrl,
                creatorSteamId = detail.creatorSteamId,
                fileSizeBytes = detail.fileSizeBytes,
                timeUpdatedEpochSeconds = detail.timeUpdatedEpochSeconds,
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
        val requiredItems: List<RequiredItem>? = null,
    )

    private fun elapsedMs(startedNs: Long): Long =
        TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNs)

    private fun describe(error: Throwable): String =
        error::class.java.simpleName + ": " + (error.message ?: error.toString())

    private companion object {
        fun publicChildLookup(context: Context): suspend (List<ULong>) -> Map<String, WorkshopChildren> {
            val api by lazy {
                val http = SteamWorkshopDirectAccess.buildClient(context) {
                    connectTimeout(3, TimeUnit.SECONDS)
                    callTimeout(4, TimeUnit.SECONDS)
                }
                val identity = SteamClientIdentity(context)
                SteamPublishedFileClient(SteamDirectoryClient(http)) { identity.createSession(http, 4_000L) }
            }
            return { ids -> api.publicChildren(SteamWorkshopPreferences.DEFAULT_APP_ID.toUInt(), ids) }
        }

        const val USER_AGENT = "WorkshopOnAndroid/1.0"
        const val PROFILE_PAGE_SIZE = 30
        val frontPageLock = Any()
        const val FRONT_PAGE_TTL_MS = 5 * 60_000L
        const val MAX_PREVIEW_AGE_MS = 24 * 60 * 60_000L
        const val MAX_PAGE_BYTES = 512 * 1024L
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
        val publishedIdRegex = Regex("""\bvar\s+publishedfileid\s*=\s*["'](\d+)["']""", RegexOption.IGNORE_CASE)
        val requiredContainerRegex = Regex("""<div\b[^>]*\bid=["']RequiredItems["'][^>]*>""", RegexOption.IGNORE_CASE)
        val requiredEntryRegex = Regex("""<div\b[^>]*\bclass=["'][^"']*\brequiredItem\b[^"']*["']""", RegexOption.IGNORE_CASE)
        val requiredItemLinkRegex = Regex(
            """<a\b[^>]*href="([^"]*filedetails/\?[^"]*\bid=(\d+)[^"]*)"[^>]*>\s*<div\b[^>]*class="requiredItem"[^>]*>(.*?)</div>\s*</a>""",
            setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
        )
    }
}
