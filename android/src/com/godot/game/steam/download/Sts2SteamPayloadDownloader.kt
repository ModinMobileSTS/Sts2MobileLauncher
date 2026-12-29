package com.godot.game.steam.download

import android.content.Context
import android.os.Bundle
import com.godot.game.PayloadManager
import com.godot.game.R
import com.godot.game.steam.auth.SteamAuthStore
import com.godot.game.steam.core.SteamClientIdentity
import com.godot.game.steam.core.SteamNetworkClientFactory
import com.godot.game.steam.core.SteamSettings
import `in`.dragonbra.javasteam.types.KeyValue
import `in`.dragonbra.javasteam.util.stream.MemoryStream
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.security.MessageDigest
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import top.apricityx.workshop.steam.protocol.SteamAccountSession
import top.apricityx.workshop.steam.protocol.SteamAppProductInfo
import top.apricityx.workshop.steam.protocol.SteamCmSession
import top.apricityx.workshop.steam.protocol.SteamDirectoryClient
import top.apricityx.workshop.workshop.ManifestFile
import top.apricityx.workshop.workshop.PreparedDepotManifest
import top.apricityx.workshop.workshop.SteamDepotDirectoryDownloadProgress
import top.apricityx.workshop.workshop.SteamDepotDirectoryDownloadRequest
import top.apricityx.workshop.workshop.SteamDepotDirectoryDownloader
import top.apricityx.workshop.workshop.SteamDepotManifestRequest

class Sts2SteamPayloadDownloader(private val context: Context) {
    data class Progress(
        val phase: String,
        val percent: Int,
        val message: String,
        val downloadedBytes: Long = 0L,
        val totalBytes: Long = 0L,
    )

    data class ManifestOption(
        val branch: String,
        val manifestId: String,
        val branchUpdatedAt: Long,
    )

    class Resume internal constructor(
        internal val task: String,
        val snapshotId: String,
        val writtenBytes: Long,
        val totalBytes: Long,
    )

    class Selection private constructor(
        val requestBranch: String,
        val manifestId: String,
        val sourceBranch: String,
        val resume: Resume? = null,
    ) {
        // UI intent, not authorization. A resumed task must still resolve to its original checkpoint.
        fun loginRequest(): Bundle = Bundle().apply {
            putString("task", resume?.task)
            putString("branch", requestBranch)
            putString("manifest", manifestId)
            putString("source", sourceBranch)
        }

        val isManifest: Boolean get() = manifestId.isNotEmpty()
        val snapshotId: String get() = resume?.snapshotId ?: manifestId

        companion object {
            @JvmStatic
            fun fromLoginRequest(context: Context, request: Bundle?): Selection? {
                if (request == null) return null
                val task = request.getString("task")
                if (task != null) {
                    return Sts2SteamPayloadDownloader(context).pendingDownloads().firstOrNull { it.resume?.task == task }
                }
                return Selection(request.getString("branch", DEFAULT_BRANCH), request.getString("manifest", ""), request.getString("source", ""))
            }

            @JvmStatic
            fun forBranch(branch: String): Selection {
                val normalized = branch.trim().ifBlank { DEFAULT_BRANCH }
                return Selection(normalized, "", normalized)
            }

            @JvmStatic
            fun forManifest(manifestId: String, requestBranch: String): Selection = Selection(
                requestBranch.trim().ifBlank { DEFAULT_BRANCH },
                normalizeManifestId(manifestId),
                "",
            )

            @JvmStatic
            fun fromCurrentManifest(option: ManifestOption): Selection = Selection(
                option.branch,
                normalizeManifestId(option.manifestId),
                option.branch,
            )

            internal fun restore(task: String, branch: String, mode: String, snapshot: String, written: Long, total: Long): Selection {
                require(branch.isNotBlank())
                val id = if (snapshot.isEmpty() && mode == "branch") "" else normalizeManifestId(snapshot)
                val resume = Resume(task, id, written, total)
                return when (mode) {
                    "branch" -> Selection(branch, "", branch, resume)
                    "current" -> Selection(branch, id, branch, resume)
                    "manual" -> Selection(branch, id, "", resume)
                    else -> throw IllegalArgumentException("Unknown Steam download selection")
                }
            }

            private fun normalizeManifestId(value: String): String {
                val trimmed = value.trim()
                require(trimmed.isNotEmpty() && trimmed.all { it in '0'..'9' }) { "Invalid ManifestID" }
                val id = trimmed.toULongOrNull()
                require(id != null && id > 0uL) { "Invalid ManifestID" }
                return id.toString()
            }
        }
    }

