package com.godot.game.steam.cloud;

import java.io.File;
import java.io.FileOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLPeerUnverifiedException;

import in.dragonbra.javasteam.steam.handlers.steamcloud.FileDownloadInfo;
import in.dragonbra.javasteam.steam.handlers.steamcloud.HttpHeaders;
import okhttp3.Call;
import okhttp3.Connection;
import okhttp3.EventListener;
import okhttp3.HttpUrl;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okio.BufferedSink;
import top.apricityx.workshop.steam.protocol.SteamNetworkRoutes;
import top.apricityx.workshop.steam.protocol.SteamServerPreference;

/** Transport for Steam's per-file grants. It never substitutes a host or sends a grant to a relay. */
final class SteamCloudHttp {
    private static final int MAX_REDIRECTS = 3;
    private static final long DOWNLOAD_MS = 60_000L;
    private final OkHttpClient downloads;
    private final OkHttpClient uploads;

    SteamCloudHttp(OkHttpClient base) {
        downloads = base.newBuilder()
            .proxy(Proxy.NO_PROXY)
            .followRedirects(false).followSslRedirects(false)
            .fastFallback(true).retryOnConnectionFailure(true)
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .callTimeout(DOWNLOAD_MS, TimeUnit.MILLISECONDS)
            .dns(host -> preferences().order(base.dns().lookup(host), ip -> key(host, ip)))
            .eventListenerFactory(call -> new RouteHealth(preferences()))
            .build();
        uploads = downloads.newBuilder()
            .readTimeout(base.readTimeoutMillis(), TimeUnit.MILLISECONDS)
            .callTimeout(base.callTimeoutMillis(), TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(false).build();
    }

    private static SteamServerPreference preferences() {
        return SteamNetworkRoutes.Companion.getCurrent().getContent();
    }

    private static String key(String host, InetAddress address) {
        return "cloud:" + host + '/' + address.getHostAddress();
    }

    private static final class RouteHealth extends EventListener {
        private final SteamServerPreference routes;

        RouteHealth(SteamServerPreference routes) { this.routes = routes; }

        @Override public void connectFailed(Call call, InetSocketAddress address, Proxy proxy,
                                            Protocol protocol, IOException error) {
            if (!call.isCanceled() && address.getAddress() != null) {
                routes.unavailable(key(call.request().url().host(), address.getAddress()));
            }
        }

        @Override public void connectionAcquired(Call call, Connection connection) {
            routes.reachable(key(call.request().url().host(), connection.route().socketAddress().getAddress()));
        }
    }

    static final class TransientFailure extends IOException {
        TransientFailure(String message) { super(message); }
    }

    /** Re-requests the CM grant on a transport failure; it never replays a write. */
    static <T> T readWithRetries(Callable<T> read) throws Exception {
        for (int attempt = 1; ; attempt++) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            try {
                return read.call();
            } catch (TransientFailure error) {
                if (attempt >= 3) throw error;
                Thread.sleep(attempt == 1 ? 250L : 1000L);
            }
        }
    }

    private static IOException failure(IOException error) {
        if (Thread.currentThread().isInterrupted() || error instanceof InterruptedIOException
            && !(error instanceof SocketTimeoutException)) {
            return new InterruptedIOException("Steam Cloud transfer interrupted.");
        }
        if (error instanceof SSLPeerUnverifiedException || error instanceof SSLHandshakeException) {
            return new IOException("Steam Cloud TLS verification failed.");
        }
        return new TransientFailure("Steam Cloud HTTP transfer failed (" + error.getClass().getSimpleName() + ").");
    }

