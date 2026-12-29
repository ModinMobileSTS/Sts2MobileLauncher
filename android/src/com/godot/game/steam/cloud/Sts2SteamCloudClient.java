package com.godot.game.steam.cloud;

import android.content.Context;
import android.os.Build;
import android.util.Log;

import com.google.protobuf.ByteString;
import com.google.protobuf.GeneratedMessage;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;
import java.security.MessageDigest;

import in.dragonbra.javasteam.enums.EResult;
import in.dragonbra.javasteam.protobufs.steamclient.Enums.ECloudStoragePersistState;
import in.dragonbra.javasteam.protobufs.steamclient.SteammessagesCloudSteamclient;
import in.dragonbra.javasteam.protobufs.steamclient.SteammessagesCloudSteamclient.CCloud_AppFileInfo;
import in.dragonbra.javasteam.protobufs.steamclient.SteammessagesCloudSteamclient.CCloud_GetAppFileChangelist_Request;
import in.dragonbra.javasteam.protobufs.steamclient.SteammessagesCloudSteamclient.CCloud_GetAppFileChangelist_Response;
import in.dragonbra.javasteam.networking.steam3.ProtocolTypes;
import in.dragonbra.javasteam.rpc.service.Cloud;
import in.dragonbra.javasteam.steam.discovery.FileServerListProvider;
import in.dragonbra.javasteam.steam.discovery.ServerRecord;
import in.dragonbra.javasteam.steam.handlers.steamcloud.FileDownloadInfo;
import in.dragonbra.javasteam.steam.handlers.steamcloud.FileUploadBlockDetails;
import in.dragonbra.javasteam.steam.handlers.steamcloud.FileUploadInfo;
import in.dragonbra.javasteam.steam.handlers.steamcloud.SteamCloud;
import in.dragonbra.javasteam.steam.handlers.steamuser.LogOnDetails;
import in.dragonbra.javasteam.steam.handlers.steamuser.SteamUser;
import in.dragonbra.javasteam.steam.handlers.steamunifiedmessages.SteamUnifiedMessages;
import in.dragonbra.javasteam.steam.handlers.steamunifiedmessages.callback.ServiceMethodResponse;
import in.dragonbra.javasteam.steam.handlers.steamuser.callback.LoggedOnCallback;
import in.dragonbra.javasteam.steam.steamclient.SteamClient;
import in.dragonbra.javasteam.steam.steamclient.callbackmgr.CallbackManager;
import in.dragonbra.javasteam.steam.steamclient.callbacks.ConnectedCallback;
import in.dragonbra.javasteam.steam.steamclient.callbacks.DisconnectedCallback;
import in.dragonbra.javasteam.steam.steamclient.configuration.SteamConfiguration;
import in.dragonbra.javasteam.types.AsyncJobSingle;
import in.dragonbra.javasteam.types.SteamID;
import top.apricityx.workshop.steam.protocol.SteamAuthenticationException;
import top.apricityx.workshop.steam.protocol.SteamNetworkRoutes;
import okhttp3.OkHttpClient;

public final class Sts2SteamCloudClient implements AutoCloseable {
    private static final String TAG = "Sts2SteamCloud";
    private static final OkHttpClient DIRECT_HTTP = com.godot.game.steam.core.SteamNetworkClientFactory.createDefaultClient()
        .newBuilder().proxy(Proxy.NO_PROXY).fastFallback(true).followRedirects(false).followSslRedirects(false).build();
    private static final SteamCloudHttp CLOUD_HTTP = new SteamCloudHttp(DIRECT_HTTP);
    private static final long LOGON_TIMEOUT_MS = 45_000L;
    private static final long RPC_TIMEOUT_MS = 90_000L;
    static final int MAX_CLOUD_FILE_BYTES = 8 * 1024 * 1024;
    private static final long CALLBACK_POLL_TIMEOUT_MS = 250L;
    private static final int CLOUD_ALL_PLATFORMS = 0xFFFF_FFFF;
    private static final int BEGIN_FILE_UPLOAD_MAX_ATTEMPTS = 5;
    private static final long[] BEGIN_FILE_UPLOAD_RETRY_DELAYS_MS = new long[] { 2_000L, 5_000L, 10_000L };
    private static final long[] BEGIN_FILE_UPLOAD_PENDING_RETRY_DELAYS_MS =
        new long[] { 10_000L, 20_000L, 30_000L, 60_000L };
    private static final int TRANSIENT_RPC_MAX_ATTEMPTS = 4;
    private static final long[] TRANSIENT_RPC_RETRY_DELAYS_MS = new long[] { 2_000L, 5_000L, 10_000L };
    private static final String OUTPUT_DIR_NAME = "steam-cloud";
    private static final String LAST_CM_ENDPOINT_FILE_NAME = "last-websocket-cm-endpoint.txt";
    private static final String CM_SERVER_LIST_FILE_NAME = "steam-cm-server-list.bin";

    private final SteamConfiguration configuration;
    private SteamClient steamClient;
    private SteamUser steamUser;
    private SteamCloud steamCloud;
    private Cloud cloudService;
    private final File lastCmEndpointFile;
    private final EnumSet<ProtocolTypes> protocolTypes = EnumSet.of(ProtocolTypes.WEB_SOCKET);
    private CompletableFuture<Void> disconnectedFuture;
    private CompletableFuture<LoggedOnCallback> loggedOnFuture;
    private volatile boolean closed;
    private volatile String currentStage = "startup";
    private volatile String currentSteamId64 = "";
    private volatile Thread callbackThread;

