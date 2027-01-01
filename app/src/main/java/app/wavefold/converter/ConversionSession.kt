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
    val results: Map<String, LocalAudioConverter.Result> = emptyMap(),
    val error: String? = null,
    val cancelled: Boolean = false,
    val destinationKey: String? = null,
) {
    fun requestPause(value: Boolean): QueueSnapshot =
        if (!running) this else copy(pauseRequested = value, paused = paused && value)

    fun hasPendingTracks(): Boolean = tracks.any { it.localUri !in results }

    fun hasWorkFor(selectedUri: String?, organize: Boolean): Boolean {
        if (selectedUri == null || tracks.isEmpty()) return false
        if (destinationKey != "$organize:$selectedUri") return true
        return tracks.any { results[it.localUri]?.state !in completedStates }
    }

    fun phase(track: Track): QueuePhase = when (results[track.localUri]?.state) {
        LocalAudioConverter.State.SAVED -> QueuePhase.SAVED
        LocalAudioConverter.State.ALREADY_CONVERTED -> QueuePhase.DUPLICATE
        LocalAudioConverter.State.DESTINATION_CONFLICT -> QueuePhase.CONFLICT
        LocalAudioConverter.State.SAME_FORMAT -> QueuePhase.SKIPPED
        LocalAudioConverter.State.UNSUPPORTED -> QueuePhase.UNSUPPORTED
        LocalAudioConverter.State.FAILED -> QueuePhase.FAILED
        null -> when {
            running && current?.song?.localUri == track.localUri -> if (current.checking) QueuePhase.CHECKING else QueuePhase.CONVERTING
            running -> QueuePhase.WAITING
            cancelled || error != null && results.isNotEmpty() -> QueuePhase.STOPPED
            else -> QueuePhase.READY
        }
    }

    // The current item is claimed by the service; all other items may be removed while running.
    fun canRemove(track: Track): Boolean = !loading &&
        (!running || current?.song?.localUri != track.localUri) &&
        tracks.any { it.localUri == track.localUri }

    fun fraction(track: Track): Float = when (phase(track)) {
        QueuePhase.SAVED -> 1f
        QueuePhase.CONVERTING -> current?.fraction?.coerceIn(0f, 1f) ?: 0f
        else -> 0f
    }
}

internal val completedStates = setOf(LocalAudioConverter.State.SAVED, LocalAudioConverter.State.ALREADY_CONVERTED, LocalAudioConverter.State.DESTINATION_CONFLICT)

internal enum class QueuePhase { READY, WAITING, CHECKING, CONVERTING, SAVED, DUPLICATE, CONFLICT, SKIPPED, UNSUPPORTED, FAILED, STOPPED }
internal data class BatchRequest(
    val tracks: List<Track>, val format: AudioConversionPolicy.Format,
    val tree: Uri, val releaseTree: Boolean, val organizeLibrary: Boolean = false, val cleanupVerifiedFlac: Boolean = false
)

/** Process-owned state; service owns the batch, not an Activity or its ViewModel. Main-thread writes only. */
internal object ConversionSession {
    private val mutable = MutableStateFlow(QueueSnapshot())
    val state = mutable.asStateFlow()
    fun update(block: (QueueSnapshot) -> QueueSnapshot) { mutable.value = block(mutable.value) }
    var pending: BatchRequest? = null
    var cancel: (() -> Unit)? = null
    var cancelPending: Boolean = false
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
