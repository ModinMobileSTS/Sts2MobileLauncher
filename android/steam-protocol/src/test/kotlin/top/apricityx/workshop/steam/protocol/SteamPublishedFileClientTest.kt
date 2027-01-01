package top.apricityx.workshop.steam.protocol

import com.google.protobuf.MessageLite
import com.google.protobuf.Parser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Test
import top.apricityx.workshop.steam.proto.CPlayer_GetPlayerLinkDetails_Request
import top.apricityx.workshop.steam.proto.CPlayer_GetPlayerLinkDetails_Response
import top.apricityx.workshop.steam.proto.CPublishedFile_GetDetails_Request
import top.apricityx.workshop.steam.proto.CPublishedFile_GetDetails_Response
import top.apricityx.workshop.steam.proto.CPublishedFile_GetItemInfo_Response
import top.apricityx.workshop.steam.proto.CPublishedFile_GetUserFiles_Request
import top.apricityx.workshop.steam.proto.CPublishedFile_GetUserFiles_Response
import top.apricityx.workshop.steam.proto.CPublishedFile_QueryFiles_Request
import top.apricityx.workshop.steam.proto.CPublishedFile_QueryFiles_Response
import top.apricityx.workshop.steam.proto.PublishedFileDetails
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class SteamPublishedFileClientTest {
    private val account = SteamAccountSession("fixture", 76561197960265771L, "fixture-token")

    @Test fun subscriptionsResolveAuthorsByIdAndKeepPrivateMetadataOnTheSameSession() = runBlocking {
        val result = client { method, request ->
            when (method) {
                "PublishedFile.GetUserFiles#1" -> {
                    val files = request as CPublishedFile_GetUserFiles_Request
                    assertEquals(account.steamId, files.steamid)
                    assertEquals("mysubscriptions", files.type)
                    assertEquals(7, files.language)
                    assertTrue(files.returnTags && files.returnMetadata && files.returnKvTags)
                    assertTrue(files.returnChildren)
                    CPublishedFile_GetUserFiles_Response.newBuilder().setTotal(33)
                        .addPublishedfiledetails(file(1, 101))
                        .addPublishedfiledetails(file(2, 102))
                        .addPublishedfiledetails(file(3, 101)).build()
                }
                "Player.GetPlayerLinkDetails#1" -> {
                    val ids = (request as CPlayer_GetPlayerLinkDetails_Request).steamidsList
                    assertEquals(listOf(101L, 102L), ids)
                    CPlayer_GetPlayerLinkDetails_Response.newBuilder()
                        .addAccounts(profile(102, "Second"))
                        .addAccounts(profile(101, "First")).build()
                }
                else -> error("Unexpected method $method")
            }
        }.querySubscriptions(account, 2868840u, 2, 30, STEAM_LANGUAGE_TRADITIONAL_CHINESE)

        assertEquals(33, result.total)
        assertEquals(listOf("First", "Second", "First"), result.items.map { it.authorName })
        val first = result.items.first()
        assertEquals(101L, first.creatorSteamId)
        assertEquals(listOf("Cards", "Relics"), first.tags)
        assertEquals(2147483648L, first.timeCreatedEpochSeconds)
        assertEquals(2147483649L, first.timeUpdatedEpochSeconds)
        assertEquals("{\"version\":\"2.1.3\"}", first.metadata)
        assertEquals("2.1.3", first.keyValueTags["version"])
        assertEquals("完整內容", first.description)
    }

    @Test fun localizedSearchKeepsIdsAndTagsWhenProfileServiceIsUnavailable() = runBlocking {
        val result = client { method, request ->
            when (method) {
                "PublishedFile.QueryFiles#1" -> {
                    val query = request as CPublishedFile_QueryFiles_Request
                    assertEquals(0, query.language)
                    assertTrue(query.returnTags && query.returnMetadata && query.returnKvTags)
                    assertTrue(query.returnChildren)
                    CPublishedFile_QueryFiles_Response.newBuilder().setTotal(1)
                        .addPublishedfiledetails(file(1, 101)).build()
                }
                "Player.GetPlayerLinkDetails#1" -> throw SteamServiceMethodException(method, 15, "Unavailable")
                else -> error("Unexpected method $method")
            }
        }.queryFiles(account, SteamPublishedFileQuery(2868840u, "item", language = STEAM_LANGUAGE_ENGLISH))

        val file = result.items.single()
        assertEquals(101L, file.creatorSteamId)
        assertEquals("", file.authorName)
        assertEquals(listOf("Cards", "Relics"), file.tags)
    }

    @Test fun signedInDetailsOnlyAcceptUnambiguousMatchingSteamRows() = runBlocking {
        val ids = listOf(1L, 2L, 3L, 4L, 5L, 6L, 7L, -2L)
        val rows = client { method, request ->
            assertEquals("PublishedFile.GetDetails#1", method)
            val query = request as CPublishedFile_GetDetails_Request
            assertEquals(2868840, query.appid)
            assertEquals(ids, query.publishedfileidsList)
            assertEquals(7, query.language)
            assertTrue(query.includemetadata && query.includekvtags)
            CPublishedFile_GetDetails_Response.newBuilder()
                .addPublishedfiledetails(file(1, 10).toBuilder().setFileUrl("https://example.invalid/item").setFilename("file.zip"))
                .addPublishedfiledetails(file(2, 10).toBuilder().setResult(15))
                .addPublishedfiledetails(file(3, 10).toBuilder().setConsumerAppid(123))
                .addPublishedfiledetails(file(4, 10).toBuilder().clearResult())
                .addPublishedfiledetails(file(5, 10).toBuilder().setVisibility(2))
                .addPublishedfiledetails(file(6, 10).toBuilder().setBanned(true))
                .addPublishedfiledetails(file(7, 10))
                .addPublishedfiledetails(file(7, 10).toBuilder().setResult(9))
                .addPublishedfiledetails(file(8, 10))
                .addPublishedfiledetails(file(-2, 10).toBuilder().setHcontentFile(-3L).setFileSize(100L))
                .build()
        }.getDetails(account, 2868840u, ids.map(Long::toULong), STEAM_LANGUAGE_TRADITIONAL_CHINESE)
        assertEquals(setOf(1uL, ULong.MAX_VALUE - 1uL), rows.keys)
        assertEquals("file.zip", rows.getValue(1uL).filename)
        assertEquals("https://example.invalid/item", rows.getValue(1uL).fileUrl)
        val manifest = rows.getValue(ULong.MAX_VALUE - 1uL)
        assertEquals(ULong.MAX_VALUE - 2uL, manifest.hcontentFile)
        assertEquals(100L, manifest.item.fileSizeBytes)
        assertEquals(2147483649L, manifest.item.timeUpdatedEpochSeconds)
        assertEquals("2.1.3", manifest.item.keyValueTags["version"])
    }

    @Test fun missingLoginCancelledAndPrivateDetailsNeverTryAnotherMethod() = runBlocking {
        val methods = mutableListOf<String>()
        val api = client { method, _ ->
            methods.add(method)
            if (method == "PublishedFile.GetItemInfo#1") {
                CPublishedFile_GetItemInfo_Response.newBuilder().addPrivateItems(42L).build()
            } else throw CancellationException()
        }
        for (invalid in listOf(account.copy(steamId = 0), account.copy(refreshToken = ""))) {
            assertFailsWith<SteamProtocolException> { api.getDetails(invalid, 2868840u, listOf(42uL)) }
        }
        assertFailsWith<CancellationException> { api.getDetails(account, 2868840u, listOf(42uL)) }
        assertFailsWith<SteamPrivateItemException> { api.getItemInfo(account, 2868840u, listOf(42uL)) }
        assertEquals(listOf("PublishedFile.GetDetails#1", "PublishedFile.GetItemInfo#1"), methods)
    }

    @Test fun publicDependenciesKeepUnsignedIdsAndRejectIncompleteOrUnrelatedRows() = runBlocking {
        fun report(id: Long, count: Int, vararg children: Long) = file(id, 101).toBuilder().setFileType(0)
            .setNumChildren(count).apply { children.forEach { addChildren(PublishedFileDetails.Child.newBuilder().setPublishedfileid(it)) } }
        val result = client(anonymous = true) { method, request ->
            assertEquals("PublishedFile.GetDetails#1", method)
            val query = request as CPublishedFile_GetDetails_Request
            assertEquals(2868840, query.appid)
            assertTrue(query.includechildren)
            assertEquals(listOf(1L, 2L, 3L, 4L, 5L, 6L), query.publishedfileidsList)
            CPublishedFile_GetDetails_Response.newBuilder()
                .addPublishedfiledetails(report(1, 0))
                .addPublishedfiledetails(report(2, 2, -2, 99))
                .addPublishedfiledetails(report(3, 2, 7))
                .addPublishedfiledetails(report(4, 1, 8).setConsumerAppid(7))
                .addPublishedfiledetails(report(5, 0).clearNumChildren())
                .addPublishedfiledetails(report(6, 0).setResult(9))
                .addPublishedfiledetails(report(7, 0)).build()
        }.publicChildren(2868840u, (1..6).map { it.toULong() })
        assertEquals(setOf("1", "2"), result.keys)
        assertEquals(emptyList<String>(), result.getValue("1").ids)
        assertEquals(listOf("18446744073709551614", "99"), result.getValue("2").ids)
    }

    private fun file(id: Long, creator: Long) = PublishedFileDetails.newBuilder()
        .setResult(1).setPublishedfileid(id).setConsumerAppid(2868840).setCreator(creator)
        .setFileDescription("完整內容").setShortDescription("摘要")
        .setTimeCreated(Int.MIN_VALUE).setTimeUpdated(Int.MIN_VALUE + 1)
        .addTags(PublishedFileDetails.Tag.newBuilder().setTag("Cards").setDisplayName("卡牌").build())
        .addTags(PublishedFileDetails.Tag.newBuilder().setTag("Relics").build())
        .addKvtags(PublishedFileDetails.KVTag.newBuilder().setKey("version").setValue("2.1.3").build())
        .setMetadata("{\"version\":\"2.1.3\"}").build()

    private fun profile(id: Long, name: String) = CPlayer_GetPlayerLinkDetails_Response.PlayerLinkDetails.newBuilder()
        .setPublicData(CPlayer_GetPlayerLinkDetails_Response.PlayerLinkDetails.AccountPublicData.newBuilder()
            .setSteamid(id).setPersonaName(name).build()).build()

    private fun client(anonymous: Boolean = false, reply: (String, MessageLite) -> MessageLite): SteamPublishedFileClient {
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body("""{"response":{"serverlist":[{"type":"websockets","endpoint":"fixture.example:443"}]}}""".toResponseBody()).build()
        }.build()
        return SteamPublishedFileClient(SteamDirectoryClient(http)) {
            object : SteamCmSession {
                override val currentSession: StateFlow<SessionContext?> = MutableStateFlow(null)
                override suspend fun connect(servers: List<CmServer>) = error("Not an anonymous request")
                override suspend fun connectAnonymous(servers: List<CmServer>): SessionContext {
                    assertTrue(anonymous)
                    return SessionContext(1, 0L, 0u, 30)
                }
                override suspend fun connectWithRefreshToken(servers: List<CmServer>, account: SteamAccountSession): SessionContext {
                    assertTrue(!anonymous)
                    assertEquals(this@SteamPublishedFileClientTest.account, account)
                    return SessionContext(1, account.steamId, 0u, 30)
                }
                override suspend fun <T : MessageLite> callServiceMethod(methodName: String, request: MessageLite, parser: Parser<T>): T =
                    parser.parseFrom(reply(methodName, request).toByteArray())
                override suspend fun requestDepotDecryptionKey(appId: UInt, depotId: UInt): ByteArray = error("No depot fixture")
                override suspend fun requestAppProductInfo(appId: UInt): SteamAppProductInfo = error("No product fixture")
                override fun close() = Unit
            }
        }
    }
}
