package com.godot.game.steam.cloud;

import android.app.Application;
import com.godot.game.AndroidLinuxTestShadow;
import com.google.protobuf.ByteString;
import in.dragonbra.javasteam.protobufs.steamclient.SteammessagesCloudSteamclient.CCloud_ClientFileDownload_Response;
import in.dragonbra.javasteam.steam.handlers.steamcloud.FileDownloadInfo;
import in.dragonbra.javasteam.steam.handlers.steamcloud.HttpHeaders;
import okhttp3.Interceptor;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.Buffer;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import javax.net.ssl.SSLPeerUnverifiedException;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.SocketTimeoutException;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 35, application = Application.class, shadows = AndroidLinuxTestShadow.class)
public class SteamCloudHttpTest {
    private static final String HOST = "cloud.steamcontent.com";
    private static final String PATH = "/save?signature=private-secret%2B1";
    private static final byte[] DATA = { 10, 20, 30, 40 };
    @Rule public TemporaryFolder folder = new TemporaryFolder();

    private static SteamCloudHttp transport(Interceptor interceptor) {
        return new SteamCloudHttp(new OkHttpClient.Builder().addInterceptor(interceptor).build());
    }

    private static CCloud_ClientFileDownload_Response.Builder grant() {
        return CCloud_ClientFileDownload_Response.newBuilder().setUseHttps(true).setUrlHost(HOST).setUrlPath(PATH)
            .setRawFileSize(DATA.length).setFileSize(DATA.length)
            .addRequestHeaders(CCloud_ClientFileDownload_Response.HTTPHeaders.newBuilder()
                .setName("Authorization").setValue("private-secret"))
            .addRequestHeaders(CCloud_ClientFileDownload_Response.HTTPHeaders.newBuilder()
                .setName("Host").setValue("unrelated.example"));
    }

    private static Response.Builder reply(Request request, int status, byte[] data) {
        return new Response.Builder().request(request).code(status).message("private-secret")
            .protocol(Protocol.HTTP_1_1).body(ResponseBody.create(data, null));
    }

    @Test public void transientDownloadGetsFreshGrantRatherThanSubstitutingHost() throws Exception {
        File target = folder.newFile();
        List<String> requested = new ArrayList<>();
        SteamCloudHttp http = transport(chain -> {
            Request request = chain.request();
            requested.add(request.url().toString());
            assertEquals("private-secret", request.header("Authorization"));
            assertNull(request.header("Host"));
            if (requested.size() == 1) throw new SocketTimeoutException(PATH);
            return reply(request, 200, DATA).build();
        });
        AtomicInteger grants = new AtomicInteger();
        SteamCloudHttp.readWithRetries(() -> {
            String host = grants.incrementAndGet() == 1 ? HOST : "region.steamcontent.com";
            return http.download(new FileDownloadInfo(grant().setUrlHost(host)), target, DATA.length, "");
        });
        assertEquals(List.of("https://" + HOST + PATH, "https://region.steamcontent.com" + PATH), requested);
        assertArrayEquals(DATA, Files.readAllBytes(target.toPath()));
    }

    @Test public void downloadFollowsOnlyBoundedSameOriginRedirects() throws Exception {
        File target = folder.newFile();
        for (String location : List.of("http://" + HOST + PATH, "https://" + HOST + ":8443/",
                "//steamcommunity.rmbgame.net/", "https://" + HOST + ".example/", "https://name@" + HOST + "/")) {
            AtomicInteger calls = new AtomicInteger();
            SteamCloudHttp http = transport(chain -> {
                calls.incrementAndGet();
                return reply(chain.request(), 302, DATA).header("Location", location).build();
            });
            IOException error = assertThrows(IOException.class, () -> http.download(new FileDownloadInfo(grant()), target, DATA.length, ""));
            assertFalse(error.getMessage().contains("private-secret"));
            assertEquals(1, calls.get());
        }
        AtomicInteger hops = new AtomicInteger();
        SteamCloudHttp looping = transport(chain -> reply(chain.request(), 307, DATA)
            .header("Location", "/next/" + hops.incrementAndGet()).build());
        assertThrows(IOException.class, () -> looping.download(new FileDownloadInfo(grant()), target, DATA.length, ""));
        assertEquals(4, hops.get());
        SteamCloudHttp allowed = transport(chain -> {
            if (chain.request().url().encodedPath().equals("/save")) {
                return reply(chain.request(), 307, DATA).header("Location", "/next?fresh=1").build();
            }
            assertEquals("https://" + HOST + "/next?fresh=1", chain.request().url().toString());
            assertEquals("private-secret", chain.request().header("Authorization"));
            return reply(chain.request(), 200, DATA).build();
        });
        allowed.download(new FileDownloadInfo(grant()), target, DATA.length, "");
        assertArrayEquals(DATA, Files.readAllBytes(target.toPath()));
    }

