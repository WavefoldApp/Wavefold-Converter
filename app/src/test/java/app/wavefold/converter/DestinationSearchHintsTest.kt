package app.wavefold.converter

import org.junit.Assert.*
import org.junit.Test

class DestinationSearchHintsTest {
    @Test fun combinesArtistAlbumAndOriginalTitle() {
        val hints = DestinationSearchHints(listOf("Beyoncé feat. Jay-Z", "Various Artists"), "Alive",
            listOf("After You", "13. After You.flac"))
        assertTrue(hints.folderScore("Library/Beyonce/Alive/") > hints.folderScore("Library/Beyonce/Other/"))
        assertTrue(hints.folderScore("Jay-Z/") > hints.folderScore("Someone Else/"))
        assertTrue(hints.folderScore("Various Artists/") > hints.folderScore("Other/"))
        assertTrue(hints.fileScore("Archive/13. After You (2).mp3") > hints.fileScore("Archive/Other Song.mp3"))
        assertTrue(hints.folderScore("Notbeyonce/") == 0)
    }

    @Test fun allCollaboratorsAndMultiValueTagsArePrioritized() {
        val hints = DestinationSearchHints(listOf("Gryffin; Illenium & Daya", "Various Artists"))
        for (artist in listOf("Gryffin", "Illenium", "Daya", "Various Artists")) {
            assertTrue(artist, hints.folderScore("$artist/") > 0)
        }
    }

    @Test fun titleAloneCanFindRenamedFolderAndMissingTagsHaveFallback() {
        val hints = DestinationSearchHints(titles = listOf("01. Dance (edit).flac"))
        assertTrue(hints.fileScore("Moved/01. Dance (edit) (2).mp3") >
            hints.fileScore("Artist/Unrelated.mp3"))
        assertEquals(0, DestinationSearchHints().fileScore("any/folder/name.mp3"))
    }

    @Test fun scansArtistFirstAndResumesWithoutRescanning() {
        val root = ""
        val frontier = DestinationFrontier(root, { it }, { it })
        val tree = mapOf(root to listOf("Other/", "Gryffin/", "Daya/"),
            "Gryffin/" to listOf("Gryffin/Alive/"), "Other/" to listOf("Other/Archive/"))
        val visited = mutableListOf<String>()
        fun scan(hints: DestinationSearchHints) = frontier.batches(hints, {}) {
            visited.add(it)
            tree[it].orEmpty() to it
        }
        val first = scan(DestinationSearchHints(listOf("Gryffin"), "Alive")).take(3).toList()
        assertEquals(listOf(root, "Gryffin/", "Gryffin/Alive/"), first)
        val next = scan(DestinationSearchHints(listOf("Daya"))).first()
        assertEquals("Daya/", next)
        // Even a renamed track under an unrelated artist/archive gets inspected on a miss.
        assertEquals(listOf("Other/", "Other/Archive/"), scan(DestinationSearchHints()).toList())
        assertEquals(visited.size, visited.distinct().size)
        assertTrue(scan(DestinationSearchHints()).none())
    }

    @Test fun artistHitAvoidsHundredsOfUnrelatedFolders() {
        val frontier = DestinationFrontier("", { it }, { it })
        val visited = mutableListOf<String>()
        val expected = "Gryffin/Alive/"
        val found = frontier.batches(DestinationSearchHints(listOf("Gryffin"), "Alive"), {}) {
            visited.add(it)
            val children = when (it) {
                "" -> (1..500).map { n -> "Artist $n/" } + "Gryffin/"
                "Gryffin/" -> listOf(expected)
                else -> emptyList()
            }
            children to it
        }.first { it == expected }
        assertEquals(expected, found)
        assertEquals(3, visited.size)
    }

    @Test fun directoryAliasesCannotCauseInfiniteTraversal() {
        val frontier = DestinationFrontier("root", { it }, { it })
        val found = frontier.batches(DestinationSearchHints(), {}) {
            (if (it == "root") listOf("a", "a") else listOf("root")) to it
        }.toList()
        assertEquals(listOf("root", "a"), found)
    }
}
