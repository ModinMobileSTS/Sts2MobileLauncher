package top.apricityx.workshop.workshop

import com.google.protobuf.ByteString
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Base64
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Test
import top.apricityx.workshop.steam.proto.ContentManifestMetadata
import top.apricityx.workshop.steam.proto.ContentManifestPayload
import top.apricityx.workshop.steam.protocol.SteamDirectoryClient

class SpireSupplyStationClientTest {
    @Test
    fun downloadsEncryptedContentWithoutSteamAndRefreshesRejectedToken() = runBlocking {
        val fixture = Fixture()
        val requests = mutableListOf<Request>()
        var tokenCalls = 0
        val client = client { request ->
            requests += request
            if (request.url.host == "workshop.apricityx.top" && request.url.queryParameter("gameBranch") != "public-beta") {
                return@client response(request, "no matching version", 409)
            }
            when {
                request.url.encodedPath.endsWith("/descriptor") ->
                    response(request, fixture.descriptor(origin = "http://cdn.example"))
                request.url.encodedPath.endsWith("/cdn/token") -> {
                    if (request.url.queryParameter("versionId") != "manifest:42") {
                        return@client response(request, "no authorization for this version", 409)
                    }
                    tokenCalls++
                    response(
                        request,
                        """{"origin":"http://cdn.example","query":"token=credential-$tokenCalls&expiration_time=4102444800"}""",
                    )
                }
                request.url.encodedPath.contains("/manifest/") -> {
                    assertTrue(request.url.encodedPath.endsWith("/18446744073709551614"))
                    if (request.url.queryParameter("token") == "credential-1")
                        response(request, fixture.manifest)
                    else response(request, "denied", 403)
                }
                request.url.encodedPath.contains("/chunk/") -> {
                    if (request.url.queryParameter("token") == "credential-2")
                        response(request, fixture.chunk)
                    else response(request, "denied", 403)
                }
                else -> error("Unexpected network request")
            }
        }
        withOutput { output ->
            val events = engine(client).download(request(output)).toList()
            assertTrue(events.last() is DownloadEvent.Completed, events.toString())
            assertContentEquals(fixture.content, File(output, "Fixture.json").readBytes())
            val resolution = events.filterIsInstance<DownloadEvent.Resolved>().single().resolution
            assertEquals("public-beta", resolution.requestedBranch)
            assertEquals(42uL, resolution.manifestId)
            assertEquals(SpireSupplyStationClient.SOURCE, resolution.source)
            assertEquals("", resolution.fallbackReason)
            val persisted =
                File(output, "metadata.json").readText() + File(output, "download.log").readText()
            assertFalse(persisted.contains("credential-"))
            assertFalse(persisted.contains(fixture.keyBase64))
            assertFalse(persisted.contains("18446744073709551614"))
        }
        assertEquals(2, tokenCalls)
        assertEquals(
            "true",
            requests
                .last { it.url.encodedPath.endsWith("/cdn/token") }
                .url
                .queryParameter("refresh"),
        )
        assertTrue(
            requests.all { it.header("Authorization") == null && it.header("Cookie") == null }
        )
        assertTrue(requests.filter { it.url.host == "cdn.example" }.all { it.url.isHttps })
    }

