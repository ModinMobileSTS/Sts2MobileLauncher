package com.godot.game

import android.app.Application
import java.io.IOException
import java.io.InterruptedIOException
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import top.apricityx.workshop.steam.protocol.SteamPublishedFileDetails
import top.apricityx.workshop.steam.protocol.SteamPublishedFileItem
import top.apricityx.workshop.steam.protocol.WorkshopChildren

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35], application = Application::class, shadows = [AndroidLinuxTestShadow::class])
class SteamWorkshopCatalogParsingTest {
    @Test fun authorPagesSliceAcrossSteamBoundariesAndEnrichOnlyTheRequestedWindow() {
        val batches = mutableListOf<List<Int>>()
        val catalog = catalog(SteamWorkshopPreferences.Language.TCHINESE) { request ->
            assertTrue(request.header("Accept-Language")!!.startsWith("zh-TW"))
            when (request.url.encodedPath) {
                "/profiles/$AUTHOR/myworkshopfiles/" -> {
                    assertEquals("2868840", request.url.queryParameter("appid"))
                    assertEquals("tchinese", request.url.queryParameter("l"))
                    val page = request.url.queryParameter("p")!!.toInt()
                    // Profile pages silently use 9 for unsupported sizes, including 20.
                    val size = request.url.queryParameter("numperpage")!!.toInt().takeIf { it in listOf(9, 18, 30) } ?: 9
                    val first = (page - 1) * size + 1
                    val last = minOf(page * size, 43)
                    buildString {
                        append("""<span id="HeaderUserInfoName"><a href="/id/vanity">A &amp; B</a></span>""")
                        append("""<div class="workshopBrowsePagingInfo">目前顯示第 $first-$last 項，共 43 項</div>""")
                        append("""<span class="page_current">$page</span>""")
                        for (id in first..last) {
                            append("""
                                <div data-panel="x" class="workshopItem">
                                    <a href="/sharedfiles/filedetails/?id=$id" data-appid="2868840"><div class="workshopItemPreviewHolder"></div></a>
                                    <div class="workshopItemTitle ellipsis">模組 $id</div>
                                    <div class="workshopItemApp">Slay the Spire 2</div>
                                </div>
                                <script>SharedFileBindMouseHover( "sharedfile_$id", false, {"description":"內容 $id"} );</script>
                            """)
                        }
                    }
                }
                WEB_API -> {
                    val ids = request.detailsIds("tchinese")
                    batches.add(ids)
                    details(ids) { id ->
                        put("consumer_app_id", if (id == 36) 99 else 2868840)
                        put("creator", if (id == 29) "76561197960265771" else AUTHOR.toString())
                        put("tags", JSONArray().put(JSONObject().put("tag", "Relics")))
                    }
                }
                else -> error("Unexpected URL ${request.url}")
            }
        }
        val middle = catalog.searchByAuthor(AUTHOR, 2, 20)
        val last = catalog.searchByAuthor(AUTHOR, 3, 20)
        assertEquals(2, middle.page)
        assertEquals(43, middle.total)
        assertEquals((21..40).filterNot { it == 29 || it == 36 }, middle.items.map { it.publishedFileId.toInt() })
        assertEquals(listOf("41", "42", "43"), last.items.map { it.publishedFileId })
        assertEquals(listOf((21..40).toList(), (41..43).toList()), batches)
        val item = middle.items.first()
        assertEquals("A & B", item.authorName)
        assertEquals(AUTHOR, item.creatorSteamId)
        assertEquals("模組 21", item.title)
        assertEquals("內容 21", item.description)
        assertEquals(1000L, item.timeCreatedEpochSeconds)
        assertEquals(2000L, item.timeUpdatedEpochSeconds)
        assertEquals(listOf("Relics"), item.tags)
    }

