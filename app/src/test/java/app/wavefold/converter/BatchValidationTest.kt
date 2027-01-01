package app.wavefold.converter

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class BatchValidationTest {
    @Test fun fullQueueIsCheckedBeforeEncodingOnlyMissingTracks() = runBlocking {
        val events = mutableListOf<String>()
        runBatchPhases(listOf("duplicate", "missing", "duplicate2", "missing2"),
            validate = { _, track -> events += "check:$track"; track.takeIf { it.startsWith("missing") } },
            convert = { _, track, prepared -> assertEquals(track, prepared); events += "encode:$track" })
        assertEquals(listOf("check:duplicate", "check:missing", "check:duplicate2", "check:missing2", "encode:missing", "encode:missing2"), events)
    }

    @Test fun cancelledValidationNeverStartsEncoder() = runBlocking {
        val encoded = mutableListOf<String>()
        try {
            runBatchPhases(listOf("one", "two"), validate = { _, track ->
                if (track == "two") throw CancellationException(); track
            }, convert = { _, track, _ -> encoded += track })
            fail("Expected cancellation")
        } catch (_: CancellationException) { }
        assertTrue(encoded.isEmpty())
    }

    @Test fun removedTracksAndTerminalChecksDoNotReachEncoding() = runBlocking {
        val live = mutableSetOf(1, 2, 3)
        val encoded = mutableListOf<Int>()
        val validated = mutableListOf<Int>()
        runBatchPhases(listOf(1, 2, 3, 4),
            validate = { _, track -> if (track in live && track != 2) track else null },
            convert = { _, track, _ -> if (track in live) encoded += track },
            onValidated = { _, track -> validated += track; if (track == 3) live.remove(1) },
            onValidationFinished = { assertEquals(listOf(1, 2, 3, 4), validated) })
        assertEquals(listOf(3), encoded)
    }
}