    @Test
    fun rotatesTheEntireManifestAndChunkPoolAndBindsEachTokenToItsNewHost() = runBlocking {
        val fixture = Fixture()
        val requests = mutableListOf<Request>()
        val replacements = setOf("edge-one.example", "edge-two.example", "edge-three.example")
        val manifestHosts = linkedSetOf<String>()
        val chunkHosts = linkedSetOf<String>()
        val client = client { request ->
            requests += request
            val url = request.url
            val host = url.host
            when {
                url.encodedPath.endsWith("/descriptor") -> {
                    val descriptor = if (url.queryParameter("refresh") == null) {
                        fixture.descriptor(origin = "https://retired.example")
                    } else {
                        fixture.descriptor(origins = replacements.map { "http://$it" }, requestCode = "900")
                    }
                    response(request, descriptor)
                }
                url.encodedPath.endsWith("/cdn/token") -> {
                    val target = url.queryParameter("host")
                    response(request, """{"origin":"https://$target","query":"token=$target"}""")
                }
                url.query == null -> response(request, "challenge", 401)
                host == "retired.example" -> response(request, "retired", 403)
                host !in replacements || url.queryParameter("token") != host -> response(request, "wrong token", 400)
                url.encodedPath.endsWith("/manifest/42/5/900") -> {
                    manifestHosts += host
                    when (manifestHosts.size) {
                        1 -> response(request, "unavailable", 503)
                        2 -> response(request, "corrupt manifest")
                        else -> response(request, fixture.manifest)
                    }
                }
                url.encodedPath.contains("/chunk/") -> {
                    chunkHosts += host
                    if (chunkHosts == replacements) response(request, fixture.chunk)
                    else response(request, "unavailable", 503)
                }
                else -> response(request, "obsolete request code", 404)
            }
        }
        withOutput { output ->
            val events = engine(client).download(request(output)).toList()
            assertTrue(events.last() is DownloadEvent.Completed, events.toString())
            assertContentEquals(fixture.content, File(output, "Fixture.json").readBytes())
        }
        assertEquals(replacements, manifestHosts)
        assertEquals(replacements, chunkHosts)
        val urls = requests.map { it.url }
        val descriptors = urls.filter { it.encodedPath.endsWith("/descriptor") }
        assertEquals(listOf(null, "manifest:42"), descriptors.map { it.queryParameter("versionId") })
        assertTrue(urls.dropWhile { it != descriptors.last() }.none { it.host == "retired.example" })
        assertTrue(urls.all { it.isHttps && it.port == 443 })
        assertTrue(urls.filter { it.host in replacements }.all { it.query == null || it.queryParameter("token") == it.host })
        val tokens = urls.filter { it.encodedPath.endsWith("/cdn/token") }
        assertEquals(4, tokens.size)
        assertTrue(tokens.all { it.queryParameter("versionId") == "manifest:42" && it.queryParameter("gameBranch") == "public-beta" })
    }

    @Test
    fun renewsTheDescriptorWhenTheStationDeniesChunkAuthorizationWithoutReplayingTheManifest() = runBlocking {
        val fixture = Fixture()
        for (denied in listOf(401, 403)) {
            val requests = mutableListOf<Request>()
            val client = client { request ->
                requests += request
                val url = request.url
                when {
                    url.encodedPath.endsWith("/descriptor") -> response(request,
                        if (url.queryParameter("refresh") == null) fixture.descriptor(query = "token=old")
                        else fixture.descriptor(origin = "https://replacement.example", query = ""))
                    url.encodedPath.contains("/manifest/") -> response(request, fixture.manifest)
                    url.encodedPath.endsWith("/cdn/token") -> {
                        if (url.queryParameter("host") == "cdn.example") response(request, "denied", denied)
                        else response(request, """{"origin":"https://replacement.example","query":"token=new"}""")
                    }
                    url.host == "replacement.example" && url.query == "token=new" -> response(request, fixture.chunk)
                    else -> response(request, "challenge", denied)
                }
            }
            withOutput { output ->
                val events = engine(client).download(request(output)).toList()
                assertTrue(events.last() is DownloadEvent.Completed, events.toString())
                assertContentEquals(fixture.content, File(output, "Fixture.json").readBytes())
            }
            val urls = requests.map { it.url }
            assertEquals(1, urls.count { it.encodedPath.contains("/manifest/") })
            assertEquals(2, urls.count { it.encodedPath.endsWith("/descriptor") })
            assertEquals(listOf(null, "token=new"), urls.filter { it.host == "replacement.example" }.map { it.query })
            assertEquals(listOf("true", null), urls.filter { it.encodedPath.endsWith("/cdn/token") }.map { it.queryParameter("refresh") })
        }
    }

    @Test
    fun tokenApiErrorsStayTypedAndOnlyAuthorizationDenialsRenewTheDescriptorOnceAcrossServers() = runBlocking {
        val fixture = Fixture()
        for (status in listOf(401, 403, 409, 200)) {
            var descriptors = 0
            val client = client { request ->
                when {
                    request.url.encodedPath.endsWith("/descriptor") -> {
                        descriptors++
                        response(request, fixture.descriptor(origins = listOf("https://one.example", "https://two.example")))
                    }
                    request.url.encodedPath.endsWith("/cdn/token") -> response(request, "token=secret: 403", status)
                    else -> response(request, "challenge", 403)
                }
            }
            val failure = downloadFailure<StationRequestFailure>(client)
            assertEquals(if (status == 200) "Token: invalid response" else "Token: HTTP $status", failure.message)
            assertEquals(if (status == 401 || status == 403) 2 else 1, descriptors)
        }
    }