    @Test fun localizedBrowseSurvivesUntranslatedDetailsAndCanExpandAMatchingPreview() {
        val catalog = catalog(SteamWorkshopPreferences.Language.SCHINESE) { request ->
            assertEquals("schinese", request.url.queryParameter("l"))
            assertTrue(request.header("Accept-Language")!!.startsWith("zh-CN"))
            when (request.url.encodedPath) {
                "/workshop/browse/" -> browsePage()
                "/sharedfiles/filedetails/" -> {
                    val content = if (request.url.queryParameter("id") == "1") {
                        "English content instead of the selected language"
                    } else {
                        "第二个<br>模组<div>完整内容</div>结尾"
                    }
                    """<div class="workshopItemTitle">English title</div><div class="workshopItemDescription" id="highlightContent">$content</div>"""
                }
                else -> error("A complete SSR page must not fetch additional files: ${request.url}")
            }
        }
        val result = catalog.search("", 1, 30)
        val item = result.items.first()
        assertEquals("Author", item.authorName)
        assertEquals(listOf("Cards", "Relics"), item.tags)
        assertEquals("1.7.3", item.modVersion)
        assertEquals(1099L, item.timeCreatedEpochSeconds)
        val detail = catalog.loadDetail(item)
        assertEquals("模组 1", detail.item.title)
        assertEquals("第一项的描述", detail.description)
        assertEquals(detail.description, detail.item.description)
        assertEquals("1.7.3", detail.item.modVersion)
        val expanded = catalog.loadDetail(result.items.last())
        assertTrue(expanded.description.contains("完整内容"))
        assertTrue(expanded.description.endsWith("结尾"))
    }

    @Test fun publicFrontPageKeepsLocalizedFieldsWithoutCrossingFiltersOrLanguage() {
        val cn = SteamWorkshopPreferences.Language.SCHINESE
        val catalog = catalog(cn) { browsePage() }
        val sort = SteamWorkshopCatalog.SortOption.MOST_POPULAR
        val window = SteamWorkshopCatalog.TimeWindow.ONE_WEEK
        val page = catalog.search("", 1, 30, sort, window)
        val reopened = catalog(cn) { error("Reading a saved page must not contact Steam") }
        assertEquals(page, reopened.cachedFrontPage(30, sort, window)?.result)
        assertNull(reopened.cachedFrontPage(30, SteamWorkshopCatalog.SortOption.MOST_RECENT, window))
        assertNull(reopened.cachedFrontPage(30, sort, SteamWorkshopCatalog.TimeWindow.ALL_TIME))
        assertNull(reopened.cachedFrontPage(10, sort, window))
        SteamWorkshopPreferences.setChoice(RuntimeEnvironment.getApplication(), "language", SteamWorkshopPreferences.Language.ENGLISH)
        assertNull(reopened.cachedFrontPage(30, sort, window))
    }

    @Test fun failedDetailsNeverMeanNoDependenciesAndNewVersionsInvalidatePreflight() {
        var page = "<html>Service unavailable</html>"
        val catalog = catalog(SteamWorkshopPreferences.Language.SCHINESE) { request ->
            when (request.url.encodedPath) {
                "/workshop/browse/" -> browsePage()
                "/sharedfiles/filedetails/" -> page
                WEB_API -> details(request.detailsIds("schinese")) { put("title", "Shared API") }
                else -> error("Unexpected path ${request.url.encodedPath}")
            }
        }
        val item = catalog.search("", 1, 30).items.first()
        assertTrue(catalog.loadDetail(item).requiredItems.isEmpty())
        assertThrows(java.io.IOException::class.java) { catalog.loadPrerequisites(item) }
        page = communityDetails("1", "73")
        val detail = catalog.loadDetail(item)
        assertEquals("73", detail.requiredItems.single().publishedFileId)
        page = communityDetails("1")
        assertEquals(detail.requiredItems, catalog.loadPrerequisites(detail.item))
        assertTrue(catalog.loadPrerequisites(item.copy(timeUpdatedEpochSeconds = 2040)).isEmpty())
    }

    @Test fun emptyChildArrayDoesNotOverrideAPositiveCountAndFreshZeroIsExplicit() {
        val catalog = catalog(SteamWorkshopPreferences.Language.SCHINESE) { request ->
            when (request.url.encodedPath) {
                "/workshop/browse/" -> browsePage { id ->
                    put("num_children", if (id == 1) 0 else 2).put("children", JSONArray())
                }
                "/sharedfiles/filedetails/" -> if (request.url.queryParameter("id") == "2") {
                    communityDetails("2", "73", "74")
                } else throw java.io.IOException("Community unavailable")
                else -> error("The dependency check must not wait for decorative metadata")
            }
        }
        val rows = catalog.search("", 1, 30).items
        assertTrue(catalog.loadPrerequisites(rows.first()).isEmpty())
        assertEquals(listOf("73", "74"), catalog.loadPrerequisites(rows.last()).map { it.publishedFileId })
        assertThrows(java.io.IOException::class.java) {
            catalog.loadPrerequisites(rows.first().copy(timeUpdatedEpochSeconds = 3000))
        }
    }

