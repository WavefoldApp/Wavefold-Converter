package app.wavefold.converter

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class BatchValidationTest {
    @Test fun removedTracksAndTerminalChecksDoNotReachEncoding() = runBlocking {
        val live=mutableSetOf(1,2,3)
        val validated=mutableListOf<Int>()
        runPrioritizedBatchPhases(listOf(1,2,3,4),
            precheck={_,t->t.takeIf{it in live && it!=2}},
            validate={_,t,p->p.takeIf{t in live}},
            onDeferred={if(it==3)live.remove(1)},
            onValidated={_,t->validated+=t},
            onValidationFinished={assertEquals(setOf(1,2,3,4),validated.toSet())},
            convertBatch={pending->assertEquals(listOf(2 to 3),pending)})
    }
    @Test fun fastChecksForEntireQueuePrecedeAnyExhaustiveScan(){runBlocking {
        val events=mutableListOf<String>()
        val counts=mutableListOf<Int>()
        runPrioritizedBatchPhases(listOf("missing1","known","missing2","known2"),
            precheck={_,track->events+="fast:$track";track.takeIf{it.startsWith("missing")}},
            validate={_,track,p->events+="full:$track";assertEquals(track,p);p},
            onDeferred={events+="release:$it"},
            onValidated={index,_->counts+=index},
            onValidationFinished={events+="validated"},
            convertBatch={pending->assertEquals(listOf(0 to "missing1",2 to "missing2"),pending);events+="convert"})
        assertEquals(listOf(0,1,2,3),counts)
        assertEquals(listOf("fast:missing1","release:missing1","fast:known","fast:missing2","release:missing2","fast:known2","full:missing1","full:missing2","validated","convert"),events)
    }}
    @Test fun prioritizedChecksNeverTreatAnInconclusiveHintAsMissing(){runBlocking {
        var converted=false
        try {
            runPrioritizedBatchPhases(listOf(1,2),precheck={_,t->t},
                validate={_,_,_->throw CancellationException()},convertBatch={converted=true})
            fail("Expected cancellation")
        }catch(_:CancellationException){}
        assertFalse(converted)
    }}
    @Test fun allKnownCopiesCauseNoExhaustiveScanOrEncoder(){runBlocking {
        var completed=false
        val terminal=mutableListOf<Int>()
        runPrioritizedBatchPhases((1..100).toList(),precheck={_,_->null as Int?},
            validate={_,_,_->error("Should not scan")},onValidated={count,_->terminal+=count},
            onValidationFinished={completed=true},convertBatch={assertTrue(it.isEmpty())})
        assertTrue(completed);assertEquals((0..99).toList(),terminal)
    }}
    @Test fun cancellationInQuickPassPreventsScanAndEncoding(){runBlocking {
        var scanned=false;var converted=false
        try {
            runPrioritizedBatchPhases(listOf(1,2,3),precheck={_,t->if(t==2)throw CancellationException() else t},
                validate={_,_,p->scanned=true;p},convertBatch={converted=true})
            fail("Expected cancellation")
        }catch(_:CancellationException){}
        assertFalse(scanned);assertFalse(converted)
    }}
    @Test fun coldQueueChecksAllBeforeAnyConversionAndKeepsOrder(){runBlocking {
        val checked=mutableListOf<Int>()
        runPrioritizedBatchPhases(listOf(1,2,3),precheck={_,t->t},validate={_,t,p->checked+=t;p.takeUnless{it==2}},
            onValidationFinished={assertEquals(listOf(1,2,3),checked)},
            convertBatch={assertEquals(listOf(0 to 1,2 to 3),it)})
    }}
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
