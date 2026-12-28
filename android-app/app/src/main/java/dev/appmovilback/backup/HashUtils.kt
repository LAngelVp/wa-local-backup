package dev.appmovilback.backup

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.OutputStream
import java.security.MessageDigest

internal class ByteLimitExceeded : IOException()

internal object HashUtils {
    const val BUFFER_SIZE = 64 * 1024
    private const val HEX = "0123456789abcdef"

    fun copy(input: InputStream, output: OutputStream, limit: Long): Long =
        read(input, limit) { buffer, count -> output.write(buffer, 0, count) }

    fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input -> read(input, Long.MAX_VALUE) { buffer, count -> digest.update(buffer, 0, count) } }
        return buildString(64) {
            for (byte in digest.digest()) {
                val value = byte.toInt() and 255
                append(HEX[value ushr 4]); append(HEX[value and 15])
            }
        }
    }

    private inline fun read(input: InputStream, limit: Long, consume: (ByteArray, Int) -> Unit): Long {
        val buffer = ByteArray(BUFFER_SIZE)
        var total = 0L
        while (true) {
            if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
            val count = input.read(buffer)
            if (count < 0) return total
            if (count == 0) throw IOException("Empty stream read")
            if (count > limit - total) throw ByteLimitExceeded()
            consume(buffer, count)
            total += count
        }
    }
}