    @Test public void unsafeGrantOrHeaderNeverLeavesClientOrAppearsInError() throws Exception {
        File target = folder.newFile();
        SteamCloudHttp http = transport(chain -> { throw new AssertionError("disallowed network call"); });
        for (CCloud_ClientFileDownload_Response.Builder bad : List.of(
                grant().setUrlHost("user:private-secret@" + HOST), grant().setUrlHost(HOST + "/private-secret"),
                grant().setUrlHost("steamstore.rmbgame.net"), grant().setUrlPath("//private-secret/"),
                grant().addRequestHeaders(CCloud_ClientFileDownload_Response.HTTPHeaders
                    .newBuilder().setName("X-Grant").setValue("private-secret\ninvalid")))) {
            IOException error = assertThrows(IOException.class, () -> http.download(new FileDownloadInfo(bad), target, DATA.length, ""));
            assertFalse(error.toString().contains("private-secret"));
            assertNull(error.getCause());
        }
    }

    @Test public void deniedOrInterruptedReadDoesNotRetryOrRetainSignedDetails() throws Exception {
        File target = folder.newFile();
        for (IOException failure : List.of(new SSLPeerUnverifiedException(PATH), new InterruptedIOException(PATH))) {
            AtomicInteger calls = new AtomicInteger();
            SteamCloudHttp http = transport(chain -> { calls.incrementAndGet(); throw failure; });
            IOException error = assertThrows(IOException.class, () -> SteamCloudHttp.readWithRetries(() ->
                http.download(new FileDownloadInfo(grant()), target, DATA.length, "")));
            assertEquals(1, calls.get());
            assertFalse(error.toString().contains("private-secret"));
            assertNull(error.getCause());
        }
        AtomicInteger calls = new AtomicInteger();
        SteamCloudHttp denied = transport(chain -> {
            calls.incrementAndGet();
            return reply(chain.request(), 403, DATA).build();
        });
        IOException error = assertThrows(IOException.class, () -> SteamCloudHttp.readWithRetries(() ->
            denied.download(new FileDownloadInfo(grant()), target, DATA.length, "")));
        assertEquals(1, calls.get());
        assertTrue(error.getMessage().contains("403"));
        assertFalse(error.toString().contains("private-secret"));
    }

    @Test public void uploadDoesNotFollowRedirectOrReplayAmbiguousFailure() {
        for (int status : List.of(307, 503, 0)) {
            AtomicInteger calls = new AtomicInteger();
            SteamCloudHttp http = transport(chain -> {
                calls.incrementAndGet();
                Buffer body = new Buffer();
                chain.request().body().writeTo(body);
                assertArrayEquals(DATA, body.readByteArray());
                assertTrue(chain.request().body().isOneShot());
                if (status == 0) throw new SocketTimeoutException(PATH);
                return reply(chain.request(), status, DATA).header("Location", "/private-secret").build();
            });
            IOException error = assertThrows(IOException.class, () -> http.upload(true, HOST, PATH,
                List.of(new HttpHeaders("Authorization", "private-secret")), "PUT", DATA));
            assertEquals(1, calls.get());
            assertFalse(error.toString().contains("private-secret"));
            assertNull(error.getCause());
        }
    }

    @Test public void streamingAndZipLimitsProtectExistingFileAndCleanTemp() throws Exception {
        File target = folder.newFile();
        byte[] original = { 1, 2 };
        Files.write(target.toPath(), original);
        byte[] oversized = zip(new byte[1024 * 1024]);
        SteamCloudHttp http = transport(chain -> reply(chain.request(), 200, oversized).build());
        assertThrows(IOException.class, () -> http.download(new FileDownloadInfo(grant().setFileSize(oversized.length)),
            target, DATA.length, ""));
        SteamCloudHttp longStream = transport(chain -> reply(chain.request(), 200, DATA)
            .body(ResponseBody.create(null, -1, new Buffer().write(DATA).writeByte(1))).build());
        assertThrows(IOException.class, () -> longStream.download(new FileDownloadInfo(grant()), target, DATA.length, ""));
        SteamCloudHttp normal = transport(chain -> reply(chain.request(), 200, DATA).build());
        assertThrows(IOException.class, () -> normal.download(new FileDownloadInfo(grant()), target, DATA.length, "bad-sha"));
        assertArrayEquals(original, Files.readAllBytes(target.toPath()));
        assertArrayEquals(new String[]{target.getName()}, folder.getRoot().list());
        byte[] valid = zip(DATA);
        SteamCloudHttp zipped = transport(chain -> reply(chain.request(), 200, valid).build());
        zipped.download(new FileDownloadInfo(grant().setFileSize(valid.length)
            .setShaFile(ByteString.copyFrom(MessageDigest.getInstance("SHA-1").digest(DATA)))), target, DATA.length, "");
        assertArrayEquals(DATA, Files.readAllBytes(target.toPath()));
    }

    private static byte[] zip(byte[] bytes) throws IOException {
        ByteArrayOutputStream result = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(result)) {
            zip.putNextEntry(new ZipEntry("profile.save"));
            zip.write(bytes);
            zip.closeEntry();
        }
        return result.toByteArray();
    }
}
