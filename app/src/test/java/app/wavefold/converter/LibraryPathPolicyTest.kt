package app.wavefold.converter

import org.junit.Assert.*
import org.junit.Test

class LibraryPathPolicyTest {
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
}