    @Test
    fun aSameHostDescriptorReplacesItsRejectedCacheAndFinalCdnDenialIsTyped() = runBlocking {
        val fixture = Fixture()
        val queries = mutableListOf<String?>()
        var descriptors = 0
        val client = client { request ->
            when {
                request.url.encodedPath.endsWith("/descriptor") -> {
                    descriptors++
                    response(request, fixture.descriptor(query = if (descriptors == 1) null else "token=fresh"))
                }
                request.url.encodedPath.endsWith("/cdn/token") ->
                    response(request, """{"origin":"https://cdn.example","query":"token=issued-$descriptors"}""")
                else -> {
                    queries += request.url.query
                    response(request, "denied", 401)
                }
            }
        }
        assertEquals(401, downloadFailure<CdnHttpFailure>(client).status)
        assertEquals(listOf(null, "token=issued-1", "token=fresh", "token=issued-2"), queries)
        assertEquals(2, descriptors)
    }

    @Test
    fun transfersOnTheSameCdnHostDoNotShareTokensBetweenBranches() = runBlocking {
        val fixture = Fixture()
        val queries = mutableListOf<String?>()
        val client = client { request ->
            val url = request.url
            val branch = url.queryParameter("gameBranch")
            when {
                url.encodedPath.endsWith("/descriptor") -> response(request, fixture.descriptor(gameBranch = branch))
                url.encodedPath.endsWith("/cdn/token") -> response(request,
                    """{"origin":"https://cdn.example","query":"token=$branch"}""")
                url.encodedPath.contains("/manifest/") -> {
                    queries += url.query
                    if (url.query == null) response(request, "challenge", 401)
                    else response(request, fixture.manifest)
                }
                else -> response(request, fixture.chunk)
            }
        }
        val engine = engine(client)
        for (branch in listOf("public", "public-beta")) {
            withOutput { output ->
                val events = engine.download(request(output).copy(branch = branch, selectedVariant = null)).toList()
                assertTrue(events.last() is DownloadEvent.Completed, events.toString())
            }
        }
        assertEquals(listOf(null, "token=public", null, "token=public-beta"), queries)
    }

    @Test
    fun versionsFailuresExposeOnlyTheirStageAndSafeReason() = runBlocking {
        val unsafe = "https://private.example/?token=credential: 403"
        val cases = mapOf(
            "timeout" to client { throw SocketTimeoutException(unsafe) },
            "network error" to client { throw IOException(unsafe) },
            "HTTP 409" to client { response(it, unsafe, 409) },
            "invalid response" to client { response(it, unsafe) },
        )
        for ((reason, client) in cases) {
            val failure = assertFailsWith<IOException> {
                SpireSupplyStationClient(client).loadBranchOptions(2868840u, 7uL)
            }
            assertEquals("Versions: $reason", failure.message)
            assertEquals(null, failure.cause)
        }
    }

    @Test
    fun listsOnlyMatchedDownloadableBranches() = runBlocking {
        val client = client { request ->
            response(request, """{
                "enabled":true,"branchSourceAvailable":true,"choices":[
                    {"gameBranch":"public","status":"NO_MATCH"},
                    {"gameBranch":"public-beta","status":"MATCH","manifestId":"42","minBranch":"public-beta","maxBranch":"public-beta"}
                ]
            }""")
        }

        val options = SpireSupplyStationClient(client).loadBranchOptions(2868840u, 7uL)

        assertEquals(listOf("public-beta" to 42uL), options.map { it.branch to it.manifestId })
    }

    @Test
    fun returnsEmptyListWhenBranchMatchingIsEnabledWithoutMatches() = runBlocking {
        val client = client { request ->
            response(request, """{
                "enabled":true,"branchSourceAvailable":true,"choices":[
                    {"gameBranch":"public","status":"NO_MATCH"},
                    {"gameBranch":"public-beta","status":"NO_MATCH"}
                ]
            }""")
        }

        val options = SpireSupplyStationClient(client).loadBranchOptions(2868840u, 7uL)

        assertTrue(options.isEmpty())
    }

