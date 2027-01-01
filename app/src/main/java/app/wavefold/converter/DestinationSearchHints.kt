package app.wavefold.converter

import java.text.Normalizer
import java.util.Locale
import java.util.PriorityQueue

/** Metadata and paths only prioritize candidates: they never prove (or rule out) a duplicate. */
internal class DestinationSearchHints(
    artists: List<String?> = emptyList(),
    album: String? = null,
    titles: List<String?> = emptyList(),
) {
    private val artistKeys = artists.filterNotNull().flatMap {
        listOf(it) + it.split(Regex("""(?i)\s+(?:feat\.?|featuring|ft\.?|with|and|x|vs\.?)\s+|[;,/&、，；\u0000]"""))
    }.map(::normalized).filter(String::isNotBlank).distinct()
    private val albumKey = normalized(album.orEmpty())
    private val titleKeys = titles.filterNotNull().map {
        normalized(it.replace(Regex("""(?i)\.(mp3|flac)$"""), "")
            .replace(Regex("""^\d{1,6}[.\-]\s*"""), "")
            .replace(Regex("""\s*\(\d+\)$"""), ""))
    }.filter(String::isNotBlank).distinct()

    private fun weight(value: String, keys: List<String>): Int =
        keys.maxOfOrNull { key ->
            when {
                value == key -> 4
                " $value ".contains(" $key ") -> 2
                else -> 0
            }
        } ?: 0

    fun folderScore(path: String): Int {
        val parts = path.split('/').map(::normalized)
        val artists = parts.maxOfOrNull { weight(it, artistKeys) } ?: 0
        val album = if (albumKey.isEmpty()) 0 else parts.maxOfOrNull { weight(it, listOf(albumKey)) } ?: 0
        return artists * 16 + album * 4
    }

    fun fileScore(path: String): Int {
        val name = path.substringAfterLast('/').replace(Regex("""(?i)\.(mp3|flac)$"""), "")
            .replace(Regex("""^\d{1,6}[.\-]\s*"""), "")
            .replace(Regex("""\s*\(\d+\)$"""), "")
        val title = normalized(name)
        return folderScore(path.substringBeforeLast('/', "")) + weight(title, titleKeys) * 32 +
            weight(title, artistKeys) * 4
    }

    private fun normalized(value: String): String = Normalizer.normalize(value, Normalizer.Form.NFKD)
        .lowercase(Locale.ROOT).replace(Regex("""\p{M}+"""), "")
        .replace(Regex("""[^\p{L}\p{N}]+"""), " ").trim()
}

/** One lazy walk per batch. Unvisited folders remain available on the next track; no
 * directory is enumerated again merely because a different song was selected. */
internal class DestinationFrontier<T>(
    root: T,
    private val identity: (T) -> String,
    private val path: (T) -> String,
) {
    private val pending = linkedMapOf(identity(root) to root)
    private val visited = HashSet<String>()

    fun <R> batches(
        hints: DestinationSearchHints,
        checkCancelled: () -> Unit,
        expand: (T) -> Pair<List<T>, R>,
    ): Sequence<R> = sequence {
        val queue = PriorityQueue<Pair<Int, T>>(compareByDescending<Pair<Int,T>> { it.first }
            .thenBy { path(it.second) })
        fun enqueue(folder: T) { queue.add(hints.folderScore(path(folder)) to folder) }
        pending.values.forEach(::enqueue)
        while (queue.isNotEmpty()) {
            checkCancelled()
            val folder = queue.remove().second
            val id = identity(folder)
            if (id in visited) continue
            val (children, files) = expand(folder)
            pending.remove(id)
            visited.add(id)
            for (child in children) {
                val childId = identity(child)
                if (childId !in visited && pending.putIfAbsent(childId, child) == null) enqueue(child)
            }
            yield(files)
        }
    }
}