    public Sts2SteamCloudClient(Context context) {

        File outputDir = new File(new File(context.getFilesDir(), "steam"), OUTPUT_DIR_NAME);
        if (!outputDir.isDirectory()) {
            outputDir.mkdirs();
        }
        lastCmEndpointFile = new File(outputDir, LAST_CM_ENDPOINT_FILE_NAME);

        File cmServerListFile = new File(outputDir, CM_SERVER_LIST_FILE_NAME);
        configuration = SteamConfiguration.create(builder -> {
            builder.withHttpClient(DIRECT_HTTP);
            builder.withConnectionTimeout(SteamCloudCm.HANDSHAKE_MS);
            builder.withProtocolTypes(protocolTypes);
            builder.withServerListProvider(new FileServerListProvider(cmServerListFile));
        });
        steamClient = new SteamClient(configuration);
    }

    public void start() throws Exception {
        SteamCloudCm selector = new SteamCloudCm(SteamNetworkRoutes.Companion.getCurrent().getCm());
        long started = System.nanoTime();
        ServerRecord record = selector.connect(candidates(selector), started, this::connectCandidate);
        steamUser = requireNonNull(steamClient.getHandler(SteamUser.class), "SteamUser handler");
        steamCloud = requireNonNull(steamClient.getHandler(SteamCloud.class), "SteamCloud handler");
        SteamUnifiedMessages unified = requireNonNull(steamClient.getHandler(SteamUnifiedMessages.class), "SteamUnifiedMessages handler");
        cloudService = unified.createService(Cloud.class);
        persistResolvedWebSocketEndpoint(record);
    }

    List<SteamCloudCm.Candidate> candidates(SteamCloudCm selector) throws InterruptedException {
        return selector.candidates(steamClient.getServers(), readOptionalTextFile(lastCmEndpointFile));
    }

    private void connectCandidate(ServerRecord record, String source, long timeoutMs) throws IOException, InterruptedException {
        if (closed) throw new InterruptedException();
        // A timed-out JavaSteam client can still publish callbacks. Never share its queue or futures
        // with the next candidate, especially the login result and disconnect signal.
        if (steamClient == null) steamClient = new SteamClient(configuration);
        SteamClient attempt = steamClient;
        CallbackManager callbacks = new CallbackManager(attempt);
        CompletableFuture<Void> connected = new CompletableFuture<>();
        CompletableFuture<Void> disconnected = new CompletableFuture<>();
        CompletableFuture<LoggedOnCallback> loggedOn = new CompletableFuture<>();
        disconnectedFuture = disconnected;
        loggedOnFuture = loggedOn;
        callbacks.subscribe(ConnectedCallback.class, ignored -> connected.complete(null));
        callbacks.subscribe(DisconnectedCallback.class, callback -> {
            String reason = callback.isUserInitiated() ? "user initiated" : "unexpected";
            disconnected.completeExceptionally(new IOException(buildDisconnectFailureMessage(reason)));
        });
        callbacks.subscribe(LoggedOnCallback.class, loggedOn::complete);
        Thread thread = new Thread(() -> {
            while (callbackThread == Thread.currentThread()) {
                try {
                    callbacks.runWaitCallbacks(CALLBACK_POLL_TIMEOUT_MS);
                } catch (Exception failure) {
                    disconnected.completeExceptionally(failure);
                    break;
                }
            }
        }, "steam-cloud-client-callbacks");
        callbackThread = thread;
        thread.setDaemon(true);
        thread.start();
        try {
            attempt.connect(record);
            waitForStage(connected, timeoutMs, "Steam connect");
        } catch (InterruptedException interrupted) {
            throw interrupted;
        } catch (Exception failure) {
            disconnect();
            throw new IOException("Steam CM connection failed", failure);
        }
    }

    public void logOnWithRefreshToken(String accountName, String refreshToken) throws Exception {
        LogOnDetails details = new LogOnDetails();
        details.setUsername(accountName);
        details.setAccessToken(refreshToken);
        details.setShouldRememberPassword(true);
        details.setLoginID(149);
        steamUser.logOn(details);

        LoggedOnCallback callback = waitForStage(loggedOnFuture, LOGON_TIMEOUT_MS, "Steam logon");
        EResult result = callback.getResult();
        if (result != EResult.OK) {
            throw new SteamAuthenticationException(result == null ? 0 : result.code(), "Steam token check failed.", null);
        }
        SteamID id = callback.getClientSteamID();
        if (id == null) id = steamClient.getSteamID();
        currentSteamId64 = id == null ? "" : String.valueOf(id.convertToUInt64());
    }

    public String getCurrentSteamId64() {
        return currentSteamId64;
    }

    public List<RemoteFileRecord> listFiles(int appId) throws Exception {
        try {
            Log.i(TAG, "Requesting Steam Cloud manifest for AppID " + appId + '.');
            CCloud_GetAppFileChangelist_Request request = CCloud_GetAppFileChangelist_Request.newBuilder()
                .setAppid(appId).setSyncedChangeNumber(0L).build();
            ServiceMethodResponse<CCloud_GetAppFileChangelist_Response.Builder> response = waitForServiceJobWithRetries(
                () -> cloudService.getAppFileChangelist(request), RPC_TIMEOUT_MS, "GetAppFileChangelist");
            ensureServiceResult(response, "GetAppFileChangelist");
            List<RemoteFileRecord> entries = decodeManifest(response.getBody());
            Log.i(TAG, "Steam Cloud manifest request completed. files=" + entries.size());
            return entries;
        } catch (Exception error) {
            Log.e(TAG, "Steam Cloud manifest request failed during " + currentStage + '.', error);
            throw error;
        }
    }

