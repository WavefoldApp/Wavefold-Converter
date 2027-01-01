package app.wavefold.converter

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Start the read-only index as soon as an authorized destination is selected, including
 * before audio selection. There is never a second scan beside conversion. Cancellation
 * preserves committed pages and unchanged headers. SAF does not guarantee a recursive
 * change token, so only a recent generation is reused for absence checks. A stale index
 * can still route live positive checks but must refresh before concluding absence. */
internal object DestinationIndexWarmup {
    private val gate = Mutex()
    private val lock = Any()
    private var job: Job? = null
    private var requested: Pair<Uri,AudioConversionPolicy.Format>? = null
    private data class Prepared(val key:Pair<Uri,AudioConversionPolicy.Format>,val generation:Long,val start:Long)
    private var prepared:Prepared?=null
    private const val FRESH_MS=60_000L
    private const val WARMUP_MS=180_000L

    fun prepare(scope: CoroutineScope, context: Context, tree: Uri, format: AudioConversionPolicy.Format) {
        if (!LibraryOutput.allowedTree(tree) || ConversionSession.state.value.running) return
        synchronized(lock) {
            if (ConversionSession.state.value.running) return
            val next=tree to format
            val fresh=prepared?.let { it.key==next && android.os.SystemClock.elapsedRealtime()-it.start in 0L..FRESH_MS }==true
            if(requested==next && (job?.isActive==true || fresh))return
            job?.cancel()
            requested=tree to format
            prepared=null
            val key=tree to format
            val started=android.os.SystemClock.elapsedRealtime()
            job=scope.launch(Dispatchers.IO,start=CoroutineStart.LAZY) {
                gate.withLock {
                    if (!ConversionSession.state.value.running) {
                        try {
                            val destination=LibraryOutput(context,tree)
                            withTimeoutOrNull(WARMUP_MS) {
                                val duplicates=DestinationDuplicates(context,destination,format,context.cacheDir)
                                synchronized(lock) {
                                    if(requested==key)prepared=Prepared(key,duplicates.generation,started)
                                }
                                duplicates.prime()
                            }
                        } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                        catch (_: Exception) {
                            // Optional optimization only; conversion still validates via SAF.
                        }
                    }
                }
            }.also { it.start() }
        }
    }

    fun cancel() = synchronized(lock) { job?.cancel() }

    suspend fun stopAndAwait(tree:Uri,format:AudioConversionPolicy.Format):Long? {
        cancel()
        // Wait for current header readers and committed index pages. Reuse only the same
        // immediately preceding preparation session; an older snapshot requires a fresh scan.
        gate.withLock { }
        return synchronized(lock) {
            val saved=prepared
            prepared=null
            requested=null
            job=null
            saved?.takeIf { it.key==(tree to format) &&
                android.os.SystemClock.elapsedRealtime()-it.start in 0L..FRESH_MS }?.generation
        }
    }
}
