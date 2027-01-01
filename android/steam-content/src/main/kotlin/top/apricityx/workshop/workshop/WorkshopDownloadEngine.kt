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
import java.io.IOException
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
        val logFile = File(request.outputDir, "download.log")
        val metadataFile = File(request.outputDir, "metadata.json")
        var stage = "Local files"
        val completedFiles = linkedMapOf<String, DownloadedFileInfo>()

        suspend fun emitEvent(event: DownloadEvent) {
            if (event is DownloadEvent.FileCompleted) {
                completedFiles[event.file.relativePath] = event.file
            } else if (event is DownloadEvent.StateChanged && event.state == DownloadState.Downloading) {
                // UGC only enters Downloading after the manifest was fetched and decoded.
                stage = "Chunk"
            }
            request.outputDir.setLastModified(System.currentTimeMillis())
            send(event)
        }

        suspend fun emitLog(message: String) {
            logFile.appendText("[${Instant.now()}] $message\n")
            send(DownloadEvent.LogAppended(message))
        }

        try {
            logFile.writeText("")
            send(DownloadEvent.StateChanged(DownloadState.Resolving))
            val branch = when (request.branch) {
                "public", "public-beta", SpireSupplyStationClient.LEGACY_DEFAULT_BRANCH -> request.branch
                else -> "custom"
            }
            emitLog("Resolving workshop metadata for app=${request.appId} publishedFileId=${request.publishedFileId} branch=$branch")

            stage = if (request.useSupplyStation) "Descriptor" else "Metadata"
            val stationDownload = if (request.useSupplyStation) supplyStationClient.resolve(request) else null
            val resolved = stationDownload?.item
                ?: resolver.resolve(
                    request.appId,
                    request.publishedFileId,
                    request.branch,
                    request.selectedVariant,
                    knownDetails,
                )
            stage = "Local files"
            prepareOutputForResolvedItem(request, resolved, stationDownload?.directContentIdentity)
            send(DownloadEvent.Resolved(resolved.resolution))
            metadataFile.writeText(resolved.metadataJson)
            emitLog("Metadata saved to ${metadataFile.name}")

            when (resolved) {
                is ResolvedWorkshopItem.DirectUrlItem -> {
                    stage = "Direct file"
                    send(DownloadEvent.StateChanged(DownloadState.Downloading))
                    emitLog("Using file_url direct download path source=${resolved.resolution.source}")
                    if (stationDownload != null) {
                        stationDownload.downloadDirect(directDownloader, ::emitEvent, ::emitLog)
                    } else {
                        directDownloader.download(request, resolved, ::emitEvent, ::emitLog)
                    }
                }

                is ResolvedWorkshopItem.UgcManifestItem -> {
                    send(DownloadEvent.StateChanged(DownloadState.Connecting))
                    val identity = "Using UGC manifest path manifest=${resolved.manifestId} depot=${resolved.depotId} " +
                        "branch=$branch source=${resolved.resolution.source}"
                    stage = "Manifest"
                    emitLog(identity)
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
        } catch (error: Exception) {
            val detail = if (request.useSupplyStation) error.transferFailureDetail() else error.userVisibleDownloadFailureMessage()
            val failureMessage = if (error is StationRequestFailure) detail else "$stage: $detail"
            try {
                emitLog("Download failed: $failureMessage")
            } catch (_: IOException) {
                // A full staging directory must not hide the original failure.
                send(DownloadEvent.LogAppended("Could not save download log: $failureMessage"))
            }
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
    stationDirectIdentity: String? = null,
) {
    val outputDir = request.outputDir
    val identityFile = File(outputDir, DOWNLOAD_IDENTITY_FILE_NAME)
    val identity = resolvedDownloadIdentity(request, item, stationDirectIdentity)
    val previous = if (identityFile.isFile) {
        runCatching { identityFile.readText() }.getOrNull()
    } else {
        null
    }
    if (previous != identity) {
        val children = outputDir.listFiles() ?: throw WorkshopDownloadException("Unable to inspect workshop download directory")
        for (child in children) {
            if (child.name != "download.log" && !child.deleteRecursively()) {
                throw WorkshopDownloadException("Unable to clear stale workshop download")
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
    stationDirectIdentity: String? = null,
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
                // Never reuse files published before range/length validation was enforced.
                append("direct-v2|")
                append(if (request.useSupplyStation) "station|" else "steam|")
                append(item.size ?: -1L)
                append('|')
                append(item.fileName.length)
                append(':')
                append(item.fileName)
                append('|')
                if (stationDirectIdentity != null) {
                    append(stationDirectIdentity)
                } else {
                    // Steam may reuse a URL and length for a different time_updated or content ID.
                    append(item.metadataJson)
                    append('|')
                    append(item.fileUrl)
                }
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