    // JavaSteam 1.6 AppFileInfo loses hasPathPrefixIndex(): root files then inherit directory zero.
    static List<RemoteFileRecord> decodeManifest(CCloud_GetAppFileChangelist_Response.Builder manifest) throws IOException {
        if (manifest.getIsOnlyDelta()) throw new IOException("Steam returned a partial save list.");
        List<RemoteFileRecord> entries = new ArrayList<>(manifest.getFilesCount());
        for (CCloud_AppFileInfo file : manifest.getFilesList()) {
            if (file.getPersistState() != ECloudStoragePersistState.k_ECloudStoragePersistStatePersisted) continue;
            String path = file.getFileName();
            if (file.hasPathPrefixIndex()) {
                int index = file.getPathPrefixIndex();
                if (index < 0 || index >= manifest.getPathPrefixesCount()) {
                    throw new IOException("Steam returned an invalid save directory index.");
                }
                path = joinRemotePath(manifest.getPathPrefixes(index), path);
            }
            int machine = file.hasMachineNameIndex() ? file.getMachineNameIndex() : -1;
            entries.add(new RemoteFileRecord(path, file.hasRawFileSize() ? file.getRawFileSize() : -1L,
                file.getTimeStamp() * 1000L,
                machine >= 0 && machine < manifest.getMachineNamesCount() ? manifest.getMachineNames(machine) : "",
                file.getPersistState().name(), bytesToHex(file.getShaFile().toByteArray())));
        }
        entries.sort(Comparator.comparing(entry -> entry.remotePath, String.CASE_INSENSITIVE_ORDER));
        return entries;
    }

    public DownloadResult downloadFile(int appId, String remotePath, File outputFile) throws Exception {
        return downloadFile(appId, remotePath, outputFile, -1L, "");
    }

    public DownloadResult downloadFile(
        int appId,
        String remotePath,
        File outputFile,
        long expectedRawSize,
        String expectedSha1
    ) throws Exception {
        return SteamCloudHttp.readWithRetries(() -> downloadFileOnce(appId, remotePath, outputFile, expectedRawSize, expectedSha1));
    }

    private DownloadResult downloadFileOnce(
        int appId,
        String remotePath,
        File outputFile,
        long expectedRawSize,
        String expectedSha1
    ) throws Exception {
        long startedAtNs = System.nanoTime();
        long rpcStartedAtNs = System.nanoTime();
        FileDownloadInfo info = waitForStageWithRetries(
            () -> steamCloud.clientFileDownload(appId, remotePath),
            RPC_TIMEOUT_MS,
            "ClientFileDownload"
        );
        long rpcMs = elapsedMillis(rpcStartedAtNs);
        if (info.getUrlHost().isEmpty()) {
            throw new IllegalStateException("Steam returned an empty download host for " + remotePath);
        }
        currentStage = "Steam Cloud HTTP download";
        SteamCloudHttp.Timing timing = CLOUD_HTTP.download(
            info, outputFile, expectedRawSize, expectedSha1
        );
        return new DownloadResult(
            remotePath,
            outputFile.getAbsolutePath(),
            timing.compressedBytes,
            timing.rawBytes,
            timing.decompressed,
            rpcMs,
            timing.httpMs,
            timing.unzipMs,
            timing.writeMs,
            elapsedMillis(startedAtNs)
        );
    }

    public UploadBatch beginUploadBatch(int appId, List<String> remotePaths) throws Exception {
        return beginUploadBatch(appId, remotePaths, Collections.emptyList());
    }

    public UploadBatch beginUploadBatch(
        int appId,
        List<String> remotePathsToUpload,
        List<String> remotePathsToDelete
    ) throws Exception {
        try {
            Log.i(
                TAG,
                "Beginning Steam Cloud upload batch. declaredUploads="
                    + remotePathsToUpload.size()
                    + " deletes="
                    + remotePathsToDelete.size()
            );
            SteammessagesCloudSteamclient.CCloud_BeginAppUploadBatch_Request request =
                SteammessagesCloudSteamclient.CCloud_BeginAppUploadBatch_Request.newBuilder()
                    .setAppid(appId)
                    .setMachineName(buildUploadMachineName())
                    .addAllFilesToUpload(remotePathsToUpload)
                    .addAllFilesToDelete(remotePathsToDelete)
                    .setClientId(0L)
                    .setAppBuildId(0L)
                    .build();
            ServiceMethodResponse<SteammessagesCloudSteamclient.CCloud_BeginAppUploadBatch_Response.Builder> response =
                waitForServiceJobWithRetries(
                    () -> cloudService.beginAppUploadBatch(request),
                    RPC_TIMEOUT_MS,
                    "BeginAppUploadBatch"
                );
            ensureServiceResult(response, "BeginAppUploadBatch");
            SteammessagesCloudSteamclient.CCloud_BeginAppUploadBatch_Response.Builder body = response.getBody();
            long batchId = body.getBatchId();
            if (batchId == 0L) {
                recordDiagnosticEvent("begin_app_upload_batch invalid_batch_id batchId=0 result=" + response.getResult());
            }
            ensureValidUploadBatchId(batchId, response.getResult());
            Log.i(
                TAG,
                "Steam Cloud upload batch started. batchId="
                    + batchId
                    + " appChangeNumber="
                    + body.getAppChangeNumber()
            );
            return new UploadBatch(batchId, body.getAppChangeNumber());
        } catch (Exception error) {
            Log.e(TAG, "Steam Cloud upload batch start failed during " + currentStage + '.', error);
            throw error;
        }
    }

    enum UploadResult { COMMITTED, VERIFY_DUPLICATE }

