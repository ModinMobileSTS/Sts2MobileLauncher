package com.godot.game

import org.junit.Assert.assertEquals
import org.junit.Test
import top.apricityx.workshop.workshop.PublishedFileWebApiDetails
import top.apricityx.workshop.workshop.WorkshopItemResolution

class SteamWorkshopInstallVersionTest {
    private val dependency = SteamWorkshopCatalog.Item(2868840, "97", "Library", "", "", "", 0L, 0L, 0, 0, 0L)
    private val details = PublishedFileWebApiDetails(
        title = "Library", filename = "", fileUrl = null, fileSize = 100, fileType = 0,
        hcontentFile = 81uL, consumerAppId = 2868840L, timeUpdatedEpochSeconds = 12345L,
    )
    private val installed = WorkshopItemResolution("public", manifestId = 81uL, source = "webapi_hcontent_file")

    @Test fun newDependencyGetsTheTimeOfItsResolvedManifestOrDirectFile() {
        assertEquals(12345L, installedItem(dependency, details, installed).timeUpdatedEpochSeconds)
        val direct = details.copy(hcontentFile = null, fileUrl = "https://cdn.example/mod.zip")
        val resolution = WorkshopItemResolution("public", source = "direct_file_url")
        assertEquals(12345L, installedItem(dependency, direct, resolution).timeUpdatedEpochSeconds)
    }

    @Test fun differentSnapshotAndOtherGameCannotSeedAnUnknownVersion() {
        val beta = installed.copy(requestedBranch = "public-beta", manifestId = 16uL, timestampEpochSeconds = 317L)
        assertEquals(0L, installedItem(dependency, details, beta).timeUpdatedEpochSeconds)
        assertEquals(0L, installedItem(dependency, details.copy(consumerAppId = 42L), installed).timeUpdatedEpochSeconds)
        assertEquals(0L, installedItem(dependency, null, installed).timeUpdatedEpochSeconds)
    }
}