    @Test
    fun fallsBackToDefaultBranchesWhenBranchMatchingIsDisabled() = runBlocking {
        val fixture = Fixture()
        val client = client { request ->
            when {
                request.url.encodedPath.endsWith("/api/workshop/versions") ->
                    response(request, """{"enabled":false,"branchSourceAvailable":true,"choices":[]}""")
                request.url.encodedPath.endsWith("/descriptor") -> {
                    val requestedBranch = request.url.queryParameter("gameBranch")
                    response(request, fixture.descriptor(gameBranch = requestedBranch))
                }
                else -> error("Unexpected network request: ${request.url}")
            }
        }

        val station = SpireSupplyStationClient(client)
        val options = station.loadBranchOptions(2868840u, 7uL)

        assertEquals(listOf("public", "public-beta"), options.map { it.branch })
        assertTrue(options.all { it.source == SpireSupplyStationClient.SOURCE })
        assertTrue(options.all { it.manifestId == null })
        assertTrue(options.all { it.fallbackReason.contains("using_station_default_content") })

        val chosen = options.last()
        withOutput { output ->
            val download = station.resolve(
                WorkshopDownloadRequest(
                    appId = 2868840u,
                    publishedFileId = 7uL,
                    outputDir = output,
                    branch = chosen.branch,
                    selectedVariant = chosen.toResolvedVariant(),
                    useSupplyStation = true,
                )
            )
            assertEquals("public-beta", download.item.resolution.requestedBranch)
            assertEquals(42uL, download.item.resolution.manifestId)
            assertEquals(SpireSupplyStationClient.SOURCE, download.item.resolution.source)
            assertEquals(chosen.fallbackReason, download.item.resolution.fallbackReason)
        }
    }

    @Test
    fun refusesDefaultContentForAnExplicitBranch() = runBlocking {
        val fixture = Fixture()
        val client = client { request ->
            assertTrue(request.url.encodedPath.endsWith("/descriptor"))
            response(request, fixture.descriptor(gameBranch = null))
        }
        withOutput { output ->
            val events = engine(client).download(request(output)).toList()
            assertTrue(events.last() is DownloadEvent.Failed)
            assertFalse(File(output, "metadata.json").exists())
        }
    }

    @Test
    fun refusesDifferentManifestAfterChoosingABranchSnapshot() = runBlocking {
        val fixture = Fixture()
        val client = client { request ->
            assertTrue(request.url.encodedPath.endsWith("/descriptor"))
            response(request, fixture.descriptor())
        }
        withOutput { output ->
            val selection = WorkshopResolvedVariant("public-beta", 43uL, null, SpireSupplyStationClient.SOURCE)
            val events = engine(client).download(request(output).copy(selectedVariant = selection)).toList()
            assertTrue(events.last() is DownloadEvent.Failed)
            assertFalse(File(output, "metadata.json").exists())
        }
    }

    @Test
    fun stillResolvesExistingStationDefaultInstallsWithoutRelabelingThem() = runBlocking {
        val fixture = Fixture()
        val client = client { request ->
            if (request.url.queryParameter("gameBranch") != null) response(request, "no matching version", 409)
            else response(request, fixture.descriptor(gameBranch = null))
        }
        withOutput { output ->
            val download = SpireSupplyStationClient(client).resolve(request(output).copy(
                branch = SpireSupplyStationClient.LEGACY_DEFAULT_BRANCH,
                selectedVariant = null,
            ))
            assertEquals(42uL, download.item.resolution.manifestId)
            assertEquals(SpireSupplyStationClient.LEGACY_DEFAULT_BRANCH, download.item.resolution.requestedBranch)
        }
    }

    @Test
    fun rejectsTokenForAnotherCdnHost() = runBlocking {
        val fixture = Fixture()
        val requests = mutableListOf<Request>()
        val client = client { request ->
            requests += request
            when {
                request.url.encodedPath.endsWith("/descriptor") ->
                    response(request, fixture.descriptor(origin = "http://cdn.example"))
                request.url.encodedPath.endsWith("/cdn/token") ->
                    response(request, """{"origin":"http://other.example","query":"token=wrong-host"}""")
                request.url.encodedPath.contains("/manifest/") -> response(request, "denied", 403)
                else -> error("Wrong-host token must not download any content")
            }
        }
        withOutput { output ->
            val events = engine(client).download(request(output)).toList()
            assertTrue(events.last() is DownloadEvent.Failed)
            assertFalse(File(output, "Fixture.json").exists())
        }
        assertTrue(requests.none { it.url.host == "other.example" || it.url.queryParameter("token") != null })
    }