    UploadResult uploadFile(int appId, String remotePath, File sourceFile, long uploadBatchId) throws Exception {
        if (!sourceFile.isFile()) {
            throw new IOException("Steam Cloud upload source file is missing: " + sourceFile.getAbsolutePath());
        }

        long fileSizeLong = sourceFile.length();
        if (fileSizeLong > Integer.MAX_VALUE) {
            throw new IOException("Steam Cloud upload does not support files larger than 2 GiB: " + remotePath);
        }
        byte[] sha1Bytes = sha1Bytes(sourceFile);
        String sha1Hex = bytesToHex(sha1Bytes);
        int fileSize = (int) fileSizeLong;
        boolean transferStarted = false;
        try {
            Log.i(
                TAG,
                "Beginning client file upload for Steam Cloud file: "
                    + remotePath
                    + " bytes="
                    + fileSize
                    + " batchId="
                    + uploadBatchId
                    + " sha1="
                    + sha1Hex
            );
            recordDiagnosticEvent(
                "client_begin_file_upload request remotePath="
                    + remotePath
                    + " bytes="
                    + fileSize
                    + " batchId="
                    + uploadBatchId
                    + " sha1="
                    + sha1Hex
            );
            SteammessagesCloudSteamclient.CCloud_ClientBeginFileUpload_Request request =
                SteammessagesCloudSteamclient.CCloud_ClientBeginFileUpload_Request.newBuilder()
                    .setAppid(appId)
                    .setFileSize(fileSize)
                    .setRawFileSize(fileSize)
                    .setFileSha(ByteString.copyFrom(sha1Bytes))
                    .setTimeStamp(Math.max(0L, sourceFile.lastModified() / 1000L))
                    .setFilename(remotePath)
                    .setPlatformsToSync(CLOUD_ALL_PLATFORMS)
                    .setCellId(steamClient.getCellID() == null ? 0 : steamClient.getCellID())
                    .setCanEncrypt(false)
                    .setIsSharedFile(false)
                    .setUploadBatchId(uploadBatchId)
                    .build();
            ServiceMethodResponse<SteammessagesCloudSteamclient.CCloud_ClientBeginFileUpload_Response.Builder> beginResponse =
                clientBeginFileUploadWithRetries(request, remotePath);
            if (beginResponse.getResult() == EResult.DuplicateRequest && beginResponse.getBody().getBlockRequestsCount() == 0) {
                return UploadResult.VERIFY_DUPLICATE;
            }
            FileUploadInfo uploadInfo = new FileUploadInfo(beginResponse.getBody());
            List<FileUploadBlockDetails> blocks = uploadInfo.getBlockRequests();
            if (uploadInfo.getEncryptFile()) {
                throw new IllegalStateException("Steam requested encrypted file upload, which is not supported on Android for " + remotePath);
            }
            if (blocks == null || blocks.isEmpty()) {
                throw new IllegalStateException("Steam returned no upload blocks for " + remotePath);
            }
            recordDiagnosticEvent(
                "client_begin_file_upload response remotePath="
                    + remotePath
                    + " blocks="
                    + blocks.size()
                    + " encrypt="
                    + uploadInfo.getEncryptFile()
            );
            transferStarted = true;
            uploadClientFileBlocks(sourceFile, remotePath, blocks);
            boolean committed = commitClientFileUpload(true, appId, sha1Bytes, remotePath);
            if (!committed) {
                throw new IllegalStateException("Steam did not commit uploaded file: " + remotePath);
            }
            Log.i(TAG, "Steam Cloud upload committed: " + remotePath);
            recordDiagnosticEvent("client_commit_file_upload committed remotePath=" + remotePath);
            return UploadResult.COMMITTED;
        } catch (Exception error) {
            recordDiagnosticEvent(
                "upload_file failed remotePath="
                    + remotePath
                    + " batchId="
                    + uploadBatchId
                    + " transferStarted="
                    + transferStarted
                    + " error="
                    + describeThrowable(error)
            );
            if (transferStarted) {
                try {
                    commitClientFileUpload(false, appId, sha1Bytes, remotePath);
                } catch (Throwable commitError) {
                    Log.w(TAG, "Failed to report Steam Cloud upload failure for " + remotePath + '.', commitError);
                }
            }
            throw error;
        }
    }

    private void uploadClientFileBlocks(File sourceFile, String remotePath, List<FileUploadBlockDetails> blocks) throws Exception {
        try (RandomAccessFile input = new RandomAccessFile(sourceFile, "r")) {
            for (int index = 0; index < blocks.size(); index++) {
                FileUploadBlockDetails block = blocks.get(index);
                byte[] requestBodyBytes = block.getExplicitBodyData();
                boolean explicitBody = requestBodyBytes != null && requestBodyBytes.length > 0;
                if (!explicitBody) {
                    int length = block.getBlockLength();
                    if (length < 0) {
                        throw new IOException("Steam returned invalid upload block length " + length + " for " + remotePath);
                    }
                    requestBodyBytes = new byte[length];
                    input.seek(block.getBlockOffset());
                    input.readFully(requestBodyBytes);
                }
                recordDiagnosticEvent(
                    "client_file_upload block remotePath="
                        + remotePath
                        + " index="
                        + (index + 1)
                        + "/"
                        + blocks.size()
                        + " offset="
                        + block.getBlockOffset()
                        + " length="
                        + requestBodyBytes.length
                        + " explicit="
                        + explicitBody
                        + " method="
                        + block.getHttpMethod()
                );
                int code = CLOUD_HTTP.upload(
                    block.getUseHttps(), block.getUrlHost(), block.getUrlPath(), block.getRequestHeaders(),
                    uploadBlockHttpMethodName(block.getHttpMethod()), requestBodyBytes
                );
                recordDiagnosticEvent(
                    "client_file_upload block_success remotePath="
                        + remotePath
                        + " index="
                        + (index + 1)
                        + "/"
                        + blocks.size()
                        + " httpCode="
                        + code
                );
            }
        }
    }

