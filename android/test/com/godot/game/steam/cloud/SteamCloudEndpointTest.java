package com.godot.game.steam.cloud;

import android.content.Context;
import in.dragonbra.javasteam.networking.steam3.ProtocolTypes;
import in.dragonbra.javasteam.steam.discovery.FileServerListProvider;
import in.dragonbra.javasteam.steam.discovery.ServerRecord;
import in.dragonbra.javasteam.steam.discovery.SmartCMServerList;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.io.File;
import java.io.IOException;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.List;

import top.apricityx.workshop.steam.protocol.SteamServerPreference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.assertThrows;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 35, shadows = com.godot.game.AndroidLinuxTestShadow.class)
public class SteamCloudEndpointTest {
    private static final String NAT64_ADDRESS = "64:ff9b::c000:201";
    private String defaultServer;
    private Sts2SteamCloudClient client;
    private FileServerListProvider serverList;

    @Before public void setUp() {
        defaultServer = SmartCMServerList.getDefaultServerWebSocket();
        // Literal endpoints and a fresh on-disk CM list keep these tests offline.
        SmartCMServerList.setDefaultServerWebSocket("127.0.0.1:443");
        Context context = RuntimeEnvironment.getApplication();
        client = new Sts2SteamCloudClient(context);
        serverList = new FileServerListProvider(new File(context.getFilesDir(),
            "steam/steam-cloud/steam-cm-server-list.bin"));
    }

    @After public void tearDown() {
        if (client != null) {
            client.close();
        }
        SmartCMServerList.setDefaultServerWebSocket(defaultServer);
    }

    @Test public void resolvedNat64CandidateRetainsIpv6AddressAndPort() throws Exception {
        serverList.updateServerList(List.of(ServerRecord.createServer(NAT64_ADDRESS, 27020, ProtocolTypes.WEB_SOCKET)));
        assertEndpoint(select(), NAT64_ADDRESS, 27020);
    }

    @Test public void persistedIpv6EndpointCanBeSelectedAfterRestart() throws Exception {
        persist(ServerRecord.createServer(NAT64_ADDRESS, 27021, ProtocolTypes.WEB_SOCKET));
        client.close();
        client = new Sts2SteamCloudClient(RuntimeEnvironment.getApplication());
        // A TCP-only list has no WebSocket candidate, so selection must use the saved endpoint.
        serverList.updateServerList(List.of(ServerRecord.createServer("127.0.0.1", 27017, ProtocolTypes.TCP)));
        assertEndpoint(select(), NAT64_ADDRESS, 27021);
    }

    @Test public void ipv6CacheDoesNotBreakOrOverrideFreshIpv4Candidate() throws Exception {
        persist(ServerRecord.createServer(NAT64_ADDRESS, 27021, ProtocolTypes.WEB_SOCKET));
        serverList.updateServerList(List.of(ServerRecord.createServer("192.0.2.2", 27022, ProtocolTypes.WEB_SOCKET)));
        assertEndpoint(select(), "192.0.2.2", 27022);
    }

    @Test public void hostnameOnlyFallbackKeepsDefaultTlsPort() throws Exception {
        SmartCMServerList.setDefaultServerWebSocket("127.0.0.1");
        serverList.updateServerList(List.of(ServerRecord.createServer("127.0.0.1", 27017, ProtocolTypes.TCP)));
        assertEndpoint(select(), "127.0.0.1", 443);
    }

    @Test public void expiredBudgetAndCancellationNeverDialAnotherEndpoint() throws Exception {
        SteamCloudCm cm = new SteamCloudCm(new SteamServerPreference());
        List<SteamCloudCm.Candidate> candidates = List.of(
            new SteamCloudCm.Candidate(new java.net.InetSocketAddress("192.0.2.1", 443), "first"),
            new SteamCloudCm.Candidate(new java.net.InetSocketAddress("192.0.2.2", 443), "next"));
        assertThrows(java.net.SocketTimeoutException.class, () -> cm.connect(candidates,
            System.nanoTime() - java.util.concurrent.TimeUnit.MINUTES.toNanos(1),
            (record, source, timeout) -> { throw new AssertionError("budget exhausted"); }));
        List<String> attempts = new ArrayList<>();
        assertThrows(InterruptedException.class, () -> cm.connect(candidates, System.nanoTime(), (record, source, timeout) -> {
            attempts.add(source);
            throw new InterruptedException();
        }));
        assertEquals(List.of("first"), attempts);
    }

    @Test public void failedCmCandidateFallsThroughToHealthyCandidate() throws Exception {
        SteamCloudCm cm = new SteamCloudCm(new SteamServerPreference());
        List<SteamCloudCm.Candidate> candidates = List.of(
            new SteamCloudCm.Candidate(java.net.InetSocketAddress.createUnresolved("192.0.2.1", 443), "bad"),
            new SteamCloudCm.Candidate(java.net.InetSocketAddress.createUnresolved("192.0.2.2", 443), "healthy")
        );
        List<String> attempts = new ArrayList<>();
        ServerRecord connected = cm.connect(candidates, System.nanoTime(), (record, source, timeout) -> {
            attempts.add(source);
            if ("bad".equals(source)) throw new IOException("candidate unavailable");
        });
        assertEquals(List.of("bad", "healthy"), attempts);
        assertEndpoint(connected, "192.0.2.2", 443);
    }

    private ServerRecord select() throws Exception {
        SteamCloudCm selector = new SteamCloudCm(new SteamServerPreference());
        return selector.connect(client.candidates(selector), System.nanoTime(), (record, source, timeout) -> {
            assertTrue(timeout > 0 && timeout <= SteamCloudCm.HANDSHAKE_MS);
        });
    }

    private void persist(ServerRecord record) {
        client.persistResolvedWebSocketEndpoint(record);
    }

    private static void assertEndpoint(ServerRecord record, String address, int port) throws Exception {
        assertEquals(InetAddress.getByName(address), record.getEndpoint().getAddress());
        assertEquals(port, record.getPort());
        assertEquals(java.util.EnumSet.of(ProtocolTypes.WEB_SOCKET), record.getProtocolTypes());
    }
}
