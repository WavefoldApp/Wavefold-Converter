package app.wavefold.converter

import java.io.InputStream
import java.security.MessageDigest

/** Exact compressed-file identity. A prior decoded match is reusable only when BOTH
 * complete file digests still match. A title, timestamp or partial digest is never proof. */
internal object VerifiedContent {
    const val VERSION = 1
    const val HEX_LENGTH = 64
    private const val MAX_BYTES = 512L * 1024 * 1024
    data class Proof(val source: String, val destination: String) {
        fun valid() = isDigest(source) && isDigest(destination)
    }
    fun isDigest(value: String) = value.length == HEX_LENGTH && value.all { it in '0'..'9' || it in 'a'..'f' }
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
    fun matches(proof: Proof, source: String?, destination: String?) =
        proof.valid() && source != null && destination != null && proof.source == source && proof.destination == destination
}