    private val downloadsRoot get() = File(context.filesDir, "steam/downloads")

    fun pendingDownloads(): List<Selection> = SteamPayloadCheckpoint.pending(context, downloadsRoot)

    fun downloadAndInstall(
        selection: Selection,
        listener: ((Progress) -> Unit)? = null,
        control: PayloadManager.ImportControl? = null,
    ): PayloadManager.Status = runBlocking {
        val appContext = context.applicationContext
        val normalizedBranch = selection.requestBranch
        val snapshotId = selection.snapshotId
        val identity = SteamClientIdentity(appContext)
        val client = SteamNetworkClientFactory.createDefaultClient()
        val directoryClient = SteamDirectoryClient(client)
        emit(listener, Progress("connect", 1, "Connecting to Steam…"))
        control?.throwIfCancelled()
        identity.createSession(client).use { session ->
            session.logOn(directoryClient, identity)
            val downloader = SteamDepotDirectoryDownloader(client, directoryClient, session)
            val manifests = mutableListOf<PreparedCandidate>()
            emit(listener, Progress("resolve", 5, if (snapshotId.isNotEmpty()) "Reading specified Steam manifest…" else "Reading Steam app info…"))
            val candidates = if (snapshotId.isNotEmpty()) {
                listOf(DepotManifestCandidate(STS2_APP_ID, WINDOWS_DEPOT_ID, snapshotId.toULong(), normalizedBranch))
            } else {
                val appInfo = parseAppInfo(session.requestAppProductInfo(STS2_APP_ID))
                resolveDepotCandidates(session, STS2_APP_ID, appInfo, normalizedBranch, linkedSetOf())
                    .distinctBy { "${it.appId}:${it.depotId}:${it.manifestId}" }
                    .sortedWith(compareBy<DepotManifestCandidate> { preferredDepotRank(it.depotId) }.thenBy { it.depotId.toLong() })
            }
            if (candidates.isEmpty()) {
                throw IOException("Steam appinfo did not expose depot manifests for app=$STS2_APP_ID branch=$normalizedBranch")
            }
            emit(listener, Progress("resolve", 8, "Checking ${candidates.size} depot manifest(s)…"))
            for ((index, candidate) in candidates.withIndex()) {
                control?.throwIfCancelled()
                try {
                    val depotKey = session.requestDepotDecryptionKey(candidate.appId, candidate.depotId)
                    val manifest = downloader.loadManifest(
                        request = SteamDepotManifestRequest(
                            appId = candidate.appId,
                            depotId = candidate.depotId,
                            manifestId = candidate.manifestId,
                            branch = normalizedBranch,
                            depotKey = depotKey,
                        ),
                        waitIfPaused = { control?.throwIfCancelled() },
                    )
                    control?.throwIfCancelled()
                    manifests += PreparedCandidate(candidate, depotKey, manifest)
                    val percent = 8 + ((index + 1) * 12 / candidates.size.coerceAtLeast(1))
                    emit(listener, Progress("resolve", percent, "Manifest ${candidate.depotId}: ${manifest.files.size} file(s)"))
                    if (manifests.any { prepared ->
                        REQUIRED_PAYLOAD_PATHS.all { prepared.manifest.containsPath(it) }
                    }) {
                        break
                    }
                } catch (error: Throwable) {
                    // Some shared depots may be unavailable or unrelated. Keep probing candidates.
                    rethrowIfCancelled(control, error)
                    if (snapshotId.isNotEmpty()) {
                        throw IOException("Unable to load specified Steam manifest ${candidate.manifestId} for Windows depot ${candidate.depotId}. No other version was selected.", error)
                    }
                }
            }
            if (manifests.isEmpty()) {
                throw IOException("Unable to download any Steam depot manifest for STS2 branch=$normalizedBranch")
            }
            downloadSelected(downloader, selection, selectManifests(manifests), listener, control)
        }
    }