    @Test fun stalePreviewCannotAuthorizeEmptyDependenciesOrCrossItsMaximumAge() {
        val catalog = catalog(SteamWorkshopPreferences.Language.SCHINESE) { request ->
            if (request.url.encodedPath != "/workshop/browse/") throw java.io.IOException("Offline")
            browsePage { put("num_children", 0).put("children", JSONArray()) }
        }
        val sort = SteamWorkshopCatalog.SortOption.MOST_POPULAR
        val window = SteamWorkshopCatalog.TimeWindow.ONE_WEEK
        catalog.search("", 1, 30)
        val fresh = requireNotNull(catalog.cachedFrontPage(30, sort, window))
        assertTrue(catalog.loadPrerequisites(fresh.result.items.first()).isEmpty())
        val file = java.io.File(RuntimeEnvironment.getApplication().cacheDir, "workshop-front-v1.json")
        val page = JSONObject(file.readText())
        file.writeText(page.put("saved", System.currentTimeMillis() - 3600_000L).toString())
        val stale = requireNotNull(catalog.cachedFrontPage(30, sort, window))
        assertTrue(stale.stale)
        assertThrows(java.io.IOException::class.java) { catalog.loadPrerequisites(stale.result.items.first()) }
        file.writeText(page.put("saved", System.currentTimeMillis() - 2 * 86_400_000L).toString())
        assertNull(catalog.cachedFrontPage(30, sort, window))
    }

    @Test fun communityFailureUsesTheCompleteAnonymousSteamResponseNotAFalseZero() {
        val catalog = catalog(SteamWorkshopPreferences.Language.SCHINESE, children = { ids ->
            mapOf(ids.single().toString() to requireNotNull(WorkshopChildren.from(ids.single().toString(), 1, listOf("73"))))
        }) { request ->
            if (request.url.encodedPath == "/workshop/browse/") browsePage { id -> put("num_children", id) }
            else "<html>Too many requests</html>"
        }
        val items = catalog.search("", 1, 30).items
        assertEquals("73", catalog.loadPrerequisites(items.first()).single().publishedFileId)
        assertThrows(java.io.IOException::class.java) { catalog.loadPrerequisites(items.last()) }
    }

    @Test fun missingCountWrongItemAndPartialHtmlCannotSilentlyPass() {
        var html = ""
        val catalog = catalog(SteamWorkshopPreferences.Language.SCHINESE) { request ->
            if (request.url.encodedPath == "/workshop/browse/") browsePage { id ->
                if (id == 2) put("num_children", 2)
                put("children", JSONArray())
            } else html
        }
        val items = catalog.search("", 1, 30).items
        for (invalid in listOf(communityDetails("999"), communityDetails("1").substringBefore("</html>"),
            communityDetails("1", "1"), communityDetails("1", "73", "73"), communityDetails("1", "73", "bad"))) {
            html = invalid
            assertThrows(java.io.IOException::class.java) { catalog.loadPrerequisites(items.first()) }
        }
        html = communityDetails("2", "73")
        assertThrows(java.io.IOException::class.java) { catalog.loadPrerequisites(items.last()) }
    }

    @Test fun batchCombinesVerifiedCmIdsWithHtmlOnlyForUnresolvedItems() {
        val catalog = catalog(SteamWorkshopPreferences.Language.SCHINESE, children = { ids ->
            assertEquals(listOf(1uL, 2uL), ids)
            mapOf("1" to requireNotNull(WorkshopChildren.from("1", 1, listOf("77"))))
        }) { request ->
            if (request.url.encodedPath == "/workshop/browse/") browsePage() else {
                assertEquals("2", request.url.queryParameter("id"))
                communityDetails("2", "78", "79")
            }
        }
        val list = catalog.loadPrerequisiteBatch(catalog.search("", 1, 30).items) {}
        assertEquals(listOf("77"), list.getValue("1").map { it.publishedFileId })
        assertEquals(listOf("78", "79"), list.getValue("2").map { it.publishedFileId })
    }

