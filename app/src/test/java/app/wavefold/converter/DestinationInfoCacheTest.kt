package app.wavefold.converter

import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class DestinationInfoCacheTest {
    private val stamp = DestinationInfoCache.Key(15732, 12345)
    private val entry = DestinationInfoCache.Entry(stamp, AudioConversionPolicy.Format.MP3, 2, 240_000_000L)

    @Test fun persistsOnlyUnchangedMediaHeaders() {
        val folder = Files.createTempDirectory("wavefold-index").toFile()
        try {
            val file = folder.resolve("index")
            DestinationInfoCache(file).apply {
                put("tree/a", entry); put("tree/b", entry); save()
            }
            DestinationInfoCache(file).apply {
                assertEquals(entry, get("tree/a", stamp))
                assertNull(get("tree/b", stamp.copy(modified = 12346)))
                assertNull(get("tree/a", null))
                assertNull(get("tree/a", stamp.copy(size = 0)))
                assertNull(get("tree/c", stamp))
                assertNull(get("tree/a", stamp.copy(size = 15733)))
                save()
            }
            assertNull(DestinationInfoCache(file).get("tree/a", stamp))
            assertFalse(file.readBytes().toString(Charsets.UTF_8).contains("tree/a"))
        } finally { folder.deleteRecursively() }
    }

    @Test fun corruptCacheNeverBreaksConversion() {
        val folder = Files.createTempDirectory("wavefold-index").toFile()
        try {
            val file = folder.resolve("index")
            file.writeText("corrupt")
            assertNull(DestinationInfoCache(file).get("a", stamp))
            DestinationInfoCache(file).apply { put("a",entry); save() }
            assertEquals(entry, DestinationInfoCache(file).get("a",stamp))
        } finally { folder.deleteRecursively() }
    }

    @Test fun largeLibraryHeadersAreReusableAfterRestart() {
        val folder = Files.createTempDirectory("wavefold-index").toFile()
        try {
            val file = folder.resolve("index")
            val count = 10_000
            val initial = DestinationInfoCache(file)
            repeat(count) { initial.put("tree/$it", entry) }
            initial.save()
            val reopened = DestinationInfoCache(file)
            var probes = 0
            repeat(count) {
                val current = if (it % 1000 == 0) stamp.copy(modified = 12346) else stamp
                if (reopened.get("tree/$it", current) == null) probes++
            }
            assertEquals(10, probes)
        } finally { folder.deleteRecursively() }
    }

    @Test fun exactTitleOnlyProbesOneOfThousandsAndRetainsAllOtherFiles() {
        val pending = DestinationProbeQueue<String,String> { it }
        val paths = (1..10_000).map { "Library/Other/Track $it.mp3" } + "Library/Artist/02. Actual Track (2).mp3"
        pending.register(paths)
        val hints = DestinationSearchHints(listOf("Artist"), titles = listOf("Actual Track"))
        val priority = pending.prioritized { hints.titleScore(it) }
        assertEquals(listOf(paths.last()), priority)
        assertTrue(pending.claim(priority.single()))
        pending.register(paths)
        assertFalse(pending.claim(priority.single()))
        val remaining = pending.remaining { hints.fileScore(it) }
        assertEquals(10_000, remaining.size)
        assertTrue(remaining.contains(paths.first()))
    }
}