    private suspend fun downloadSelected(
        downloader: SteamDepotDirectoryDownloader,
        selection: Selection,
        selected: List<PreparedCandidate>,
        listener: ((Progress) -> Unit)?,
        control: PayloadManager.ImportControl?,
    ): PayloadManager.Status {
        val appContext = context.applicationContext
        val normalizedBranch = selection.requestBranch
        val concurrentChunks = SteamSettings.getPayloadConcurrentChunks(appContext)
        val covered = selected.flatMap { prepared -> REQUIRED_PAYLOAD_PATHS.filter { prepared.manifest.containsPath(it) } }.toSet()
        if (!covered.containsAll(REQUIRED_PAYLOAD_PATHS)) {
            throw IOException("Steam depot manifests did not contain all required STS2 payload files. Missing: ${(REQUIRED_PAYLOAD_PATHS - covered).joinToString()}")
        }
        val totalBytes = selected.sumOf { it.manifest.totalRegularBytes(::includePayloadFile) }
        return prepareStagingTask(selection, selected.map { it.manifest }, totalBytes).use { lockedTask ->
            val staging = lockedTask.directory
            val depotsJson = JSONArray()
            var completedDepotBytes = 0L
            selected.forEach { prepared ->
                control?.throwIfCancelled()
                val depotBytes = prepared.manifest.totalRegularBytes { file -> includePayloadFile(file) }
                emit(listener, Progress("verify", downloadPercent(completedDepotBytes, totalBytes),
                    appContext.getString(R.string.steam_payload_checking_files), completedDepotBytes, totalBytes))
                downloader.download(
                    request = SteamDepotDirectoryDownloadRequest(
                        appId = prepared.candidate.appId,
                        depotId = prepared.candidate.depotId,
                        manifestId = prepared.candidate.manifestId,
                        branch = normalizedBranch,
                        outputRoot = staging,
                        depotKey = prepared.depotKey,
                        includePredicate = { file -> includePayloadFile(file) },
                        preparedManifest = prepared.manifest,
                        maxConcurrentChunks = concurrentChunks,
                    ),
                    emitProgress = { progress ->
                        val globalWritten = (completedDepotBytes + progress.writtenBytes)
                            .coerceIn(0L, totalBytes.coerceAtLeast(0L))
                        if (progress.phase == "download") lockedTask.checkpoint.record(globalWritten)
                        emit(
                            listener,
                            progress.toPayloadProgress(
                                percent = downloadPercent(globalWritten, totalBytes),
                                downloadedBytes = globalWritten,
                                totalDownloadBytes = totalBytes,
                            ),
                        )
                    },
                    waitIfPaused = { control?.throwIfCancelled() },
                )
                completedDepotBytes = (completedDepotBytes + depotBytes).coerceAtMost(totalBytes)
                depotsJson.put(JSONObject()
                    .put("app_id", prepared.candidate.appId.toLong())
                    .put("depot_id", prepared.candidate.depotId.toLong())
                    .put("manifest_id", prepared.candidate.manifestId.toString())
                    .put("branch", selection.sourceBranch)
                    .put("request_branch", normalizedBranch)
                    .put("file_count", prepared.manifest.regularFiles().count { includePayloadFile(it) })
                    .put("total_bytes", depotBytes))
            }
            emit(listener, Progress("install", 86, "Installing downloaded payload…", totalBytes, totalBytes))
            val installedBytes = directorySize(staging)
            val extras = JSONObject()
                .put("steam", JSONObject()
                    .put("app_id", STS2_APP_ID.toLong())
                    .put("branch", selection.sourceBranch)
                    .put("request_branch", normalizedBranch)
                    .put("selection_mode", if (selection.isManifest) "manifest" else "branch")
                    .put("concurrent_chunks", concurrentChunks)
                    .put("depots", depotsJson)
                    .put("downloaded_at_unix", System.currentTimeMillis() / 1000L)
                    .put("file_count", countFiles(staging))
                    .put("total_bytes", installedBytes))
            val source = PayloadManager.SourceInfo(
                "steam_depot",
                if (selection.isManifest) "Steam App $STS2_APP_ID / Manifest ${selection.manifestId}" else "Steam App $STS2_APP_ID / $normalizedBranch",
                installedBytes,
                "",
                extras,
            )
            PayloadManager(appContext).importPayloadDirectory(staging, source, { percent, stage ->
                emit(listener, Progress("install", 86 + ((percent.coerceIn(0, 100) * 14) / 100), "Installing: $stage", totalBytes, totalBytes))
            }, control)
        }
    }

