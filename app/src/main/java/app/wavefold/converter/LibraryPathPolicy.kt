package app.wavefold.converter

import java.text.Normalizer
import java.util.Locale

/** Metadata only supplies individual display-name components, never a file or document path. */
internal object LibraryPathPolicy {
    fun key(value: String): String = Normalizer.normalize(value, Normalizer.Form.NFC).lowercase(Locale.ROOT)

    fun component(value: String?, fallback: String): String {
        fun clean(raw: String): String {
            val normalized = Normalizer.normalize(raw, Normalizer.Form.NFC)
                .replace(Regex("[\\\\/:*?\"<>|\\p{Cc}\\p{Cf}]"), "_")
                .trim { it.isWhitespace() || it == '.' }
            val result = StringBuilder()
            var bytes = 0
            var i = 0
            while (i < normalized.length) {
                val code = normalized.codePointAt(i)
                val chars = Character.toChars(code)
                val size = String(chars).toByteArray(Charsets.UTF_8).size
                if (bytes + size > 120) break
                result.append(chars); bytes += size; i += chars.size
            }
            val short = result.toString().trimEnd { it.isWhitespace() || it == '.' }
            return if (short.substringBefore('.').uppercase(Locale.ROOT) in reserved) "_$short" else short
        }
        return clean(value.orEmpty()).ifBlank { clean(fallback).ifBlank { "_" } }
    }

    private val reserved = setOf("CON", "PRN", "AUX", "NUL") +
        (1..9).flatMap { listOf("COM$it", "LPT$it") }

    fun artist(albumArtist: String?, artist: String?, unknown: String): String =
        component(albumArtist?.takeIf { it.isNotBlank() } ?: artist, unknown)
}
