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
    @Test fun batchEncoderReceivesOnlyPendingAfterAllValidation() = runBlocking {
        val validated=mutableListOf<Int>()
        runBatchPhases(listOf(1,2,3), validate={_,track->track.takeIf{it!=2}},
            convert={_,_,_->fail("Unexpected serial fallback")},
            onValidated={_,track->validated+=track},
            convertBatch={ pending->assertEquals(listOf(1,2,3),validated);assertEquals(listOf(0 to 1,2 to 3),pending) })
    }
    @Test fun stagesRunTogetherButResultsStayOrdered() = runBlocking {
        val firstStarted=kotlinx.coroutines.CompletableDeferred<Unit>()
        val secondFinished=kotlinx.coroutines.CompletableDeferred<Unit>()
        val results=kotlinx.coroutines.withTimeout(2000) {
            stageIndependent(listOf(1,2)){i->
                if(i==1){firstStarted.complete(Unit);secondFinished.await()}
                else {firstStarted.await();secondFinished.complete(Unit)}
                i
            }
        }
        assertEquals(listOf(1,2),results)
    }
    @Test fun stageFailureCancelsOtherWorker() = runBlocking {
        val active=kotlinx.coroutines.CompletableDeferred<Unit>()
        val cancelled=kotlinx.coroutines.CompletableDeferred<Unit>()
        try {
            kotlinx.coroutines.withTimeout(2000){
                stageIndependent(listOf(1,2)){i->
                    if(i==1){active.complete(Unit);try{kotlinx.coroutines.awaitCancellation()}finally{cancelled.complete(Unit)}}
                    else{active.await();throw IllegalStateException("encode failure")}
                }
            }
            fail("Expected failure")
        }catch(e:IllegalStateException){assertEquals("encode failure",e.message)}
        assertTrue(cancelled.isCompleted)
    }
}
