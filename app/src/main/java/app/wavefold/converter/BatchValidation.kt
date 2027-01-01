package app.wavefold.converter

import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.Dispatchers

/** Check all fast, indexed routes before any miss triggers an exhaustive SAF walk.
 * An unresolved precheck is NOT an absence verdict. Keep queue order for the second
 * pass and release the claimed row while it is deferred. No encoder can start until
 * all deferred rows are fully validated. */
internal suspend fun <T,P:Any> runPrioritizedBatchPhases(
    tracks:List<T>,
    precheck:suspend(Int,T)->P?,
    validate:suspend(Int,T,P)->P?,
    onDeferred:suspend(T)->Unit={},
    onValidated:suspend(Int,T)->Unit={_,_->},
    onValidationFinished:suspend()->Unit={},
    convertBatch:suspend(List<Pair<Int,P>>)->Unit,
) {
    val deferred=ArrayList<Pair<Int,P>>()
    var validated=0
    for((index,track) in tracks.withIndex()) {
        coroutineContext.ensureActive()
        val entry=precheck(index,track)
        if(entry==null)onValidated(validated++,track)
        else { deferred.add(index to entry);onDeferred(track) }
    }
    val pending=ArrayList<Pair<Int,P>>()
    for((index,entry) in deferred) {
        coroutineContext.ensureActive()
        val track=tracks[index]
        validate(index,track,entry)?.let{pending.add(index to it)}
        onValidated(validated++,track)
    }
    coroutineContext.ensureActive()
    onValidationFinished()
    convertBatch(pending)
}

// Staging jobs are private and independent; return results in queue order even if
// the second encoder finishes first. An uncaught failure cancels the sibling.
internal suspend fun <T,R> stageIndependent(items:List<T>,stage:suspend(T)->R):List<R> = coroutineScope {
    require(items.size in 1..2)
    items.map { item->async(Dispatchers.IO){stage(item)} }.awaitAll()
}
