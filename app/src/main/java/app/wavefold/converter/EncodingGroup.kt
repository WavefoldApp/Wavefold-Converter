package app.wavefold.converter

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

/** Structured concurrency: wait for all claimed work before pausing; a batch
 * cancellation interrupts every lane. Individual file errors are handled in the lane. */
internal suspend fun <T> runEncodingGroup(items:List<T>,parallel:Boolean,work:suspend(T)->Unit) {
    require(items.size<=4)
    if(parallel)coroutineScope{items.map{item->async{work(item)}}.awaitAll()}
    else for(item in items)work(item)
}
