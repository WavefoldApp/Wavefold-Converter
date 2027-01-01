package app.wavefold.converter

import org.junit.Assert.*
import org.junit.Test

class BatchProgressTest {
    private val first = Track("First", "content://media/1", "Artist")
    private val second = Track("Second", "content://media/2")
    private val third = Track("Third", "content://media/3")
    private val queue = QueueSnapshot(tracks = listOf(first, second, third), running = true)
    private fun progress(track: Track, value: Float) = LocalAudioConverter.Progress(
        queue.tracks.indexOf(track) + 1, queue.tracks.size, track, value)
    private fun result(track: Track, state: LocalAudioConverter.State) =
        LocalAudioConverter.Result(track, state)
    private fun close(expected: Float, actual: Float) = assertEquals(expected, actual, 0.000001f)

    @Test fun cachedProgressDoesNotRescanTenThousandTracksOnEachTick() {
        val source = (1..10_000).map { Track("Track $it", "content://media/$it") }
        var reads = 0
        val tracked = object : AbstractList<Track>() {
            override val size = source.size
            override fun get(index: Int): Track { reads++; return source[index] }
        }
        val cache = BatchProgress.Companion.Cache()
        val active = source.last()
        val initial = QueueSnapshot(tracks = tracked, running = true)
        cache.from(initial)
        val initialReads = reads
        for (i in 1..1000) {
            val fraction = i / 1000f
            val actual = cache.from(initial.copy(current = LocalAudioConverter.Progress(1, source.size, active, fraction)))
            assertEquals(active, actual.active)
            close(fraction / 10_000, actual.fraction)
        }
        assertEquals(initialReads, reads)
        val done = initial.copy(results = mapOf(active.localUri to result(active, LocalAudioConverter.State.SAVED)))
        assertEquals(1, cache.from(done).saved)
        assertEquals(0, cache.from(done.copy(tracks = emptyList())).saved)
        assertEquals(1, cache.from(done).processed)
        assertEquals(0, cache.from(initial).processed)
    }

    @Test fun activeItemNeverCountsTwiceWhenResultArrives() {
        val converting = queue.copy(current = progress(first, .6f))
        val inProgress = BatchProgress.from(converting)
        assertEquals(first, inProgress.active)
        assertEquals(0, inProgress.processed)
        close(.2f, inProgress.fraction)
        val exported = converting.copy(current = progress(first, 1f))
        val completed = exported.copy(results = mapOf(first.localUri to result(first, LocalAudioConverter.State.SAVED)))
        val final = BatchProgress.from(completed)
        close(1f / 3f, final.fraction)
        assertEquals(1, final.processed)
        assertEquals(1, final.saved)
        assertNull(final.active)
        assertTrue(final.fraction >= BatchProgress.from(exported).fraction)
        val next = completed.copy(current = progress(second, 0f))
        close(final.fraction, BatchProgress.from(next).fraction)
    }

    @Test fun allTerminalOutcomesCountAsProcessedButOnlySavedIsConverted() {
        val completed = queue.copy(running = false, results = mapOf(
            first.localUri to result(first, LocalAudioConverter.State.SAVED),
            second.localUri to result(second, LocalAudioConverter.State.UNSUPPORTED),
            third.localUri to result(third, LocalAudioConverter.State.FAILED)
        ))
        val summary = BatchProgress.from(completed)
        assertEquals(3, summary.total)
        assertEquals(3, summary.processed)
        assertEquals(1, summary.saved)
        assertEquals(100, summary.percent)
        close(1f, summary.fraction)
    }

    @Test fun retryIncludesPreviouslySavedFilesWithoutUsingAttemptIndex() {
        val p = LocalAudioConverter.Progress(1, 2, second, .5f)
        val active = queue.copy(current = p, results = mapOf(first.localUri to result(first, LocalAudioConverter.State.SAVED)))
        val summary = BatchProgress.from(active)
        assertEquals(3, summary.total)
        assertEquals(1, summary.processed)
        assertEquals(1, summary.saved)
        assertEquals(second, summary.active)
        assertEquals(50, summary.percent)
        close(.5f, summary.fraction)
    }

    @Test fun fallbackDoesNotResetActiveProgressAndNewTrackStartsAtZero() {
        val active = queue.copy(current = progress(first, .4f))
        close(.4f, BatchProgress.acceptProgress(active, progress(first, .02f))!!.fraction)
        close(.4f, BatchProgress.acceptProgress(active, progress(first, Float.NaN))!!.fraction)
        val done = active.copy(results = mapOf(first.localUri to result(first, LocalAudioConverter.State.SAVED)))
        close(0f, BatchProgress.acceptProgress(done, progress(second, 0f))!!.fraction)
        assertEquals(done.current, BatchProgress.acceptProgress(done, progress(first, 1f)))
    }

    @Test fun cancellationCountsOnlyCommittedResultsAndEmptyQueueIsZero() {
        val cancelled = queue.copy(running = false, cancelled = true, current = progress(second, .8f),
            results = mapOf(first.localUri to result(first, LocalAudioConverter.State.SAVED)))
        val summary = BatchProgress.from(cancelled)
        assertNull(summary.active)
        assertEquals(1, summary.processed)
        close(1f / 3f, summary.fraction)
        assertEquals(0, BatchProgress.from(QueueSnapshot()).percent)
    }


    @Test fun callbacksFromOtherBatchesCannotAppearAsActiveProgress() {
        val outsider = Track("Outside", "content://media/999")
        val active = queue.copy(current = progress(first, .3f),
            results = mapOf(outsider.localUri to result(outsider, LocalAudioConverter.State.SAVED)))
        val summary = BatchProgress.from(active)
        assertEquals(0, summary.processed)
        assertEquals(0, summary.saved)
        assertEquals(first, summary.active)
        assertEquals(active.current, BatchProgress.acceptProgress(active, progress(outsider, 1f)))
        assertEquals(active.current, BatchProgress.acceptProgress(active.copy(running = false), progress(second, .9f)))
    }

    @Test fun lastExportEventDoesNotShowGlobalCompletionBeforeResult() {
        val finalTrack = QueueSnapshot(tracks = listOf(first), running = true,
            current = LocalAudioConverter.Progress(1, 1, first, 1f))
        val pending = BatchProgress.from(finalTrack)
        assertEquals(99, pending.percent)
        assertTrue(pending.fraction < 1f)
        val finished = finalTrack.copy(results = mapOf(first.localUri to result(first, LocalAudioConverter.State.SAVED)))
        assertEquals(100, BatchProgress.from(finished).percent)
    }
    @Test fun independentWorkersHaveMonotonicPerTrackAndAggregateProgress(){
        val firstActive=BatchProgress.record(queue,progress(first,.4f))
        val both=BatchProgress.record(firstActive,progress(second,.6f))
        close(1f/3f,BatchProgress.from(both).fraction)
        assertFalse(both.canRemove(first));assertFalse(both.canRemove(second));assertTrue(both.canRemove(third))
        assertEquals(first,BatchProgress.from(both).active)
        val stale=BatchProgress.record(both,progress(first,.1f))
        close(.4f,stale.fraction(first))
        val finished=BatchProgress.retire(stale.copy(results=mapOf(first.localUri to result(first,LocalAudioConverter.State.SAVED))),first)
        close(1.6f/3f,BatchProgress.from(finished).fraction)
        assertEquals(second,BatchProgress.from(finished).active)
        assertEquals(QueuePhase.CONVERTING,finished.phase(second))
    }
}