    private static String uploadBlockHttpMethodName(int steamHttpMethod) {
        // Steam uses the Steamworks EHTTPMethod numeric values:
        // 0 invalid, 1 GET, 2 HEAD, 3 POST, 4 PUT, 5 DELETE, 6 OPTIONS.
        // Cloud upload block requests are expected to be POST or PUT; an absent/invalid
        // value is treated as the legacy whole-file upload default, PUT.
        switch (steamHttpMethod) {
            case 0:
            case 4:
                return "PUT";
            case 3:
                return "POST";
            default:
                throw new IllegalArgumentException("Unsupported Steam Cloud upload HTTP method: " + steamHttpMethod);
        }
    }

    public void completeUploadBatch(int appId, long batchId, EResult batchResult) throws Exception {
        try {
            SteammessagesCloudSteamclient.CCloud_CompleteAppUploadBatch_Request request =
                SteammessagesCloudSteamclient.CCloud_CompleteAppUploadBatch_Request.newBuilder()
                    .setAppid(appId)
                    .setBatchId(batchId)
                    .setBatchEresult(batchResult.code())
                    .build();
            ServiceMethodResponse<SteammessagesCloudSteamclient.CCloud_CompleteAppUploadBatch_Response.Builder> response =
                waitForServiceJobWithRetries(
                    () -> cloudService.completeAppUploadBatchBlocking(request),
                    RPC_TIMEOUT_MS,
                    "CompleteAppUploadBatch"
                );
            ensureServiceResult(response, "CompleteAppUploadBatch");
            Log.i(TAG, "Steam Cloud upload batch completed. batchId=" + batchId + " result=" + batchResult);
        } catch (Exception error) {
            Log.e(TAG, "Steam Cloud upload batch completion failed during " + currentStage + '.', error);
            throw error;
        }
    }

    @Override
    public void close() {
        closed = true;
        disconnect();
    }

    private void disconnect() {
        Thread thread = callbackThread;
        callbackThread = null;
        if (thread != null) thread.interrupt();
        if (steamClient != null) {
            try { steamClient.disconnect(); }
            catch (RuntimeException error) { Log.w(TAG, "Steam disconnect failed."); }
            steamClient = null;
        }
    }

    private <T> T waitForStage(CompletableFuture<T> future, long timeoutMs, String stage) throws Exception {
        currentStage = stage;
        recordDiagnosticEvent("stage_begin name=" + stage + " timeoutMs=" + timeoutMs);
        long startedAtNs = System.nanoTime();
        try {
            T value = waitForEither(future, disconnectedFuture, timeoutMs, stage);
            recordDiagnosticEvent("stage_success name=" + stage + " durationMs=" + elapsedMillis(startedAtNs));
            return value;
        } catch (Exception error) {
            recordDiagnosticEvent(
                "stage_failed name="
                    + stage
                    + " durationMs="
                    + elapsedMillis(startedAtNs)
                    + " error="
                    + describeThrowable(error)
            );
            throw error;
        }
    }

    private <T> T waitForStageWithRetries(
        Supplier<CompletableFuture<T>> futureSupplier,
        long timeoutMs,
        String stage
    ) throws Exception {
        for (int attempt = 1; attempt <= TRANSIENT_RPC_MAX_ATTEMPTS; attempt++) {
            try {
                return waitForStage(futureSupplier.get(), timeoutMs, stage);
            } catch (Exception error) {
                if (!isRetryableSteamCloudException(error) || attempt >= TRANSIENT_RPC_MAX_ATTEMPTS) {
                    throw error;
                }
                sleepBeforeTransientRetry(stage, error, attempt);
            }
        }
        throw new IllegalStateException(stage + " failed without completing.");
    }

    void persistResolvedWebSocketEndpoint(ServerRecord serverRecord) {
        if (serverRecord == null || !serverRecord.getProtocolTypes().contains(ProtocolTypes.WEB_SOCKET)) {
            return;
        }
        InetSocketAddress endpoint = serverRecord.getEndpoint();
        if (endpoint == null) {
            return;
        }
        String address = endpoint.getHostString();
        if (endpoint.getAddress() != null && !isBlank(endpoint.getAddress().getHostAddress())) {
            address = endpoint.getAddress().getHostAddress();
        }
        address = SteamCloudCm.formatHostPort(address, endpoint.getPort());
        try {
            writeTextFile(lastCmEndpointFile, address + "\n");
        } catch (IOException ignored) {
            // Best effort cache.
        }
    }

    // Do not attach a process-wide JavaSteam log listener. Library messages and traces can
    // contain authentication data, including data from other concurrent Steam operations.
    private static void recordDiagnosticEvent(String message) {
        Log.i(TAG, "diag " + sanitizeSingleLine(message));
    }

    private String buildDisconnectFailureMessage(String reason) {
        return "Steam disconnected (" + sanitizeSingleLine(reason) + ") during " + currentStage + '.';
    }

