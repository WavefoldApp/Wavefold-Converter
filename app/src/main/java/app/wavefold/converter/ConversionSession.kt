package app.wavefold.converter

import android.net.Uri
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.ensureActive

internal data class QueueSnapshot(
    val tracks: List<Track> = emptyList(),
    val target: AudioConversionPolicy.Format = AudioConversionPolicy.Format.FLAC,
    val loading: Boolean = false,
    val running: Boolean = false,
    val pauseRequested: Boolean = false,
    val paused: Boolean = false,
    val current: LocalAudioConverter.Progress? = null,
    val activeProgress: Map<String, LocalAudioConverter.Progress> = emptyMap(),
    val validationTotal: Int = 0,
    val validated: Int = 0,
    val validating: Boolean = false,
    val results: Map<String, LocalAudioConverter.Result> = emptyMap(),
    val error: String? = null,
    val cancelled: Boolean = false,
    val destinationKey: String? = null,
    val batchFailed:Boolean=false,
    val conflict:DirectConflict?=null,
) {
    fun requestPause(value: Boolean): QueueSnapshot =
        if (!running) this else copy(pauseRequested = value, paused = paused && value)

    /** Failure is distinct from a voluntary cancellation. Keep completed results and
     * allow the remaining queue to be retried after either outcome. */
    fun batchFailure(message:String)=copy(error=message,batchFailed=true,cancelled=false)
    fun batchCancellation()=copy(batchFailed=false,cancelled=true)

    fun hasPendingTracks(): Boolean = tracks.any { it.localUri !in results }

    fun hasWorkFor(selectedUri: String?, organize: Boolean,cleanup:Boolean=false,verify:Boolean=true): Boolean {
        if (selectedUri == null || tracks.isEmpty()) return false
        val prior=resultsFor(selectedUri,organize)
        return tracks.any { !completeFor(prior[it.localUri],cleanup,verify) }
    }

    /** A file already removed after an explicitly verified cleanup cannot be read
     * again even if the user changes export destinations. Preserve that outcome. */
    fun resultsFor(selectedUri:String,organize:Boolean):Map<String,LocalAudioConverter.Result> =
        if(destinationKey=="$organize:$selectedUri")results else results.filterValues{it.originalRemoved}

    fun progressFor(track:Track):LocalAudioConverter.Progress? = activeProgress[track.localUri] ?: current?.takeIf{it.song.localUri==track.localUri}

    fun phase(track: Track): QueuePhase = when (results[track.localUri]?.state) {
        LocalAudioConverter.State.SAVED -> QueuePhase.SAVED
        LocalAudioConverter.State.ALREADY_CONVERTED -> QueuePhase.DUPLICATE
        LocalAudioConverter.State.DESTINATION_CONFLICT -> QueuePhase.CONFLICT
        LocalAudioConverter.State.SAME_FORMAT -> QueuePhase.SKIPPED
        LocalAudioConverter.State.CANCELLED_FILE -> QueuePhase.CANCELLED_FILE
        LocalAudioConverter.State.UNSUPPORTED -> QueuePhase.UNSUPPORTED
        LocalAudioConverter.State.FAILED -> QueuePhase.FAILED
        null -> when {
            running && progressFor(track)!=null -> if (progressFor(track)?.checking==true) QueuePhase.CHECKING else QueuePhase.CONVERTING
            running -> QueuePhase.WAITING
            cancelled || batchFailed || error != null && results.isNotEmpty() -> QueuePhase.STOPPED
            else -> QueuePhase.READY
        }
    }

    // The current item is claimed by the service; all other items may be removed while running.
    fun canRemove(track: Track): Boolean = !loading &&
        (!running || progressFor(track)==null) &&
        QueueMembership.contains(tracks,track.localUri)

    fun fraction(track: Track): Float = when (phase(track)) {
        QueuePhase.SAVED -> 1f
        QueuePhase.CONVERTING -> progressFor(track)?.fraction?.coerceIn(0f, 1f) ?: 0f
        else -> 0f
    }
}

internal fun completeFor(result:LocalAudioConverter.Result?,cleanup:Boolean,verify:Boolean=true):Boolean = when(result?.state) {
    LocalAudioConverter.State.SAVED, LocalAudioConverter.State.CANCELLED_FILE -> true
    LocalAudioConverter.State.ALREADY_CONVERTED -> result.originalRemoved || verify && (!cleanup || !result.cleanupEligible)
    // The destination may have been renamed/moved since a conflict, so allow retry.
    else -> false
}

internal enum class QueuePhase { READY, WAITING, CHECKING, CONVERTING, SAVED, DUPLICATE, CONFLICT, SKIPPED, UNSUPPORTED, FAILED, STOPPED, CANCELLED_FILE }
internal data class BatchRequest(
    val tracks: List<Track>, val format: AudioConversionPolicy.Format,
    val tree: Uri, val releaseTree: Boolean, val organizeLibrary: Boolean = false, val cleanupVerifiedFlac: Boolean = false, val verifyDuplicates:Boolean=true
)

/** Membership is rebuilt only when the actual queue changes, not on every progress tick. */
internal object QueueMembership {
    private data class Lookup(val tracks:List<Track>,val ids:Set<String>)
    @Volatile private var lookup=Lookup(emptyList(),emptySet())
    fun contains(tracks:List<Track>,uri:String):Boolean {
        val current=lookup
        if(current.tracks===tracks)return uri in current.ids
        return synchronized(this){
            if(lookup.tracks!==tracks)lookup=Lookup(tracks,tracks.mapTo(HashSet(tracks.size)){it.localUri})
            uri in lookup.ids
        }
    }
    fun reset(tracks:List<Track>) {
        synchronized(this) { if(lookup.tracks!==tracks)lookup=Lookup(tracks,tracks.mapTo(HashSet(tracks.size)){it.localUri}) }
    }
}

/** Process-owned state; service owns the batch, not an Activity or its ViewModel. Main-thread writes only. */
internal object ConversionSession {
    private val mutable = MutableStateFlow(QueueSnapshot())
    val state = mutable.asStateFlow()
    fun update(block: (QueueSnapshot) -> QueueSnapshot) {
        val next=block(mutable.value)
        if(next.tracks!==mutable.value.tracks)QueueMembership.reset(next.tracks)
        mutable.value=next
    }
    var pending: BatchRequest? = null
    var cancel: (() -> Unit)? = null
    var cancelPending: Boolean = false
    var conflictDecision: kotlinx.coroutines.CompletableDeferred<ConflictChoice>? = null
    fun decideConflict(choice:ConflictChoice) { conflictDecision?.complete(choice) }
    var pauseChanged: (() -> Unit)? = null
    fun requestPause(value: Boolean) {
        update { it.requestPause(value) }
        pauseChanged?.invoke()
    }
}

/** A pause is acknowledged only at a safe file boundary, never during a write or deletion.
 * Cancellation interrupts the suspended wait immediately; no busy polling. */
internal suspend fun awaitBatchResume(
    state: StateFlow<QueueSnapshot>,
    onPaused: () -> Unit,
    onResumed: () -> Unit,
) {
    while (state.value.pauseRequested && state.value.hasPendingTracks()) {
        coroutineContext.ensureActive()
        onPaused()
        state.first { !it.pauseRequested || !it.hasPendingTracks() }
        coroutineContext.ensureActive()
        onResumed()
    }
}
