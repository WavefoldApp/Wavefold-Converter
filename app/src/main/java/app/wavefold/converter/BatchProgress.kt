package app.wavefold.converter

/**
 * One progress model shared by the converter UI, the foreground notification and the final
 * summary. A processed item is a terminal result (whether it was saved, skipped or failed).
 * Each active item contributes at most one item to the total, and never contributes after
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
        fun from(snapshot: QueueSnapshot): BatchProgress = Cache().from(snapshot)

        /**
         * A batch changes its track list or terminal results only at boundaries, not with every
         * encoder tick. Each observer keeps one bounded cache, avoiding a full queue scan per tick.
         */
        class Cache {
            private var tracks: List<Track>? = null
            private var results: Map<String, LocalAudioConverter.Result>? = null
            private var byUri: Map<String, Track> = emptyMap()
            private var processed = 0
            private var saved = 0

            fun from(snapshot: QueueSnapshot): BatchProgress {
                val changedTracks = tracks !== snapshot.tracks
                if (changedTracks) {
                    tracks = snapshot.tracks
                    byUri = snapshot.tracks.associateBy { it.localUri }
                }
                if (changedTracks || results !== snapshot.results) {
                    results = snapshot.results
                    processed = 0
                    saved = 0
                    for ((uri, result) in snapshot.results) {
                        if (uri !in byUri) continue
                        processed++
                        if (result.state == LocalAudioConverter.State.SAVED) saved++
                    }
                }
                val progresses=if(snapshot.running) {
                    if(snapshot.activeProgress.isNotEmpty())snapshot.activeProgress.values
                    else listOfNotNull(snapshot.current)
                } else emptyList()
                val live=progresses.filter{it.song.localUri in byUri && it.song.localUri !in snapshot.results}
                val current=live.minByOrNull{it.index}
                val inFlight=live.sumOf{sanitize(it.fraction).toDouble()}
                val active = current?.song?.localUri?.let {
                    if (it in snapshot.results) null else byUri[it]
                }
                val total = snapshot.tracks.size
                val activeFraction = if (active != null) sanitize(current.fraction) else 0f
                val fraction = when {
                    total == 0 -> 0f
                    processed == total -> 1f
                    else -> ((processed.toDouble() + inFlight) / total)
                        .toFloat().coerceIn(0f, Float.fromBits(0x3f7fffff))
                }
                return BatchProgress(total, processed, saved, active, activeFraction, fraction)
            }
        }

        /**
         * Reject invalid/stale callbacks and do not let encoder fallback or irregular FFmpeg
         * progress reports move an active row backwards. New tracks legitimately start at zero.
         */
        fun acceptProgress(snapshot: QueueSnapshot, incoming: LocalAudioConverter.Progress): LocalAudioConverter.Progress? {
            if (!snapshot.running || snapshot.results.containsKey(incoming.song.localUri) ||
                !QueueMembership.contains(snapshot.tracks,incoming.song.localUri)) return snapshot.current
            val previous = snapshot.progressFor(incoming.song)
            val prior = if (previous?.song?.localUri == incoming.song.localUri) sanitize(previous.fraction) else 0f
            return incoming.copy(fraction = maxOf(prior, sanitize(incoming.fraction)))
        }

        fun record(snapshot:QueueSnapshot,incoming:LocalAudioConverter.Progress):QueueSnapshot {
            if(!snapshot.running || incoming.song.localUri in snapshot.results || !QueueMembership.contains(snapshot.tracks,incoming.song.localUri))return snapshot
            val progress=acceptProgress(snapshot,incoming)?:return snapshot
            val active=snapshot.activeProgress+ (incoming.song.localUri to progress)
            return snapshot.copy(activeProgress=active,current=active.values.minByOrNull{it.index})
        }
        fun retire(snapshot:QueueSnapshot,track:Track):QueueSnapshot {
            val active=snapshot.activeProgress-track.localUri
            return snapshot.copy(activeProgress=active,current=active.values.minByOrNull{it.index})
        }

        private fun sanitize(value: Float): Float = if (value.isFinite()) value.coerceIn(0f, 1f) else 0f
    }
}
