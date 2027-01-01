package top.apricityx.workshop.workshop

import java.io.File
import java.net.SocketTimeoutException
import kotlin.io.path.createTempDirectory
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Test

class WorkshopDownloadFailureTest {
    private val fixture = SpireSupplyStationClientTest.Fixture()
    private val manifestCode = "164853907192753"
    private val ugc = fixture.descriptor(gameBranch = "public", requestCode = manifestCode)

    @Test fun steamFailureWritesOnlySafeStageAndReasonForMetadataAndDirectTransfers() = runBlocking {
        for (stage in listOf("Metadata", "Direct file")) {
            val output = createTempDirectory("workshop-diagnostics-").toFile()
            try {
                val client = OkHttpClient.Builder().addInterceptor { chain ->
                    val request = chain.request()
                    if (stage == "Metadata" || request.url.host == "cdn.example") {
                        throw SocketTimeoutException("untrusted-response: ${request.url}")
                    }
                    response(request, 200, """{"response":{"publishedfiledetails":[{"result":1,"publishedfileid":"7",
                        "consumer_app_id":2868840,"filename":"demo.bin","file_url":"https://cdn.example/file?auth=signed-value"}]}}""")
                }.build()
                val events = WorkshopDownloadEngine.createDefault(client)
                    .download(WorkshopDownloadRequest(2868840u, 7uL, output, branch = "user-private-branch")).toList()
                val message = assertIs<DownloadEvent.Failed>(events.last()).message
                assertTrue(message.contains(stage) && message.contains("timeout"), message)
                val log = File(output, "download.log").readText()
                assertTrue(log.contains(message))
                val diagnostic = log + events.joinToString() + File(output, "metadata.json").takeIf(File::exists)?.readText().orEmpty()
                for (secret in listOf("untrusted-response", "signed-value")) assertFalse(diagnostic.contains(secret))
                assertFalse(log.contains("user-private-branch"))
            } finally {
                output.deleteRecursively()
            }
        }
    }

    @Test fun metadataFailuresPreserveOnlyTheTransportCategoryOrStatus() = runBlocking {
        for ((expected, cause) in listOf(
            "DNS lookup failed" to java.net.UnknownHostException("secret.host"),
            "TLS failure" to javax.net.ssl.SSLException("secret certificate details"),
            "HTTP 503" to null, "HTTP 403" to null,
        )) {
            val client = OkHttpClient.Builder().addInterceptor {
                if (cause != null) throw cause
                response(it.request(), expected.substringAfter(' ').toInt(), "secret response")
            }.build()
            val failure = kotlin.test.assertFailsWith<java.io.IOException> {
                PublishedFileResolver(client).loadDetails(2868840u, 7uL)
            }
            assertTrue(failure.userVisibleDownloadFailureMessage() == expected)
            assertFalse(failure.toString().contains("secret"))
        }
    }

    @Test fun descriptorRejectionSurvivesAnEmptyStagingDirectory() {
        failure("Descriptor", "429") { response(it, 429, "untrusted-response") }
    }

    @Test fun tokenStatusSurvivesTheManifestAndRouteWrappers() {
        failure("Token", "409") { request ->
            when (request.url.encodedPath) {
                "/api/downloads/browser/descriptor" -> response(request, 200, ugc)
                "/api/downloads/browser/cdn/token" -> response(request, 409, "untrusted-response")
                else -> response(request, 403, "untrusted-response")
            }
        }
    }

    @Test fun manifestTimeoutDoesNotExposeTheRequestCodeOrExceptionText() {
        failure("Manifest", "timeout") { request ->
            if (request.url.host == "cdn.example") throw SocketTimeoutException("untrusted-response: ${request.url}")
            response(request, 200, ugc)
        }
    }

    @Test fun chunkFailureAfterSuccessfulManifestReportsTheContentHttpStatus() {
        failure("Chunk", "404") { request ->
            when {
                request.url.encodedPath.endsWith("/descriptor") -> response(request, 200, ugc)
                request.url.encodedPath.contains("/manifest/") -> response(request, 200, fixture.manifest)
                request.url.encodedPath.contains("/chunk/") -> response(request, 404, "untrusted-response")
                else -> error("Unexpected request")
            }
        }
    }

    @Test fun directFileRetriesNeverLogSignedUrls() {
        failure("Direct", "timeout") { request ->
            if (request.url.host == "cdn.example") throw SocketTimeoutException("untrusted-response: ${request.url}")
            response(request, 200, """{
                "appId":2868840,"publishedFileId":"7","mode":"DIRECT","title":"fixture","fileName":"mod.zip",
                "gameBranch":"public","contentVersion":"v1","directUrl":"https://cdn.example/file?auth=signed-value",
                "expiresAt":"2100-01-01T00:00:00Z"}""")
        }
    }

    private fun failure(stage: String, reason: String, serve: (Request) -> Response) = runBlocking {
        val output = createTempDirectory("workshop-diagnostics-").toFile()
        try {
            val client = OkHttpClient.Builder().addInterceptor { serve(it.request()) }.build()
            val engine = WorkshopDownloadEngine.createDefault(client, sessionFactory = { error("unexpected Steam session") })
            val events = engine.download(WorkshopDownloadRequest(2868840u, 7uL, output, useSupplyStation = true)).toList()
            val failure = assertIs<DownloadEvent.Failed>(events.last()).message
            assertTrue(failure.contains(stage, ignoreCase = true) && failure.contains(reason, ignoreCase = true), failure)
            val log = File(output, "download.log").readText()
            assertTrue(log.contains(failure), log)
            for (text in listOf(log, events.joinToString(), File(output, "metadata.json").takeIf(File::exists)?.readText().orEmpty())) {
                for (secret in listOf("untrusted-response", "signed-value", manifestCode, fixture.keyBase64)) {
                    assertFalse(text.contains(secret), "Sensitive data leaked into a download diagnostic")
                }
            }
        } finally {
            output.deleteRecursively()
        }
    }

    private fun response(request: Request, status: Int, body: String) = response(request, status, body.toByteArray())

    private fun response(request: Request, status: Int, body: ByteArray) = Response.Builder()
        .request(request).protocol(Protocol.HTTP_1_1).code(status).message("fixture").body(body.toResponseBody()).build()
}
