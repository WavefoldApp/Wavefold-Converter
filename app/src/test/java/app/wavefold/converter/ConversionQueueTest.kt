package app.wavefold.converter

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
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
            destinationKey="true:$target",running=true,validating=true,validationTotal=163)
            .batchFailure("Failed").copy(running=false,validating=false)
        assertTrue(failed.batchFailed)
        assertFalse(failed.cancelled)
        assertTrue(failed.results.isEmpty())
        assertEquals(163,failed.tracks.size)
        assertEquals(0,BatchProgress.from(failed).processed)
        assertTrue(items.all{failed.phase(it)==QueuePhase.STOPPED})
        assertTrue(failed.hasWorkFor(target,true,cleanup=true))
        assertTrue(failed.batchCancellation().cancelled)
        assertFalse(failed.batchCancellation().batchFailed)
    }
    @Test fun failureAndRetryPreserveCompletedAndAlreadyRemovedOriginals(){
        val completed=LocalAudioConverter.Result(first,LocalAudioConverter.State.ALREADY_CONVERTED,
            "Artist/Album/copy.mp3",cleanupRequested=true,originalRemoved=true,cleanupEligible=true)
        val failed=selected.copy(results=mapOf(first.localUri to completed)).batchFailure("Failed")
        assertEquals(QueuePhase.DUPLICATE,failed.phase(first))
        assertEquals(QueuePhase.STOPPED,failed.phase(second))
        assertTrue(completeFor(failed.results[first.localUri],cleanup=true))
        assertFalse(completeFor(failed.results[second.localUri],cleanup=true))
    }
    @Test fun destinationDuplicatesAreTerminalButNotReportedAsNewConversions() {
        val target = "content://local/tree/folder"
        val duplicate = LocalAudioConverter.Result(first, LocalAudioConverter.State.ALREADY_CONVERTED, "Artist/Album/renamed.flac")
        val state = QueueSnapshot(tracks = listOf(first), destinationKey = "true:$target", results = mapOf(first.localUri to duplicate))
        assertEquals(QueuePhase.DUPLICATE,state.phase(first))
        assertFalse(state.hasWorkFor(target,true))
        assertTrue(state.hasWorkFor(target,false))
        assertEquals(1,BatchProgress.from(state).processed)
        assertEquals(0,BatchProgress.from(state).saved)
    }

    @Test fun waitingTrackCanBeRemovedDuringBatchButActiveCannot() {
        val active = selected.copy(running = true,current = LocalAudioConverter.Progress(1,2,first,0.5f))
        assertFalse(active.canRemove(first))
        assertTrue(active.canRemove(second))
        val removed=active.copy(tracks=listOf(first))
        assertFalse(removed.canRemove(second))
        assertEquals(1,BatchProgress.from(removed).total)
    }

    @Test fun occupiedNamesAreBlockedWithoutClaimingAudioMatch() {
        val conflict = LocalAudioConverter.Result(first,LocalAudioConverter.State.DESTINATION_CONFLICT,"02. Alive.mp3")
        val state = selected.copy(results=mapOf(first.localUri to conflict))
        assertEquals(QueuePhase.CONFLICT,state.phase(first))
        assertFalse(conflict.originalRemoved)
        assertEquals(0,BatchProgress.from(state).saved)
    }

    @Test fun conflictCanBeRetriedAndCleanupCanBeEnabledAfterDetection() {
        val folder="content://local/tree/folder"
        val conflict=LocalAudioConverter.Result(first,LocalAudioConverter.State.DESTINATION_CONFLICT)
        val base=QueueSnapshot(tracks=listOf(first),destinationKey="true:$folder")
        assertTrue(base.copy(results=mapOf(first.localUri to conflict)).hasWorkFor(folder,true))
        val duplicate=LocalAudioConverter.Result(first,LocalAudioConverter.State.ALREADY_CONVERTED,cleanupEligible=true)
        val detected=base.copy(results=mapOf(first.localUri to duplicate))
        assertFalse(detected.hasWorkFor(folder,true))
        assertTrue(detected.hasWorkFor(folder,true,cleanup=true))
        val removed=detected.copy(results=mapOf(first.localUri to duplicate.copy(originalRemoved=true,cleanupRequested=true)))
        assertFalse(removed.hasWorkFor(folder,true,cleanup=true))
        assertFalse(removed.hasWorkFor("other",false))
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
}