    fun listCurrentManifests(): List<ManifestOption> = runBlocking {
        val appContext = context.applicationContext
        val identity = SteamClientIdentity(appContext)
        val client = SteamNetworkClientFactory.createDefaultClient()
        val directory = SteamDirectoryClient(client)
        identity.createSession(client).use { session ->
            session.logOn(directory, identity)
            currentManifestOptions(parseAppInfo(session.requestAppProductInfo(STS2_APP_ID)))
        }
    }

    internal fun currentManifestOptions(appInfo: KeyValue): List<ManifestOption> {
        val depots = appInfo.child("depots") ?: return emptyList()
        val depot = depots.child(WINDOWS_DEPOT_ID.toString()) ?: return emptyList()
        val config = depot.child("config")
        if (config?.child("oslist")?.asString() != "windows" || config.child("osarch")?.asString() != "64") {
            throw IOException("Steam appinfo does not identify the expected Windows x64 depot.")
        }
        val branches = depots.child("branches")
        return depot.child("manifests")?.children.orEmpty().mapNotNull { branch ->
            val id = branch.child("gid")?.asManifestId()?.takeIf { it > 0uL } ?: return@mapNotNull null
            ManifestOption(branch.name, id.toString(), branches?.child(branch.name)?.child("timeupdated")?.asLong(0L) ?: 0L)
        }.sortedWith(compareBy<ManifestOption> {
            when (it.branch) { "public" -> 0; "public-beta" -> 1; else -> 2 }
        }.thenBy { it.branch })
    }

    private fun SteamDepotDirectoryDownloadProgress.toPayloadProgress(
        percent: Int,
        downloadedBytes: Long = writtenBytes,
        totalDownloadBytes: Long = totalBytes,
    ): Progress = Progress(
        phase = phase,
        percent = percent.coerceIn(0, 100),
        message = buildString {
            if (phase == "verify") {
                append(context.getString(R.string.steam_payload_checking_files))
                append(' ')
                append(currentFile)
                return@buildString
            }
            if (currentFile.isNotBlank()) {
                append(currentFile)
                append(" · ")
            } else if (writtenBytes > 0 && writtenBytes < totalBytes) {
                append(context.getString(R.string.steam_payload_resume))
                append(" · ")
            }
            append(completedFiles)
            append("/")
            append(totalFiles)
            append(" file(s)")
            if (totalChunks > 0) {
                append(" · chunk ")
                append(completedChunks)
                append("/")
                append(totalChunks)
            }
        },
        downloadedBytes = downloadedBytes,
        totalBytes = totalDownloadBytes,
    )

