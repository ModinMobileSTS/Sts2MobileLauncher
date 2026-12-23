package top.apricityx.workshop.workshop

import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.io.RandomAccessFile
import java.security.MessageDigest
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import top.apricityx.workshop.steam.protocol.OkHttpSteamCmSession
import top.apricityx.workshop.steam.protocol.SteamDirectoryClient
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SteamDepotResumeTest {
    @get:Rule val temp = TemporaryFolder()
    private val target get() = File(temp.root, "game.pck")
    private val part get() = File(temp.root, "game.pck.steam.part")
    private val chunks = listOf("first", "second", "third", "fourth").map { it.toByteArray() }
    private val content = chunks.reduce(ByteArray::plus)
    private val manifest = manifest(chunks)

    @Test fun stoppingAfterAWriteAndRestartingFetchesOnlyTheRemainingChunks() = runBlocking {
        assertFailsWith<InterruptedIOException> {
            transfer(progress = { if (it.writtenBytes > 0) throw InterruptedIOException("stopped") })
        }
        assertFalse(target.exists())
        assertContentEquals(chunks.first(), part.readBytes())
        val progress = mutableListOf<SteamDepotDirectoryDownloadProgress>()
        val fetched = mutableListOf<Int>()
        transfer(progress = { progress += it }) { index -> fetched += index; chunks[index] }
        assertEquals(listOf(1, 2, 3), fetched)
        assertEquals(chunks.first().size.toLong(), progress.first().writtenBytes)
        assertEquals(content.size.toLong(), progress.last().writtenBytes)
        assertContentEquals(content, target.readBytes())
        assertFalse(part.exists())
    }

    @Test fun networkFailureKeepsWrittenDataAndAnotherInterruptionDuringVerificationDoesNotTruncateIt() = runBlocking {
        assertFailsWith<WorkshopDownloadException> {
            transfer { if (it == 2) throw IOException("disconnected") else chunks[it] }
        }
        val saved = chunks[0] + chunks[1]
        assertContentEquals(saved, part.readBytes())
        var checks = 0
        assertFailsWith<InterruptedIOException> {
            transfer(check = { if (++checks == 3) throw InterruptedIOException("stopped") })
        }
        assertContentEquals(saved, part.readBytes())
        transfer { index -> assertTrue(index >= 2); chunks[index] }
        assertContentEquals(content, target.readBytes())
    }

    @Test fun outOfOrderWritesLeaveHolesAndOnlyVerifiedRangesCountAsDownloaded() = runBlocking {
        val large = ByteArray(150_000) { (it * 17).toByte() }
        val data = listOf(chunks[0], chunks[1], large, chunks[3])
        val file = manifest(data)
        RandomAccessFile(part, "rw").use {
            it.write(ByteArray(data[0].size) { 7 }) // damaged first chunk, missing second
            it.seek(file.chunks[2].offset)
            it.write(large)
            it.write(data[3], 0, 2) // interrupted final write
        }
        val fetched = mutableListOf<Int>()
        val progress = mutableListOf<Long>()
        transfer(file, progress = { progress += it.writtenBytes }) { index -> fetched += index; data[index] }
        assertEquals(listOf(0, 1, 3), fetched)
        assertEquals(large.size.toLong(), progress.first())
        assertContentEquals(data.reduce(ByteArray::plus), target.readBytes())
    }

    @Test fun cancelledInstallRepairsOnlyModifiedChunksAndACompleteRetryNeedsNoFetch() = runBlocking {
        target.writeBytes(content)
        RandomAccessFile(target, "rw").use { it.seek(manifest.chunks[1].offset); it.write(0) }
        transfer { index -> assertEquals(1, index); chunks[index] }
        assertContentEquals(content, target.readBytes())
        part.writeText("stale")
        transfer { error("complete file was downloaded again") }
        assertFalse(part.exists())
        assertContentEquals(content, target.readBytes())
    }

    @Test fun completedPartStillRequiresTheFinalFileHashBeforePublication() = runBlocking {
        part.writeBytes(content)
        assertFailsWith<WorkshopDownloadException> {
            transfer(manifest.copy(shaContent = ByteArray(20))) { error("unexpected fetch") }
        }
        assertFalse(target.exists())
        assertContentEquals(content, part.readBytes())
        transfer { error("unexpected fetch") }
        assertContentEquals(content, target.readBytes())
    }

    @Test fun invalidRangeIsRejectedBeforeFetchingOrPublishing() = runBlocking {
        part.writeBytes(content)
        assertFailsWith<WorkshopDownloadException> {
            transfer(manifest.copy(chunks = listOf(manifest.chunks.first().copy(offset = -1)))) { error("unexpected fetch") }
        }
        assertFalse(target.exists())
        assertContentEquals(content, part.readBytes())
    }

    @Test fun platformChecksumMatchesSteamZeroSeedAcrossBufferAndModulusBoundaries() {
        for (size in listOf(0, 1, 65520, 65521, 65536, 150_000)) {
            val bytes = ByteArray(size) { (it * 17 + 255).toByte() }
            val expected = referenceChecksum(bytes)
            assertEquals(expected, steamAdler32(bytes))
            assertEquals(expected, steamAdler32(bytes.inputStream()))
        }
    }

    private suspend fun transfer(
        file: ManifestFile = manifest,
        progress: (SteamDepotDirectoryDownloadProgress) -> Unit = {},
        check: () -> Unit = {},
        fetch: (Int) -> ByteArray = { chunks[it] },
    ) {
        val client = OkHttpClient()
        OkHttpSteamCmSession(client).use { session ->
            val downloader = SteamDepotDirectoryDownloader(client, SteamDirectoryClient(client), session)
            downloader.downloadFiles(temp.root, listOf(file), 1, { progress(it) }, { check() }) { chunk ->
                fetch(chunk.id.first().toInt())
            }
        }
    }

    private fun manifest(data: List<ByteArray>): ManifestFile {
        var offset = 0L
        val chunks = data.mapIndexed { index, bytes ->
            ManifestChunk(byteArrayOf(index.toByte()), referenceChecksum(bytes), offset, bytes.size, bytes.size)
                .also { offset += bytes.size }
        }
        val digest = MessageDigest.getInstance("SHA-1")
        data.forEach { digest.update(it) }
        return ManifestFile("game.pck", offset, 0u, digest.digest(), null, chunks)
    }

    private fun referenceChecksum(bytes: ByteArray): UInt {
        var a = 0
        var b = 0
        for (byte in bytes) {
            a = (a + (byte.toInt() and 255)) % 65521
            b = (b + a) % 65521
        }
        return ((b shl 16) or a).toUInt()
    }
}
