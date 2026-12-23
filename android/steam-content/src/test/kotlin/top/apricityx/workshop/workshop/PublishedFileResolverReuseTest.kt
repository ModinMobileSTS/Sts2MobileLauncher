package top.apricityx.workshop.workshop

import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class PublishedFileResolverReuseTest {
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
            rawJson = "{\"response\":{}}",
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