    private fun communityDetails(id: String, vararg ids: String): String {
        val links = ids.joinToString("") { """<a href="https://steamcommunity.com/workshop/filedetails/?id=$it" target="_blank"><div class="requiredItem">Library $it</div></a>""" }
        val required = if (ids.isEmpty()) "" else """<div class="requiredItemsContainer" id="RequiredItems">$links</div>"""
        return """<html><script>var publishedfileid = '$id';</script><div class="workshopItemTitle">Test</div><div id="rightContents">$required</div></html>"""
    }

    @Test fun openByIdSelectsTheOwnerNotAnotherContributorOrCommenter() {
        val catalog = catalog(SteamWorkshopPreferences.Language.ENGLISH) { request ->
            when (request.url.encodedPath) {
                WEB_API -> details(request.detailsIds("english")) { put("creator", AUTHOR.toString()) }
                "/sharedfiles/filedetails/" -> {
                    assertEquals("english", request.url.queryParameter("l"))
                    """
                        <div class="creatorsBlock">
                            <div class="friendBlock persona online" data-miniprofile="43"><div class="friendBlockContent">Contributor<br>Online</div></div>
                            <div class="friendBlock persona offline" data-miniprofile="42">
                                <a class="friendBlockLinkOverlay" href="https://steamcommunity.com/id/vanity"></a>
                                <div class="friendBlockContent">A &amp; B<br><span class="friendSmallText">Offline</span></div>
                            </div>
                        </div>
                        <a class="commentthread_author_link" data-miniprofile="44">Commenter</a>
                        <div class="workshopItemTitle">Full title</div>
                        <div class="workshopItemDescription" id="highlightContent">Full description</div>
                    """
                }
                else -> error("Unexpected URL ${request.url}")
            }
        }
        val shell = SteamWorkshopCatalog.Item(2868840, "33", "Workshop #33", "", "", "", 0, 0, 0, 0, 0)
        val detail = catalog.loadDetail(shell)
        assertEquals("Full title", detail.item.title)
        assertEquals("Full description", detail.description)
        assertEquals(AUTHOR, detail.item.creatorSteamId)
        assertEquals("A & B", detail.item.authorName)
        assertEquals(1000L, detail.item.timeCreatedEpochSeconds)
    }

    @Test fun unavailableWebApiStillAllowsOpeningPublicDetailsById() {
        val catalog = catalog(SteamWorkshopPreferences.Language.ENGLISH) { request ->
            when (request.url.encodedPath) {
                WEB_API -> "<html>Temporarily unavailable</html>"
                "/sharedfiles/filedetails/" -> """
                    <div class="creatorsBlock"><div class="friendBlock persona offline">
                        <a class="friendBlockLinkOverlay" href="https://steamcommunity.com/profiles/$AUTHOR"></a>
                        <div class="friendBlockContent">Owner<br>Offline</div>
                    </div></div>
                    <div class="workshopItemTitle">Public item</div>
                    <div id="highlightContent">Available without signing in</div>
                """
                else -> error("Unexpected URL ${request.url}")
            }
        }
        val shell = SteamWorkshopCatalog.Item(2868840, "34", "Workshop #34", "", "", "", 0, 0, 0, 0, 0)
        val detail = catalog.loadDetail(shell)
        assertEquals("Public item", detail.item.title)
        assertEquals(AUTHOR, detail.item.creatorSteamId)
        assertEquals("Owner", detail.item.authorName)
        assertEquals("Available without signing in", detail.description)
    }

    @Test fun notesKeepSteamDatesLineBreaksAndOnlyNonemptyBodies() {
        val catalog = catalog(SteamWorkshopPreferences.Language.ENGLISH) { request ->
            assertEquals("english", request.url.queryParameter("l"))
            val empty = note("No text", "None") + note("Blank", "<br>")
            when (request.url.encodedPath) {
                "/sharedfiles/filedetails/changelog/42" -> "<p id=\"11\">Unrelated</p>" +
                    note("Update: Dec 10 @ 3:18am", "v1.2<br>Fixed <b>A &amp; B</b>") + empty + note("Update: Dec 9", "Added cards")
                "/sharedfiles/filedetails/changelog/43" -> empty
                else -> error("Unexpected URL ${request.url}")
            }
        }
        assertEquals("Update: Dec 10 @ 3:18am\nv1.2\nFixed A & B\n\nUpdate: Dec 9\nAdded cards", catalog.loadChangeNotes("42"))
        assertEquals("", catalog.loadChangeNotes("43"))
    }

