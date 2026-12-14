package top.apricityx.workshop.steam.protocol

import com.google.protobuf.MessageLite
import com.google.protobuf.Parser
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
import top.apricityx.workshop.steam.proto.CPublishedFile_GetUserFiles_Request
import top.apricityx.workshop.steam.proto.CPublishedFile_GetUserFiles_Response
import top.apricityx.workshop.steam.proto.CPublishedFile_QueryFiles_Request
import top.apricityx.workshop.steam.proto.CPublishedFile_QueryFiles_Response
import top.apricityx.workshop.steam.proto.PublishedFileDetails
import kotlin.test.assertEquals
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

    private fun client(reply: (String, MessageLite) -> MessageLite): SteamPublishedFileClient {
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body("""{"response":{"serverlist":[]}}""".toResponseBody()).build()
        }.build()
        return SteamPublishedFileClient(SteamDirectoryClient(http)) {
            object : SteamCmSession {
                override val currentSession: StateFlow<SessionContext?> = MutableStateFlow(null)
                override suspend fun connect(servers: List<CmServer>) = error("Not an anonymous request")
                override suspend fun connectAnonymous(servers: List<CmServer>): SessionContext = error("Account required")
                override suspend fun connectWithRefreshToken(servers: List<CmServer>, account: SteamAccountSession): SessionContext {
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