    @Test
    fun rejectsDescriptorForAnotherItemBeforeFetchingContent() = runBlocking {
        val fixture = Fixture()
        val client = client { request ->
            assertTrue(request.url.encodedPath.endsWith("/descriptor"))
            response(request, fixture.descriptor(publishedFileId = "999"))
        }
        withOutput { output ->
            val events = engine(client).download(request(output)).toList()
            assertTrue(events.last() is DownloadEvent.Failed)
            assertFalse(File(output, "Fixture.json").exists())
        }
    }

    @Test
    fun rejectsContentChangeWhileRefreshingManifestAuthorization() = runBlocking {
        val fixture = Fixture()
        val client = client { request ->
            when {
                request.url.encodedPath.endsWith("/descriptor") ->
                    if (request.url.queryParameter("refresh") == "true" &&
                        request.url.queryParameter("versionId") != "manifest:42") {
                        error("Descriptor refresh must pin the previously resolved version")
                    } else response(
                        request,
                        fixture.descriptor(
                            manifestId =
                                if (request.url.queryParameter("refresh") == "true") "43" else "42"
                        ),
                    )
                request.url.encodedPath.endsWith("/cdn/token") ->
                    response(
                        request,
                        """{"origin":"https://cdn.example","query":"token=rejected&expiration_time=4102444800"}""",
                    )
                request.url.encodedPath.contains("/manifest/") -> response(request, "denied", 403)
                else -> error("Changed content must not be downloaded")
            }
        }
        withOutput { output ->
            val events = engine(client).download(request(output)).toList()
            assertTrue(events.last() is DownloadEvent.Failed)
            assertFalse(File(output, "Fixture.json").exists())
        }
    }

    @Test
    fun expiredDescriptorsCannotSwitchItemBranchOrContentBeforeTheFirstCdnRequest() = runBlocking {
        val fixture = Fixture()
        val replacements = mapOf(
            "item mismatch" to fixture.descriptor(publishedFileId = "99"),
            "branch mismatch" to fixture.descriptor(gameBranch = "public"),
            "content changed" to fixture.descriptor(contentVersion = "different-version"),
            "authorization expired" to fixture.descriptor(expiresAt = "2001-01-01T00:00:00Z"),
            "invalid response" to fixture.descriptor(origin = "https://bad.example:8443/?token=secret"),
        )
        withOutput { output ->
            for ((reason, replacement) in replacements) {
                val client = client { request ->
                    val url = request.url
                    if (url.queryParameter("refresh") == null) {
                        response(request, fixture.descriptor(expiresAt = "2000-01-01T00:00:00Z"))
                    } else if (url.queryParameter("versionId") == "manifest:42" && url.queryParameter("gameBranch") == "public-beta") {
                        response(request, replacement)
                    } else response(request, "unexpected identity", 409)
                }
                val failure = assertFailsWith<StationRequestFailure> { SpireSupplyStationClient(client).resolve(request(output)) }
                assertEquals("Descriptor: $reason", failure.message)
            }
        }
    }

