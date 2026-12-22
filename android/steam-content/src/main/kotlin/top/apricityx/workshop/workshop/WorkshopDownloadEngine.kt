package top.apricityx.workshop.workshop

import top.apricityx.workshop.steam.protocol.CmServer
import top.apricityx.workshop.steam.protocol.OkHttpSteamCmSession
import top.apricityx.workshop.steam.protocol.SessionContext
import top.apricityx.workshop.steam.protocol.SteamCmSession
import top.apricityx.workshop.steam.protocol.SteamDirectoryClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import top.apricityx.workshop.steam.protocol.newDefaultOkHttpClient
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.Instant

class WorkshopDownloadEngine(
    private val resolver: PublishedFileResolver,
    private val directDownloader: DirectWorkshopDownloader,
    private val ugcWorkshopDownloader: UgcWorkshopDownloader,
    private val supplyStationClient: SpireSupplyStationClient,
) {
    fun download(
        request: WorkshopDownloadRequest,
        knownDetails: PublishedFileWebApiDetails? = null,
    ): Flow<DownloadEvent> = channelFlow {
        if (!request.outputDir.isDirectory && !request.outputDir.mkdirs() && !request.outputDir.isDirectory) {
            throw WorkshopDownloadException("Unable to create workshop download directory: ${request.outputDir.absolutePath}")
        }
        request.outputDir.setLastModified(System.currentTimeMillis())
        val logFile = File(request.outputDir, "download.log").apply {
            parentFile?.mkdirs()
            writeText("")
        }
        val metadataFile = File(request.outputDir, "metadata.json")
        val completedFiles = linkedMapOf<String, DownloadedFileInfo>()

        suspend fun emitEvent(event: DownloadEvent) {
            if (event is DownloadEvent.FileCompleted) {
                completedFiles[event.file.relativePath] = event.file
            }
            request.outputDir.setLastModified(System.currentTimeMillis())
            send(event)
        }

        suspend fun emitLog(message: String) {
            logFile.appendText("[${Instant.now()}] $message\n")
            send(DownloadEvent.LogAppended(message))
        }

        try {
            send(DownloadEvent.StateChanged(DownloadState.Resolving))
            emitLog("Resolving workshop metadata for app=${request.appId} publishedFileId=${request.publishedFileId} branch=${request.branch}")

            val stationDownload = if (request.useSupplyStation) supplyStationClient.resolve(request) else null
            val resolved = stationDownload?.item
                ?: resolver.resolve(
                    request.appId,
                    request.publishedFileId,
                    request.branch,
                    request.selectedVariant,
                    knownDetails,
                )
            prepareOutputForResolvedItem(request, resolved)
            send(DownloadEvent.Resolved(resolved.resolution))
            metadataFile.writeText(resolved.metadataJson)
            emitLog("Metadata saved to ${metadataFile.name}")

            when (resolved) {
                is ResolvedWorkshopItem.DirectUrlItem -> {
                    send(DownloadEvent.StateChanged(DownloadState.Downloading))
                    emitLog("Using file_url direct download path source=${resolved.resolution.source} fallback=${resolved.resolution.fallbackReason}")
                    directDownloader.download(request, resolved, ::emitEvent, ::emitLog)
                }

                is ResolvedWorkshopItem.UgcManifestItem -> {
                    send(DownloadEvent.StateChanged(DownloadState.Connecting))
                    emitLog(
                        "Using UGC manifest path manifest=${resolved.manifestId} depot=${resolved.depotId} " +
                            "branch=${request.branch} source=${resolved.resolution.source} " +
                            "matched=${resolved.resolution.matchedBranchMin}..${resolved.resolution.matchedBranchMax} " +
                            "fallback=${resolved.resolution.fallbackReason}",
                    )
                    if (stationDownload != null) {
                        stationDownload.downloadUgc(ugcWorkshopDownloader, ::emitEvent, ::emitLog)
                    } else {
                        ugcWorkshopDownloader.download(request, resolved, ::emitEvent, ::emitLog)
                    }
                }
            }

            val files = completedFiles
                .values
                .sortedBy(DownloadedFileInfo::relativePath)
                .ifEmpty { discoverFiles(request.outputDir) }
            send(DownloadEvent.StateChanged(DownloadState.Success))
            emitLog("Download finished with ${files.size} discovered files")
            send(DownloadEvent.Completed(files))
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            val failureMessage = if (request.useSupplyStation &&
                (error is kotlinx.serialization.SerializationException || error.message.orEmpty().contains("://"))) {
                "Invalid supply station response or download address"
            } else error.userVisibleDownloadFailureMessage()
            send(DownloadEvent.LogAppended("Download failed: $failureMessage"))
            send(DownloadEvent.StateChanged(DownloadState.Failed))
            send(DownloadEvent.Failed(failureMessage))
        }
    }

    companion object {
        fun createDefault(
            client: OkHttpClient = newDefaultOkHttpClient(),
            sessionFactory: () -> SteamCmSession = { OkHttpSteamCmSession(client) },
            sessionConnector: suspend (SteamCmSession, List<CmServer>) -> SessionContext = { session, servers ->
                session.connectAnonymous(servers)
            },
            maxConcurrentChunks: Int = UgcWorkshopDownloader.DEFAULT_MAX_CONCURRENT_CHUNKS,
            allowPublicCdnFallbackOnSessionFailure: Boolean = true,
            publishedFileLanguage: String? = null,
            metadataClient: OkHttpClient = client,
        ): WorkshopDownloadEngine {
            val directoryClient = SteamDirectoryClient(metadataClient)
            return WorkshopDownloadEngine(
                resolver = PublishedFileResolver(
                    client = metadataClient,
                    json = Json { ignoreUnknownKeys = true },
                    language = publishedFileLanguage,
                ),
                directDownloader = DirectWorkshopDownloader(client),
                ugcWorkshopDownloader = UgcWorkshopDownloader(
                    client = client,
                    directoryClient = directoryClient,
                    maxConcurrentChunks = maxConcurrentChunks,
                    sessionFactory = sessionFactory,
                    sessionConnector = sessionConnector,
                    allowPublicCdnFallbackOnSessionFailure = allowPublicCdnFallbackOnSessionFailure,
                ),
                supplyStationClient = SpireSupplyStationClient(client, metadataClient),
            )
        }
    }
}

