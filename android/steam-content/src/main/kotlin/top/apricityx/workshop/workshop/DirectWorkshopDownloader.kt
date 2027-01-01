package top.apricityx.workshop.workshop

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

internal class DirectHttpFailure(val status: Int) : IOException("Direct download failed: $status")
internal class DirectIntegrityFailure : IOException("Direct download size or range mismatch")

class DirectWorkshopDownloader(private val client: OkHttpClient) {
    suspend fun download(
        request: WorkshopDownloadRequest,
        item: ResolvedWorkshopItem.DirectUrlItem,
        emit: suspend (DownloadEvent) -> Unit,
        log: suspend (String) -> Unit,
    ) = downloadAuthorized(request, item, emit, log, allowResume = true, renew = null)

    internal suspend fun downloadAuthorized(
        request: WorkshopDownloadRequest,
        item: ResolvedWorkshopItem.DirectUrlItem,
        emit: suspend (DownloadEvent) -> Unit,
        log: suspend (String) -> Unit,
        allowResume: Boolean,
        renew: (suspend (DirectHttpFailure) -> HttpUrl)?,
    ) = withContext(Dispatchers.IO) {
        var url = item.fileUrl.toHttpUrlOrNull() ?: throw WorkshopDownloadException("Invalid direct URL")
        if (item.size != null && item.size <= 0) throw DirectIntegrityFailure()
        var knownSize = item.size
        val outputFile = File(request.outputDir, sanitizeFileName(item.fileName))
        val partialFile = File(request.outputDir, "${outputFile.name}.part")
        outputFile.parentFile?.mkdirs()
        if (outputFile.isFile) {
            if (allowResume && outputFile.length() == knownSize) {
                log("Reusing completed direct download")
                emit(DownloadEvent.Progress(outputFile.length(), knownSize, completedFiles = 1, totalFiles = 1))
                emitCompletedFile(outputFile, emit)
                return@withContext
            }
            outputFile.discard()
        }

        log("Starting direct file download")
        var failures = 0
        var restarted = false
        while (true) {
            ensureActive()
            var offset = partialFile.length()
            if (offset > 0 && (!allowResume || knownSize?.let { offset >= it } == true)) {
                // Even an exactly-sized .part was never verified and published.
                partialFile.discard()
                offset = 0L
                restarted = true
            }
            if (offset > 0) log("Resuming direct file_url download from $offset bytes")
            val httpRequest = Request.Builder()
                .url(url)
                .tag(SteamContentRequest::class.java, SteamContentRequest)
                .header("Accept-Encoding", "identity")
                .apply { if (offset > 0) header("Range", "bytes=$offset-") }
                .build()
            try {
                coroutineScope {
                    val call = client.newCall(httpRequest)
                    val cancellation = launch(start = CoroutineStart.UNDISPATCHED) {
                        try {
                            awaitCancellation()
                        } finally {
                            call.cancel()
                        }
                    }
                    try {
                        call.execute().use { response ->
                            ensureActive()
                            val start = when (response.code) {
                                200 -> 0L // Range ignored: consume this full response, truncating the old prefix.
                                206 -> offset
                                else -> throw DirectHttpFailure(response.code)
                            }
                            knownSize = checkedTotal(response, start, knownSize)
                            writeBody(response, partialFile, start, knownSize, emit)
                        }
                    } finally {
                        cancellation.cancel()
                    }
                }
                break
            } catch (error: IOException) {
                ensureActive()
                if (Thread.currentThread().isInterrupted) throw error
                if (error is DirectHttpFailure && (error.status == 401 || error.status == 403)) {
                    url = renew?.invoke(error) ?: throw error
                    continue
                }
                if (error is DirectIntegrityFailure || (error is DirectHttpFailure && error.status == 416)) {
                    partialFile.discard()
                    if (offset == 0L || restarted) throw error
                    restarted = true
                    log("Invalid direct download range, restarting from zero")
                    continue
                }
                failures++
                log("Direct download attempt $failures/$MAX_DIRECT_DOWNLOAD_ATTEMPTS failed: ${error.transferFailureDetail()}")
                if (failures >= MAX_DIRECT_DOWNLOAD_ATTEMPTS) {
                    throw WorkshopDownloadException("Direct download exhausted retries", error)
                }
            }
        }
        ensureActive()
        if (!partialFile.renameTo(outputFile)) throw WorkshopDownloadException("Unable to publish direct download")
        emitCompletedFile(outputFile, emit)
    }

    private fun File.discard() {
        if (exists() && !delete()) throw WorkshopDownloadException("Unable to remove stale direct download")
    }