    @Test
    fun directRenewalPinsTheStationVersionAndResumesAcrossSignatureAndHostRotation() = runBlocking {
        for (denied in listOf(401, 403)) withOutput { output ->
            val requests = mutableListOf<Request>()
            var signature = "signature-first"
            val client = client { http ->
                requests += http
                when (http.url.host) {
                    "workshop.apricityx.top" -> {
                        val refresh = http.url.queryParameter("refresh") == "true"
                        val url = if (refresh) "https://new.example/object?sig=signature-fresh"
                            else "https://old.example/object?sig=$signature"
                        response(http, directDescriptor(url))
                    }
                    "old.example" -> response(http, "untrusted-response", denied)
                    "new.example" -> response(http, "cde", 206).newBuilder().header("Content-Range", "bytes 2-4/5").build()
                    else -> error("Unexpected host")
                }
            }
            val request = request(output)
            val first = SpireSupplyStationClient(client).resolve(request)
            prepareOutputForResolvedItem(request, first.item, first.directContentIdentity)
            File(output, "file.zip.part").writeText("ab")
            signature = "signature-stale"
            requests.clear()

            val events = engine(client).download(request).toList()
            assertTrue(events.last() is DownloadEvent.Completed, events.toString())
            assertEquals("abcde", File(output, "file.zip").readText())
            assertEquals(listOf("workshop.apricityx.top", "old.example", "workshop.apricityx.top", "new.example"),
                requests.map { it.url.host })
            val descriptors = requests.filter { it.url.host == "workshop.apricityx.top" }
            assertTrue(descriptors.all { it.url.encodedPath.endsWith("/descriptor") && it.url.queryParameter("gameBranch") == "public-beta" })
            assertEquals(listOf(null, "direct:42"), descriptors.map { it.url.queryParameter("versionId") })
            val direct = requests.filter { it.url.host != "workshop.apricityx.top" }
            assertTrue(direct.all { it.header("Range") == "bytes=2-" && it.tag(SteamContentRequest::class.java) != null })
            assertTrue(requests.all { it.header("Authorization") == null && it.header("Cookie") == null })
            assertEquals(listOf("signature-stale", "signature-fresh"), direct.map { it.url.queryParameter("sig") })
            assertNoDirectSecrets(output, events)
        }
    }

    @Test
    fun renewedDirectDescriptorCannotChangeThePinnedItemBranchModeOrFile() = runBlocking {
        val replacement = directDescriptor("https://new.example/file?sig=signature-fresh")
        val invalid = listOf(
            replacement.replace("2868840", "1"),
            replacement.replace("\"7\"", "\"8\""),
            replacement.replace("public-beta", "public"),
            replacement.replace("DIRECT", "UGC"),
            replacement.replace("direct:42", "direct:43"),
            replacement.replace("fixture-v1", "fixture-v2"),
            replacement.replace("file.zip", "changed.zip"),
            replacement.replace("\"fileSizeBytes\":5", "\"fileSizeBytes\":6"),
            replacement.replace("2100-", "2000-"),
            replacement.replace("https://new", "http://new"),
        )
        for (descriptor in invalid) withOutput { output ->
            val hosts = mutableListOf<String>()
            val client = client { http ->
                hosts += http.url.host
                when {
                    http.url.host == "old.example" -> response(http, "untrusted-response", 403)
                    http.url.queryParameter("refresh") == "true" -> response(http, descriptor)
                    else -> response(http, directDescriptor())
                }
            }
            val events = engine(client).download(request(output)).toList()
            assertTrue(events.last() is DownloadEvent.Failed)
            assertEquals(listOf("workshop.apricityx.top", "old.example", "workshop.apricityx.top"), hosts)
            assertTrue(events.none { it is DownloadEvent.FileCompleted })
            assertNoDirectSecrets(output, events)
        }
    }

    @Test
    fun directDenialsRefreshOnlyOnceAndNeverReplayTheSameRejectedUrl() = runBlocking {
        for (rotate in listOf(true, false)) withOutput { output ->
            val signatures = mutableListOf<String?>()
            var descriptors = 0
            val client = client { http ->
                if (http.url.encodedPath.endsWith("/descriptor")) {
                    descriptors++
                    val sig = if (rotate) "signature-$descriptors" else "signature-same#$descriptors"
                    response(http, directDescriptor("https://cdn.example/file?sig=$sig"))
                } else {
                    signatures += http.url.queryParameter("sig")
                    response(http, "untrusted-response", 401)
                }
            }
            val events = engine(client).download(request(output)).toList()
            assertTrue(events.last() is DownloadEvent.Failed)
            assertEquals(2, descriptors)
            val expected: List<String?> = if (rotate) listOf("signature-1", "signature-2") else listOf("signature-same")
            assertEquals(expected, signatures)
            assertFalse(File(output, "file.zip").exists())
            assertNoDirectSecrets(output, events)
        }
    }

