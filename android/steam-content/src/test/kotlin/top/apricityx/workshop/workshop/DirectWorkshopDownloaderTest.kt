package top.apricityx.workshop.workshop

import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.io.path.createTempDirectory
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.ForwardingSource
import okio.buffer
import org.junit.Test

class DirectWorkshopDownloaderTest {
    @Test
    fun interruptedBodyResumesAtTheFlushedPrefixAndOnlyPublishesTheWholeFile() = runBlocking {
        withTransfer {
            val interrupted = object : ForwardingSource(Buffer().writeUtf8("ab")) {
                override fun read(sink: Buffer, byteCount: Long): Long {
                    val read = super.read(sink, byteCount)
                    if (read == -1L) throw IOException("untrusted-response")
                    return read
                }
            }
            download(size = null) { request ->
                if (request.header("Range") == null) {
                    response(request, 200, interrupted.buffer().asResponseBody(contentLength = 5))
                } else {
                    assertEquals("ab", partial.readText())
                    assertFalse(output.exists())
                    response(request, 206, "cde".toResponseBody(), "bytes 2-4/5")
                }
            }
            assertEquals(listOf(null, "bytes=2-"), ranges)
            assertEquals("abcde", output.readText())
            assertFalse(partial.exists())
            assertEquals(5L, events.filterIsInstance<DownloadEvent.FileCompleted>().single().file.sizeBytes)
            assertFalse(logs.joinToString().contains("untrusted-response"))
        }
    }

    @Test
    fun ignoredRangeConsumesTheSameFullResponseAndRestartsProgressFromZero() = runBlocking {
        withTransfer {
            partial.writeText("xx")
            download { response(it, 200, "abcde".toResponseBody()) }
            assertEquals(listOf<String?>("bytes=2-"), ranges)
            assertEquals("abcde", output.readText())
            val progress = events.filterIsInstance<DownloadEvent.Progress>()
            assertEquals(5L, progress.last().writtenBytes)
            assertTrue(progress.all { it.writtenBytes <= 5 && it.totalBytes == 5L })
        }
    }

    @Test
    fun invalidRangesAnd416DiscardThePrefixAndRecoverOnceWithoutRange() = runBlocking {
        val cases = listOf(
            416 to "bytes */5", 206 to null, 206 to "bytes 1-4/5", 206 to "bytes 2-3/5",
            206 to "bytes 2-5/5", 206 to "bytes 2-4/*", 206 to "bytes 2-4/6",
            206 to "bytes 2-4/5, 6-7/8", 206 to "bytes 2-4/18446744073709551615",
        )
        for ((code, range) in cases) withTransfer {
            partial.writeText("xx")
            download { request ->
                if (request.header("Range") != null) response(request, code, "bad".toResponseBody(), range)
                else response(request, 200, "abcde".toResponseBody())
            }
            assertEquals(listOf("bytes=2-", null), ranges, range)
            assertEquals("abcde", output.readText(), range)
        }
        withTransfer {
            partial.writeText("ab")
            val failure = assertFailsWith<DirectHttpFailure> {
                download { response(it, 416, "denied".toResponseBody()) }
            }
            assertEquals(416, failure.status)
            assertEquals(listOf("bytes=2-", null), ranges)
            assertNotPublished()
            assertFalse(partial.exists())
        }
    }

    @Test
    fun rejectsWrongWireLengthsEvenWhenTheRangeHeaderOrBodyLengthLooksRight() = runBlocking {
        for (body in listOf("cd", "cdef")) {
            for (declared in listOf(-1L, 3L, body.length.toLong())) withTransfer {
                partial.writeText("ab")
                assertFailsWith<DirectIntegrityFailure> {
                    download { request ->
                        val stream = Buffer().writeUtf8(body).asResponseBody(contentLength = declared)
                        response(request, 206, stream, "bytes 2-4/5")
                    }
                }
                assertEquals(listOf("bytes=2-", null), ranges)
                assertNotPublished()
                assertFalse(partial.exists())
            }
        }
        for (body in listOf("", "abcd", "abcdef")) {
            for (declared in listOf(-1L, 5L, body.length.toLong())) withTransfer {
                assertFailsWith<DirectIntegrityFailure> {
                    download { response(it, 200, Buffer().writeUtf8(body).asResponseBody(contentLength = declared)) }
                }
                assertNotPublished()
                assertFalse(partial.exists())
            }
        }
    }