private const val DOWNLOAD_IDENTITY_FILE_NAME = ".download_identity"

internal fun prepareOutputForResolvedItem(
    request: WorkshopDownloadRequest,
    item: ResolvedWorkshopItem,
) {
    val outputDir = request.outputDir
    val identityFile = File(outputDir, DOWNLOAD_IDENTITY_FILE_NAME)
    val identity = resolvedDownloadIdentity(request, item)
    val previous = if (identityFile.isFile) {
        runCatching { identityFile.readText() }.getOrNull()
    } else {
        null
    }
    val hasPayload = outputDir.listFiles().orEmpty().any { child ->
        child.name !in setOf(DOWNLOAD_IDENTITY_FILE_NAME, "download.log", "metadata.json")
    }
    if (previous != identity || (previous == null && hasPayload)) {
        outputDir.listFiles().orEmpty().forEach { child ->
            if (child.name != "download.log") {
                child.deleteRecursively()
            }
        }
    }
    val temporary = File(outputDir, "$DOWNLOAD_IDENTITY_FILE_NAME.tmp")
    FileOutputStream(temporary).use { output ->
        output.write(identity.toByteArray(StandardCharsets.UTF_8))
        output.fd.sync()
    }
    if (!temporary.renameTo(identityFile)) {
        if (!identityFile.delete() || !temporary.renameTo(identityFile)) {
            temporary.delete()
            throw WorkshopDownloadException("Unable to publish workshop download identity")
        }
    }
}

internal fun resolvedDownloadIdentity(
    request: WorkshopDownloadRequest,
    item: ResolvedWorkshopItem,
): String {
    val raw = buildString {
        append(request.appId)
        append('|')
        append(request.publishedFileId)
        append('|')
        append(request.branch.trim().ifBlank { "public" })
        append('|')
        when (item) {
            is ResolvedWorkshopItem.DirectUrlItem -> {
                append("direct|")
                append(item.fileUrl)
                append('|')
                append(item.size ?: -1L)
            }
            is ResolvedWorkshopItem.UgcManifestItem -> {
                append("ugc|")
                append(item.depotId)
                append('|')
                append(item.manifestId)
                append('|')
                append(item.resolution.source)
            }
        }
    }
    return MessageDigest.getInstance("SHA-256")
        .digest(raw.toByteArray(StandardCharsets.UTF_8))
        .joinToString(separator = "") { byte -> "%02x".format(byte) }
}

private fun discoverFiles(root: File): List<DownloadedFileInfo> {
    if (!root.exists()) {
        return emptyList()
    }

    return root.walkTopDown()
        .filter { it.isFile }
        .filterNot {
            it.name == "metadata.json" || it.name == "download.log" ||
                it.name == DOWNLOAD_IDENTITY_FILE_NAME || it.extension == "tmp" || it.extension == "part"
        }
        .filterNot { it.toRelativeString(root).startsWith(".chunks") }
        .map {
            DownloadedFileInfo(
                relativePath = it.toRelativeString(root).replace(File.separatorChar, '/'),
                sizeBytes = it.length(),
                modifiedEpochMillis = it.lastModified(),
            )
        }
        .toList()
}