    private fun checkedTotal(response: Response, start: Long, knownSize: Long?): Long? {
        if (response.headers("Content-Encoding").any { !it.equals("identity", ignoreCase = true) }) {
            throw DirectIntegrityFailure()
        }
        val lengths = response.headers("Content-Length")
        val declared = if (lengths.isEmpty()) null else {
            lengths.singleOrNull()?.takeIf { it.all { c -> c in '0'..'9' } }?.toLongOrNull()
                ?: throw DirectIntegrityFailure()
        }
        val length = response.body.contentLength().takeIf { it >= 0 } ?: declared
        if (declared != null && declared != length) throw DirectIntegrityFailure()
        val ranges = response.headers("Content-Range")
        if (response.code == 200) {
            if (ranges.isNotEmpty() || (knownSize != null && length != null && knownSize != length)) {
                throw DirectIntegrityFailure()
            }
            return knownSize ?: length
        }

        // An open-ended byte request must return precisely the remaining suffix, not a slice.
        val range = ranges.singleOrNull()?.let(CONTENT_RANGE::matchEntire) ?: throw DirectIntegrityFailure()
        val total = range.groupValues[3].toLongOrNull() ?: throw DirectIntegrityFailure()
        if (start == 0L || start >= total || range.groupValues[1].toLongOrNull() != start ||
            range.groupValues[2].toLongOrNull() != total - 1 || (knownSize != null && total != knownSize) ||
            (length != null && length != total - start)) {
            throw DirectIntegrityFailure()
        }
        return total
    }

    private suspend fun writeBody(
        response: Response,
        partialFile: File,
        start: Long,
        total: Long?,
        emit: suspend (DownloadEvent) -> Unit,
    ) {
        val progress = DirectProgressEmitter(total, emit)
        if (start > 0) progress.emit(start, force = true)
        val input = response.body.byteStream()
        val context = currentCoroutineContext()
        var written = start
        FileOutputStream(partialFile, start > 0).buffered(IO_BUFFER_SIZE).use { output ->
            val buffer = ByteArray(IO_BUFFER_SIZE)
            var bytesSinceYield = 0L
            while (true) {
                context.ensureActive()
                val read = input.read(buffer)
                if (read == -1) break
                if (total != null && read > total - written) throw DirectIntegrityFailure()
                output.write(buffer, 0, read)
                written += read
                bytesSinceYield += read
                progress.emit(written)
                if (bytesSinceYield >= IO_YIELD_BYTES) {
                    yield()
                    bytesSinceYield = 0L
                }
            }
        }
        if (written == 0L || (total != null && written != total) || partialFile.length() != written) {
            throw DirectIntegrityFailure()
        }
        progress.emit(written, force = true)
    }

    private fun sanitizeFileName(fileName: String): String =
        when (val name = fileName.replace('\\', '_').replace('/', '_').ifBlank { "workshop.bin" }) {
            ".", "..", ".download_identity", ".download_identity.tmp", "metadata.json", "download.log" ->
                throw WorkshopDownloadException("Invalid direct file name")
            else -> name
        }

    private suspend fun emitCompletedFile(outputFile: File, emit: suspend (DownloadEvent) -> Unit) {
        emit(
            DownloadEvent.FileCompleted(
                DownloadedFileInfo(
                    relativePath = outputFile.name,
                    sizeBytes = outputFile.length(),
                    modifiedEpochMillis = outputFile.lastModified(),
                )
            )
        )
    }

    private class DirectProgressEmitter(
        private val totalBytes: Long?,
        private val emit: suspend (DownloadEvent) -> Unit,
    ) {
        private var lastEmittedAtMs = 0L
        private var lastEmittedBytes = -1L

        suspend fun emit(writtenBytes: Long, force: Boolean = false) {
            val now = System.currentTimeMillis()
            val byteDelta =
                if (lastEmittedBytes < 0L) Long.MAX_VALUE
                else (writtenBytes - lastEmittedBytes).coerceAtLeast(0L)
            if (
                !force &&
                    byteDelta < PROGRESS_EMIT_BYTES &&
                    now - lastEmittedAtMs < PROGRESS_EMIT_INTERVAL_MS
            ) {
                return
            }
            lastEmittedAtMs = now
            lastEmittedBytes = writtenBytes
            emit(
                DownloadEvent.Progress(
                    writtenBytes = writtenBytes,
                    totalBytes = totalBytes,
                    completedFiles = 0,
                    totalFiles = 1,
                )
            )
        }
    }

    companion object {
        private const val MAX_DIRECT_DOWNLOAD_ATTEMPTS = 3
        private val CONTENT_RANGE = Regex("bytes ([0-9]+)-([0-9]+)/([0-9]+)", RegexOption.IGNORE_CASE)
        private const val IO_BUFFER_SIZE = 64 * 1024
        private const val IO_YIELD_BYTES = 1024 * 1024L
        private const val PROGRESS_EMIT_BYTES = 512 * 1024L
        private const val PROGRESS_EMIT_INTERVAL_MS = 250L
    }
}
