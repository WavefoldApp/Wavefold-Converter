package app.wavefold.converter

/**
 * One progress model shared by the converter UI, the foreground notification and the final
 * summary. A processed item is a terminal result (whether it was saved, skipped or failed).
 * The active item can contribute at most one item to the total, and never contributes after
 * its result has been published. An unfinished batch is never presented as 100%.
 *
 * QueueSnapshot.tracks contains unique local URIs; the session preserves that invariant while
 * importing, removing and retrying files, including the saved items left from a prior attempt.
 */
internal data class BatchProgress(
    val total: Int,
    val processed: Int,
    val saved: Int,
    val active: Track?,
    val activeFraction: Float,
    val fraction: Float,
) {
    val percent: Int get() = (fraction * 100f).toInt().let {
        if (total > 0 && processed < total) it.coerceIn(0, 99) else it.coerceIn(0, 100)
    }
    val activePercent: Int get() = (activeFraction * 100f).toInt().coerceIn(0, 100)

    companion object {
        fun from(snapshot: QueueSnapshot): BatchProgress {
            val current = snapshot.current.takeIf { snapshot.running }
            var processed = 0
            var saved = 0
            var active: Track? = null
            // No temporary per-file collection on frequent encoder updates.
            for (track in snapshot.tracks) {
                val result = snapshot.results[track.localUri]
                if (result != null) {
                    processed++
                    if (result.state == LocalAudioConverter.State.SAVED) saved++
                } else if (current?.song?.localUri == track.localUri) {
                    active = track
                }
            }
            val total = snapshot.tracks.size
            val activeFraction = if (active != null) sanitize(current?.fraction ?: 0f) else 0f
            val fraction = when {
                total == 0 -> 0f
                processed == total -> 1f
                // The 1.0 progress event can precede publishing its terminal result. Keep
                // global completion below 100% until that result is actually in the queue.
                else -> ((processed.toDouble() + activeFraction.toDouble()) / total)
                    .toFloat().coerceIn(0f, Float.fromBits(0x3f7fffff))
            }
            return BatchProgress(total, processed, saved, active, activeFraction, fraction)
        }

        /**
         * Reject invalid/stale callbacks and do not let encoder fallback or irregular FFmpeg
         * progress reports move an active row backwards. New tracks legitimately start at zero.
         */
        fun acceptProgress(snapshot: QueueSnapshot, incoming: LocalAudioConverter.Progress): LocalAudioConverter.Progress? {
            if (!snapshot.running || snapshot.results.containsKey(incoming.song.localUri) ||
                snapshot.tracks.none { it.localUri == incoming.song.localUri }) return snapshot.current
            val previous = snapshot.current
            val prior = if (previous?.song?.localUri == incoming.song.localUri) sanitize(previous.fraction) else 0f
            return incoming.copy(fraction = maxOf(prior, sanitize(incoming.fraction)))
        }

        private fun sanitize(value: Float): Float = if (value.isFinite()) value.coerceIn(0f, 1f) else 0f
    }
}
