package top.apricityx.workshop.workshop

import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Test
import top.apricityx.workshop.steam.protocol.SteamPublishedFileAuthorSnapshot
import top.apricityx.workshop.steam.protocol.SteamPublishedFileDetails
import top.apricityx.workshop.steam.protocol.SteamPublishedFileItem
import top.apricityx.workshop.steam.protocol.SteamPublishedFileItemInfo
import top.apricityx.workshop.steam.protocol.SteamServiceMethodException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class PublishedFileResolverReuseTest {
    private val item = SteamPublishedFileItem(42uL, 2868840u, "Fixture", "", "", 77L, 128L, 0, 0, 0, 100L, 200L)

    private fun cm(row: SteamPublishedFileItem = item, type: Int = 0) =
        SteamPublishedFileDetails(row, type, "item.zip", "", ULong.MAX_VALUE - 1uL)

    private fun resolver(body: String, code: Int = 200) = PublishedFileResolver(OkHttpClient.Builder()
        .addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(code).message("fixture")
                .body(body.toResponseBody()).build()
        }.build())

    @Test fun verifiedCmDetailsAndAuthorBranchesSurviveTransferWithoutASecondWebRequest() = runBlocking {
        val requests = AtomicInteger()
        val web = PublishedFileResolver(OkHttpClient.Builder().addInterceptor {
            requests.incrementAndGet()
            throw IOException("public endpoint unavailable")
        }.build())
        val details = web.loadDetails(2868840u, 42uL) { cm() }
        assertEquals(200L, details.timeUpdatedEpochSeconds)
        val variant = WorkshopVariantResolver(web, PublishedFileItemInfoProvider { _, id ->
            SteamPublishedFileItemInfo(id, 201L, 0uL, 0,
                listOf(SteamPublishedFileAuthorSnapshot(199, "public-beta", "public-beta", 900uL)))
        }, PublishedFileChangeHistoryProvider { error("author snapshots take precedence") })
        val choices = variant.resolveCandidates(2868840u, 42uL, details)
        assertEquals(listOf("public-beta", "public"), choices.map { it.branch })
        assertEquals(WorkshopVariantResolver.SOURCE_CM_HCONTENT_FILE, choices.last().source)
        for ((branch, manifest) in mapOf("public-beta" to 900uL, "public" to ULong.MAX_VALUE - 1uL)) {
            val selected = choices.single { it.branch == branch }.toResolvedVariant()
            val transfer = assertIs<ResolvedWorkshopItem.UgcManifestItem>(
                web.resolve(2868840u, 42uL, selectedVariant = selected, knownDetails = details))
            assertEquals(manifest, transfer.manifestId)
            assertEquals(2868840u, transfer.depotId)
            assertEquals(branch, transfer.resolution.requestedBranch)
        }
        assertEquals(1, requests.get())
    }

    @Test fun unavailablePublicApiRequiresMatchingCmIdentitySupportedContentAndLogin() = runBlocking {
        val web = resolver("unavailable", 503)
        assertFailsWith<PublishedFileWebApiUnavailable> { web.loadDetails(2868840u, 42uL) }
        for (row in listOf(null, cm(item.copy(appId = 7u)), cm(item.copy(publishedFileId = 7uL)), cm(type = 2))) {
            assertFailsWith<WorkshopDownloadException> { web.loadDetails(2868840u, 42uL) { row } }
        }
        val empty = web.loadDetails(2868840u, 42uL) { SteamPublishedFileDetails(item, 0, "", "", 0uL) }
        assertEquals(emptyList(), WorkshopVariantResolver(web).resolveCandidates(2868840u, 42uL, empty))
        assertFailsWith<WorkshopDownloadException> { web.resolve(2868840u, 42uL, knownDetails = empty) }
        assertFailsWith<CancellationException> { web.loadDetails(2868840u, 42uL) { throw CancellationException() } }
        Unit
    }

    @Test fun cancellingAnInFlightPublicRequestCancelsOkHttpBeforeCmFallback() = runBlocking {
        val started = CompletableDeferred<Call>()
        val release = CountDownLatch(1)
        val web = PublishedFileResolver(OkHttpClient.Builder().addInterceptor { chain ->
            started.complete(chain.call())
            release.await(5, TimeUnit.SECONDS)
            throw IOException("offline")
        }.build())
        val lookup = launch { web.loadDetails(2868840u, 42uL) { error("Unexpected CM fallback") } }
        try {
            val call = withTimeout(5_000L) { started.await() }
            lookup.cancel()
            assertTrue(call.isCanceled())
        } finally {
            release.countDown()
            lookup.join()
        }
    }

    @Test fun accessDenialAndCancellationAreNotAlternativeRoutes() = runBlocking {
        val never: suspend () -> SteamPublishedFileDetails = { error("Unexpected CM fallback") }
        for (status in listOf(401, 403, 404)) {
            assertFailsWith<IOException> { resolver("", status).loadDetails(2868840u, 42uL, never) }
        }
        for (fields in listOf("\"result\":9", "\"result\":15", "\"result\":1,\"visibility\":2",
                "\"result\":1,\"consumer_app_id\":7", "\"result\":1,\"publishedfileid\":7")) {
            val web = resolver("""{"response":{"publishedfiledetails":[{$fields,"hcontent_file":"22"}]}}""")
            assertFailsWith<WorkshopDownloadException> { web.loadDetails(2868840u, 42uL, never) }
        }
        val interrupted = PublishedFileResolver(OkHttpClient.Builder().addInterceptor { throw InterruptedIOException() }.build())
        assertFailsWith<InterruptedIOException> { interrupted.loadDetails(2868840u, 42uL, never) }
        val denied = WorkshopVariantResolver(resolver("", 503), PublishedFileItemInfoProvider { _, _ ->
            throw SteamServiceMethodException("PublishedFile.GetItemInfo#1", 15, "private service text")
        }, PublishedFileChangeHistoryProvider { error("must not query history on denial") })
        val details = resolver("", 503).loadDetails(2868840u, 42uL) { cm() }
        val error = assertFailsWith<WorkshopDownloadException> { denied.resolveCandidates(2868840u, 42uL, details) }
        assertFalse(error.message.orEmpty().contains("private service text"))
    }

    @Test fun publicSuccessKeepsOriginalDirectUrlButNoSignedUrlOrServiceTextGoesToDisk() = runBlocking {
        val url = "https://fixture.invalid/item?signature=private"
        val web = resolver("""{"response":{"publishedfiledetails":[{"result":1,"publishedfileid":"42","consumer_app_id":2868840,"file_url":"$url","time_updated":2099,"banned":0}]}}""")
        val details = web.loadDetails(2868840u, 42uL) { error("Unexpected CM fallback") }
        assertEquals(2099L, details.timeUpdatedEpochSeconds)
        val candidate = WorkshopVariantResolver(web, PublishedFileItemInfoProvider { _, _ -> throw IOException("private service text") })
            .resolveCandidates(2868840u, 42uL, details).single()
        val direct = assertIs<ResolvedWorkshopItem.DirectUrlItem>(
            web.resolve(2868840u, 42uL, selectedVariant = candidate.toResolvedVariant(), knownDetails = details))
        assertEquals(url, direct.fileUrl)
        assertFalse(direct.metadataJson.contains("private"))
    }

    @Test
    fun knownDetailsAvoidsSecondWebApiRequest() = runBlocking {
        val requests = AtomicInteger()
        val client = OkHttpClient.Builder()
            .addInterceptor {
                requests.incrementAndGet()
                error("The resolver should use the supplied details")
            }
            .build()
        val resolver = PublishedFileResolver(client)
        val details = PublishedFileWebApiDetails(
            title = "Fixture MOD",
            filename = "fixture.pak",
            fileUrl = "https://cdn.example/fixture.pak",
            fileSize = 4L,
            fileType = 0,
            hcontentFile = null,
            consumerAppId = 2868840L,
        )

        val resolved = resolver.resolve(
            appId = 2868840u,
            publishedFileId = 42uL,
            knownDetails = details,
        )

        val direct = assertIs<ResolvedWorkshopItem.DirectUrlItem>(resolved)
        assertEquals("https://cdn.example/fixture.pak", direct.fileUrl)
        assertEquals(0, requests.get())
    }
}
