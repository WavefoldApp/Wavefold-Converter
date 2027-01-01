package app.wavefold.converter

import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.Dispatchers

/**
 * The destination is validated once for the complete queue before encoding.
 * Only undecided inputs are retained for the conversion phase; completed or
 * removed items never enter the encoder. Callbacks claim/check live membership.
 */
internal suspend fun <T, P : Any> runBatchPhases(
    tracks: List<T>,
    validate: suspend (Int, T) -> P?,
    convert: suspend (Int, T, P) -> Unit,
    onValidated: suspend (Int, T) -> Unit = { _, _ -> },
    onValidationFinished: suspend () -> Unit = {},
    convertBatch: (suspend (List<Pair<Int, P>>) -> Unit)? = null,
) {
    data class Pending<P>(val index: Int, val prepared: P)
    val pending = ArrayList<Pending<P>>()
    for ((index, track) in tracks.withIndex()) {
        coroutineContext.ensureActive()
        validate(index, track)?.let { pending.add(Pending(index, it)) }
        onValidated(index, track)
    }
    onValidationFinished()
    if (convertBatch != null) {
        convertBatch(pending.map { it.index to it.prepared })
        return
    }
    for ((index, prepared) in pending) {
        coroutineContext.ensureActive()
        convert(index, tracks[index], prepared)
    }
}


// Staging jobs are private and independent; return results in queue order even if
// the second encoder finishes first. An uncaught failure cancels the sibling.
internal suspend fun <T,R> stageIndependent(items:List<T>,stage:suspend(T)->R):List<R> = coroutineScope {
    require(items.size in 1..2)
    items.map { item->async(Dispatchers.IO){stage(item)} }.awaitAll()
}
