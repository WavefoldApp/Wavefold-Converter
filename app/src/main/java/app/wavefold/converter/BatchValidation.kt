package app.wavefold.converter

import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.ensureActive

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
) {
    data class Pending<P>(val index: Int, val prepared: P)
    val pending = ArrayList<Pending<P>>()
    for ((index, track) in tracks.withIndex()) {
        coroutineContext.ensureActive()
        validate(index, track)?.let { pending.add(Pending(index, it)) }
        onValidated(index, track)
    }
    onValidationFinished()
    for ((index, prepared) in pending) {
        coroutineContext.ensureActive()
        convert(index, tracks[index], prepared)
    }
}