    private suspend fun SteamCmSession.logOn(directory: SteamDirectoryClient, identity: SteamClientIdentity) {
        val auth = SteamAuthStore.readAuthMaterial(context) ?: throw IOException(context.getString(R.string.steam_not_logged_in))
        val account = SteamAccountSession(
            accountName = auth.accountName,
            steamId = auth.steamId64.toLongOrNull()?.takeIf { it > 0L } ?: 0L,
            refreshToken = auth.refreshToken,
            machineName = identity.machineName,
        )
        val connected = try {
            connectWithRefreshToken(directory.loadServers(), account)
        } catch (error: Exception) {
            SteamAuthStore.recordAccessFailure(context, auth, error)
            throw error
        }
        if (!SteamAuthStore.recordSuccessfulConnect(context, auth, connected.steamId.toString())) {
            throw IOException(context.getString(R.string.steam_signin_account_changed))
        }
    }

    private suspend fun resolveDepotCandidates(
        session: top.apricityx.workshop.steam.protocol.SteamCmSession,
        appId: UInt,
        appInfo: KeyValue,
        branch: String,
        visitedAppIds: LinkedHashSet<UInt>,
    ): List<DepotManifestCandidate> {
        if (!visitedAppIds.add(appId)) {
            return emptyList()
        }
        val depots = appInfo.child("depots") ?: return emptyList()
        val candidates = mutableListOf<DepotManifestCandidate>()
        for (depot in depots.children) {
            val depotId = depot.name.trim().toUIntOrNull() ?: continue
            val manifestId = depot.child("manifests")
                ?.child(branch)
                ?.child("gid")
                ?.asManifestId()
            if (manifestId != null) {
                candidates += DepotManifestCandidate(appId, depotId, manifestId, branch)
                continue
            }
            val depotFromApp = depot.child("depotfromapp")?.asAppId()?.takeIf { it != appId } ?: continue
            val parentInfo = parseAppInfo(session.requestAppProductInfo(depotFromApp))
            candidates += resolveDepotCandidates(session, depotFromApp, parentInfo, branch, visitedAppIds)
                .filter { it.depotId == depotId }
        }
        return candidates
    }

    private fun parseAppInfo(productInfo: SteamAppProductInfo): KeyValue {
        val root = KeyValue()
        val bufferSize = productInfo.buffer.size.let { size ->
            if (size > 0 && productInfo.buffer[size - 1] == 0.toByte()) size - 1 else size
        }
        MemoryStream(productInfo.buffer, 0, bufferSize).use { stream ->
            if (!root.readAsText(stream)) {
                throw IOException("Failed to parse Steam appinfo for app=${productInfo.appId}")
            }
        }
        return root
    }

    private fun selectManifests(candidates: List<PreparedCandidate>): List<PreparedCandidate> {
        candidates.firstOrNull { prepared -> REQUIRED_PAYLOAD_PATHS.all { prepared.manifest.containsPath(it) } }?.let { return listOf(it) }
        val remaining = REQUIRED_PAYLOAD_PATHS.toMutableSet()
        val selected = mutableListOf<PreparedCandidate>()
        for (candidate in candidates.sortedByDescending { prepared -> REQUIRED_PAYLOAD_PATHS.count { prepared.manifest.containsPath(it) } }) {
            val covered = remaining.filter { candidate.manifest.containsPath(it) }
            if (covered.isEmpty()) {
                continue
            }
            selected += candidate
            remaining.removeAll(covered.toSet())
            if (remaining.isEmpty()) {
                break
            }
        }
        return selected
    }

    private fun includePayloadFile(file: ManifestFile): Boolean {
        val path = file.path.replace('\\', '/').trim().trimStart('/')
        if (path.isBlank() || path.contains("/../") || path.startsWith("../") || path.contains(':')) {
            return false
        }
        // STS2 PC payload currently needs the root pack/release metadata and the Windows .NET publish tree.
        return path == "SlayTheSpire2.pck" ||
            path == "release_info.json" ||
            path.startsWith("data_sts2_windows_x86_64/")
    }

