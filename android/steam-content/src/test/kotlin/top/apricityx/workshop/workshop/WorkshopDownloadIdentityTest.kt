package top.apricityx.workshop.workshop

import java.io.File
import kotlin.io.path.createTempDirectory
import org.junit.Test
import kotlin.test.assertFalse
import kotlin.test.assertEquals

class WorkshopDownloadIdentityTest {
    @Test
    fun changedContentIdentityRemovesStalePayloadButKeepsDownloadLog() {
        val root = createTempDirectory("sts2-workshop-identity-").toFile()
        try {
            val request = WorkshopDownloadRequest(
                appId = 2868840u,
                publishedFileId = 42uL,
                outputDir = root,
            )
            val first = directItem("https://cdn.example/old.pak")
            val second = directItem("https://cdn.example/new.pak")
            File(root, "download.log").writeText("keep")
            prepareOutputForResolvedItem(request, first)
            File(root, "old.pak").writeText("stale")

            prepareOutputForResolvedItem(request, second)

            assertFalse(File(root, "old.pak").exists())
            assertEquals("keep", File(root, "download.log").readText())
            assertEquals(
                resolvedDownloadIdentity(request, second),
                File(root, ".download_identity").readText(),
            )
        } finally {
            root.deleteRecursively()
        }
    }

    private fun directItem(url: String) = ResolvedWorkshopItem.DirectUrlItem(
        fileName = "fixture.pak",
        fileUrl = url,
        size = 5L,
        title = "Fixture",
        metadataJson = "{}",
        resolution = WorkshopItemResolution(
            requestedBranch = "public",
            source = "direct_file_url",
        ),
    )
}
