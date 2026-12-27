package app.wavefold.converter

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ConversionQueueTest {
    private val first = Track("First", "content://media/1", "Artist")
    private val second = Track("Second", "content://media/2")
    private val selected = QueueSnapshot(tracks = listOf(first, second))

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