    private static Request.Builder request(boolean https, String host, String path, List<HttpHeaders> headers)
        throws IOException {
        try {
            if (host == null || host.isEmpty() || path == null || !path.startsWith("/")
                || path.startsWith("//") || path.indexOf('\\') >= 0 || path.indexOf('#') >= 0) {
                throw new IOException("Invalid Steam Cloud transfer endpoint.");
            }
            String scheme = https ? "https://" : "http://";
            URI origin = URI.create(scheme + host);
            if (origin.getHost() == null || origin.getRawUserInfo() != null || !host.equals(origin.getRawAuthority())) {
                throw new IOException("Invalid Steam Cloud transfer endpoint.");
            }
            HttpUrl url = HttpUrl.get(scheme + host + path);
            String name = url.host().toLowerCase(java.util.Locale.ROOT);
            if (name.endsWith(".") || name.equals("rmbgame.net") || name.endsWith(".rmbgame.net")) {
                throw new IOException("Invalid Steam Cloud transfer host.");
            }
            Request.Builder builder = new Request.Builder().url(url);
            for (HttpHeaders header : headers) {
                String field = header.getName();
                if (field == null || field.isEmpty() || "Host".equalsIgnoreCase(field)
                    || "Content-Length".equalsIgnoreCase(field) || "Transfer-Encoding".equalsIgnoreCase(field)
                    || "Connection".equalsIgnoreCase(field) || field.regionMatches(true, 0, "Proxy-", 0, 6)) continue;
                builder.addHeader(field, header.getValue());
            }
            return builder;
        } catch (IllegalArgumentException invalid) {
            throw new IOException("Invalid Steam Cloud transfer request.");
        }
    }

