package top.apricityx.workshop.workshop

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.LinkedHashMap
import java.util.Locale
import java.util.zip.Adler32
import java.util.zip.ZipInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import top.apricityx.workshop.steam.protocol.CdnServer
import top.apricityx.workshop.steam.protocol.SteamCmSession
import top.apricityx.workshop.steam.protocol.SteamContentClient
import top.apricityx.workshop.steam.protocol.SteamDirectoryClient

/**
 * SteamPipe downloader for a whole depot subset.  It intentionally downloads
 * into a caller supplied staging directory and never overwrites a live game
 * payload directly.
 */
data class SteamDepotManifestRequest(
    val appId: UInt,
    val depotId: UInt,
    val manifestId: ULong,
    val branch: String = "public",
    val depotKey: ByteArray,
)

data class SteamDepotDirectoryDownloadRequest(
    val appId: UInt,
    val depotId: UInt,
    val manifestId: ULong,
    val branch: String = "public",
    val outputRoot: File,
    val depotKey: ByteArray,
    val includePredicate: (ManifestFile) -> Boolean = { true },
    val preparedManifest: PreparedDepotManifest? = null,
    val maxConcurrentChunks: Int = 1,
)

data class SteamDepotDirectoryDownloadProgress(
    val phase: String,
    val currentFile: String = "",
    val writtenBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val completedFiles: Int = 0,
    val totalFiles: Int = 0,
    val completedChunks: Int = 0,
    val totalChunks: Int = 0,
) {
    val progressPercent: Int
        get() = if (totalBytes <= 0L) 0 else ((writtenBytes.coerceIn(0L, totalBytes) * 100L) / totalBytes).toInt()
}

data class PreparedDepotManifest(
    val appId: UInt,
    val depotId: UInt,
    val manifestId: ULong,
    val branch: String,
    val createdAtEpochSeconds: Long,
    val files: List<ManifestFile>,
) {
    fun regularFiles(): List<ManifestFile> = files.filter { it.linkTarget.isNullOrBlank() && !requiresDirectory(it) }

    fun containsPath(path: String): Boolean = files.any { it.path.equals(path, ignoreCase = true) }

    fun totalRegularBytes(predicate: (ManifestFile) -> Boolean = { true }): Long = regularFiles()
        .asSequence()
        .filter(predicate)
        .sumOf { it.size.coerceAtLeast(0L) }

    private fun requiresDirectory(file: ManifestFile): Boolean {
        if ((file.flags and DEPOT_FILE_FLAG_DIRECTORY) != 0u) {
            return true
        }
        val prefix = "${file.path.trimEnd('/')}/"
        return files.any { other -> other !== file && other.path.startsWith(prefix) }
    }
}

