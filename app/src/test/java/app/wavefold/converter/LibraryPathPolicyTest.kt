package app.wavefold.converter

import org.junit.Assert.*
import org.junit.Test

class LibraryPathPolicyTest {
    @Test fun libraryUsesOriginalAlbumPositionAndTitleForBothFormats() {
        val mp3 = AudioConversionPolicy.Format.MP3
        val flac = AudioConversionPolicy.Format.FLAC
        assertEquals("01. Dance (edit).mp3", LibraryPathPolicy.exportName(true, "other.flac", "Dance (edit)", "1/12", mp3))
        assertEquals("07. Café (Live).flac", LibraryPathPolicy.exportName(true, "01. wrong.mp3", "Café (Live)", "07/12", flac))
        assertEquals("103. A.B.flac", LibraryPathPolicy.exportName(true, "random.mp3", "A.B", "103", flac))
        assertEquals("02. Second.flac", LibraryPathPolicy.exportName(true, "anything.mp3", "Second", "2", flac))
        assertEquals("01. First.flac", LibraryPathPolicy.exportName(true, "anything.mp3", "First", "1", flac))
    }

    @Test fun missingTagsPreserveKnownOriginalNameAndNeverInventPosition() {
        val flac = AudioConversionPolicy.Format.FLAC
        assertEquals("03. Original.flac", LibraryPathPolicy.exportName(true, "03. Original.mp3", null, null, flac))
        assertEquals("08. Original.flac", LibraryPathPolicy.exportName(true, "03. Original.mp3", null, "8/12", flac))
        assertEquals("Unnumbered.flac", LibraryPathPolicy.exportName(true, "random.mp3", "Unnumbered", "0", flac))
        assertEquals("Original.flac", LibraryPathPolicy.exportName(true, "Original.mp3", null, "invalid", flac))
        assertEquals("raw name.mp3", LibraryPathPolicy.exportName(false, "raw name.mp3", "Different", "7", flac))
        assertEquals("04. A_B.flac", LibraryPathPolicy.exportName(true, "raw.mp3", "A/B", "4", flac))

    }

    @Test fun albumArtistKeepsCompilationTracksTogether() {
        assertEquals("Various Artists", LibraryPathPolicy.artist("Various Artists", "Artist A", "Unknown"))
        assertEquals("Various Artists", LibraryPathPolicy.artist("Various Artists", "Artist B", "Unknown"))
        assertEquals("Artist A", LibraryPathPolicy.artist(" ", "Artist A", "Unknown"))
        assertEquals("Artista desconhecido", LibraryPathPolicy.artist(null, null, "Artista desconhecido"))
    }

    @Test fun untrustedMetadataCannotChoosePathsOrReservedNames() {
        listOf("../Music", "a/b", "a\\b", "bad\u0000name", "C:drive", ".", "..", "  ").forEach {
            val name = LibraryPathPolicy.component(it, "Unknown Album")
            assertTrue(name.isNotBlank())
            assertFalse(name.contains('/')); assertFalse(name.contains('\\')); assertFalse(name.contains(':'))
            assertFalse(name.startsWith('.')); assertFalse(name.contains('\u0000'))
        }
        assertEquals("_CON", LibraryPathPolicy.component("CON", "Unknown"))
        assertEquals("Álbum desconhecido", LibraryPathPolicy.component(null, "Álbum desconhecido"))
    }

    @Test fun unicodeComponentsAreCanonicalAndBounded() {
        assertEquals(LibraryPathPolicy.key("Café"), LibraryPathPolicy.key("CAFE\u0301"))
        val name = LibraryPathPolicy.component("😀".repeat(90), "Unknown")
        assertTrue(name.toByteArray(Charsets.UTF_8).size <= 120)
        assertEquals("😀".repeat(30), name)
    }
    @Test fun providerAlternativesAndNameFamiliesAreConservative(){
        assertTrue(LibraryPathPolicy.numberedAlternative("Song.mp3","Song (1).mp3"))
        assertTrue(LibraryPathPolicy.numberedAlternative("Café.mp3","CAFE\u0301 (23).MP3"))
        assertFalse(LibraryPathPolicy.numberedAlternative("Song.mp3","Song (Live).mp3"))
        assertEquals("song.mp3",OutputNameIndex.family("song (2).mp3"))
        assertEquals("song (live).mp3",OutputNameIndex.family("song (live).mp3"))
    }
}
