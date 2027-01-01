package app.wavefold.converter

import org.junit.Assert.*
import org.junit.Test

class DocumentIdGuardTest {
    @Test fun millionEntryIdentityGuardDoesNotMissExistingFiles() {
        val guard=DocumentIdGuard()
        repeat(1_000_000){guard.add("doc/$it")}
        repeat(1_000_000){assertTrue(guard.contains("doc/$it"))}
        assertFalse(guard.contains("new-document"))
    }
    @Test fun onePassNameMatcherPrefersExactOverNumberedCopy() {
        val matcher=LibraryPathPolicy.CollisionMatcher("01. Song.mp3")
        matcher.accept("01. Song (2).mp3")
        assertEquals("01. Song (2).mp3",matcher.result)
        matcher.accept("01. SONG.mp3")
        assertEquals("01. SONG.mp3",matcher.result)
    }
    @Test fun queueMembershipUpdatesWhenRowsRemoved() {
        val tracks=(1..10_000).map{Track("Track $it","file/$it")}
        assertTrue(QueueMembership.contains(tracks,"file/9999"))
        val next=tracks.filterNot{it.localUri=="file/9999"}
        assertFalse(QueueMembership.contains(next,"file/9999"))
        assertTrue(QueueMembership.contains(next,"file/10000"))
    }
    @Test fun directAlbumHintsAreBoundToSafeComponents() {
        val hints=DestinationSearchHints(listOf("../Artist", "Artist feat. Guest"),"../Album")
        assertTrue(hints.directAlbumFolders.isNotEmpty())
        assertTrue(hints.directAlbumFolders.all { it.split('/').size==2 && !it.split('/').contains("..") })
        val names=DestinationSearchHints(titles=listOf("01. Song.flac","../malicious")).directNames(AudioConversionPolicy.Format.MP3)
        assertTrue("01. Song.mp3" in names)
        assertTrue("01. Song (2).mp3" in names)
        assertTrue(names.all{!it.contains('/') && !it.contains('\\')})
    }
}
