package app.wavefold.converter

/** Local conversion only. Arguments are passed individually, never through a shell. */
internal object AudioConversionPolicy {
    enum class Format(val extension: String, val mime: String) {
        MP3("mp3", "audio/mpeg"), FLAC("flac", "audio/flac")
    }

    fun fromMime(mime: String?): Format? = when (mime?.lowercase()) {
        "audio/mpeg", "audio/mp3" -> Format.MP3
        "audio/flac", "audio/x-flac" -> Format.FLAC
        else -> null
    }

    fun localUri(value: String?): Boolean =
        value?.startsWith("content://") == true || value?.startsWith("file://") == true

    fun fileName(original: String, target: Format, occupied: Set<String>): String =
        fileNameFromNormalizedNames(original, target, occupied.mapTo(HashSet()) { it.lowercase() })

    /** The batch normalizes the destination listing once, then updates it after each successful export. */
    fun fileNameFromNormalizedNames(original: String, target: Format, names: Set<String>): String {
        val stem = original.substringBeforeLast('.', original)
            .replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_").trim().trim('.').take(120)
            .ifBlank { "Wavefold" }
        var sequence = 1
        while (true) {
            val suffix = if (sequence == 1) "" else " ($sequence)"
            val name = "$stem$suffix.${target.extension}"
            if (name.lowercase() !in names) return name
            sequence++
        }
    }

    fun arguments(executable: String, input: String, output: String, from: Format, to: Format, inputSampleRate: Int = 48000): List<String> {
        require(from != to)
        val encoding = when (to) {
            // Keep the highest MP3 bitrate. LAME cannot be lossless.
            Format.MP3 -> listOf("-c:a", "libmp3lame", "-b:a", if (inputSampleRate >= 32000) "320k" else "160k", "-compression_level", "0", "-id3v2_version", "4")
            // Same lossless 24-bit samples, less CPU effort (larger files than level 8).
            // No artificial upsampling.
            Format.FLAC -> listOf("-c:a", "flac", "-sample_fmt", "s32", "-bits_per_raw_sample", "24", "-compression_level", "3")
        }
        return listOf(executable, "-nostdin", "-max_alloc", "134217728", "-hide_banner", "-loglevel", "error", "-nostats",
            "-stats_period", "0.15", "-progress", "pipe:1", "-filter_threads", "1", "-threads", "2", "-f", from.extension, "-i", input,
            "-map", "0:a:0", "-map", "0:v?", "-map_metadata", "0", "-map_metadata:s:a:0", "0:s:a:0",
            "-c:v", "copy", "-disposition:v", "attached_pic") + encoding +
            listOf("-threads", "2", "-f", to.extension, "-y", output)
    }
}