    private fun buildDownloadFingerprint(
        branch: String,
        selected: List<PreparedDepotManifest>,
    ): String {
        val identity = buildString {
            append(DOWNLOAD_LAYOUT_VERSION)
            append('|')
            append(branch.trim().lowercase(Locale.ROOT))
            selected.sortedWith(compareBy<PreparedDepotManifest> { it.appId }.thenBy { it.depotId })
                .forEach { manifest ->
                    append('|')
                    append(manifest.appId)
                    append(':')
                    append(manifest.depotId)
                    append(':')
                    append(manifest.manifestId)
                }
        }
        return MessageDigest.getInstance("SHA-256")
            .digest(identity.toByteArray(StandardCharsets.UTF_8))
            .joinToString(separator = "") { byte -> "%02x".format(byte) }
    }

    internal fun prepareStagingTask(selection: Selection, selected: List<PreparedDepotManifest>, totalBytes: Long): LockedStagingTask {
        val fingerprint = buildDownloadFingerprint(selection.requestBranch, selected)
        val root = downloadsRoot
        if (!root.isDirectory && !root.mkdirs()) {
            throw IOException("Unable to create Steam downloads directory: ${root.absolutePath}")
        }
        val taskName = "payload-${fingerprint.take(DOWNLOAD_FINGERPRINT_LENGTH)}"
        if (selection.resume != null && selection.resume.task != taskName) {
            throw IOException(context.getString(R.string.steam_payload_snapshot_changed))
        }
        val lockRoot = File(root, "locks")
        if (!lockRoot.isDirectory && !lockRoot.mkdirs()) {
            throw IOException("Unable to create Steam download lock directory: ${lockRoot.absolutePath}")
        }
        val lockHandle = RandomAccessFile(File(lockRoot, PAYLOAD_DOWNLOAD_LOCK_FILE_NAME), "rw")
        val taskLock = try {
            try {
                lockHandle.channel.tryLock()
            } catch (_: OverlappingFileLockException) {
                null
            }
        } catch (error: Throwable) {
            runCatching { lockHandle.close() }
            throw error
        }
        if (taskLock == null) {
            lockHandle.close()
            throw IOException("Another Steam payload download or install is already running.")
        }

        val now = System.currentTimeMillis()
        try {
            root.listFiles()?.forEach { child ->
                if (child.name.startsWith("staging-") || child.name.startsWith("failed-")) {
                    child.deleteRecursively()
                } else if (child.name.startsWith("payload-") &&
                    child.name != taskName &&
                    now - child.lastModified() >= STALE_DOWNLOAD_RETENTION_MILLIS
                ) {
                    if (child.deleteRecursively()) SteamPayloadCheckpoint.forget(context, child)
                }
            }
            val dir = File(root, taskName)
            if (selection.resume != null && !dir.isDirectory) {
                throw IOException(context.getString(R.string.steam_payload_snapshot_changed))
            }
            if (dir.exists() && !dir.isDirectory) {
                throw IOException("Steam payload task path is not a directory: ${dir.absolutePath}")
            }
            if (!dir.isDirectory && !dir.mkdirs()) {
                throw IOException("Unable to create Steam payload staging directory: ${dir.absolutePath}")
            }
            dir.setLastModified(now)
            // A failed install can leave its generated manifest behind. It is not depot content.
            val generatedManifest = File(dir, PayloadManager.MANIFEST_FILE_NAME)
            if (generatedManifest.exists() && !generatedManifest.delete()) {
                throw IOException("Unable to clear previous payload installation metadata.")
            }
            // Only the Windows depot supports requests by exact ID. Multi-depot selections must
            // resolve again and match the original fingerprint before touching any staged byte.
            val pinned = selected.singleOrNull()?.takeIf {
                it.appId == STS2_APP_ID && it.depotId == WINDOWS_DEPOT_ID
            }?.manifestId?.toString().orEmpty()
            val checkpoint = SteamPayloadCheckpoint(context, dir, selection, pinned, totalBytes)
            return LockedStagingTask(dir, checkpoint, taskLock, lockHandle)
        } catch (error: Throwable) {
            runCatching { taskLock.release() }
            runCatching { lockHandle.close() }
            throw error
        }
    }

