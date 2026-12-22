package top.apricityx.workshop.steam.protocol

import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Test

class SteamNetworkRoutesTest {
    @Test
    fun preferredEndpointStaysFirstAndUnavailableMovesToFallback() {
        val preference = SteamServerPreference()
        val servers = listOf("slow", "fast", "backup")

        preference.promote(listOf("fast"))
        assertEquals(listOf("fast", "slow", "backup"), preference.order(servers) { it })

        preference.unavailable("fast")
        assertEquals(listOf("slow", "backup", "fast"), preference.order(servers) { it })

        preference.reachable("backup")
        assertEquals("backup", preference.order(servers) { it }.first())
        assertTrue(preference.order(servers) { it }.last() == "fast")
    }

    @Test
    fun rankingPreservesEverySteamWeightExactlyOnce() {
        val preference = SteamServerPreference()
        preference.promote(listOf("fast"))
        preference.unavailable("slow")
        val weighted = listOf("slow", "fast", "ok", "slow", "fast", "ok")
        assertEquals(listOf("fast", "fast", "ok", "ok", "slow", "slow"), preference.order(weighted) { it })
    }

    @Test
    fun networkChangedDoesNotCarryOldEndpointPreference() {
        val old = SteamNetworkRoutes.current
        old.content.promote(listOf("old-endpoint"))

        SteamNetworkRoutes.networkChanged()

        assertEquals(
            listOf("new-endpoint", "other-endpoint"),
            SteamNetworkRoutes.current.content.order(listOf("new-endpoint", "other-endpoint")) { it },
        )
    }
}
