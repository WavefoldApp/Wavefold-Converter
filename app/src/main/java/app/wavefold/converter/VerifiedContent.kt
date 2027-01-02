package app.wavefold.converter

import java.io.InputStream
import java.security.MessageDigest

/** Exact byte integrity of the newly staged/exported file before FLAC cleanup. */
internal object VerifiedContent {
    private const val HEX_LENGTH=64
    private const val MAX_BYTES=512L*1024*1024
    fun hash(input: InputStream, expected: Long, checkCancelled: () -> Unit = {}): String? {
        if (expected !in 1..MAX_BYTES) return null
        val md = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(128 * 1024)
        var count = 0L
        while (true) {
            checkCancelled()
            val n = input.read(buffer)
            if (n < 0) break
            if (n == 0) return null
            count += n
            if (count > expected) return null
            md.update(buffer, 0, n)
        }
        if (count != expected) return null
        val hex = "0123456789abcdef"
        return buildString(HEX_LENGTH) {
            for (b in md.digest()) { val n = b.toInt() and 255; append(hex[n ushr 4]); append(hex[n and 15]) }
        }
    }
}
