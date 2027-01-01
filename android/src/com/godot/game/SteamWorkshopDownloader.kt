package com.godot.game

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.godot.game.steam.auth.SteamAuthStore
import com.godot.game.steam.auth.SteamLoginCoordinator
import com.godot.game.steam.core.SteamClientIdentity
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import top.apricityx.workshop.workshop.SpireSupplyStationClient
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Protocol
import top.apricityx.workshop.steam.protocol.STEAM_LANGUAGE_ENGLISH
import top.apricityx.workshop.steam.protocol.STEAM_LANGUAGE_SIMPLIFIED_CHINESE
import top.apricityx.workshop.steam.protocol.STEAM_LANGUAGE_TRADITIONAL_CHINESE
import top.apricityx.workshop.steam.protocol.SteamAccountSession
import top.apricityx.workshop.steam.protocol.SteamDirectoryClient
import top.apricityx.workshop.steam.protocol.SteamPublishedFileClient
import top.apricityx.workshop.workshop.DownloadEvent
import top.apricityx.workshop.workshop.DownloadState
import top.apricityx.workshop.workshop.PublishedFileChangeHistoryProvider
import top.apricityx.workshop.workshop.PublishedFileItemInfoProvider
import top.apricityx.workshop.workshop.PublishedFileResolver
import top.apricityx.workshop.workshop.PublishedFileWebApiDetails
import top.apricityx.workshop.workshop.WorkshopDownloadEngine
import top.apricityx.workshop.workshop.WorkshopDownloadRequest
import top.apricityx.workshop.workshop.WorkshopItemResolution
import top.apricityx.workshop.workshop.WorkshopResolvedVariant
import top.apricityx.workshop.workshop.WorkshopVariantCandidate
import top.apricityx.workshop.workshop.WorkshopVariantResolver
import top.apricityx.workshop.workshop.WorkshopVariantResolver.Companion.SOURCE_CM_HCONTENT_FILE
import top.apricityx.workshop.workshop.normalizeWorkshopBranch
import top.apricityx.workshop.workshop.transferFailureDetail

// A branch snapshot date and an item's global time_updated are different clocks. Never
// promote a later default-manifest timestamp to the baseline of another installed branch.
internal fun installedItem(
    item: SteamWorkshopCatalog.Item,
    details: PublishedFileWebApiDetails?,
    resolution: WorkshopItemResolution?,
): SteamWorkshopCatalog.Item {
    if (details == null || resolution == null || details.timeUpdatedEpochSeconds <= 0L) return item
    if (details.consumerAppId != null && details.consumerAppId != item.appId.toLong()) return item
    val matches = if (resolution.manifestId != null) resolution.manifestId == details.hcontentFile
        else !details.fileUrl.isNullOrBlank()
    return if (matches && details.timeUpdatedEpochSeconds != item.timeUpdatedEpochSeconds) {
        item.copy(timeUpdatedEpochSeconds = details.timeUpdatedEpochSeconds)
    } else item
}