    @Test
    fun unversionedDirectContentDoesNotAppendBytesFromAnOlderGrant() = runBlocking {
        withOutput { output ->
            val ranges = mutableListOf<String?>()
            val client = client { http ->
                when {
                    http.url.encodedPath.endsWith("/descriptor") -> {
                        val host = if (http.url.queryParameter("refresh") == null) "old.example" else "new.example"
                        response(http, directDescriptor("https://$host/file").replace("fixture-v1", "").replace("\"direct:42\"", "null"))
                    }
                    else -> {
                        ranges += http.header("Range")
                        if (http.url.host == "old.example") response(http, "denied", 403)
                        else response(http, "abcde")
                    }
                }
            }
            val request = request(output)
            val initial = SpireSupplyStationClient(client).resolve(request)
            prepareOutputForResolvedItem(request, initial.item, initial.directContentIdentity)
            File(output, "file.zip.part").writeText("xx")
            val events = engine(client).download(request).toList()
            assertTrue(events.last() is DownloadEvent.Completed)
            assertEquals(listOf<String?>(null, null), ranges)
            assertEquals("abcde", File(output, "file.zip").readText())
        }
    }

    private fun directDescriptor(url: String = "https://old.example/file?sig=signature-old") = """{
        "mode":"DIRECT","appId":2868840,"publishedFileId":"7","title":"fixture",
        "fileName":"file.zip","fileSizeBytes":5,"contentVersion":"fixture-v1","versionId":"direct:42",
        "gameBranch":"public-beta","directUrl":"$url","expiresAt":"2100-01-01T00:00:00Z"
    }"""

    private fun assertNoDirectSecrets(output: File, events: List<DownloadEvent>) {
        val diagnostics = events.joinToString() + output.listFiles().orEmpty().joinToString { it.readText() }
        for (secret in listOf("signature-", "untrusted-response", "https://", "direct:42")) {
            assertFalse(diagnostics.contains(secret), "Leaked DIRECT authorization")
        }
    }

    @Test
    fun keepsSteamPathWhenSupplyStationIsDisabled() = runBlocking {
        val content = "original Steam download"
        val client = client { request ->
            when (request.url.host) {
                "api.steampowered.com" ->
                    response(
                        request,
                        """{"response":{"publishedfiledetails":[{"result":1,"publishedfileid":"7","consumer_app_id":2868840,"title":"fixture","filename":"fixture.bin","file_url":"https://steamcontent.example/file","file_size":${content.length}}]}}""",
                    )
                "steamcontent.example" -> response(request, content)
                else -> error("Disabled source must never contact the supply station")
            }
        }
        withOutput { output ->
            val events =
                engine(client).download(WorkshopDownloadRequest(2868840u, 7uL, output)).toList()
            assertTrue(events.last() is DownloadEvent.Completed, events.toString())
            assertEquals(content, File(output, "fixture.bin").readText())
        }
    }

    @Test
    fun preservesNestedAuthorizationErrorsWithoutMisclassifyingLocalPermissions() {
        val noLicense =
            IOException(
                "Unable to download UGC manifest",
                IOException("Depot request failed: NoLicense"),
            )
        val rejected =
            IOException("Failed to download chunk", IOException("Steam CDN request failed: 403"))
        assertTrue(isSteamAuthorizationFailure(noLicense.userVisibleDownloadFailureMessage()))
        assertTrue(isSteamAuthorizationFailure(rejected.userVisibleDownloadFailureMessage()))
        assertFalse(isSteamAuthorizationFailure("Permission denied writing MOD directory"))
        assertFalse(isSteamAuthorizationFailure("Network timeout"))
    }

    private suspend inline fun <reified T : Throwable> downloadFailure(client: OkHttpClient): T =
        withOutput { output ->
            val download = SpireSupplyStationClient(client).resolve(request(output))
            val downloader = UgcWorkshopDownloader(client, SteamDirectoryClient(client))
            val failure = assertFails { download.downloadUgc(downloader, emit = {}, log = {}) }
            generateSequence(failure) { it.cause }.filterIsInstance<T>().first()
        }

    private fun engine(client: OkHttpClient) =
        WorkshopDownloadEngine.createDefault(
            client = client,
            sessionFactory = { error("Anonymous station downloads must not open Steam CM") },
        )

    private fun request(output: File) =
        WorkshopDownloadRequest(
            2868840u,
            7uL,
            output,
            branch = "public-beta",
            selectedVariant =
                WorkshopResolvedVariant("public-beta", 999uL, 2868840u, "steam_snapshot"),
            useSupplyStation = true,
        )

    private suspend fun <T> withOutput(block: suspend (File) -> T): T {
        val output = Files.createTempDirectory("supply-station-test").toFile()
        try {
            return block(output)
        } finally {
            output.deleteRecursively()
        }
    }