    internal class LockedStagingTask(
        val directory: File,
        val checkpoint: SteamPayloadCheckpoint,
        private val taskLock: FileLock,
        private val lockHandle: RandomAccessFile,
    ) : Closeable {
        override fun close() {
            lockHandle.use { taskLock.use { checkpoint.close() } }
        }
    }

    private fun downloadPercent(downloadedBytes: Long, totalBytes: Long): Int {
        if (totalBytes <= 0L) return DOWNLOAD_PERCENT_START
        val normalized = downloadedBytes.coerceIn(0L, totalBytes)
        return DOWNLOAD_PERCENT_START + ((normalized * DOWNLOAD_PERCENT_SPAN) / totalBytes).toInt()
    }

    private fun rethrowIfCancelled(control: PayloadManager.ImportControl?, error: Throwable) {
        if (error is Error) throw error
        if (error is CancellationException) throw error
        if (error is InterruptedException) {
            Thread.currentThread().interrupt()
            throw error
        }
        if (control?.isCancelled == true || Thread.currentThread().isInterrupted) {
            throw IOException("Import cancelled.", error)
        }
    }

    private fun countFiles(file: File): Int {
        if (!file.exists()) return 0
        if (file.isFile) return 1
        return file.listFiles()?.sumOf { countFiles(it) } ?: 0
    }

    private fun directorySize(file: File): Long {
        if (!file.exists()) return 0L
        if (file.isFile) return file.length()
        return file.listFiles()?.sumOf { directorySize(it) } ?: 0L
    }

    private fun KeyValue.child(name: String): KeyValue? = get(name).takeIf { it != KeyValue.INVALID }

    private fun KeyValue.asManifestId(): ULong? {
        asString()?.trim()?.toULongOrNull()?.let { return it }
        val value = asLong(0L)
        return value.takeIf { it > 0L }?.toULong()
    }

    private fun KeyValue.asAppId(): UInt? {
        asString()?.trim()?.toUIntOrNull()?.let { return it }
        val value = asInteger(0)
        return value.takeIf { it > 0 }?.toUInt()
    }

    private fun preferredDepotRank(depotId: UInt): Int {
        val index = PREFERRED_DEPOT_IDS.indexOf(depotId)
        return if (index >= 0) index else Int.MAX_VALUE
    }

    private fun emit(listener: ((Progress) -> Unit)?, progress: Progress) {
        listener?.invoke(progress)
    }

    private data class DepotManifestCandidate(
        val appId: UInt,
        val depotId: UInt,
        val manifestId: ULong,
        val branch: String,
    )

    private data class PreparedCandidate(
        val candidate: DepotManifestCandidate,
        val depotKey: ByteArray,
        val manifest: PreparedDepotManifest,
    )

    companion object {
        const val DEFAULT_BRANCH = "public"
        val STS2_APP_ID: UInt = 2868840u
        private val WINDOWS_DEPOT_ID: UInt = 2868841u
        private const val DOWNLOAD_LAYOUT_VERSION = "steam-payload-v2"
        private const val DOWNLOAD_FINGERPRINT_LENGTH = 24
        private const val DOWNLOAD_PERCENT_START = 20
        private const val DOWNLOAD_PERCENT_SPAN = 62
        private const val PAYLOAD_DOWNLOAD_LOCK_FILE_NAME = "payload-download.lock"
        private const val STALE_DOWNLOAD_RETENTION_MILLIS = 7L * 24L * 60L * 60L * 1000L
        private val REQUIRED_PAYLOAD_PATHS = setOf(
            "SlayTheSpire2.pck",
            "release_info.json",
            "data_sts2_windows_x86_64/sts2.dll",
            "data_sts2_windows_x86_64/sts2.deps.json",
            "data_sts2_windows_x86_64/sts2.runtimeconfig.json",
        )
        // Unknown depots are still considered; this only keeps likely Windows depots first if IDs are known later.
        private val PREFERRED_DEPOT_IDS = listOf(2868841u, 2868842u, 2868840u)
    }
}
