package app.wavefold.converter

import java.util.concurrent.atomic.AtomicLong

/** Aggregate troubleshooting measurements, no paths, titles, or other user media data. */
internal class BatchTiming {
    private val started=System.nanoTime()
    private val validation=AtomicLong()
    private val encoding=AtomicLong()
    private val writing=AtomicLong()
    private val workers=AtomicLong(1)
    enum class Stage { VALIDATION, ENCODING, WRITING }
    suspend fun <T> measure(stage:Stage,block:suspend()->T):T {
        val before=System.nanoTime()
        return try{block()}finally{
            val elapsed=(System.nanoTime()-before).coerceAtLeast(0)
            when(stage){Stage.VALIDATION->validation;Stage.ENCODING->encoding;Stage.WRITING->writing}.addAndGet(elapsed)
        }
    }
    fun usedWorkers(count:Int){workers.updateAndGet{maxOf(it,count.toLong())}}
    fun summary():String = "elapsed_ms="+(System.nanoTime()-started)/1_000_000+
        " validation_ms="+validation.get()/1_000_000+" encoder_worker_ms="+encoding.get()/1_000_000+
        " export_ms="+writing.get()/1_000_000+" max_workers="+workers.get()
}