    @SuppressWarnings("unchecked")
    private static <T> T waitForEither(
        CompletableFuture<T> future,
        CompletableFuture<?> abortFuture,
        long timeoutMs,
        String stage
    ) throws Exception {
        CompletableFuture<Object> combined = new CompletableFuture<>();
        future.whenComplete((value, error) -> {
            if (error != null) {
                combined.completeExceptionally(error);
                return;
            }
            combined.complete(value);
        });

        if (abortFuture != null) {
            abortFuture.whenComplete((value, error) -> {
                if (error != null) {
                    combined.completeExceptionally(error);
                    return;
                }
                combined.completeExceptionally(new IllegalStateException(stage + " was aborted before completion."));
            });
        }

        try {
            return (T) combined.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (ExecutionException error) {
            Throwable cause = unwrapAsyncThrowable(error);
            if (cause instanceof Exception) {
                throw (Exception) cause;
            }
            if (cause instanceof Error) {
                throw (Error) cause;
            }
            throw new IllegalStateException(stage + " failed.", cause);
        } catch (TimeoutException error) {
            throw new TimeoutException(stage + " timed out after " + (timeoutMs / 1000L) + "s.");
        }
    }

    private static Throwable unwrapAsyncThrowable(Throwable error) {
        Throwable current = error;
        while (current instanceof ExecutionException && current.getCause() != null && current.getCause() != current) {
            current = current.getCause();
        }
        return current;
    }

    private static String sanitizeSingleLine(String value) {
        if (value == null) {
            return "";
        }
        return value.replace('\r', ' ').replace('\n', ' ').trim();
    }

    private static String describeThrowable(Throwable error) {
        return error.getClass().getSimpleName();
    }

    private static String joinRemotePath(String prefix, String filename) {
        if (isBlank(prefix)) {
            return filename;
        }
        if (isBlank(filename)) {
            return prefix;
        }
        char separator = prefix.indexOf('\\') >= 0 && prefix.indexOf('/') < 0 ? '\\' : '/';
        if (prefix.endsWith("/") || prefix.endsWith("\\")) {
            return prefix + filename;
        }
        return prefix + separator + filename;
    }

    private boolean commitClientFileUpload(
        boolean transferSucceeded,
        int appId,
        byte[] sha1Bytes,
        String remotePath
    ) throws Exception {
        SteammessagesCloudSteamclient.CCloud_ClientCommitFileUpload_Request request =
            SteammessagesCloudSteamclient.CCloud_ClientCommitFileUpload_Request.newBuilder()
                .setTransferSucceeded(transferSucceeded)
                .setAppid(appId)
                .setFileSha(ByteString.copyFrom(sha1Bytes))
                .setFilename(remotePath)
                .build();
        ServiceMethodResponse<SteammessagesCloudSteamclient.CCloud_ClientCommitFileUpload_Response.Builder> response = null;
        for (int attempt = 1; attempt <= TRANSIENT_RPC_MAX_ATTEMPTS; attempt++) {
            response = waitForServiceJob(
                cloudService.clientCommitFileUpload(request),
                RPC_TIMEOUT_MS,
                "ClientCommitFileUpload"
            );
            EResult result = response.getResult();
            if (result == EResult.OK) {
                return response.getBody().getFileCommitted();
            }
            if (!isRetryableSteamCloudResult(result) || attempt >= TRANSIENT_RPC_MAX_ATTEMPTS) {
                ensureServiceResult(response, "ClientCommitFileUpload");
            }
            sleepBeforeTransientRetry("ClientCommitFileUpload", result, remotePath, attempt);
        }

        ensureServiceResult(response, "ClientCommitFileUpload");
        throw new IllegalStateException("ClientCommitFileUpload failed without a response result.");
    }

    private <T extends GeneratedMessage.Builder<T>> ServiceMethodResponse<T> waitForServiceJob(
        AsyncJobSingle<ServiceMethodResponse<T>> job,
        long timeoutMs,
        String stage
    ) throws Exception {
        return waitForStage(job.toFuture(), timeoutMs, stage);
    }

    private <T extends GeneratedMessage.Builder<T>> ServiceMethodResponse<T> waitForServiceJobWithRetries(
        Supplier<AsyncJobSingle<ServiceMethodResponse<T>>> jobSupplier,
        long timeoutMs,
        String stage
    ) throws Exception {
        ServiceMethodResponse<T> response = null;
        for (int attempt = 1; attempt <= TRANSIENT_RPC_MAX_ATTEMPTS; attempt++) {
            response = waitForServiceJob(jobSupplier.get(), timeoutMs, stage);
            EResult result = response.getResult();
            if (result == EResult.OK) {
                return response;
            }
            if (!isRetryableSteamCloudResult(result) || attempt >= TRANSIENT_RPC_MAX_ATTEMPTS) {
                return response;
            }
            sleepBeforeTransientRetry(stage, result, "", attempt);
        }

        ensureServiceResult(response, stage);
        throw new IllegalStateException(stage + " failed without a response result.");
    }

    private ServiceMethodResponse<SteammessagesCloudSteamclient.CCloud_ClientBeginFileUpload_Response.Builder>
    requestUpload(SteammessagesCloudSteamclient.CCloud_ClientBeginFileUpload_Request request) throws Exception {
        return waitForServiceJob(cloudService.clientBeginFileUpload(request), RPC_TIMEOUT_MS, "ClientBeginFileUpload");
    }

    private ServiceMethodResponse<SteammessagesCloudSteamclient.CCloud_ClientBeginFileUpload_Response.Builder>
    clientBeginFileUploadWithRetries(
        SteammessagesCloudSteamclient.CCloud_ClientBeginFileUpload_Request request,
        String remotePath
    ) throws Exception {
        ServiceMethodResponse<SteammessagesCloudSteamclient.CCloud_ClientBeginFileUpload_Response.Builder> response = null;
        for (int attempt = 1; attempt <= BEGIN_FILE_UPLOAD_MAX_ATTEMPTS; attempt++) {
            response = requestUpload(request);
            EResult result = response.getResult();
            SteammessagesCloudSteamclient.CCloud_ClientBeginFileUpload_Response.Builder body = response.getBody();
            int blockRequestCount = body == null ? 0 : body.getBlockRequestsCount();
            recordDiagnosticEvent(
                "client_begin_file_upload result remotePath="
                    + remotePath
                    + " attempt="
                    + attempt
                    + "/"
                    + BEGIN_FILE_UPLOAD_MAX_ATTEMPTS
                    + " result="
                    + result
                    + " blockRequests="
                    + blockRequestCount
            );
            if (result == EResult.OK || result == EResult.DuplicateRequest) return response;
            if (!isRetryableBeginFileUploadResult(result) || attempt >= BEGIN_FILE_UPLOAD_MAX_ATTEMPTS) {
                ensureServiceResult(response, "ClientBeginFileUpload");
            }

            long delayMs = beginFileUploadRetryDelayMs(result, attempt);
            Log.w(
                TAG,
                "ClientBeginFileUpload returned "
                    + result
                    + " for "
                    + remotePath
                    + "; retrying attempt "
                    + (attempt + 1)
                    + "/"
                    + BEGIN_FILE_UPLOAD_MAX_ATTEMPTS
                    + " after "
                    + delayMs
                    + "ms."
                    + beginFileUploadRetryHint(result)
            );
            sleepBeforeRetry(delayMs);
        }

        ensureServiceResult(response, "ClientBeginFileUpload");
        throw new IllegalStateException("ClientBeginFileUpload failed without a response result.");
    }

    private static void sleepBeforeTransientRetry(
        String stage,
        EResult result,
        String remotePath,
        int attempt
    ) throws InterruptedException {
        long delayMs = transientRetryDelayMs(attempt);
        Log.w(
            TAG,
            stage
                + " returned "
                + result
                + (isBlank(remotePath) ? "" : " for " + remotePath)
                + "; retrying attempt "
                + (attempt + 1)
                + "/"
                + TRANSIENT_RPC_MAX_ATTEMPTS
                + " after "
                + delayMs
                + "ms."
        );
        sleepBeforeRetry(delayMs);
    }

    private static void sleepBeforeTransientRetry(
        String stage,
        Exception error,
        int attempt
    ) throws InterruptedException {
        long delayMs = transientRetryDelayMs(attempt);
        Log.w(
            TAG,
            stage
                + " failed transiently: "
                + sanitizeSingleLine(error.getMessage())
                + "; retrying attempt "
                + (attempt + 1)
                + "/"
                + TRANSIENT_RPC_MAX_ATTEMPTS
                + " after "
                + delayMs
                + "ms.",
            error
        );
        sleepBeforeRetry(delayMs);
    }

    private static long transientRetryDelayMs(int attempt) {
        return TRANSIENT_RPC_RETRY_DELAYS_MS[
            Math.min(attempt - 1, TRANSIENT_RPC_RETRY_DELAYS_MS.length - 1)
        ];
    }

    private static boolean isRetryableSteamCloudResult(EResult result) {
        return result == EResult.Busy
            || result == EResult.ServiceUnavailable
            || result == EResult.Timeout
            || result == EResult.RemoteCallFailed;
    }

    private static boolean isRetryableSteamCloudException(Throwable error) {
        Throwable current = error;
        while (current != null) {
            if (current instanceof TimeoutException) {
                return true;
            }
            String message = current.getMessage();
            if (message != null) {
                String normalized = message.toLowerCase(Locale.ROOT);
                if (normalized.contains("busy")
                    || normalized.contains("timeout")
                    || normalized.contains("timed out")
                    || normalized.contains("serviceunavailable")
                    || normalized.contains("service unavailable")
                    || normalized.contains("remotecallfailed")
                    || normalized.contains("remote call failed")
                ) {
                    return true;
                }
            }
            current = current.getCause();
        }
        return false;
    }

    private static boolean isRetryableBeginFileUploadResult(EResult result) {
        return isRetryableSteamCloudResult(result) || result == EResult.TooManyPending;
    }

    private static long beginFileUploadRetryDelayMs(EResult result, int attempt) {
        long[] delays;
        if (result == EResult.TooManyPending) {
            delays = BEGIN_FILE_UPLOAD_PENDING_RETRY_DELAYS_MS;
        } else {
            delays = BEGIN_FILE_UPLOAD_RETRY_DELAYS_MS;
        }
        return delays[Math.min(attempt - 1, delays.length - 1)];
    }

    private static String beginFileUploadRetryHint(EResult result) {
        if (result == EResult.TooManyPending) {
            return " Steam may still be clearing an earlier unfinished upload batch.";
        }
        return "";
    }

    private static void sleepBeforeRetry(long delayMs) throws InterruptedException {
        Thread.sleep(delayMs);
    }

    private static <T extends GeneratedMessage.Builder<T>> void ensureServiceResult(
        ServiceMethodResponse<T> response,
        String operation
    ) {
        if (response.getResult() != EResult.OK) {
            throw new IllegalStateException(operation + " failed: " + response.getResult());
        }
    }

    private static void ensureValidUploadBatchId(long batchId, EResult result) {
        if (batchId != 0L) {
            return;
        }
        throw new IllegalStateException(
            "BeginAppUploadBatch returned invalid batchId=0 (result=" + result
                + "). Steam may still be clearing an earlier unfinished upload batch."
        );
    }

    private static byte[] sha1Bytes(File file) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-1");
        } catch (Exception error) {
            throw new IOException("Failed to initialize SHA-1 digest.", error);
        }
        try (InputStream input = Files.newInputStream(file.toPath())) {
            byte[] buffer = new byte[8192];
            int read;
            while ((read = input.read(buffer)) != -1) {
                digest.update(buffer, 0, read);
            }
        } catch (IOException error) {
            throw new IOException("Failed to read Steam Cloud upload source file.", error);
        }
        return digest.digest();
    }

    static String bytesToHex(byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            return "";
        }
        StringBuilder builder = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) {
            builder.append(String.format(Locale.US, "%02x", value & 0xFF));
        }
        return builder.toString();
    }

    private static String buildUploadMachineName() {
        String manufacturer = sanitizeSingleLine(Build.MANUFACTURER);
        String model = sanitizeSingleLine(Build.MODEL);
        String base = manufacturer.isEmpty() ? model : manufacturer + ' ' + model;
        if (base.trim().isEmpty()) {
            return "Android (Steam Cloud)";
        }
        return base.trim() + " (Steam Cloud)";
    }

    private static long elapsedMillis(long startedAtNs) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAtNs);
    }

    private static String readOptionalTextFile(File file) {
        if (file == null || !file.isFile()) {
            return "";
        }
        try {
            byte[] bytes = java.nio.file.Files.readAllBytes(file.toPath());
            return new String(bytes, StandardCharsets.UTF_8).trim();
        } catch (Throwable ignored) {
            return "";
        }
    }

    static void ensureDirectoryExists(File directory, String description) throws IOException {
        if (directory == null || directory.isDirectory()) {
            return;
        }
        if (directory.mkdirs() || directory.isDirectory()) {
            return;
        }
        throw new IOException("Failed to create " + description + ": " + directory.getAbsolutePath());
    }

    private static void writeTextFile(File target, String content) throws IOException {
        File parent = target.getParentFile();
        ensureDirectoryExists(parent, "parent directory for " + target.getAbsolutePath());
        File tempFile = new File(parent, "." + target.getName() + "." + System.nanoTime() + ".tmp");
        try (FileOutputStream output = new FileOutputStream(tempFile)) {
            output.write(content.getBytes(StandardCharsets.UTF_8));
        }
        if (target.exists() && !target.delete()) {
            throw new IOException("Failed to replace existing file: " + target.getAbsolutePath());
        }
        if (!tempFile.renameTo(target)) {
            throw new IOException("Failed to move temp file into place: " + target.getAbsolutePath());
        }
    }

    private static boolean isBlank(String value) {
        return value == null || value.trim().isEmpty();
    }

    private static <T> T requireNonNull(T value, String label) {
        return Objects.requireNonNull(value, label + " was not available.");
    }

    public static final class RemoteFileRecord {
        private final String remotePath;
        private final long rawFileSize;
        private final long timestampMs;
        private final String machineName;
        private final String persistState;
        private final String sha1;

        public RemoteFileRecord(
            String remotePath,
            long rawFileSize,
            long timestampMs,
            String machineName,
            String persistState,
            String sha1
        ) {
            this.remotePath = remotePath;
            this.rawFileSize = rawFileSize;
            this.timestampMs = timestampMs;
            this.machineName = machineName;
            this.persistState = persistState;
            this.sha1 = sha1 == null ? "" : sha1;
        }

        public String getRemotePath() {
            return remotePath;
        }

        public long getRawFileSize() {
            return rawFileSize;
        }

        public long getTimestampMs() {
            return timestampMs;
        }

        public String getMachineName() {
            return machineName;
        }

        public String getPersistState() {
            return persistState;
        }

        public String getSha1() {
            return sha1;
        }
    }

    public static final class DownloadResult {
        private final String remotePath;
        private final String outputPath;
        private final long compressedBytes;
        private final long rawBytes;
        private final boolean decompressed;
        private final long rpcMs;
        private final long httpMs;
        private final long unzipMs;
        private final long writeMs;
        private final long totalMs;

        private DownloadResult(
            String remotePath,
            String outputPath,
            long compressedBytes,
            long rawBytes,
            boolean decompressed,
            long rpcMs,
            long httpMs,
            long unzipMs,
            long writeMs,
            long totalMs
        ) {
            this.remotePath = remotePath;
            this.outputPath = outputPath;
            this.compressedBytes = compressedBytes;
            this.rawBytes = rawBytes;
            this.decompressed = decompressed;
            this.rpcMs = rpcMs;
            this.httpMs = httpMs;
            this.unzipMs = unzipMs;
            this.writeMs = writeMs;
            this.totalMs = totalMs;
        }

        public String getRemotePath() {
            return remotePath;
        }

        public String getOutputPath() {
            return outputPath;
        }

        public long getCompressedBytes() {
            return compressedBytes;
        }

        public long getRawBytes() {
            return rawBytes;
        }

        public boolean getDecompressed() {
            return decompressed;
        }

        public long getRpcMs() {
            return rpcMs;
        }

        public long getHttpMs() {
            return httpMs;
        }

        public long getUnzipMs() {
            return unzipMs;
        }

        public long getWriteMs() {
            return writeMs;
        }

        public long getTotalMs() {
            return totalMs;
        }
    }

    public static final class UploadBatch {
        private final long batchId;
        private final long appChangeNumber;

        private UploadBatch(long batchId, long appChangeNumber) {
            this.batchId = batchId;
            this.appChangeNumber = appChangeNumber;
        }

        public long getBatchId() {
            return batchId;
        }

        public long getAppChangeNumber() {
            return appChangeNumber;
        }
    }

}