    @Test fun largeLibrariesPreserveOrderAcrossBatchesAndDoNotGuessVersionsFromTimestamps() {
        val batches = mutableListOf<Int>()
        val catalog = catalog(SteamWorkshopPreferences.Language.ENGLISH) { request ->
            val ids = request.detailsIds("english")
            batches.add(ids.size)
            details(ids) { id ->
                when (id) {
                    1 -> put("metadata", "{\"mod_version\":\"1.2.3-beta\"}")
                    2 -> put("kvtags", JSONArray().put(JSONObject().put("key", "version").put("value", "v2")))
                    3 -> put("metadata", "{\"game_version\":\"9.9.9\"}")
                    4 -> put("metadata", "1791348800")
                    5 -> put("metadata", "{broken")
                    101 -> put("result", 9)
                }
            }
        }
        val ids = (1..201).map { it.toString() }
        val items = catalog.loadDetails(ids)
        assertEquals(listOf(100, 100, 1), batches)
        assertEquals(ids - "101", items.keys.toList())
        assertEquals("1.2.3-beta", items.getValue("1").modVersion)
        assertEquals("v2", items.getValue("2").modVersion)
        assertTrue(items.values.drop(2).all { it.modVersion.isEmpty() })
    }

    @Test fun updateFallbackUsesOnlyFailedSteamBatchesAndNeverOpensStationAccounts() {
        val batches = mutableListOf<List<ULong>>()
        val catalog = catalog(SteamWorkshopPreferences.Language.TCHINESE, updates = { ids, language ->
            batches.add(ids)
            assertEquals(7, language)
            ids.associateWith { id ->
                val item = SteamPublishedFileItem(id, 2868840u, "CM $id", "", "", AUTHOR, 120, 0, 0, 100, 1011L, 2099L,
                    keyValueTags = mapOf("version" to "1.5"))
                SteamPublishedFileDetails(item, 0, "", if (id == 103uL) "https://fixture.invalid/direct" else "", ULong.MAX_VALUE - 1uL)
            }
        }) { request ->
            val ids = request.detailsIds("tchinese")
            if (ids.first() > 100) throw IOException("public API unavailable")
            details(ids) { id -> if (id == 2) put("result", 15) }
        }
        val ids = (1..103).map { it.toString() }
        val result = catalog.loadUpdateDetails(ids, ids - "102")
        assertEquals(listOf(listOf(101uL, 103uL)), batches)
        assertEquals(ids - "2" - "102", result.keys.toList())
        assertEquals("Unlocalized 1", result.getValue("1").title)
        assertEquals(2099L, result.getValue("101").timeUpdatedEpochSeconds)
        assertEquals("1.5", result.getValue("101").modVersion)
        assertEquals("18446744073709551614", result.getValue("101").contentManifestId)
        assertEquals("", result.getValue("103").contentManifestId)
        assertThrows(IOException::class.java) { catalog.loadUpdateDetails(listOf("102"), emptySet()) }
        assertThrows(IOException::class.java) { catalog.loadDetails(listOf("101")) }
        assertEquals(listOf(listOf(101uL, 103uL)), batches)
        val mixed = catalog.loadUpdateDetails((101..201).map { it.toString() }, listOf("201"))
        assertEquals(setOf("201"), mixed.keys)
        assertEquals(listOf(listOf(101uL, 103uL), listOf(201uL)), batches)
    }

    @Test fun cancelledUpdateChecksNeverUseSteamAccount() {
        val catalog = catalog(SteamWorkshopPreferences.Language.ENGLISH, updates = { _, _ -> error("Unexpected CM call") }) {
            throw InterruptedIOException()
        }
        assertThrows(InterruptedIOException::class.java) { catalog.loadUpdateDetails(listOf("1"), listOf("1")) }
    }

