package top.apricityx.workshop.workshop

import top.apricityx.workshop.steam.protocol.CdnServer
import top.apricityx.workshop.steam.protocol.OkHttpSteamCmSession
import top.apricityx.workshop.steam.protocol.SteamCmSession
import top.apricityx.workshop.steam.protocol.SteamContentClient
import top.apricityx.workshop.steam.protocol.SteamDirectoryClient
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.yield
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.util.zip.ZipInputStream

class UgcWorkshopDownloader(
    private val client: OkHttpClient,
    private val directoryClient: SteamDirectoryClient,
    private val maxConcurrentChunks: Int = DEFAULT_MAX_CONCURRENT_CHUNKS,
    private val sessionFactory: () -> SteamCmSession = { OkHttpSteamCmSession(client) },
    private val sessionConnector: suspend (SteamCmSession, List<top.apricityx.workshop.steam.protocol.CmServer>) -> top.apricityx.workshop.steam.protocol.SessionContext =
        { session, servers -> session.connectAnonymous(servers) },
    private val allowPublicCdnFallbackOnSessionFailure: Boolean = true,
) {
    suspend fun download(
        request: WorkshopDownloadRequest,
        item: ResolvedWorkshopItem.UgcManifestItem,
        emit: suspend (DownloadEvent) -> Unit,
        log: suspend (String) -> Unit,
    ) = withContext(Dispatchers.IO) {
        val cdnTransport = SteamCdnTransport.shared(client)
        sessionFactory().use { session ->
            // A failed session would otherwise reconnect independently for the manifest code,
            // content directory, depot key and every rejected CDN request.
            val contentClient = try {
                val connected = sessionConnector(session, directoryClient.loadServers())
                log("Connected to Steam CM cell=${connected.cellId}")
                SteamContentClient(session, directoryClient)
            } catch (error: Exception) {
                error.throwIfCancellation()
                if (!allowPublicCdnFallbackOnSessionFailure) throw error
                log("Steam CM unavailable; trying public CDN (${error.javaClass.simpleName})")
                null
            }

            val manifestRequestCode = if (contentClient == null) 0uL else runCatching {
                contentClient.getManifestRequestCode(
                    appId = request.appId,
                    depotId = item.depotId,
                    manifestId = item.manifestId,
                    branch = request.branch,
                )
            }.getOrElse {
                it.throwIfCancellation()
                log("Manifest request code unavailable for branch=${request.branch}, retrying without request code: ${it.message}")
                0uL
            }

            val contentServers = contentClient?.getServersForSteamPipe() ?: directoryClient.loadContentServers()

            require(contentServers.isNotEmpty()) { "No CDN servers available for SteamPipe" }
            log("Loaded ${contentServers.size} SteamPipe content servers")
            val serverPool = cdnTransport.buildServerPool(request.appId, contentServers)
            require(serverPool.downloadServers.isNotEmpty()) { "No CDN download servers available for app=${request.appId}" }
            val downloadServers = cdnTransport.rankServers(
                serverPool.downloadServers.distinctBy(::physicalServerKey),
            )
            log(
                "Selected ${serverPool.downloadServers.size} weighted CDN entries " +
                    "from ${downloadServers.size} physical servers",
            )
            serverPool.proxyServer?.let { proxy ->
                log("Detected CDN proxy host=${proxy.host} template=${proxy.proxyRequestPathTemplate ?: "(none)"}")
            }
            val cdnAuthTokenCache = SteamCdnAuthTokenCache()

            val depotKey = if (contentClient == null) null else runCatching {
                session.requestDepotDecryptionKey(
                    appId = request.appId,
                    depotId = item.depotId,
                )
            }.onSuccess {
                log("Loaded depot key for depot=${item.depotId}")
            }.onFailure {
                it.throwIfCancellation()
                log("Depot key request failed for depot=${item.depotId}: ${it.message}")
            }.getOrNull()

            downloadAuthorized(
                request = request,
                item = item,
                servers = downloadServers,
                depotKey = depotKey,
                manifestRequestCode = manifestRequestCode,
                serverRanker = cdnTransport::rankServers,
                fetchBytes = { server, path, expectedLength ->
                    requestBytes(
                        server,
                        serverPool.proxyServer,
                        path,
                        request.appId,
                        item.depotId,
                        contentClient,
                        cdnTransport,
                        cdnAuthTokenCache,
                        expectedLength,
                    )
                },
                emit = emit,
                log = log,
            )
        }
    }

    internal suspend fun downloadAuthorized(
        request: WorkshopDownloadRequest,
        item: ResolvedWorkshopItem.UgcManifestItem,
        servers: List<CdnServer>,
        depotKey: ByteArray?,
        manifestRequestCode: ULong,
        serverRanker: (List<CdnServer>) -> List<CdnServer> = { it },
        fetchBytes: suspend (CdnServer, String, Long?) -> ByteArray,
        emit: suspend (DownloadEvent) -> Unit,
        log: suspend (String) -> Unit,
    ) = withContext(Dispatchers.IO) {
        val manifest = downloadManifest(item, servers, manifestRequestCode, serverRanker, fetchBytes, log)
        require(manifest.depotId == item.depotId && manifest.manifestId == item.manifestId) {
            "Steam manifest identity does not match the requested content"
        }
        val preparedManifest = when {
            !manifest.filenamesEncrypted -> manifest
            request.useSupplyStation -> manifest.decryptFilenames(requireNotNull(depotKey) { "Encrypted manifest requires a depot key" })
            depotKey != null -> runCatching { manifest.decryptFilenames(depotKey) }.getOrElse {
                it.throwIfCancellation()
                log("Manifest filename decryption failed; continuing with encoded names: ${it.message}")
                manifest
            }
            else -> {
                log("Manifest filenames are encrypted but depot key is unavailable; continuing with encoded names")
                manifest
            }
        }
        emit(DownloadEvent.StateChanged(DownloadState.Downloading))
        val chunks = preparedManifest.uniqueChunks()
        val totalBytes = chunks.sumOf { it.uncompressedLength.toLong() }
        val totalFiles = preparedManifest.files.count {
            it.linkTarget.isNullOrBlank() && !preparedManifest.requiresDirectory(it)
        }
        log("Manifest ${preparedManifest.manifestId} contains ${preparedManifest.files.size} files and ${chunks.size} unique chunks")
        emit(DownloadEvent.Progress(0L, totalBytes, 0, chunks.size, 0, totalFiles))
        val stageDir = File(request.outputDir, ".chunks").apply { mkdirs() }
        cacheChunks(
            depotId = item.depotId,
            contentServers = servers,
            serverRanker = serverRanker,
            fetchBytes = fetchBytes,
            chunks = chunks,
            stageDir = stageDir,
            depotKey = depotKey,
            totalFiles = totalFiles,
            emit = emit,
            log = log,
        )
        pruneObsoleteFiles(request.outputDir, preparedManifest)
        assembleFiles(preparedManifest, request.outputDir, stageDir, totalBytes, chunks.size, totalFiles, emit, log)
    }

    // A station refresh can replace every CDN origin, including the one we were trying.
    // Re-rank once per pass, keeping decoding/verification inside the per-server attempt.
    private inline fun tryServers(
        servers: List<CdnServer>,
        rank: (List<CdnServer>) -> List<CdnServer>,
        failure: (CdnServer, Throwable) -> Unit,
        attempt: (CdnServer) -> Nothing,
    ): Throwable? {
        var lastError: Throwable? = null
        var refreshed = false
        retry@ while (true) {
            for (server in rank(servers)) {
                try {
                    attempt(server) // Returns from the caller on success.
                } catch (error: Throwable) {
                    error.throwIfCancellation()
                    // A failed descriptor renewal invalidates the entire set, not one origin.
                    if (error is StationRequestFailure && error.stage == StationRequestFailure.Stage.Descriptor) throw error
                    if (!refreshed && error is StationEndpointsChanged) {
                        refreshed = true
                        continue@retry
                    }
                    lastError = error
                    failure(server, error)
                }
            }
            return lastError
        }
    }

    private suspend fun downloadManifest(
        item: ResolvedWorkshopItem.UgcManifestItem,
        contentServers: List<CdnServer>,
        manifestRequestCode: ULong,
        serverRanker: (List<CdnServer>) -> List<CdnServer>,
        fetchBytes: suspend (CdnServer, String, Long?) -> ByteArray,
        log: suspend (String) -> Unit,
    ): DepotManifest {
        val path = buildString {
            append("depot/${item.depotId}/manifest/${item.manifestId}/5")
            if (manifestRequestCode > 0uL) append("/$manifestRequestCode")
        }
        val lastError = tryServers(contentServers, serverRanker, failure = { server, error ->
            log("Manifest download failed from ${server.host}: ${error.transferFailureDetail()}")
        }) { server ->
            log("Trying manifest download from ${server.host}")
            val bytes = fetchBytes(server, path, null)
            return DepotManifestParser.parse(unzipSingleEntry(bytes))
        }
        throw WorkshopDownloadException("Unable to download UGC manifest", lastError)
    }

    private suspend fun cacheChunks(
        depotId: UInt,
        contentServers: List<CdnServer>,
        serverRanker: (List<CdnServer>) -> List<CdnServer>,
        fetchBytes: suspend (CdnServer, String, Long?) -> ByteArray,
        chunks: List<ManifestChunk>,
        stageDir: File,
        depotKey: ByteArray?,
        totalFiles: Int,
        emit: suspend (DownloadEvent) -> Unit,
        log: suspend (String) -> Unit,
    ) {
        if (chunks.isEmpty()) {
            return
        }
        val totalChunks = chunks.size
        val totalBytes = chunks.sumOf { it.uncompressedLength.toLong() }
        var cachedBytes = 0L
        var cachedChunks = 0
        val plans = ArrayList<PlannedChunk<ManifestChunk, File>>(chunks.size)
        for (chunk in chunks) {
            currentCoroutineContext().ensureActive()
            val stageFile = File(stageDir, "${chunk.idHex}.chunk")
            if (stageFile.isFile && validateChunkFile(stageFile, chunk)) {
                cachedBytes += stageFile.length()
                cachedChunks++
            } else {
                if (stageFile.exists() && !stageFile.delete()) {
                    throw WorkshopDownloadException("Unable to remove invalid cached chunk: ${stageFile.absolutePath}")
                }
                plans += PlannedChunk(
                    chunk = chunk,
                    destinations = listOf(stageFile),
                    estimatedBytes = estimatedChunkMemoryBytes(chunk),
                    progressBytes = chunk.uncompressedLength.toLong(),
                )
            }
        }
        emit(
            DownloadEvent.Progress(
                writtenBytes = cachedBytes.coerceAtMost(totalBytes),
                totalBytes = totalBytes,
                completedChunks = cachedChunks,
                totalChunks = totalChunks,
                completedFiles = 0,
                totalFiles = totalFiles,
            ),
        )
        if (plans.isEmpty()) {
            return
        }

        runBoundedChunkPipeline(
            plannedChunks = plans,
            options = BoundedChunkPipelineOptions(
                workerCount = maxConcurrentChunks.coerceIn(1, minOf(MAX_CONCURRENT_CHUNKS, plans.size)),
                resultBufferCapacity = if (maxConcurrentChunks > 1) 1 else 0,
                maxEstimatedBytesInFlight = chunkMemoryBudgetBytes(),
            ),
            fetch = { plan ->
                downloadChunkWithRetries(
                    depotId = depotId,
                    contentServers = contentServers,
                    serverRanker = serverRanker,
                    fetchBytes = fetchBytes,
                    chunk = plan.chunk,
                    depotKey = depotKey,
                    log = log,
                )
            },
            write = { plan, payload ->
                if (payload.size != plan.chunk.uncompressedLength) {
                    throw WorkshopDownloadException("Processed UGC chunk ${plan.chunk.idHex} has an unexpected length")
                }
                writeAtomically(plan.destinations.single(), payload)
            },
            onProgress = { progress ->
                emit(
                    DownloadEvent.Progress(
                        writtenBytes = (cachedBytes + progress.completedBytes).coerceAtMost(totalBytes),
                        totalBytes = totalBytes,
                        completedChunks = cachedChunks + progress.completedChunks,
                        totalChunks = totalChunks,
                        completedFiles = 0,
                        totalFiles = totalFiles,
                    ),
                )
            },
        )
    }

    private fun estimatedChunkMemoryBytes(chunk: ManifestChunk): Long {
        val compressed = chunk.compressedLength.coerceAtLeast(0).toLong()
        val uncompressed = chunk.uncompressedLength.coerceAtLeast(0).toLong()
        return (compressed + uncompressed) * CHUNK_MEMORY_ESTIMATE_MULTIPLIER
    }

    private fun chunkMemoryBudgetBytes(): Long =
        (Runtime.getRuntime().maxMemory() / CHUNK_MEMORY_HEAP_DIVISOR)
            .coerceIn(MIN_CHUNK_MEMORY_BUDGET_BYTES, MAX_CHUNK_MEMORY_BUDGET_BYTES)

    private suspend fun downloadChunkWithRetries(
        depotId: UInt,
        contentServers: List<CdnServer>,
        serverRanker: (List<CdnServer>) -> List<CdnServer>,
        fetchBytes: suspend (CdnServer, String, Long?) -> ByteArray,
        chunk: ManifestChunk,
        depotKey: ByteArray?,
        log: suspend (String) -> Unit,
    ): ByteArray {
        var lastError: Throwable? = null

        val path = "depot/$depotId/chunk/${chunk.idHex}"
        val length = chunk.compressedLength.toLong().takeIf { it > 0L }
        for (attempt in 1..MAX_CHUNK_DOWNLOAD_ATTEMPTS) {
            lastError = tryServers(contentServers, serverRanker, failure = { server, error ->
                log("Chunk ${chunk.idHex} failed from ${server.host}: ${error.transferFailureDetail()}")
            }) { server ->
                val raw = fetchBytes(server, path, length)
                return ChunkProcessor.process(raw, chunk, depotKey)
            }

            if (attempt < MAX_CHUNK_DOWNLOAD_ATTEMPTS) {
                log("Retrying chunk ${chunk.idHex} (${attempt + 1}/$MAX_CHUNK_DOWNLOAD_ATTEMPTS)")
                delay(CHUNK_RETRY_DELAY_MILLIS * attempt)
            }
        }

        throw WorkshopDownloadException("Failed to download chunk ${chunk.idHex}", lastError)
    }

    private fun pruneObsoleteFiles(outputDir: File, manifest: DepotManifest) {
        val expectedFiles = manifest.files
            .asSequence()
            .filter { it.linkTarget.isNullOrBlank() && !manifest.requiresDirectory(it) }
            .map { it.path.replace('\\', '/').trim().trimStart('/') }
            .filter(String::isNotBlank)
            .toSet()
        val preserved = setOf("metadata.json", "download.log", ".download_identity")
        outputDir.walkBottomUp().forEach { candidate ->
            if (candidate == outputDir) return@forEach
            val relative = candidate.toRelativeString(outputDir).replace(File.separatorChar, '/')
            if (relative == ".chunks" || relative.startsWith(".chunks/")) return@forEach
            if (relative in preserved) return@forEach
            if (candidate.isFile) {
                if (relative !in expectedFiles && !candidate.delete()) {
                    throw WorkshopDownloadException("Unable to remove obsolete Workshop file: ${candidate.absolutePath}")
                }
            } else if (candidate.isDirectory && candidate.listFiles().orEmpty().isEmpty()) {
                candidate.delete()
            }
        }
    }

    private suspend fun assembleFiles(
        manifest: DepotManifest,
        outputDir: File,
        stageDir: File,
        totalBytes: Long,
        totalChunks: Int,
        totalFiles: Int,
        emit: suspend (DownloadEvent) -> Unit,
        log: suspend (String) -> Unit,
    ) {
        var completedFiles = 0
        val progress = CoalescedProgressEmitter(
            totalBytes = totalBytes,
            totalChunks = totalChunks,
            totalFiles = totalFiles,
            eventSink = emit,
        )
        manifest.files.forEach { file ->
            if (!file.linkTarget.isNullOrBlank()) {
                log("Skipping symlink-like manifest entry ${file.path} -> ${file.linkTarget}")
                return@forEach
            }

            val preparedEntry = WorkshopOutputPathManager.prepare(
                outputDir = outputDir,
                manifest = manifest,
                file = file,
            )
            if (preparedEntry is PreparedManifestEntry.DirectoryEntry) {
                log("Created directory entry ${file.path}")
                return@forEach
            }
            val target = (preparedEntry as PreparedManifestEntry.FileEntry).target

            val existingValidation = target
                .takeIf { it.exists() && it.length() == file.size }
                ?.let { WorkshopFileIntegrityVerifier.assess(it, file) }
            val reuse = existingValidation != null && existingValidation !is AssembledFileValidation.Invalid
            if (existingValidation is AssembledFileValidation.ChunkVerifiedHashMismatch) {
                log(
                    "Reusing ${file.path} despite SHA-1 mismatch because all chunk ranges validated " +
                        "expected=${existingValidation.expectedShaHex} actual=${existingValidation.actualShaHex}",
                )
            }
            if (!reuse) {
                RandomAccessFile(target, "rw").use { output ->
                    output.setLength(file.size)
                    file.chunks.forEach { chunk ->
                        val chunkFile = File(stageDir, "${chunk.idHex}.chunk")
                        output.seek(chunk.offset)
                        chunkFile.inputStream().buffered(IO_BUFFER_SIZE).use { input ->
                            val buffer = ByteArray(IO_BUFFER_SIZE)
                            var bytesSinceYield = 0L
                            while (true) {
                                val read = input.read(buffer)
                                if (read == -1) {
                                    break
                                }
                                output.write(buffer, 0, read)
                                bytesSinceYield += read
                                if (bytesSinceYield >= IO_YIELD_BYTES) {
                                    yield()
                                    bytesSinceYield = 0L
                                }
                            }
                        }
                    }
                }

                when (val validation = WorkshopFileIntegrityVerifier.assess(target, file)) {
                    AssembledFileValidation.Verified -> Unit

                    is AssembledFileValidation.ChunkVerifiedHashMismatch -> {
                        log(
                            "Assembled ${file.path} with valid chunk coverage, but manifest SHA-1 differed; " +
                                "continuing expected=${validation.expectedShaHex} actual=${validation.actualShaHex}",
                        )
                    }

                    is AssembledFileValidation.Invalid -> {
                        throw WorkshopDownloadException(
                            "Assembled file checksum mismatch for ${file.path} " +
                                "(expected=${validation.expectedShaHex} actual=${validation.actualShaHex} " +
                                "exactChunkCoverage=${validation.exactChunkCoverage} " +
                                "chunkChecksumsValid=${validation.chunkChecksumsValid})",
                        )
                    }
                }
            }

            completedFiles += 1
            progress.emit(
                writtenBytes = totalBytes,
                completedChunks = totalChunks,
                completedFiles = completedFiles,
                force = completedFiles >= totalFiles,
            )
        }
    }

    private suspend fun requestBytes(
        server: CdnServer,
        proxyServer: CdnServer?,
        path: String,
        appId: UInt,
        depotId: UInt,
        contentClient: SteamContentClient?,
        cdnTransport: SteamCdnTransport,
        cdnAuthTokenCache: SteamCdnAuthTokenCache,
        expectedLength: Long? = null,
    ): ByteArray {
        if (contentClient == null) {
            return cdnTransport.requestBytes(server, path, null, proxyServer, expectedLength = expectedLength)
        }
        return cdnTransport.requestBytes(
            server = server,
            path = path,
            query = cdnAuthTokenCache.cached(server.host),
            proxyServer = proxyServer,
            expectedLength = expectedLength,
            resolveAuthToken = { host ->
                cdnAuthTokenCache.resolve(host) { tokenHost ->
                    contentClient.getCdnAuthToken(appId, depotId, tokenHost)
                }
            },
            resolveRejectedAuthToken = { host, rejectedToken ->
                cdnAuthTokenCache.resolve(host, rejectedToken) { tokenHost ->
                    contentClient.getCdnAuthToken(appId, depotId, tokenHost)
                }
            },
        )
    }

    private fun unzipSingleEntry(zipBytes: ByteArray): ByteArray {
        ZipInputStream(ByteArrayInputStream(zipBytes)).use { zip ->
            val entry = zip.nextEntry ?: throw WorkshopDownloadException("Zip payload was empty")
            val output = ByteArrayOutputStream()
            zip.copyTo(output)
            zip.closeEntry()
            return output.toByteArray()
        }
    }

    private fun validateChunkFile(file: File, chunk: ManifestChunk): Boolean {
        if (!file.isFile || file.length() != chunk.uncompressedLength.toLong()) {
            return false
        }
        file.inputStream().buffered().use { input ->
            val checksum = steamAdler32(input)
            return checksum == chunk.checksum
        }
    }

    private suspend fun writeAtomically(target: File, bytes: ByteArray) {
        val temp = File(target.parentFile, "${target.name}.tmp")
        temp.outputStream().buffered(IO_BUFFER_SIZE).use { output ->
            var offset = 0
            var bytesSinceYield = 0L
            while (offset < bytes.size) {
                val count = minOf(IO_BUFFER_SIZE, bytes.size - offset)
                output.write(bytes, offset, count)
                offset += count
                bytesSinceYield += count
                if (bytesSinceYield >= IO_YIELD_BYTES) {
                    yield()
                    bytesSinceYield = 0L
                }
            }
        }
        if (!temp.renameTo(target)) {
            temp.copyTo(target, overwrite = true)
            temp.delete()
        }
    }

    private fun physicalServerKey(server: CdnServer): String =
        server.host.trim().lowercase(Locale.ROOT)

    private fun Throwable.throwIfCancellation() {
        when (this) {
            is Error -> throw this
            is CancellationException -> throw this
            is InterruptedException -> {
                Thread.currentThread().interrupt()
                throw this
            }
        }
    }

    private class CoalescedProgressEmitter(
        private val totalBytes: Long,
        private val totalChunks: Int,
        private val totalFiles: Int,
        private val eventSink: suspend (DownloadEvent) -> Unit,
    ) {
        private val mutex = Mutex()
        private var lastEmittedAtMs = 0L
        private var lastWrittenBytes = -1L
        private var lastCompletedChunks = -1
        private var lastCompletedFiles = -1

        suspend fun emit(
            writtenBytes: Long,
            completedChunks: Int,
            completedFiles: Int,
            force: Boolean = false,
        ) {
            val event = mutex.withLock {
                val now = System.currentTimeMillis()
                val byteDelta = if (lastWrittenBytes < 0L) Long.MAX_VALUE else (writtenBytes - lastWrittenBytes).coerceAtLeast(0L)
                val chunkDelta = completedChunks - lastCompletedChunks
                val fileDelta = completedFiles - lastCompletedFiles
                val shouldEmit = force ||
                    byteDelta >= PROGRESS_EMIT_BYTES ||
                    chunkDelta >= PROGRESS_EMIT_CHUNKS ||
                    fileDelta >= PROGRESS_EMIT_FILES ||
                    now - lastEmittedAtMs >= PROGRESS_EMIT_INTERVAL_MS
                if (!shouldEmit) {
                    null
                } else {
                    lastEmittedAtMs = now
                    lastWrittenBytes = writtenBytes
                    lastCompletedChunks = completedChunks
                    lastCompletedFiles = completedFiles
                    DownloadEvent.Progress(
                        writtenBytes = writtenBytes,
                        totalBytes = totalBytes,
                        completedChunks = completedChunks,
                        totalChunks = totalChunks,
                        completedFiles = completedFiles,
                        totalFiles = totalFiles,
                    )
                }
            }
            if (event != null) {
                eventSink(event)
            }
        }
    }

    companion object {
        const val DEFAULT_MAX_CONCURRENT_CHUNKS = 4
        private const val MAX_CHUNK_DOWNLOAD_ATTEMPTS = 3
        private const val CHUNK_RETRY_DELAY_MILLIS = 750L
        private const val MAX_CONCURRENT_CHUNKS = 8
        private const val CHUNK_MEMORY_HEAP_DIVISOR = 12L
        private const val CHUNK_MEMORY_ESTIMATE_MULTIPLIER = 2L
        private const val MIN_CHUNK_MEMORY_BUDGET_BYTES = 16L * 1024L * 1024L
        private const val MAX_CHUNK_MEMORY_BUDGET_BYTES = 64L * 1024L * 1024L
        private const val IO_BUFFER_SIZE = 64 * 1024
        private const val IO_YIELD_BYTES = 1024 * 1024L
        private const val PROGRESS_EMIT_BYTES = 512 * 1024L
        private const val PROGRESS_EMIT_CHUNKS = 4
        private const val PROGRESS_EMIT_FILES = 8
        private const val PROGRESS_EMIT_INTERVAL_MS = 250L
    }
}
