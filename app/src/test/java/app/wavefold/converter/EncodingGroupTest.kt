package app.wavefold.converter

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class EncodingGroupTest {
    @Test fun fourWorkersActuallyOverlapAndAllFinishBeforePauseBoundary()=runBlocking {
        val started=mutableListOf<Int>()
        val release=CompletableDeferred<Unit>()
        val job=launch {runEncodingGroup(listOf(1,2,3,4),true){started.add(it);release.await()}}
        withTimeout(2000){while(started.size!=4)yield()}
        assertEquals(setOf(1,2,3,4),started.toSet())
        assertTrue(job.isActive)
        release.complete(Unit)
        job.join()
        assertTrue(job.isCompleted)
    }
    @Test fun resourcePressureRunsSeriallyAndCancellationStopsAllWorkers()=runBlocking {
        val serial=mutableListOf<Int>()
        runEncodingGroup(listOf(1,2,3),false){serial.add(it)}
        assertEquals(listOf(1,2,3),serial)
        var started=0
        var stopped=0
        val job=launch {runEncodingGroup(listOf(1,2,3),true){
            started++
            try{awaitCancellation()}finally{stopped++}
        }}
        withTimeout(2000){while(started<3)yield()}
        job.cancelAndJoin()
        assertEquals(3,stopped)
    }
    @Test fun skippedWorkDoesNotStopOtherConcurrentLanes()=runBlocking {
        val finished=mutableListOf<Pair<Int,LocalAudioConverter.State>>()
        runEncodingGroup(listOf(1,2,3,4),true){index->
            if(index==2)finished.add(index to LocalAudioConverter.State.DESTINATION_EXISTS)
            else {yield();finished.add(index to LocalAudioConverter.State.SAVED)}
        }
        assertEquals(4,finished.size)
        assertEquals(3,finished.count{it.second==LocalAudioConverter.State.SAVED})
        assertEquals(1,finished.count{it.second==LocalAudioConverter.State.DESTINATION_EXISTS})
    }
}