/** One download task. The caller owns the connected session and prepares depots sequentially. */
class SteamDepotDirectoryDownloader(
    client: OkHttpClient,
    private val directoryClient: SteamDirectoryClient,
    session: SteamCmSession,
) {
    private val cdnTransport = SteamCdnTransport.shared(client)
    private val contentClient = SteamContentClient(session, directoryClient)
    private var contentServers: List<CdnServer>? = null
    private val depots = mutableMapOf<Pair<UInt, UInt>, DepotSource>()

    // The directory is session-wide, but permissions and CDN tokens are scoped to app + depot + host.
    private suspend fun source(appId: UInt, depotId: UInt): DepotSource {
        val key = appId to depotId
        depots[key]?.let { return it }
        val servers = contentServers ?: loadContentServers().also {
            require(it.isNotEmpty()) { "No CDN servers available for SteamPipe" }
            contentServers = it
        }
        val pool = cdnTransport.buildServerPool(appId, servers)
        require(pool.downloadServers.isNotEmpty()) { "No CDN download servers available for app=$appId" }
        return DepotSource(appId, depotId, pool).also { depots[key] = it }
    }

    private inner class DepotSource(
        private val appId: UInt,
        private val depotId: UInt,
        pool: SteamCdnServerPool,
    ) {
        val nodes = SteamDepotCdnPool(cdnTransport.rankServers(pool.downloadServers))
        private val proxy = pool.proxyServer
        private val tokens = SteamCdnAuthTokenCache()

        suspend fun request(server: CdnServer, path: String, expectedLength: Long? = null): ByteArray =
            cdnTransport.requestBytes(
                server = server,
                path = path,
                query = tokens.cached(server.host),
                proxyServer = proxy,
                expectedLength = expectedLength,
                resolveRejectedAuthToken = { host, rejected ->
                    tokens.resolve(host, rejected) { contentClient.getCdnAuthToken(appId, depotId, it) }
                },
            )
    }

    suspend fun loadManifest(
        request: SteamDepotManifestRequest,
        waitIfPaused: suspend () -> Unit = {},
    ): PreparedDepotManifest = withContext(Dispatchers.IO) {
        withCancellationPolling(waitIfPaused) { downloadManifest(request, waitIfPaused) }
    }

    suspend fun download(
        request: SteamDepotDirectoryDownloadRequest,
        emitProgress: suspend (SteamDepotDirectoryDownloadProgress) -> Unit,
        waitIfPaused: suspend () -> Unit = {},
    ): List<File> = withContext(Dispatchers.IO) {
        withCancellationPolling(waitIfPaused) {
            val prepared = request.preparedManifest?.also { requirePreparedManifestMatches(request, it) }
                ?: downloadManifest(
                    SteamDepotManifestRequest(request.appId, request.depotId, request.manifestId, request.branch, request.depotKey),
                    waitIfPaused,
                )
            val source = source(request.appId, request.depotId)
            val files = prepared.regularFiles()
                .asSequence()
                .filter(request.includePredicate)
                .sortedBy { it.path.lowercase(Locale.ROOT) }
                .toList()
            downloadFiles(request.outputRoot, files, request.maxConcurrentChunks, emitProgress, waitIfPaused) { chunk ->
                val path = "depot/${request.depotId}/chunk/${chunk.idHex}"
                source.nodes.fetchChunk(
                    expectedBytes = chunk.compressedLength,
                    waitIfPaused = waitIfPaused,
                    request = { server -> source.request(server, path, chunk.compressedLength.toLong().takeIf { it > 0L }) },
                    process = { raw -> ChunkProcessor.process(raw, chunk, request.depotKey) },
                )
            }
        }
    }

    private suspend fun downloadManifest(
        request: SteamDepotManifestRequest,
        waitIfPaused: suspend () -> Unit,
    ): PreparedDepotManifest {
        val (appId, depotId, manifestId, branch, depotKey) = request
        val code = contentClient.getManifestRequestCode(appId, depotId, manifestId, branch)
        if (code == 0uL) {
            throw WorkshopDownloadException("Steam returned no manifest request code for depot=$depotId manifest=$manifestId")
        }
        waitIfPaused()
        val source = source(appId, depotId)
        val path = "depot/$depotId/manifest/$manifestId/5/$code"
        var lastError: Throwable? = null
        for (server in source.nodes.rankedForManifest()) {
            waitIfPaused()
            try {
                val parsed = DepotManifestParser.parse(unzipSingleEntry(source.request(server, path)))
                if (parsed.depotId != depotId || parsed.manifestId != manifestId) {
                    throw WorkshopDownloadException("Steam returned a different depot/manifest than requested.")
                }
                val manifest = if (parsed.filenamesEncrypted) parsed.decryptFilenames(depotKey) else parsed
                return manifest.toPrepared(appId, branch)
            } catch (error: Throwable) {
                rethrowDepotCancellation(error)
                source.nodes.manifestFailed(server)
                lastError = error
            }
        }
        throw WorkshopDownloadException("Unable to download Steam depot manifest for depot=$depotId manifest=$manifestId branch=$branch", lastError)
    }

    internal suspend fun downloadFiles(
        outputRoot: File,
        files: List<ManifestFile>,
        maxConcurrentChunks: Int,
        emitProgress: suspend (SteamDepotDirectoryDownloadProgress) -> Unit,
        waitIfPaused: suspend () -> Unit,
        fetchChunk: suspend (ManifestChunk) -> ByteArray,
    ): List<File> {
        val totalBytes = files.sumOf { it.size.coerceAtLeast(0L) }
        val outputs = mutableListOf<DepotOutputFile>()
        val chunkGroups = linkedMapOf<String, DepotChunkGroup>()
        val outputWriter = DepotOutputWriter(MAX_OPEN_OUTPUT_FILES)
        var completedDestinationBytes = 0L
        var completedFiles = 0
        var lastVerifiedBytes = 0L
        val verifier by lazy(LazyThreadSafetyMode.NONE) { PartVerifier() }

        try {
            for (manifestFile in files) {
                waitIfPaused()
                if (manifestFile.size < 0L) {
                    throw WorkshopDownloadException("Depot manifest reported a negative file size: ${manifestFile.path}")
                }
                val target = resolveSafeOutputFile(outputRoot, manifestFile.path)
                ensureParentDirectory(target)
                val reusable = isReusableCompleteFile(target, manifestFile, waitIfPaused)
                val part = File(target.parentFile, "${target.name}$PART_FILE_SUFFIX")
                if (reusable) {
                    completedFiles++
                    if (part.exists() && !part.deleteRecursively()) {
                        throw WorkshopDownloadException("Failed to clear stale partial output: ${part.absolutePath}")
                    }
                } else {
                    preparePartFile(target, part)
                }
                val output = DepotOutputFile(manifestFile, target, part, reusable)
                outputs += output

                // Concurrent downloads can leave holes; length is only an upper bound on readable offsets.
                val resumeLength = if (reusable) 0L else part.length()
                val resumeFile = if (resumeLength > 0L) RandomAccessFile(part, "r") else null
                try {
                    for (chunk in manifestFile.chunks.sortedBy(ManifestChunk::offset)) {
                        waitIfPaused()
                        currentCoroutineContext().ensureActive()
                        validateChunkRange(manifestFile, chunk)
                        val group = chunkGroups.getOrPut(chunk.idHex) { DepotChunkGroup(chunk) }
                        requireMatchingChunkDefinition(group.chunk, chunk)
                        val destinationBytes = chunk.uncompressedLength.toLong()
                        if (reusable || (resumeFile != null && chunk.offset <= resumeLength - destinationBytes &&
                                verifier.matches(resumeFile, chunk))) {
                            completedDestinationBytes = saturatingAddDownloadBytes(completedDestinationBytes, destinationBytes)
                            if (completedDestinationBytes - lastVerifiedBytes >= PARTIAL_SYNC_THRESHOLD_BYTES) {
                                lastVerifiedBytes = completedDestinationBytes
                                emitProgress(SteamDepotDirectoryDownloadProgress(
                                    phase = "verify", currentFile = manifestFile.path,
                                    writtenBytes = completedDestinationBytes.coerceAtMost(totalBytes), totalBytes = totalBytes,
                                    completedFiles = completedFiles, totalFiles = files.size,
                                ))
                            }
                        } else {
                            group.destinations += DepotChunkDestination(output, chunk.offset)
                            group.pendingProgressBytes = saturatingAddDownloadBytes(
                                group.pendingProgressBytes,
                                destinationBytes,
                            )
                        }
                    }
                } finally {
                    resumeFile?.close()
                }
            }

            val completedChunkGroups = chunkGroups.values.count { it.destinations.isEmpty() }
            val plannedChunks = chunkGroups.values
                .asSequence()
                .filter { it.destinations.isNotEmpty() }
                .map { group ->
                    PlannedChunk(
                        chunk = group.chunk,
                        destinations = group.destinations.toList(),
                        estimatedBytes = estimatedChunkMemoryBytes(group.chunk),
                        progressBytes = group.pendingProgressBytes,
                    )
                }
                .toList()
            val totalChunks = chunkGroups.size
            var currentFile = ""

            emitProgress(
                SteamDepotDirectoryDownloadProgress(
                    phase = "download",
                    writtenBytes = completedDestinationBytes.coerceAtMost(totalBytes),
                    totalBytes = totalBytes,
                    completedFiles = completedFiles,
                    totalFiles = files.size,
                    completedChunks = completedChunkGroups,
                    totalChunks = totalChunks,
                ),
            )

            if (plannedChunks.isNotEmpty()) {
                val workerCount = maxConcurrentChunks.coerceIn(1, MAX_CONCURRENT_CHUNKS)
                runBoundedChunkPipeline(
                        plannedChunks = plannedChunks,
                        options = BoundedChunkPipelineOptions(
                            workerCount = workerCount,
                            resultBufferCapacity = if (workerCount > 1) 1 else 0,
                            maxEstimatedBytesInFlight = chunkMemoryBudgetBytes(),
                        ),
                        fetch = { plan ->
                            waitIfPaused()
                            try {
                                fetchChunk(plan.chunk)
                            } catch (error: Throwable) {
                                rethrowDepotCancellation(error)
                                throw WorkshopDownloadException(
                                    "Failed to download depot chunk ${plan.chunk.idHex}: ${describeThrowable(error)}",
                                    error,
                                )
                            }
                        },
                        write = { plan, payload ->
                            waitIfPaused()
                            if (payload.size != plan.chunk.uncompressedLength) {
                                throw WorkshopDownloadException(
                                    "Processed depot chunk ${plan.chunk.idHex} has an unexpected length",
                                )
                            }
                            for (destination in plan.destinations) {
                                outputWriter.write(destination, payload)
                                currentFile = destination.output.manifestFile.path
                            }
                        },
                        onProgress = { progress ->
                            emitProgress(
                                SteamDepotDirectoryDownloadProgress(
                                    phase = "download",
                                    currentFile = currentFile,
                                    writtenBytes = saturatingAddDownloadBytes(
                                        completedDestinationBytes,
                                        progress.completedBytes,
                                    ).coerceAtMost(totalBytes),
                                    totalBytes = totalBytes,
                                    completedFiles = completedFiles,
                                    totalFiles = files.size,
                                    completedChunks = completedChunkGroups + progress.completedChunks,
                                    totalChunks = totalChunks,
                                ),
                            )
                        },
                    )
            }

            outputWriter.syncAndClose()

            for (output in outputs) {
                if (output.reused) continue
                waitIfPaused()
                RandomAccessFile(output.part, "rw").use { completedFile ->
                    completedFile.setLength(output.manifestFile.size)
                    completedFile.fd.sync()
                }
                when (val validation = WorkshopFileIntegrityVerifier.assessCancellable(
                    output.part,
                    output.manifestFile,
                    waitIfPaused,
                )) {
                    AssembledFileValidation.Verified -> Unit

                    is AssembledFileValidation.ChunkVerifiedHashMismatch -> throw WorkshopDownloadException(
                        "Downloaded file SHA-1 mismatch for ${output.manifestFile.path} " +
                            "(expected=${validation.expectedShaHex} actual=${validation.actualShaHex})",
                    )

                    is AssembledFileValidation.Invalid -> throw WorkshopDownloadException(
                        "Downloaded file checksum mismatch for ${output.manifestFile.path} " +
                            "(expected=${validation.expectedShaHex} actual=${validation.actualShaHex})",
                    )
                }
                if (output.target.exists() && !output.target.deleteRecursively()) {
                    throw WorkshopDownloadException("Failed to replace incomplete output: ${output.target.absolutePath}")
                }
                if (!output.part.renameTo(output.target)) {
                    throw WorkshopDownloadException("Failed to finalize downloaded file: ${output.target.absolutePath}")
                }
                completedFiles += 1
                emitProgress(
                    SteamDepotDirectoryDownloadProgress(
                        phase = "download",
                        currentFile = output.manifestFile.path,
                        writtenBytes = totalBytes,
                        totalBytes = totalBytes,
                        completedFiles = completedFiles,
                        totalFiles = files.size,
                        completedChunks = totalChunks,
                        totalChunks = totalChunks,
                    ),
                )
            }

            if (files.isEmpty() || completedFiles == files.size) {
                emitProgress(
                    SteamDepotDirectoryDownloadProgress(
                        phase = "download",
                        writtenBytes = totalBytes,
                        totalBytes = totalBytes,
                        completedFiles = files.size,
                        totalFiles = files.size,
                        completedChunks = totalChunks,
                        totalChunks = totalChunks,
                    ),
                )
            }
            return outputs.map(DepotOutputFile::target)
        } finally {
            outputWriter.closeQuietly()
        }
    }

    private suspend fun loadContentServers(): List<CdnServer> = try {
        contentClient.getServersForSteamPipe()
    } catch (error: Throwable) {
        rethrowDepotCancellation(error)
        directoryClient.loadContentServers()
    }

    private fun requirePreparedManifestMatches(
        request: SteamDepotDirectoryDownloadRequest,
        prepared: PreparedDepotManifest,
    ) {
        if (prepared.appId != request.appId ||
            prepared.depotId != request.depotId ||
            prepared.manifestId != request.manifestId
        ) {
            throw WorkshopDownloadException("Prepared manifest identity does not match the requested Steam depot")
        }
    }

    private fun ensureParentDirectory(target: File) {
        val parent = target.parentFile ?: return
        if (!parent.isDirectory && !parent.mkdirs()) {
            throw WorkshopDownloadException("Failed to create output directory: ${parent.absolutePath}")
        }
    }

    private suspend fun isReusableCompleteFile(
        target: File,
        manifestFile: ManifestFile,
        waitIfPaused: suspend () -> Unit,
    ): Boolean {
        if (!target.isFile || target.length() != manifestFile.size || manifestFile.shaContent.isEmpty()) return false
        return WorkshopFileIntegrityVerifier.assessCancellable(
            target,
            manifestFile,
            waitIfPaused,
        ) is AssembledFileValidation.Verified
    }

    private fun preparePartFile(target: File, part: File) {
        if (part.isDirectory && !part.deleteRecursively()) {
            throw WorkshopDownloadException("Failed to replace invalid partial directory: ${part.absolutePath}")
        }
        if (!target.exists()) return
        // A cancelled install may have patched only a few chunks of an otherwise complete file.
        if (target.isFile && part.length() == 0L) {
            if (!target.renameTo(part)) throw WorkshopDownloadException("Failed to recover output: ${target.absolutePath}")
        } else if (!target.deleteRecursively()) {
            throw WorkshopDownloadException("Failed to clear incomplete output: ${target.absolutePath}")
        }
    }

    private class PartVerifier {
        private val buffer = ByteArray(64 * 1024)
        private val checksum = Adler32()

        fun matches(file: RandomAccessFile, chunk: ManifestChunk): Boolean {
            checksum.reset()
            file.seek(chunk.offset)
            var remaining = chunk.uncompressedLength
            while (remaining > 0) {
                val count = file.read(buffer, 0, minOf(buffer.size, remaining))
                if (count < 0) return false
                checksum.update(buffer, 0, count)
                remaining -= count
            }
            return checksum.steamValue(chunk.uncompressedLength.toLong()) == chunk.checksum
        }
    }

    private fun validateChunkRange(manifestFile: ManifestFile, chunk: ManifestChunk) {
        val length = chunk.uncompressedLength.toLong()
        if (chunk.offset < 0L || length < 0L || chunk.offset > manifestFile.size - length) {
            throw WorkshopDownloadException(
                "Depot chunk ${chunk.idHex} is outside file bounds for ${manifestFile.path}",
            )
        }
        if (chunk.compressedLength < 0) {
            throw WorkshopDownloadException("Depot chunk ${chunk.idHex} reported a negative compressed length")
        }
    }

    private fun requireMatchingChunkDefinition(expected: ManifestChunk, actual: ManifestChunk) {
        if (!expected.id.contentEquals(actual.id) ||
            expected.checksum != actual.checksum ||
            expected.compressedLength != actual.compressedLength ||
            expected.uncompressedLength != actual.uncompressedLength
        ) {
            throw WorkshopDownloadException("Conflicting depot metadata for chunk ${actual.idHex}")
        }
    }

    private fun estimatedChunkMemoryBytes(chunk: ManifestChunk): Long {
        val compressed = chunk.compressedLength.coerceAtLeast(0).toLong()
        val uncompressed = chunk.uncompressedLength.coerceAtLeast(0).toLong()
        return (compressed + uncompressed) * CHUNK_MEMORY_ESTIMATE_MULTIPLIER
    }

    private fun chunkMemoryBudgetBytes(): Long {
        val adaptive = Runtime.getRuntime().maxMemory() / CHUNK_MEMORY_HEAP_DIVISOR
        return adaptive.coerceIn(MIN_CHUNK_MEMORY_BUDGET_BYTES, MAX_CHUNK_MEMORY_BUDGET_BYTES)
    }

    private suspend fun <T> withCancellationPolling(
        waitIfPaused: suspend () -> Unit,
        block: suspend () -> T,
    ): T = coroutineScope {
        waitIfPaused()
        val monitor = launch {
            while (isActive) {
                delay(CANCELLATION_POLL_MILLIS)
                waitIfPaused()
            }
        }
        try {
            block()
        } finally {
            monitor.cancel()
        }
    }

    private fun saturatingAddDownloadBytes(left: Long, right: Long): Long =
        if (right > 0L && left > Long.MAX_VALUE - right) Long.MAX_VALUE else left + right

    private class DepotOutputFile(
        val manifestFile: ManifestFile,
        val target: File,
        val part: File,
        val reused: Boolean,
    )

    private class DepotChunkGroup(
        val chunk: ManifestChunk,
        val destinations: MutableList<DepotChunkDestination> = mutableListOf(),
        var pendingProgressBytes: Long = 0L,
    )

    private data class DepotChunkDestination(
        val output: DepotOutputFile,
        val offset: Long,
    )

    private class DepotOutputWriter(
        private val maxOpenFiles: Int,
    ) {
        private val openFiles = LinkedHashMap<File, RandomAccessFile>(maxOpenFiles, 0.75f, true)

        private var unsyncedBytes = 0L

        fun write(destination: DepotChunkDestination, payload: ByteArray) {
            val target = destination.output.part
            val output = openFiles[target] ?: RandomAccessFile(target, "rw").also { opened ->
                openFiles[target] = opened
                evictIfNeeded()
            }
            output.seek(destination.offset)
            output.write(payload)
            unsyncedBytes += payload.size
            if (unsyncedBytes >= PARTIAL_SYNC_THRESHOLD_BYTES) {
                syncOpenFiles()
            }
        }

        fun syncAndClose() {
            var firstError: IOException? = null
            try {
                syncOpenFiles()
            } catch (error: IOException) {
                firstError = error
            }
            for (output in openFiles.values) {
                try {
                    output.close()
                } catch (error: IOException) {
                    if (firstError == null) firstError = error
                }
            }
            openFiles.clear()
            firstError?.let { throw it }
        }

        fun closeQuietly() {
            openFiles.values.forEach { output ->
                runCatching { output.fd.sync() }
                runCatching { output.close() }
            }
            openFiles.clear()
            unsyncedBytes = 0L
        }

        private fun syncOpenFiles() {
            openFiles.values.forEach { output -> output.fd.sync() }
            unsyncedBytes = 0L
        }

        private fun evictIfNeeded() {
            while (openFiles.size > maxOpenFiles) {
                val iterator = openFiles.entries.iterator()
                val eldest = iterator.next()
                eldest.value.fd.sync()
                eldest.value.close()
                iterator.remove()
            }
        }
    }

    private fun DepotManifest.toPrepared(appId: UInt, branch: String): PreparedDepotManifest = PreparedDepotManifest(
        appId = appId,
        depotId = depotId,
        manifestId = manifestId,
        branch = branch,
        createdAtEpochSeconds = createdAt.epochSecond,
        files = files,
    )

    private fun unzipSingleEntry(zipBytes: ByteArray): ByteArray {
        ZipInputStream(ByteArrayInputStream(zipBytes)).use { zip ->
            zip.nextEntry ?: throw WorkshopDownloadException("Zip payload was empty")
            val output = ByteArrayOutputStream()
            zip.copyTo(output)
            zip.closeEntry()
            return output.toByteArray()
        }
    }

    private fun resolveSafeOutputFile(root: File, rawPath: String): File {
        val normalized = rawPath.replace('\\', '/').trim().trimStart('/')
        if (normalized.isBlank() || normalized == "." || normalized == ".." || normalized.contains(':')) {
            throw WorkshopDownloadException("Blocked invalid depot path: $rawPath")
        }
        val segments = normalized.split('/')
        if (segments.any { it.isBlank() || it == "." || it == ".." }) {
            throw WorkshopDownloadException("Blocked invalid depot path: $rawPath")
        }
        val output = File(root, segments.joinToString(File.separator))
        try {
            val rootPath = root.canonicalPath
            val outputPath = output.canonicalPath
            if (outputPath != rootPath && !outputPath.startsWith(rootPath + File.separator)) {
                throw WorkshopDownloadException("Blocked depot path outside output root: $rawPath")
            }
        } catch (error: IOException) {
            throw WorkshopDownloadException("Unable to validate depot path: $rawPath", error)
        }
        return output
    }

    private fun describeThrowable(error: Throwable?): String {
        if (error == null) {
            return "unknown error"
        }
        val seen = LinkedHashSet<String>()
        var current: Throwable? = error
        while (current != null && seen.size < 6) {
            val text = buildString {
                append(current!!::class.java.simpleName)
                current!!.message?.trim()?.takeIf(String::isNotBlank)?.let { message ->
                    append(": ")
                    append(message)
                }
            }
            seen += text
            val next = current.cause
            if (next == current) {
                break
            }
            current = next
        }
        return seen.joinToString(" <- ")
    }

    private companion object {
        private const val MAX_CONCURRENT_CHUNKS = 8
        private const val MAX_OPEN_OUTPUT_FILES = 8
        private const val CANCELLATION_POLL_MILLIS = 150L
        private const val CHUNK_MEMORY_HEAP_DIVISOR = 12L
        private const val CHUNK_MEMORY_ESTIMATE_MULTIPLIER = 2L
        private const val MIN_CHUNK_MEMORY_BUDGET_BYTES = 16L * 1024L * 1024L
        private const val MAX_CHUNK_MEMORY_BUDGET_BYTES = 64L * 1024L * 1024L
        private const val PART_FILE_SUFFIX = ".steam.part"
        private const val PARTIAL_SYNC_THRESHOLD_BYTES = 16L * 1024L * 1024L
    }
}
