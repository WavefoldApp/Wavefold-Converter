package app.wavefold.converter

import java.nio.ByteBuffer
import java.util.zip.Deflater
import java.util.zip.Inflater

/** Compact, lossless prefix cache. Never quantize samples used for rejection. */
internal object PrefixStorage {
    // Bump for any PCM representation or rejection-algorithm change.
    const val VERSION = 1
    fun key(prefix:AudioFingerprint.PreparedPrefix):String {
        val raw=ByteBuffer.allocate(prefix.data.size*2+4)
        raw.putInt(prefix.channels)
        raw.asShortBuffer().put(prefix.data)
        val digest=java.security.MessageDigest.getInstance("SHA-256").digest(raw.array())
        val hex="0123456789abcdef"
        return buildString(64){for(b in digest){val n=b.toInt() and 255;append(hex[n ushr 4]);append(hex[n and 15])}}
    }

    private const val MAX_CHANNELS = 2
    private const val MAX_BYTES = AudioFingerprint.PREFIX_FRAMES * MAX_CHANNELS * 2

    fun encode(prefix: AudioFingerprint.Prefix): ByteArray? {
        if (prefix.channels !in 1..MAX_CHANNELS ||
            prefix.samples.size != AudioFingerprint.PREFIX_FRAMES * prefix.channels) return null
        val raw = ByteBuffer.allocate(prefix.bytes).apply {
            asShortBuffer().put(prefix.samples)
        }.array()
        val compressor = Deflater(Deflater.BEST_SPEED)
        return try {
            compressor.setInput(raw); compressor.finish()
            val bytes = ByteArray(raw.size + 128)
            val count = compressor.deflate(bytes)
            if (compressor.finished() && count in 1..MAX_BYTES + 128) bytes.copyOf(count) else null
        } finally { compressor.end() }
    }

    fun decode(version: Int, channels: Int, payload: ByteArray): AudioFingerprint.Prefix? {
        if (version != VERSION || channels !in 1..MAX_CHANNELS ||
            payload.size !in 1..MAX_BYTES + 128) return null
        val decoder = Inflater()
        return try {
            val count = AudioFingerprint.PREFIX_FRAMES * channels
            val raw = ByteArray(count * 2)
            decoder.setInput(payload)
            var offset = 0
            while (!decoder.finished() && offset < raw.size) {
                val n = decoder.inflate(raw, offset, raw.size - offset)
                if (n <= 0) break
                offset += n
            }
            if (offset != raw.size || !decoder.finished() || decoder.remaining != 0) null
            else AudioFingerprint.Prefix(channels, ShortArray(count).also {
                ByteBuffer.wrap(raw).asShortBuffer().get(it)
            })
        } catch (_: java.util.zip.DataFormatException) { null }
        finally { decoder.end() }
    }
}
