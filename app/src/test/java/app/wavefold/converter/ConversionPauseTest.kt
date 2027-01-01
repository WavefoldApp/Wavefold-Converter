package app.wavefold.converter

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test

class ConversionPauseTest {
    private val first = Track("First", "content://media/1")
    private val second = Track("Second", "content://media/2")
    private val saved = LocalAudioConverter.Result(first, LocalAudioConverter.State.SAVED)
    private val running = QueueSnapshot(tracks = listOf(first,second), running = true,
        results = mapOf(first.localUri to saved))

    @Test fun pauseBlocksNextTrackAndResumeRetainsCompletedProgress() = runBlocking {
        val state = MutableStateFlow(running.requestPause(true))
        var resumed = false
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            awaitBatchResume(state, { state.value = state.value.copy(paused = true) },
                { state.value = state.value.copy(paused = false) })
            resumed = true
        }
        assertTrue(state.value.paused)
        assertFalse(resumed)
        assertEquals(50, BatchProgress.from(state.value).percent)
        assertTrue(state.value.canRemove(second))
        state.value = state.value.requestPause(false)
        job.join()
        assertTrue(resumed)
        assertFalse(state.value.paused)
        assertEquals(QueuePhase.SAVED, state.value.phase(first))
    }

    @Test fun cancelWhilePausedDoesNotResumeOrStartAnotherTrack() = runBlocking {
        val state = MutableStateFlow(running.requestPause(true))
        var resumed = false
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            awaitBatchResume(state, {}, { resumed = true })
        }
        job.cancelAndJoin()
        assertFalse(resumed)
        assertEquals(saved, state.value.results[first.localUri])
    }

    @Test fun removingAllWaitingTracksUnblocksPausedBatch() = runBlocking {
        val state = MutableStateFlow(running.requestPause(true))
        var finished = false
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            awaitBatchResume(state, {}, {})
            finished = true
        }
        assertFalse(finished)
        state.value = state.value.copy(tracks = listOf(first))
        job.join()
        assertTrue(finished)
        assertEquals(100, BatchProgress.from(state.value).percent)
    }

    @Test fun noPauseWhenIdleAndActiveTrackIsNotMisrepresented() {
        assertFalse(QueueSnapshot().requestPause(true).pauseRequested)
        val active = running.copy(current = LocalAudioConverter.Progress(2, 2, second, .5f)).requestPause(true)
        assertFalse(active.paused)
        assertEquals(75, BatchProgress.from(active).percent)
        assertEquals(QueuePhase.CONVERTING, active.phase(second))
        assertFalse(active.canRemove(second))
    }
}
