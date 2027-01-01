package app.wavefold.converter

import java.text.Normalizer
import java.util.Locale

/** Metadata and paths only prioritize candidates: they never prove (or rule out) a duplicate. */
internal class DestinationSearchHints(
    artists: List<String?> = emptyList(),
    album: String? = null,
    titles: List<String?> = emptyList(),
) {
    companion object {
    private val extension = Regex("""(?i)\.(mp3|flac)$""")
    private val trackPrefix = Regex("""^\d{1,6}[.\-]\s*""")
    private val numberedCopy = Regex("""\s*\(\d+\)$""")
    private val marks = Regex("""\p{M}+""")
    private val separators = Regex("""[^\p{L}\p{N}]+""")
    internal fun normalizedTitle(value: String) = normalized(value.replace(extension, "").replace(trackPrefix, "").replace(numberedCopy, ""))
    private fun normalized(value: String): String = Normalizer.normalize(value, Normalizer.Form.NFKD)
        .lowercase(Locale.ROOT).replace(marks, "").replace(separators, " ").trim()
    }
    private fun titleKey(value: String) = normalizedTitle(value)
    private val folderScores = object: LinkedHashMap<String,Int>(128,0.75f,true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String,Int>?) = size > 256
    }
    private val artistParts = artists.filterNotNull().flatMap {
        listOf(it) + it.split(Regex("""(?i)\s+(?:feat\.?|featuring|ft\.?|with|and|x|vs\.?)\s+|[;,/&、，；\u0000]"""))
    }.filter(String::isNotBlank).distinct()
    private val artistKeys = artistParts.map(::normalized).filter(String::isNotBlank).distinct()
    // Actual names from the same export naming policy, inside the selected SAF tree only.
    val directAlbumFolders: List<String> = if (album.isNullOrBlank()) emptyList() else
        artistParts.take(12).map { LibraryPathPolicy.component(it,"_") + "/" + LibraryPathPolicy.component(album,"_") }.distinct()
    private val albumKey = normalized(album.orEmpty())
    private val rawTitles=titles.filterNotNull().filter(String::isNotBlank).distinct().take(4)
    fun directNames(target:AudioConversionPolicy.Format):List<String> = rawTitles.flatMap { raw ->
        val base=LibraryPathPolicy.component(raw.replace(extension,""),"_")
        listOf("$base.${target.extension}","$base (2).${target.extension}")
    }.distinct()
    internal val titleKeys = titles.filterNotNull().map {
        titleKey(it)
    }.filter(String::isNotBlank).distinct()

    private fun weight(value: String, keys: List<String>): Int =
        keys.maxOfOrNull { key ->
            when {
                value == key -> 4
                " $value ".contains(" $key ") -> 2
                else -> 0
            }
        } ?: 0

    fun folderScore(path: String): Int = folderScores.getOrPut(path.trimEnd('/')) {
        val parts = path.split('/').map(::normalized)
        val artists = parts.maxOfOrNull { weight(it, artistKeys) } ?: 0
        val album = if (albumKey.isEmpty()) 0 else parts.maxOfOrNull { weight(it, listOf(albumKey)) } ?: 0
        artists * 16 + album * 4
    }

    fun clearScores() { folderScores.clear() }

    fun fileScore(path: String): Int {
        val title = titleKey(path.substringAfterLast('/'))
        return folderScore(path.substringBeforeLast('/', "")) + weight(title, titleKeys) * 32 +
            weight(title, artistKeys) * 4
    }

}