    private fun client(handler: (Request) -> Response) =
        OkHttpClient.Builder().addInterceptor { handler(it.request()) }.build()

    private fun response(request: Request, body: String, status: Int = 200) =
        response(request, body.toByteArray(), status)

    private fun response(request: Request, body: ByteArray, status: Int = 200) =
        Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(status)
            .message("fixture")
            .body(body.toResponseBody("application/octet-stream".toMediaType()))
            .build()

    internal class Fixture {
        val content =
            """{"id":"Fixture","version":"1.0","has_dll":false,"has_pck":false}""".toByteArray()
        private val key = ByteArray(32) { it.toByte() }
        val keyBase64: String = Base64.getEncoder().encodeToString(key)
        private val sha = MessageDigest.getInstance("SHA-1").digest(content)
        val chunk = encrypt(zip(content))
        val manifest: ByteArray

        init {
            val mapping =
                ContentManifestPayload.FileMapping.newBuilder()
                    .setFilename(
                        Base64.getEncoder()
                            .encodeToString(encrypt("Fixture.json\u0000".toByteArray()))
                    )
                    .setSize(content.size.toLong())
                    .setShaContent(ByteString.copyFrom(sha))
                    .addChunks(
                        ContentManifestPayload.FileMapping.ChunkData.newBuilder()
                            .setSha(ByteString.copyFrom(sha))
                            .setCrc(steamAdler32(content).toInt())
                            .setOffset(0)
                            .setCbOriginal(content.size)
                            .setCbCompressed(chunk.size)
                    )
            val payload =
                ContentManifestPayload.newBuilder().addMappings(mapping).build().toByteArray()
            val metadata =
                ContentManifestMetadata.newBuilder()
                    .setDepotId(2868840)
                    .setGidManifest(42)
                    .setCreationTime(1)
                    .setFilenamesEncrypted(true)
                    .build()
                    .toByteArray()
            val bytes = ByteArrayOutputStream()
            bytes.write(intBytes(0x71F617D0))
            bytes.write(intBytes(payload.size))
            bytes.write(payload)
            bytes.write(intBytes(0x1F4812BE))
            bytes.write(intBytes(metadata.size))
            bytes.write(metadata)
            bytes.write(intBytes(0x32C415AB))
            manifest = zip(bytes.toByteArray())
        }

        fun descriptor(
            publishedFileId: String = "7",
            manifestId: String = "42",
            origin: String = "https://cdn.example",
            gameBranch: String? = "public-beta",
            origins: List<String> = listOf(origin),
            query: String? = null,
            requestCode: String = "18446744073709551614",
            expiresAt: String = "2100-01-01T00:00:00Z",
            contentVersion: String = "fixture-v1",
        ) =
            """{
            "mode":"UGC","appId":2868840,"publishedFileId":"$publishedFileId","title":"fixture",
            "fileName":"fixture.zip","fileSizeBytes":${content.size},"contentVersion":"$contentVersion",
            "gameBranch":${gameBranch?.let { "\"$it\"" } ?: "null"},"versionId":"manifest:$manifestId",
            "manifestId":"$manifestId","depotId":2868840,"requestCode":"$requestCode",
            "endpoints":[${origins.joinToString { """{"origin":"$it","query":${query?.let { value -> "\"$value\"" } ?: "null"}}""" }}],
            "depotKeyBase64":"$keyBase64","expiresAt":"$expiresAt"} """

        private fun encrypt(clear: ByteArray): ByteArray {
            val iv = ByteArray(16) { 3 }
            val keySpec = SecretKeySpec(key, "AES")
            val ecb =
                Cipher.getInstance("AES/ECB/NoPadding").apply { init(Cipher.ENCRYPT_MODE, keySpec) }
            val cbc =
                Cipher.getInstance("AES/CBC/PKCS5Padding").apply {
                    init(Cipher.ENCRYPT_MODE, keySpec, IvParameterSpec(iv))
                }
            return ecb.doFinal(iv) + cbc.doFinal(clear)
        }

        private fun zip(bytes: ByteArray): ByteArray {
            val output = ByteArrayOutputStream()
            ZipOutputStream(output).use {
                it.putNextEntry(ZipEntry("payload"))
                it.write(bytes)
                it.closeEntry()
            }
            return output.toByteArray()
        }

        private fun intBytes(value: Int) =
            ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(value).array()
    }
}
