package app.wavefold.converter

import org.junit.Assert.*
import org.junit.Test

class DirectConversionTest {
    @Test fun comparesNamesAcrossFoldersAndNumberedCopiesWithoutFuzzyAudioClaims() {
        assertEquals(DirectNames.family("01. Dance.MP3"),DirectNames.family("01. dance (2).mp3"))
        assertEquals(DirectNames.family("Café.flac"),DirectNames.family("Cafe\u0301 (31).FLAC"))
        assertNotEquals(DirectNames.family("01. Dance.mp3"),DirectNames.family("01. Dance (edit).mp3"))
        assertNotEquals(DirectNames.family("01. Dance.mp3"),DirectNames.family("01. Dance.flac"))
        assertEquals("01. Dance (3).mp3",DirectNames.copyName("01. Dance (2).mp3",3))
    }

    @Test fun directModeRetriesEarlierDuplicateButNeverReadsRemovedOriginal() {
        val track=Track("Track","source")
        val existing=LocalAudioConverter.Result(track,LocalAudioConverter.State.ALREADY_CONVERTED)
        assertTrue(completeFor(existing,false,true))
        assertFalse(completeFor(existing,false,false))
        assertTrue(completeFor(existing.copy(originalRemoved=true),false,false))
        assertTrue(completeFor(existing.copy(state=LocalAudioConverter.State.CANCELLED_FILE),false,false))
    }

    private class Files {
        val data=mutableMapOf("song.mp3" to "old","tmp.mp3" to "new")
        var failRename=false
        var invalidSize=false
        val deletions=mutableListOf<String>()
        fun swap():String=SafeReplacement.swap("song.mp3","tmp.mp3","song.mp3","tmp.mp3","backup.bak",
            rename={old,new->
                if(failRename && old=="tmp.mp3")error("rename failure")
                check(new !in data)
                data[new]=requireNotNull(data.remove(old))
                new
            },
            hasName={id,name->id==name && id in data},same={a,b->a==b},
            verify={id->!invalidSize && data[id]=="new"},
            deleteBackup={id->deletions.add(id);data.remove(id)})
    }
    @Test fun replacesOnlyAfterNewFileIsVerified() {
        val files=Files()
        assertEquals("song.mp3",files.swap())
        assertEquals(mapOf("song.mp3" to "new"),files.data)
        assertEquals(listOf("backup.bak"),files.deletions)
    }
    @Test fun failedRenameRestoresOriginalAndRetainsNewFile() {
        val files=Files().apply{failRename=true}
        assertTrue(runCatching{files.swap()}.isFailure)
        assertEquals(mapOf("song.mp3" to "old","tmp.mp3" to "new"),files.data)
        assertTrue(files.deletions.isEmpty())
    }
    @Test fun invalidReplacementRetainsRecoverableOriginal() {
        val files=Files().apply{invalidSize=true}
        assertTrue(runCatching{files.swap()}.isFailure)
        assertEquals(mapOf("song.mp3" to "new","backup.bak" to "old"),files.data)
        assertTrue(files.deletions.isEmpty())
    }
}