    private static Response execute(OkHttpClient client, Request request, long remainingMs) throws IOException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("Steam Cloud transfer interrupted.");
        Call call = client.newCall(request);
        if (remainingMs > 0) call.timeout().timeout(remainingMs, TimeUnit.MILLISECONDS);
        try {
            return call.execute();
        } catch (IOException error) {
            throw failure(error);
        }
    }

    int upload(boolean https, String host, String path, List<HttpHeaders> headers, String method, byte[] data)
        throws IOException {
        RequestBody body = new RequestBody() {
            @Override public MediaType contentType() { return null; }
            @Override public long contentLength() { return data.length; }
            @Override public void writeTo(BufferedSink sink) throws IOException { sink.write(data); }
            @Override public boolean isOneShot() { return true; }
        };
        Request request = request(https, host, path, headers).method(method, body).build();
        try (Response response = execute(uploads, request, 0)) {
            if (!response.isSuccessful()) throw new IOException("Steam Cloud upload HTTP " + response.code());
            return response.code();
        }
    }

    static final class Timing {
        long compressedBytes;
        long rawBytes;
        boolean decompressed;
        long httpMs;
        long unzipMs;
        long writeMs;
    }

    Timing download(FileDownloadInfo info, File output, long expectedSize, String expectedSha1) throws IOException {
        int size = info.getRawFileSize();
        int wireSize = info.getFileSize();
        if (size < 0 || wireSize < 0 || (expectedSize >= 0 && size != expectedSize)
            || size > Sts2SteamCloudClient.MAX_CLOUD_FILE_BYTES
            || wireSize > Sts2SteamCloudClient.MAX_CLOUD_FILE_BYTES * 2L) {
            throw new IOException("Steam Cloud download size mismatch.");
        }
        if (info.getEncrypted() || info.isExplicitDelete()) throw new IOException("Steam Cloud file unavailable.");
        Request request = request(info.getUseHttps(), info.getUrlHost(), info.getUrlPath(), info.getRequestHeaders())
            .header("Accept-Encoding", "identity").build();
        long started = System.nanoTime();
        for (int redirects = 0; ; redirects++) {
            long remaining = DOWNLOAD_MS - elapsedMs(started);
            if (remaining <= 0) throw new TransientFailure("Steam Cloud download timed out.");
            try (Response response = execute(downloads, request, remaining)) {
                int status = response.code();
                if (response.isRedirect()) {
                    String location = response.header("Location");
                    HttpUrl next = location == null ? null : request.url().resolve(location);
                    if (redirects >= MAX_REDIRECTS || next == null || !next.host().equals(request.url().host())
                        || next.port() != request.url().port()
                        || request.url().isHttps() && !next.isHttps()
                        || !next.username().isEmpty() || !next.password().isEmpty() || next.fragment() != null) {
                        throw new IOException("Unsafe Steam Cloud download redirect.");
                    }
                    request = request.newBuilder().url(next).build();
                    continue;
                }
                if (status != 200) {
                    String message = "Steam Cloud download HTTP " + status;
                    if (status == 408 || status == 429 || status >= 500 && status <= 599) {
                        throw new TransientFailure(message);
                    }
                    throw new IOException(message);
                }
                if (response.body() == null) throw new IOException("Steam Cloud response body unavailable.");
                long length = response.body().contentLength();
                if (length >= 0 && length != wireSize) throw new IOException("Steam Cloud response length mismatch.");
                Timing timing = new Timing();
                timing.httpMs = elapsedMs(started);
                timing.compressedBytes = wireSize;
                timing.rawBytes = size;
                timing.decompressed = wireSize != size;
                save(new WireInput(response.body().byteStream(), wireSize), output, size, wireSize != size,
                    expectedSha1, info.getShaFile(), timing);
                return timing;
            }
        }
    }

    private static void save(WireInput wire, File output, int size, boolean compressed, String expectedSha1,
                             byte[] fileSha1, Timing timing) throws IOException {
        MessageDigest digest;
        try { digest = MessageDigest.getInstance("SHA-1"); }
        catch (NoSuchAlgorithmException error) { throw new IOException("SHA-1 unavailable."); }
        File parent = output.getAbsoluteFile().getParentFile();
        Sts2SteamCloudClient.ensureDirectoryExists(parent, "download directory");
        File temp = File.createTempFile("cloud-", ".part", parent);
        long started = System.nanoTime();
        long writeNs = 0L;
        try {
            try (FileOutputStream out = new FileOutputStream(temp);
                 ZipInputStream zip = compressed ? new ZipInputStream(wire) : null) {
                InputStream input = zip;
                if (compressed) {
                    ZipEntry entry = zip.getNextEntry();
                    if (entry == null || entry.isDirectory()) throw new IOException("Invalid Steam Cloud ZIP.");
                } else input = wire;
                byte[] buffer = new byte[16384];
                int left = size;
                int n;
                while ((n = input.read(buffer, 0, Math.min(buffer.length, left + 1))) != -1) {
                    if (n > left) throw new IOException("Steam Cloud download exceeds declared size.");
                    left -= n;
                    long writeStart = System.nanoTime();
                    digest.update(buffer, 0, n);
                    out.write(buffer, 0, n);
                    writeNs += System.nanoTime() - writeStart;
                }
                if (left != 0) throw new IOException("Steam Cloud download size mismatch.");
                if (compressed && zip.getNextEntry() != null) throw new IOException("Steam Cloud ZIP has extra entries.");
            }
            byte[] sha1 = digest.digest();
            if ((fileSha1.length != 0 && !MessageDigest.isEqual(sha1, fileSha1))
                || (expectedSha1 != null && !expectedSha1.trim().isEmpty()
                    && !expectedSha1.trim().equalsIgnoreCase(Sts2SteamCloudClient.bytesToHex(sha1)))) {
                throw new IOException("Steam Cloud download SHA-1 mismatch.");
            }
            if (!temp.renameTo(output)) throw new IOException("Cannot publish Steam Cloud download.");
        } finally { temp.delete(); }
        timing.writeMs = TimeUnit.NANOSECONDS.toMillis(writeNs);
        if (compressed) timing.unzipMs = Math.max(0, elapsedMs(started) - timing.writeMs);
    }

    private static long elapsedMs(long started) { return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started); }

    private static final class WireInput extends FilterInputStream {
        private int left;
        WireInput(InputStream input, int size) { super(input); left = size; }
        @Override public int read(byte[] buffer, int offset, int length) throws IOException {
            if (length == 0) return 0;
            if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("Steam Cloud transfer interrupted.");
            int n;
            try { n = in.read(buffer, offset, Math.min(length, left + 1)); }
            catch (IOException error) { throw failure(error); }
            if (n < 0) { if (left != 0) throw new TransientFailure("Steam Cloud transfer ended early."); return -1; }
            if (n > left) throw new IOException("Steam Cloud response exceeds declared size.");
            left -= n;
            return n;
        }
        @Override public int read() throws IOException {
            byte[] one = new byte[1];
            return read(one, 0, 1) < 0 ? -1 : one[0] & 255;
        }
    }
}
