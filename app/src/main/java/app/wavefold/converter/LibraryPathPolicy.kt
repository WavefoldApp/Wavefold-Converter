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

    // Prefer the original album track tag (e.g. 2/12), never the conversion queue index.
    // A clearly numbered original filename is a fallback when the tag is missing.
    private val numberedName = Regex("""^([0-9]{1,6})[.]\s+(.+)$""")
    private val trackTag = Regex("""^([0-9]{1,6})(?:\s*/\s*[0-9]{1,6})?$""")

    fun exportName(organize: Boolean, originalName: String, title: String?, track: String?,
                   target: AudioConversionPolicy.Format): String {
        if (!organize) return originalName
        val stem = originalName.replace(Regex("""(?i)\.(mp3|flac)$"""), "")
        val originalNumbered = numberedName.matchEntire(stem)
        val number = trackTag.matchEntire(track.orEmpty().trim())?.groupValues?.get(1)
            ?.toIntOrNull()?.takeIf { it > 0 }
            ?: originalNumbered?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it > 0 }
        val originalTitle = title?.trim()?.takeIf { it.isNotBlank() }
            ?: originalNumbered?.groupValues?.get(2) ?: stem
        val prefix = number?.let { it.toString().padStart(2, '0') + ". " }.orEmpty()
        return component(prefix + originalTitle, stem) + "." + target.extension
    }

    /** Never manufacture a numbered duplicate. Match exact normalized names and previous
     * provider-generated numeric copies of the same requested name in this folder only. */
    fun destinationName(inputName: String, target: AudioConversionPolicy.Format): String {
        val stem = component(inputName.substringBeforeLast('.', inputName), "Wavefold")
        return "$stem.${target.extension}"
    }

    internal class CollisionMatcher(requested: String) {
        private val expected=key(requested)
        private val stem=expected.substringBeforeLast('.')
        private val extension=expected.substringAfterLast('.')
        private val numbered=Regex(Regex.escape(stem) + """ \((?:[2-9]|[1-9][0-9]+)\)\.""" + Regex.escape(extension))
        var exact: String? = null
            private set
        var copy: String? = null
            private set
        fun accept(name:String) {
            val normalized=key(name)
            if(normalized==expected) exact=name
            else if(copy==null && numbered.matches(normalized)) copy=name
        }
        val result get()=exact ?: copy
    }
    fun collision(requested: String, existing: Iterable<String>): String? {
        val matcher=CollisionMatcher(requested)
        for(name in existing) { matcher.accept(name); matcher.exact?.let { return it } }
        return matcher.result
    }

    private val reserved = setOf("CON", "PRN", "AUX", "NUL") +
        (1..9).flatMap { listOf("COM$it", "LPT$it") }

    fun artist(albumArtist: String?, artist: String?, unknown: String): String =
        component(albumArtist?.takeIf { it.isNotBlank() } ?: artist, unknown)
}
