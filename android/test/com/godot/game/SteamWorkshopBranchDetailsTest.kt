package com.godot.game

import android.app.Application
import java.io.IOException
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import top.apricityx.workshop.steam.protocol.SteamPublishedFileAuthorSnapshot
import top.apricityx.workshop.steam.protocol.SteamPublishedFileItemInfo
import top.apricityx.workshop.workshop.PublishedFileItemInfoProvider
import top.apricityx.workshop.workshop.PublishedFileResolver
import top.apricityx.workshop.workshop.PublishedFileWebApiDetails
import top.apricityx.workshop.workshop.WorkshopVariantResolver

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35], application = Application::class, shadows = [AndroidLinuxTestShadow::class])
class SteamWorkshopBranchDetailsTest {
    private val item = SteamWorkshopCatalog.Item(2868840, "42", "Demo", "", "", "", 0, 0, 0, 0, 0)
    private val details = PublishedFileWebApiDetails("Demo", "demo.zip", null, 40, 0, 300uL, 2868840, 500, true)

    @Test fun fixedAndPromptedChoicesUseAuthorSnapshotThenActualCmDefault() = runBlocking {
        val downloader = SteamWorkshopDownloader(RuntimeEnvironment.getApplication())
        val resolver = WorkshopVariantResolver(PublishedFileResolver(OkHttpClient.Builder()
            .addInterceptor { error("must not requery public details") }.build()),
            PublishedFileItemInfoProvider { _, id ->
                SteamPublishedFileItemInfo(id, 500, 0uL, 0,
                    listOf(SteamPublishedFileAuthorSnapshot(490, "public-beta", "public-beta", 222uL)))
            })
        val candidates = resolver.resolveCandidates(2868840u, 42uL, details)
        val snapshot = SteamWorkshopDownloader.BranchDetails(2868840u, 42uL, details, null)
        val prompted = downloader.branchOptions(candidates, emptyList(), snapshot)
        assertEquals("222", prompted.first { it.branch == "public-beta" }.manifestId)
        assertEquals("300", prompted.first { it.branch == "public" }.manifestId)
        val fixed = downloader.branchOptions(candidates, listOf("custom"), snapshot)
        val custom = downloader.selectBranchOption(fixed, "custom")!!
        assertEquals("300", custom.manifestId)
        assertEquals("requested_branch_default_manifest", custom.source)
        assertThrows(IOException::class.java) { downloader.takeDetails(item, custom, null) }
        Unit
    }

    @Test fun directChoiceCarriesItsOwnDetailsAcrossInstancesWithoutLeakingUrlsOrCrossingItems() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val prompt = SteamWorkshopDownloader(context)
        val transfer = SteamWorkshopDownloader(context)
        val resolver = WorkshopVariantResolver(PublishedFileResolver(OkHttpClient.Builder()
            .addInterceptor { error("must not requery public details") }.build()))
        suspend fun choice(version: Long): SteamWorkshopDownloader.BranchOption {
            val direct = details.copy(fileUrl = "https://fixture.invalid/item?signature=$version", hcontentFile = null,
                timeUpdatedEpochSeconds = version, fromAuthenticatedCm = false)
            val choices = prompt.branchOptions(resolver.resolveCandidates(2868840u, 42uL, direct), emptyList(),
                SteamWorkshopDownloader.BranchDetails(2868840u, 42uL, direct, null))
            return prompt.selectBranchOption(choices, "public-beta")!!
        }
        val first = choice(500)
        val second = choice(600)
        assertEquals(600L, transfer.takeDetails(item, second, null).timeUpdatedEpochSeconds)
        assertEquals(500L, transfer.takeDetails(item, first, null).timeUpdatedEpochSeconds)
        assertFalse(first.toString().contains("signature"))
        assertThrows(IOException::class.java) { transfer.takeDetails(item.copy(publishedFileId = "43"), first, null) }
        assertThrows(IOException::class.java) { transfer.takeDetails(item.copy(appId = 123), first, null) }
        Unit
    }
}