class SteamWorkshopDownloader(private val context: Context) {
    internal class BranchDetails(
        val appId: UInt,
        val publishedFileId: ULong,
        val details: PublishedFileWebApiDetails,
        val login: SteamAuthStore.AuthSnapshot?,
    )
    // Share sockets, not account sessions or per-download authorization caches.
    private val metadataClient by lazy {
        SteamWorkshopDirectAccess.buildClient(context.applicationContext) {
            connectTimeout(4, TimeUnit.SECONDS)
            // Keep 12 seconds for the preferred Steam route plus 6 for failover.
            callTimeout(18, TimeUnit.SECONDS)
            protocols(listOf(Protocol.HTTP_1_1))
        }.also {
            // OkHttp otherwise caps asynchronous chunk requests to one host at five.
            it.dispatcher.maxRequestsPerHost = 8
        }
    }
    private val client by lazy {
        metadataClient.newBuilder()
            .connectTimeout(WORKSHOP_CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(WORKSHOP_READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .writeTimeout(WORKSHOP_WRITE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .callTimeout(WORKSHOP_CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .build()
    }

    class CancellationToken {
        private val cancelled = AtomicBoolean(false)

        @Volatile private var job: Job? = null
        fun cancel() {
            cancelled.set(true)
            job?.cancel()
        }

        fun bind(value: Job?) {
            job = value
            if (cancelled.get()) value?.cancel()
        }
        fun throwIfCancelled() {
            if (cancelled.get() || Thread.currentThread().isInterrupted) {
                throw IOException("Workshop download cancelled.")
            }
        }
    }

    data class Progress(
        val percent: Int,
        val message: String,
        val downloadedBytes: Long = 0L,
        val totalBytes: Long = 0L,
        val indeterminate: Boolean = false,
    )

    data class BranchOption(
        val branch: String,
        val manifestId: String,
        val depotId: String,
        val source: String,
        val fallbackReason: String,
        val matchedBranchMin: String,
        val matchedBranchMax: String,
        val timestampEpochSeconds: Long,
        val title: String,
        val fileSizeBytes: Long,
    ) {
        // The prompt and transfer use different downloader instances. Carry the exact response
        // on this in-memory choice, outside constructor/equality/toString (it may hold a URL).
        internal var boundDetails: BranchDetails? = null
    }

    data class Result(
        val item: SteamWorkshopCatalog.Item,
        val outputDir: File,
        val branch: String,
        val manifestId: String,
        val depotId: String,
        val resolutionSource: String,
        val fallbackReason: String,
        val matchedBranchMin: String,
        val matchedBranchMax: String,
    )

    class SupplyStationDownloadException(message: String, val detail: String) : IOException(message)
    internal class TransferFailure(detail: String) : IOException(detail)

    fun loadBranchOptions(item: SteamWorkshopCatalog.Item, useSupplyStation: Boolean): List<BranchOption> = runBlocking {
        if (!useSupplyStation) return@runBlocking loadBranchOptions(item, emptyList())
        val publishedFileId = item.publishedFileId.toULongOrNull()
            ?: throw IOException("Invalid Steam Workshop file id: ${item.publishedFileId}")
        try {
            SpireSupplyStationClient(metadataClient).loadBranchOptions(resolveAppId(item), publishedFileId).map { it.toBranchOption() }
        } catch (error: IOException) {
            throw supplyStationFailure(publishedFileId, error.transferFailureDetail())
        }
    }

    private fun supplyStationFailure(id: ULong, detail: String): SupplyStationDownloadException {
        return SupplyStationDownloadException(context.getString(R.string.workshop_supply_station_failure, detail, id.toString()), detail)
    }

    fun loadBranchOption(item: SteamWorkshopCatalog.Item, branch: String): BranchOption = runBlocking {
        val normalizedBranch = normalizeWorkshopBranch(branch).ifBlank { "public" }
        val options = loadBranchOptions(item, listOf(normalizedBranch))
        selectBranchOption(options, normalizedBranch)
            ?: throw IOException("Unable to resolve Steam Workshop content for branch: $normalizedBranch")
    }

    private suspend fun loadBranchOptions(
        item: SteamWorkshopCatalog.Item,
        extraBranches: Collection<String>,
    ): List<BranchOption> {
        val appContext = context.applicationContext
        val appId = resolveAppId(item)
        if (appId.toInt() != SteamWorkshopPreferences.DEFAULT_APP_ID) throw IOException("Unexpected Steam Workshop app")
        val publishedFileId = item.publishedFileId.toULongOrNull()?.takeIf { it > 0uL && it.toString() == item.publishedFileId }
            ?: throw IOException("Invalid Steam Workshop file id")
        val identity = SteamClientIdentity(appContext)
        val login = SteamAuthStore.readSnapshot(appContext)
        val account = createAccountSession(appContext, identity)
        val publishedFileClient = SteamPublishedFileClient(
            directoryClient = SteamDirectoryClient(metadataClient),
            sessionFactory = { identity.createSession(metadataClient, WORKSHOP_CM_CONNECT_MS) },
        )
        val language = SteamWorkshopPreferences.getLanguage(appContext)
        val publishedFileResolver = PublishedFileResolver(client = metadataClient, language = language)
        // Start the existing shared CM budget only after the public routes have finished.
        val deadline by lazy { SystemClock.elapsedRealtime() + 10_000L }
        val details = if (account == null) {
            publishedFileResolver.loadDetails(appId, publishedFileId)
        } else publishedFileResolver.loadDetails(appId, publishedFileId) {
            val code = when (language) {
                "tchinese" -> STEAM_LANGUAGE_TRADITIONAL_CHINESE
                "schinese" -> STEAM_LANGUAGE_SIMPLIFIED_CHINESE
                else -> STEAM_LANGUAGE_ENGLISH
            }
            val rows = withTimeoutOrNull(deadline - SystemClock.elapsedRealtime()) {
                publishedFileClient.workshopDetails(login, account, listOf(publishedFileId), code)
            } ?: throw java.net.SocketTimeoutException("Steam Workshop detail lookup timed out")
            rows[publishedFileId]
        }
        val resolver = WorkshopVariantResolver(
            publishedFileResolver = publishedFileResolver,
            itemInfoProvider = PublishedFileItemInfoProvider { providerAppId, providerPublishedFileId ->
                val snapshots = withTimeoutOrNull(deadline - SystemClock.elapsedRealtime()) {
                    publishedFileClient.getItemInfo(account, providerAppId, listOf(providerPublishedFileId))
                } ?: throw IOException("Steam Workshop snapshot lookup timed out")
                snapshots.firstOrNull { it.publishedFileId == providerPublishedFileId }
            },
            changeHistoryProvider = PublishedFileChangeHistoryProvider { providerPublishedFileId ->
                withTimeoutOrNull(deadline - SystemClock.elapsedRealtime()) {
                    publishedFileClient.getChangeHistory(account, providerPublishedFileId)
                } ?: throw IOException("Steam Workshop history lookup timed out")
            },
        )
        val candidates = resolver.resolveCandidates(appId, publishedFileId, details)
        if (details.fromAuthenticatedCm) login.requireWorkshopLogin(account)
        return branchOptions(candidates, extraBranches, BranchDetails(appId, publishedFileId, details,
            login.takeIf { details.fromAuthenticatedCm }))
    }

    internal fun branchOptions(
        candidates: List<WorkshopVariantCandidate>,
        extraBranches: Collection<String>,
        snapshot: BranchDetails,
    ): List<BranchOption> {
        val options = addDefaultManifestBranchFallbackOptions(context.applicationContext,
            candidates.map { it.toBranchOption() }, extraBranches)
        options.forEach { it.boundDetails = snapshot }
        return options
    }

    fun download(
        item: SteamWorkshopCatalog.Item,
        selectedOption: BranchOption,
        listener: ((Progress) -> Unit)? = null,
        cancellationToken: CancellationToken? = null,
    ): Result = runBlocking {
        val appContext = context.applicationContext
        val useSupplyStation = selectedOption.source == SpireSupplyStationClient.SOURCE
        cancellationToken?.bind(currentCoroutineContext()[Job])
        val identity = SteamClientIdentity(appContext)
        val started = SystemClock.elapsedRealtime()
        cancellationToken?.throwIfCancelled()
        val account = if (useSupplyStation) null else createAccountSession(appContext, identity)
        val publishedFileId = item.publishedFileId.toULongOrNull()
            ?: throw IOException("Invalid Steam Workshop file id: ${item.publishedFileId}")
        val outputDir = prepareOutputDir(appContext, item, selectedOption)
        val knownDetails = if (useSupplyStation) null else takeDetails(item, selectedOption, account)
        val workers = SteamWorkshopPreferences.getConcurrentChunks(appContext)
        val engine = WorkshopDownloadEngine.createDefault(
            client = client,
            metadataClient = metadataClient,
            sessionFactory = { identity.createSession(metadataClient, WORKSHOP_CM_CONNECT_MS) },
            sessionConnector = { session, servers ->
                if (account != null && account.steamId > 0L) {
                    session.connectWithRefreshToken(servers, account)
                } else {
                    session.connectAnonymous(servers)
                }
            },
            maxConcurrentChunks = workers,
            allowPublicCdnFallbackOnSessionFailure = true,
            publishedFileLanguage = SteamWorkshopPreferences.getLanguage(appContext),
        )
        val selectedVariant = selectedOption.toResolvedVariant()
        val branch = selectedVariant.branch
        var resolvedResolution: WorkshopItemResolution? = null
        var sawDeterminateProgress = false
        var resolvedMs = -1L
        var manifestMs = -1L
        var firstDataMs = -1L
        var transferMs = -1L
        var processedBytes = 0L
        var lastPercent = 0
        var lastMessage = "Resolving workshop item ($branch)..."
        emit(listener, Progress(0, lastMessage, indeterminate = true))
        engine.download(
            WorkshopDownloadRequest(
                appId = resolveAppId(item),
                publishedFileId = publishedFileId,
                outputDir = outputDir,
                branch = branch,
                selectedVariant = selectedVariant,
                useSupplyStation = useSupplyStation,
            ),
            knownDetails = knownDetails,
        ).collect { event ->
            cancellationToken?.throwIfCancelled()
            when (event) {
                is DownloadEvent.StateChanged -> {
                    lastMessage = stateLabel(event.state)
                    val pendingState = isPendingDownloadState(event.state)
                    val percent = if (sawDeterminateProgress && pendingState) lastPercent else statePercent(event.state)
                    emit(listener, Progress(
                        percent,
                        lastMessage,
                        indeterminate = !sawDeterminateProgress && pendingState,
                    ))
                }
                is DownloadEvent.Resolved -> {
                    resolvedResolution = event.resolution
                    resolvedMs = SystemClock.elapsedRealtime() - started
                }
                is DownloadEvent.Progress -> {
                    val totalBytes = event.totalBytes
                    if (manifestMs < 0) manifestMs = SystemClock.elapsedRealtime() - started
                    if (event.writtenBytes > 0 && firstDataMs < 0) firstDataMs = SystemClock.elapsedRealtime() - started
                    if (transferMs < 0 && totalBytes != null && event.writtenBytes >= totalBytes) {
                        transferMs = SystemClock.elapsedRealtime() - started
                    }
                    processedBytes = maxOf(processedBytes, event.writtenBytes)
                    val hasKnownTotal = totalBytes != null && totalBytes > 0L
                    val percent = if (hasKnownTotal) {
                        ((event.writtenBytes.coerceAtLeast(0L) * 100L) / totalBytes).toInt().coerceIn(0, 100)
                    } else {
                        0
                    }
                    if (hasKnownTotal) {
                        sawDeterminateProgress = true
                        lastPercent = percent
                    }
                    val label = buildProgressLabel(event, lastMessage)
                    emit(listener, Progress(percent, label, event.writtenBytes, event.totalBytes ?: 0L, indeterminate = !hasKnownTotal))
                }
                is DownloadEvent.FileCompleted -> {
                    sawDeterminateProgress = true
                    lastPercent = 96
                    emit(listener, Progress(lastPercent, event.file.relativePath))
                }
                is DownloadEvent.Completed -> {
                    Log.i("STS2WorkshopPerf", "download station=$useSupplyStation workers=$workers resolved_ms=$resolvedMs " +
                        "progress_ms=$manifestMs first_data_ms=$firstDataMs payload_ms=$transferMs " +
                        "elapsed_ms=${SystemClock.elapsedRealtime() - started} processed_bytes=$processedBytes")
                    emit(listener, Progress(100, "Workshop download complete."))
                }
                is DownloadEvent.Failed -> {
                    if (useSupplyStation) throw supplyStationFailure(publishedFileId, event.message)
                    throw TransferFailure(event.message)
                }
                is DownloadEvent.LogAppended -> Unit
            }
        }
        val finalResolution = resolvedResolution
        Result(
            item = installedItem(item, knownDetails, finalResolution),
            outputDir = outputDir,
            branch = branch,
            manifestId = finalResolution?.manifestId?.toString() ?: selectedOption.manifestId,
            depotId = finalResolution?.depotId?.toString() ?: selectedOption.depotId,
            resolutionSource = finalResolution?.source ?: selectedOption.source,
            fallbackReason = finalResolution?.fallbackReason ?: selectedOption.fallbackReason,
            matchedBranchMin = finalResolution?.matchedBranchMin ?: selectedOption.matchedBranchMin,
            matchedBranchMax = finalResolution?.matchedBranchMax ?: selectedOption.matchedBranchMax,
        )
    }

    private fun buildProgressLabel(event: DownloadEvent.Progress, fallback: String): String {
        val totalFiles = event.totalFiles
        val files = if (totalFiles != null && totalFiles > 0) {
            " · ${event.completedFiles ?: 0}/$totalFiles files"
        } else {
            ""
        }
        val totalChunks = event.totalChunks
        val chunks = if (totalChunks != null && totalChunks > 0) {
            " · ${event.completedChunks ?: 0}/$totalChunks chunks"
        } else {
            ""
        }
        return fallback + files + chunks
    }

    private fun stateLabel(state: DownloadState): String =
        when (state) {
            DownloadState.Idle -> "Queued."
            DownloadState.Resolving -> "Resolving workshop metadata..."
            DownloadState.Connecting -> "Connecting to Steam..."
            DownloadState.Downloading -> "Downloading workshop files..."
            DownloadState.Paused -> "Paused."
            DownloadState.Success -> "Workshop download complete."
            DownloadState.Failed -> "Workshop download failed."
        }

    private fun statePercent(state: DownloadState): Int =
        when (state) {
            DownloadState.Idle -> 0
            DownloadState.Resolving -> 3
            DownloadState.Connecting -> 8
            DownloadState.Downloading -> 12
            DownloadState.Paused -> 0
            DownloadState.Success -> 100
            DownloadState.Failed -> 0
        }

    private fun isPendingDownloadState(state: DownloadState): Boolean =
        when (state) {
            DownloadState.Idle,
            DownloadState.Resolving,
            DownloadState.Connecting,
            DownloadState.Downloading,
            DownloadState.Paused -> true
            DownloadState.Success,
            DownloadState.Failed -> false
        }


    private fun addDefaultManifestBranchFallbackOptions(
        context: Context,
        options: List<BranchOption>,
        extraBranches: Collection<String> = emptyList(),
    ): List<BranchOption> {
        val defaultManifestOption = options.firstOrNull { option ->
            option.manifestId.isNotBlank() && option.source == SOURCE_CM_MANIFEST_ID
        } ?: options.firstOrNull { option ->
            option.manifestId.isNotBlank() && (option.source == SOURCE_WEBAPI_HCONTENT_FILE || option.source == SOURCE_CM_HCONTENT_FILE)
        } ?: options.firstOrNull { option ->
            option.manifestId.isNotBlank()
        } ?: return options

        val branches = linkedSetOf("public")
        branches.addAll(selectedPayloadBranches(context))
        extraBranches.map(::normalizeWorkshopBranch).filter(String::isNotBlank).forEach(branches::add)
        branches.add("public-beta")

        val result = options.toMutableList()
        for (branchValue in branches) {
            val branch = normalizeWorkshopBranch(branchValue)
            if (branch.isBlank()) {
                continue
            }
            val alreadyPresent = result.any { option ->
                normalizeWorkshopBranch(option.branch) == branch &&
                    option.manifestId == defaultManifestOption.manifestId &&
                    option.depotId == defaultManifestOption.depotId
            }
            if (alreadyPresent) {
                continue
            }
            result += defaultManifestOption.copy(
                branch = branch,
                source = SOURCE_BRANCH_DEFAULT_MANIFEST,
                fallbackReason = "no_branch_specific_snapshot_for_branch=$branch; using_default_manifest=${defaultManifestOption.manifestId}",
                matchedBranchMin = "",
                matchedBranchMax = "",
            )
        }
        return result.sortedWith(
            compareBy<BranchOption> { branchOptionSourceRank(it.source) }
                .thenBy { branchOptionSortKey(it.branch) }
                .thenByDescending { it.timestampEpochSeconds }
                .thenBy { it.manifestId },
        )
    }

    internal fun selectBranchOption(options: List<BranchOption>, branch: String): BranchOption? {
        val normalizedBranch = normalizeWorkshopBranch(branch).ifBlank { "public" }
        options.firstOrNull { normalizeWorkshopBranch(it.branch) == normalizedBranch }?.let { return it }
        val direct = options.firstOrNull { it.source == SOURCE_DIRECT_FILE_URL } ?: return null
        return direct.copy(
            branch = normalizedBranch,
            fallbackReason = "direct_file_url_ignores_branch=$normalizedBranch",
        ).also { it.boundDetails = direct.boundDetails }
    }

    private fun selectedPayloadBranches(context: Context): List<String> {
        val payload = runCatching { LaunchProfileManager(context).selectedPayload }.getOrNull() ?: return emptyList()
        val manifest = payload.manifest
        val branches = linkedSetOf<String>()
        manifest.optJSONObject("source")
            ?.optJSONObject("steam")
            ?.optString("branch")
            ?.let(branches::add)
        manifest.optJSONObject("identity")
            ?.optString("branch")
            ?.let(branches::add)
        manifest.optJSONObject("identity")
            ?.optJSONObject("release_info")
            ?.optString("branch")
            ?.let(branches::add)
        manifest.optJSONObject("game")
            ?.optJSONObject("release_info")
            ?.optString("branch")
            ?.let(branches::add)
        if (payload.version.trim().equals("v0.108.0", ignoreCase = true) || payload.version.trim().equals("0.108.0", ignoreCase = true)) {
            branches.add("public-beta")
        }
        return branches.map(::normalizeWorkshopBranch).filter(String::isNotBlank).distinct()
    }

    private fun branchOptionSourceRank(source: String): Int = when (source) {
        SOURCE_AUTHOR_SNAPSHOT -> 0
        SOURCE_CHANGE_HISTORY_SNAPSHOT -> 1
        SOURCE_CM_MANIFEST_ID -> 2
        SOURCE_BRANCH_DEFAULT_MANIFEST -> 3
        SOURCE_CM_HCONTENT_FILE, SOURCE_WEBAPI_HCONTENT_FILE -> 4
        SOURCE_DIRECT_FILE_URL -> 5
        else -> 9
    }

    private fun branchOptionSortKey(branch: String): Int = when (normalizeWorkshopBranch(branch)) {
        "public" -> 0
        "public-beta" -> 1
        else -> 2
    }

    private fun WorkshopVariantCandidate.toBranchOption(): BranchOption = BranchOption(
        branch = normalizeWorkshopBranch(branch),
        manifestId = manifestId?.toString().orEmpty(),
        depotId = depotId?.toString().orEmpty(),
        source = source,
        fallbackReason = fallbackReason,
        matchedBranchMin = matchedBranchMin,
        matchedBranchMax = matchedBranchMax,
        timestampEpochSeconds = timestampEpochSeconds,
        title = title,
        fileSizeBytes = fileSizeBytes ?: 0L,
    )

    private fun BranchOption.toResolvedVariant(): WorkshopResolvedVariant = WorkshopResolvedVariant(
        branch = normalizeWorkshopBranch(branch),
        manifestId = manifestId.trim().takeIf(String::isNotBlank)?.toULongOrNull(),
        depotId = depotId.trim().takeIf(String::isNotBlank)?.toUIntOrNull(),
        source = source,
        fallbackReason = fallbackReason,
        matchedBranchMin = matchedBranchMin,
        matchedBranchMax = matchedBranchMax,
        timestampEpochSeconds = timestampEpochSeconds,
    )

    private fun resolveAppId(item: SteamWorkshopCatalog.Item): UInt =
        (if (item.appId > 0) item.appId else SteamWorkshopPreferences.DEFAULT_APP_ID).toUInt()

    private fun createAccountSession(context: Context, identity: SteamClientIdentity): SteamAccountSession? {
        val auth = SteamAuthStore.readAuthMaterial(context) ?: return null
        return SteamAccountSession(
            accountName = auth.accountName,
            steamId = authSteamIdOrResolve(context),
            refreshToken = auth.refreshToken,
            machineName = identity.machineName,
        )
    }

    private fun prepareOutputDir(
        context: Context,
        item: SteamWorkshopCatalog.Item,
        option: BranchOption,
    ): File {
        val publishedFileId = item.publishedFileId.trim().takeIf { value ->
            value.isNotEmpty() && value.all { it.isDigit() }
        } ?: throw IOException("Invalid Steam Workshop file id: ${item.publishedFileId}")
        val stableIdentity = buildString {
            append(resolveAppId(item))
            append('|')
            append(publishedFileId)
            append('|')
            append(normalizeWorkshopBranch(option.branch))
            append('|')
            append(option.source.trim())
            append('|')
            append(option.manifestId.trim())
            append('|')
            append(option.depotId.trim())
        }
        val fingerprint = MessageDigest.getInstance("SHA-256")
            .digest(stableIdentity.toByteArray(StandardCharsets.UTF_8))
            .joinToString(separator = "") { byte -> "%02x".format(byte) }
            .take(DOWNLOAD_FINGERPRINT_LENGTH)
        val root = File(File(context.filesDir, "workshop"), "downloads")
        if (!root.isDirectory && !root.mkdirs() && !root.isDirectory) {
            throw IOException("Unable to create workshop downloads directory: ${root.absolutePath}")
        }
        return File(root, "$publishedFileId-$fingerprint").also { dir ->
            if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) {
                throw IOException("Unable to create workshop output directory: ${dir.absolutePath}")
            }
        }
    }

    internal fun takeDetails(
        item: SteamWorkshopCatalog.Item,
        option: BranchOption,
        account: SteamAccountSession?,
    ): PublishedFileWebApiDetails {
        val snapshot = option.boundDetails ?: throw IOException("Missing Steam Workshop branch details")
        if (snapshot.appId != resolveAppId(item) || snapshot.publishedFileId.toString() != item.publishedFileId) {
            throw IOException("Steam Workshop branch belongs to a different item")
        }
        if (snapshot.details.fromAuthenticatedCm) {
            val login = snapshot.login ?: throw IOException("Missing Steam Workshop branch login")
            login.requireWorkshopLogin(account)
        }
        return snapshot.details
    }

    private fun authSteamIdOrZero(context: Context): Long =
        SteamAuthStore.readSnapshot(context).steamId64.trim().toLongOrNull() ?: 0L

    private fun authSteamIdOrResolve(context: Context): Long {
        val stored = authSteamIdOrZero(context)
        if (stored > 0L) {
            return stored
        }
        return runCatching {
            SteamLoginCoordinator.verifyRefreshToken(context).trim().toLongOrNull() ?: 0L
        }.getOrDefault(0L)
    }

    private fun emit(listener: ((Progress) -> Unit)?, progress: Progress) {
        listener?.invoke(progress)
    }

    companion object {
        // Keep enough headroom for slow regional CDN redirects without leaving a dead route
        // at the fixed 8% connecting state for the older 180-second call timeout.
        private const val WORKSHOP_CONNECT_TIMEOUT_SECONDS = 25L
        private const val WORKSHOP_READ_TIMEOUT_SECONDS = 75L
        private const val WORKSHOP_WRITE_TIMEOUT_SECONDS = 75L
        private const val WORKSHOP_CALL_TIMEOUT_SECONDS = 120L
        private const val DOWNLOAD_FINGERPRINT_LENGTH = 24

        private const val SOURCE_AUTHOR_SNAPSHOT = "cm_get_item_info_author_snapshot"
        private const val SOURCE_CHANGE_HISTORY_SNAPSHOT = "cm_get_change_history_snapshot"
        private const val SOURCE_CM_MANIFEST_ID = "cm_get_item_info_manifest_id"
        private const val SOURCE_BRANCH_DEFAULT_MANIFEST = "requested_branch_default_manifest"
        private const val SOURCE_WEBAPI_HCONTENT_FILE = "webapi_hcontent_file"
        private const val SOURCE_DIRECT_FILE_URL = "direct_file_url"
    }
}
