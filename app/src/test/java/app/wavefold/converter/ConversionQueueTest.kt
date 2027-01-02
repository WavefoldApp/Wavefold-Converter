package app.wavefold.converter

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class ConversionQueueTest {
    private val first = Track("First", "content://media/1", "Artist")
    private val second = Track("Second", "content://media/2")
    private val selected = QueueSnapshot(tracks = listOf(first, second))

    @Test fun destinationSelectionDoesNotRequireAnyWorkAndChangedFolderCanExportAgain() {
        val target = "content://com.android.externalstorage.documents/tree/primary%3AMusic"
        val different = "content://com.android.externalstorage.documents/tree/primary%3AOther"
        assertFalse(QueueSnapshot().hasWorkFor(target, true))
        assertFalse(selected.hasWorkFor(null, true))
        assertTrue(selected.hasWorkFor(target, true))
        val completed = selected.copy(destinationKey = "true:$target", results = selected.tracks.associate {
            it.localUri to LocalAudioConverter.Result(it, LocalAudioConverter.State.SAVED, it.title)
        })
        assertFalse(completed.hasWorkFor(target, true))
        assertTrue(completed.hasWorkFor(different, true))
        assertTrue(completed.hasWorkFor(target, false))
        assertTrue(completed.copy(results = completed.results - second.localUri).hasWorkFor(target, true))
    }

    @Test fun queueUsesActualFileProgressAndKeepsCompletedSeparate() {
        assertEquals(QueuePhase.READY, selected.phase(first))
        assertEquals(0f, selected.fraction(first))
        val running = selected.copy(running = true, current = LocalAudioConverter.Progress(1, 2, first, .45f))
        assertEquals(QueuePhase.CONVERTING, running.phase(first))
        assertEquals(.45f, running.fraction(first))
        assertEquals(QueuePhase.WAITING, running.phase(second))
        val completed = running.copy(results = mapOf(first.localUri to LocalAudioConverter.Result(first, LocalAudioConverter.State.SAVED, "First.flac")))
        assertEquals(QueuePhase.SAVED, completed.phase(first))
        assertEquals(1f, completed.fraction(first))
        assertEquals(QueuePhase.WAITING, completed.phase(second))
    }

    @Test fun cancellingKeepsSavedFilesAndDoesNotMarkPendingAsConverted() {
        val saved = LocalAudioConverter.Result(first, LocalAudioConverter.State.SAVED, "First.flac")
        val stopped = selected.copy(cancelled = true, results = mapOf(first.localUri to saved))
        assertEquals(QueuePhase.SAVED, stopped.phase(first))
        assertEquals(QueuePhase.STOPPED, stopped.phase(second))
        assertEquals(0f, stopped.fraction(second))
        assertTrue(stopped.results.containsKey(first.localUri))
    }

    @Test fun startupFailureIsNotVoluntaryCancellationAndKeepsAll163TracksRetryable(){
        val items=(1..163).map{Track("Track $it","content://media/$it")}
        val target="content://local/tree/folder"
        val failed=QueueSnapshot(tracks=items,target=AudioConversionPolicy.Format.MP3,
            destinationKey="true:$target",running=true)
            .batchFailure("Failed").copy(running=false)
        assertTrue(failed.batchFailed)
        assertFalse(failed.cancelled)
        assertTrue(failed.results.isEmpty())
        assertEquals(163,failed.tracks.size)
        assertEquals(0,BatchProgress.from(failed).processed)
        assertTrue(items.all{failed.phase(it)==QueuePhase.STOPPED})
        assertTrue(failed.hasWorkFor(target,true))
        assertTrue(failed.batchCancellation().cancelled)
        assertFalse(failed.batchCancellation().batchFailed)
    }
    @Test fun retryPreservesSavedExportsAndRemovedOriginals(){
        val completed=LocalAudioConverter.Result(first,LocalAudioConverter.State.SAVED,
            "Artist/Album/copy.mp3",cleanupRequested=true,originalRemoved=true)
        val failed=selected.copy(results=mapOf(first.localUri to completed)).batchFailure("Failed")
        assertEquals(QueuePhase.SAVED,failed.phase(first))
        assertEquals(QueuePhase.STOPPED,failed.phase(second))
        assertTrue(completeFor(failed.results[first.localUri]))
        assertFalse(completeFor(failed.results[second.localUri]))
        assertTrue(failed.resultsFor("different",false).containsKey(first.localUri))
    }
    @Test fun waitingTrackCanBeRemovedDuringBatchButActiveCannot() {
        val active = selected.copy(running = true,current = LocalAudioConverter.Progress(1,2,first,0.5f))
        assertFalse(active.canRemove(first))
        assertTrue(active.canRemove(second))
        val removed=active.copy(tracks=listOf(first))
        assertFalse(removed.canRemove(second))
        assertEquals(1,BatchProgress.from(removed).total)
    }

    @Test fun onlySavedFilesAreTerminalForRetry() {
        for(state in LocalAudioConverter.State.entries) {
            assertEquals(state==LocalAudioConverter.State.SAVED,completeFor(LocalAudioConverter.Result(first,state)))
        }
    }
    @Test fun rejectedOrFailedAreNeverMarkedSaved() {
        mapOf(LocalAudioConverter.State.SAME_FORMAT to QueuePhase.SKIPPED,
              LocalAudioConverter.State.UNSUPPORTED to QueuePhase.UNSUPPORTED,
              LocalAudioConverter.State.FAILED to QueuePhase.FAILED).forEach { (result, expected) ->
            val state = selected.copy(results = mapOf(first.localUri to LocalAudioConverter.Result(first, result)))
            assertEquals(expected, state.phase(first))
            assertEquals(0f, state.fraction(first))
        }
    }
    @Test fun queueMembershipUpdatesWhenRowsRemoved() {
        val tracks=(1..10000).map{Track("Track $it","file/$it")}
        assertTrue(QueueMembership.contains(tracks,"file/9999"))
        val next=tracks.filterNot{it.localUri=="file/9999"}
        assertFalse(QueueMembership.contains(next,"file/9999"))
        assertTrue(QueueMembership.contains(next,"file/10000"))
    }
    @Test fun occupiedNameIsNotSavedAndCanRetryWithSkipDisabled(){
        val folder="content://local/tree/folder"
        val result=LocalAudioConverter.Result(first,LocalAudioConverter.State.DESTINATION_EXISTS,"Artist/Album/song.mp3")
        val state=selected.copy(destinationKey="true:$folder",results=mapOf(first.localUri to result))
        assertEquals(QueuePhase.EXISTS,state.phase(first))
        assertTrue(state.phase(first).unconverted)
        assertFalse(result.originalRemoved)
        assertNull(result.cleanupReceipt)
        assertTrue(state.hasWorkFor(folder,true))
        assertEquals(0,BatchProgress.from(state).saved)
    }
}