    @Test
    fun rejectsConflictingLengthsAndTotalsEvenWithPlausiblePayloads() = runBlocking {
        withTransfer {
            assertFailsWith<DirectIntegrityFailure> {
                download { response(it, 200, "abcde".toResponseBody()).newBuilder().header("Content-Length", "4").build() }
            }
            assertNotPublished()
        }
        withTransfer {
            partial.writeText("ab")
            assertFailsWith<DirectIntegrityFailure> {
                download { response(it, 206, "cdef".toResponseBody(), "bytes 2-5/6") }
            }
            assertNotPublished()
        }
    }

    @Test
    fun neverPromotesAnUnverifiedFullOrOversizedPartial() = runBlocking {
        for (stale in listOf("12345", "123456")) withTransfer {
            partial.writeText(stale)
            download { response(it, 200, "abcde".toResponseBody()) }
            assertEquals(listOf<String?>(null), ranges)
            assertEquals("abcde", output.readText())
        }
    }

    @Test
    fun steamAuthorizationDenialIsNotRetriedOrForwarded() = runBlocking {
        for (code in listOf(401, 403)) withTransfer {
            partial.writeText("ab")
            val failure = assertFailsWith<DirectHttpFailure> {
                download { response(it, code, "untrusted-response".toResponseBody()) }
            }
            assertEquals(code, failure.status)
            assertEquals(listOf<String?>("bytes=2-"), ranges)
            assertEquals("ab", partial.readText())
            assertNotPublished()
        }
    }

    @Test
    fun cancellationAbortsTheActiveCallWithoutRetryingOrPublishing() = runBlocking {
        withTransfer {
            val started = CompletableDeferred<Unit>()
            val cancelled = CountDownLatch(1)
            val listener = object : EventListener() {
                override fun canceled(call: Call) = cancelled.countDown()
            }
            withTimeout(5_000) {
                val transfer = launch {
                    download(listener = listener) {
                        started.complete(Unit)
                        assertTrue(cancelled.await(4, TimeUnit.SECONDS))
                        throw IOException("cancelled")
                    }
                }
                started.await()
                transfer.cancelAndJoin()
            }
            assertEquals(0L, cancelled.count)
            assertEquals(listOf<String?>(null), ranges)
            assertNotPublished()
        }
    }

    private suspend fun withTransfer(block: suspend Transfer.() -> Unit) {
        val root = createTempDirectory("workshop-direct-").toFile()
        try {
            Transfer(root).block()
        } finally {
            root.deleteRecursively()
        }
    }

    private class Transfer(root: File) {
        val partial = File(root, "file.zip.part")
        val output = File(root, "file.zip")
        val events = mutableListOf<DownloadEvent>()
        val logs = mutableListOf<String>()
        val ranges = mutableListOf<String?>()
        private val request = WorkshopDownloadRequest(2868840u, 7uL, root)

        suspend fun download(
            size: Long? = 5L,
            listener: EventListener = EventListener.NONE,
            serve: (Request) -> Response,
        ) {
            val client = OkHttpClient.Builder().eventListener(listener).addInterceptor {
                val http = it.request()
                assertEquals("steamcontent.example", http.url.host)
                assertEquals(SteamContentRequest, http.tag(SteamContentRequest::class.java))
                assertEquals("identity", http.header("Accept-Encoding"))
                ranges += http.header("Range")
                serve(http)
            }.build()
            val item = ResolvedWorkshopItem.DirectUrlItem(
                output.name, "https://steamcontent.example/file", size, "fixture", "{}",
                WorkshopItemResolution("public", source = "direct_file_url"),
            )
            DirectWorkshopDownloader(client).download(request, item, { events += it }, { logs += it })
        }

        fun assertNotPublished() {
            assertFalse(output.exists())
            assertTrue(events.none { it is DownloadEvent.FileCompleted })
        }
    }

    private fun response(request: Request, code: Int, body: ResponseBody, range: String? = null) =
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message("fixture")
            .apply { if (range != null) header("Content-Range", range) }.body(body).build()
}