    @Test fun manifestBaselineRequiresAnExplicitMatchingConsumerAndNoDirectUrl() {
        val catalog = catalog(SteamWorkshopPreferences.Language.ENGLISH) { request ->
            details(request.detailsIds("english")) { id ->
                put("hcontent_file", "18446744073709551614")
                if (id > 2) put("consumer_app_id", 2868840)
                when (id) {
                    1 -> put("consumer_appid", 2868840)
                    2 -> put("appid", 2868840)
                    3 -> put("file_url", "https://fixture.invalid/direct")
                    4 -> put("consumer_appid", 7)
                    5 -> put("hcontent_file", "18446744073709551616")
                    6 -> put("hcontent_file", "0")
                    7 -> put("hcontent_file", "+12")
                    8 -> put("hcontent_file", "-1")
                    9 -> put("hcontent_file", 17)
                }
            }
        }
        val ids = (1..9).map(Int::toString)
        val result = catalog.loadUpdateDetails(ids, ids)
        assertEquals("18446744073709551614", result.getValue("1").contentManifestId)
        for (id in 2..8) assertEquals("", result.getValue(id.toString()).contentManifestId)
        assertEquals("17", result.getValue("9").contentManifestId)
    }

    private fun note(date: String, body: String) = """
        <div class="detailBox workshopAnnouncement noFooter changeLogCtn">
            <div class="changelog headline">$date</div><div class="changelog author">by Author</div>
            <p id="1796901525">$body</p>
            <div class="commentsLink changeLog">Discuss this update</div>
        </div>
    """

    private fun browsePage(customize: JSONObject.(Int) -> Unit = {}): String {
        val results = JSONArray()
        for (id in 1..2) {
            results.put(JSONObject()
                .put("publishedfileid", "$id").put("creator", AUTHOR.toString())
                .put("title", "模组 $id").put("short_description", if (id == 1) "第一项的描述" else "第二个 模组…")
                .put("time_created", 1099).put("time_updated", 2033)
                .put("metadata", JSONObject().put("version", "1.7.3"))
                .put("file_type", 0).put("consumer_appid", 2868840).apply { customize(id) }
                .put("tags", JSONArray().put(JSONObject().put("tag", "Cards").put("display_name", "卡牌"))
                    .put("Relics").put("Cards").put(JSONObject.NULL)))
        }
        val publicData = JSONObject().put("steamid", AUTHOR.toString()).put("persona_name", "Author")
        val listing = JSONObject().put("results", results).put("current_page", 1).put("total_pages", 1)
            .put("creator_player_link_details", JSONArray().put(JSONObject().put("public_data", publicData)))
        val query = JSONObject().put("state", JSONObject().put("data", listing))
        val context = JSONObject().put("queryData", JSONObject().put("queries", JSONArray().put(query)).toString())
        return """<script id="valve-ssr-data">${JSONObject().put("renderContext", context)}</script>"""
    }

    private fun Request.detailsIds(language: String): List<Int> {
        val form = body as FormBody
        val fields = (0 until form.size).associate { form.name(it) to form.value(it) }
        assertEquals(language, fields["language"])
        val count = fields.getValue("itemcount").toInt()
        require(count in 1..100)
        return List(count) { fields.getValue("publishedfileids[$it]").toInt() }
    }

    private fun details(ids: List<Int>, customize: JSONObject.(Int) -> Unit): String {
        val rows = JSONArray()
        for (id in ids) {
            rows.put(JSONObject().put("result", 1).put("publishedfileid", "$id")
                .put("title", "Unlocalized $id").put("description", "English description $id")
                .put("time_created", 1000).put("time_updated", 2000).apply { customize(id) })
        }
        return JSONObject().put("response", JSONObject().put("publishedfiledetails", rows)).toString()
    }

    private fun catalog(language: SteamWorkshopPreferences.Language,
        children: suspend (List<ULong>) -> Map<String, WorkshopChildren> = { emptyMap() },
        updates: (suspend (List<ULong>, Int) -> Map<ULong, SteamPublishedFileDetails>)? = null,
        reply: (Request) -> String): SteamWorkshopCatalog {
        val context = RuntimeEnvironment.getApplication()
        SteamWorkshopPreferences.setChoice(context, "language", language)
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(reply(request).toResponseBody()).build()
        }.build()
        return SteamWorkshopCatalog(context, children, updates) { _, _ -> client }
    }

    private companion object {
        const val AUTHOR = 76561197960265770L
        const val WEB_API = "/ISteamRemoteStorage/GetPublishedFileDetails/v1/"
    }
}
