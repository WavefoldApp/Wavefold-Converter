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
    private val extension = Regex("""(?i)\.(mp3|flac)$""")
    private val trackPrefix = Regex("""^\d{1,6}[.\-]\s*""")
    private val numberedCopy = Regex("""\s*\(\d+\)$""")
    private val marks = Regex("""\p{M}+""")
    private val separators = Regex("""[^\p{L}\p{N}]+""")
    private fun titleKey(value: String) = normalized(value.replace(extension, "").replace(trackPrefix, "").replace(numberedCopy, ""))
    private val folderScores = HashMap<String, Int>()
    private val artistKeys = artists.filterNotNull().flatMap {
        listOf(it) + it.split(Regex("""(?i)\s+(?:feat\.?|featuring|ft\.?|with|and|x|vs\.?)\s+|[;,/&、，；\u0000]"""))
    }.map(::normalized).filter(String::isNotBlank).distinct()
    private val albumKey = normalized(album.orEmpty())
    private val titleKeys = titles.filterNotNull().map {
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

    fun titleScore(path: String): Int = weight(titleKey(path.substringAfterLast('/')), titleKeys)

    fun fileScore(path: String): Int {
        val title = titleKey(path.substringAfterLast('/'))
        return folderScore(path.substringBeforeLast('/', "")) + weight(title, titleKeys) * 32 +
            weight(title, artistKeys) * 4
    }

    private fun normalized(value: String): String = Normalizer.normalize(value, Normalizer.Form.NFKD)
        .lowercase(Locale.ROOT).replace(marks, "")
        .replace(separators, " ").trim()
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

/** Name discovery and expensive media probing are separate. Claim a file only when processing
 * it; unclaimed siblings survive early returns and can be considered for the next song. */
internal class DestinationProbeQueue<K, T>(private val identity: (T) -> K) {
    private val pending = LinkedHashMap<K, T>()
    private val claimed = HashSet<K>()

    fun register(files: Iterable<T>) {
        for (file in files) if (identity(file) !in claimed) pending.putIfAbsent(identity(file), file)
    }
    fun claim(file: T): Boolean {
        val id = identity(file)
        pending.remove(id)
        return claimed.add(id)
    }
    fun prioritized(score: (T) -> Int): List<T> = pending.values.map { score(it) to it }
        .filter { it.first > 0 }.sortedByDescending { it.first }.map { it.second }
    fun remaining(score: (T) -> Int): List<T> = pending.values.map { score(it) to it }
        .sortedByDescending { it.first }.map { it.second }
}
