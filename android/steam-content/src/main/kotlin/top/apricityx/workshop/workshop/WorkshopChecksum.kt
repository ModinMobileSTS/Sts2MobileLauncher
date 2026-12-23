package top.apricityx.workshop.workshop

import java.io.InputStream
import java.util.zip.Adler32

internal fun steamAdler32(input: ByteArray): UInt =
    Adler32().apply { update(input) }.steamValue(input.size.toLong())

internal fun steamAdler32(input: InputStream): UInt {
    val checksum = Adler32()
    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
    var length = 0L
    while (true) {
        val read = input.read(buffer)
        if (read == -1) break
        checksum.update(buffer, 0, read)
        length += read
    }
    return checksum.steamValue(length)
}

// Steam seeds the first sum with zero rather than one. The extra one contributes once to
// the low sum and once per input byte to the high sum of the platform Adler32.
internal fun Adler32.steamValue(length: Long): UInt {
    val mod = 65521L
    val sums = value
    val low = ((sums and 0xffff) + mod - 1) % mod
    val high = ((sums ushr 16) + mod - length % mod) % mod
    return ((high shl 16) or low).toUInt()
}
