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

}
