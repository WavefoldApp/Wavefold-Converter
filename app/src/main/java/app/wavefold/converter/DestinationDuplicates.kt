package app.wavefold.converter

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import java.io.File
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.ensureActive

/** Batch-scoped recursive SAF index. Fast name-directed pass, then exhaustive audio fallback. */
internal class DestinationDuplicates(
    private val context: Context,
    private val destination: LibraryOutput,
    private val target: AudioConversionPolicy.Format,
    private val dir: File,
) {
    private data class Candidate(val document: LibraryOutput.Existing, val info: LocalAudioFingerprint.Info, val cached: Boolean = false)
    data class Match(val path: String, val sameDocument: Boolean, val uri: Uri, val stamp: LocalDocuments.Stamp? = null)
    private val index = mutableMapOf<Long, MutableList<Candidate>>()
    private val probes = DestinationProbeQueue<Uri, LibraryOutput.Existing> { it.uri }
    private val cache = DestinationInfoCache(File(context.cacheDir, "destination-audio-index.v1"))
    private fun bucket(durationUs: Long) = durationUs / AudioFingerprint.DURATION_TOLERANCE_US
    private fun key(stamp: LocalDocuments.Stamp?) = stamp?.let { DestinationInfoCache.Key(it.size, it.modified) }

    private fun remember(document: LibraryOutput.Existing): Candidate? {
        if (!probes.claim(document)) return null
        val stamp = key(document.stamp)
        val cached = cache.get(document.uri.toString(), stamp)
        val actual = cached?.let { LocalAudioFingerprint.Info(it.format, it.channels, it.duration) }
            ?: LocalAudioFingerprint.info(context, document.uri)?.also { info ->
                if (stamp != null) cache.put(document.uri.toString(),
                    DestinationInfoCache.Entry(stamp, info.format, info.channels, info.durationUs))
            }
        return actual?.takeIf { it.format == target }?.let { info ->
            Candidate(document, info, cached != null).also {
                index.getOrPut(bucket(info.durationUs)) { ArrayList() }.add(it)
            }
        }
    }

    suspend fun find(source: Uri, info: LocalAudioFingerprint.Info, hints: DestinationSearchHints): Match? {
        val ctx = coroutineContext
        val key = bucket(info.durationUs)
        val nearby = (-1L..1L).flatMap { index[key+it].orEmpty() }
        val candidates = sequence {
            // A title match should not wait for decoding unrelated tracks in the same album,
            // nor for low-priority files discovered on previous searches.
            val priority = probes.prioritized { if (hints.titleScore(it.path) > 0) hints.fileScore(it.path) else 0 }
            for (document in priority) { ctx.ensureActive(); remember(document)?.let { yield(it) } }
            val (named, other) = nearby.partition { hints.titleScore(it.document.path) > 0 }
            yieldAll(named.sortedByDescending { hints.fileScore(it.document.path) })
            for (documents in destination.existingAudio(target, hints) { ctx.ensureActive() }) {
                // Register the whole folder cheaply before yielding. Early returns preserve
                // unprobed files for later songs, even when names or folders were changed.
                ctx.ensureActive()
                probes.register(documents)
                for (document in documents.filter { hints.titleScore(it.path) > 0 }
                    .sortedByDescending { hints.fileScore(it.path) }) {
                    ctx.ensureActive()
                    remember(document)?.let { yield(it) }
                }
            }
            // No name match anywhere: still verify renamed and moved recordings. Probe only
            // unindexed files, reuse unchanged headers between batches, and retain duration buckets.
            yieldAll(other.sortedByDescending { hints.fileScore(it.document.path) })
            for (document in probes.remaining { hints.fileScore(it.path) }) {
                ctx.ensureActive()
                remember(document)?.let { yield(it) }
            }
        }
        val sourcePcm = File(dir,"source.fingerprint")
        val destPcm = File(dir,"destination.fingerprint")
        try {
            var decoded: AudioFingerprint.Signature? = null
            var decodeAttempted = false
            var hashed = false
            var inputHash: ByteArray? = null
            for (candidate in candidates) {
                ctx.ensureActive()
                if (sameDocument(source,candidate.document.uri)) return Match(candidate.document.path,true,candidate.document.uri)
                if (candidate.info.channels != info.channels ||
                    !AudioFingerprint.durationCandidate(info.durationUs,candidate.info.durationUs)) continue
                // Cached metadata selects candidates only. Reopen the actual recording before
                // verification; neither metadata nor the cache can authorize source deletion.
                if (candidate.cached) {
                    val actual = LocalAudioFingerprint.info(context, candidate.document.uri) ?: continue
                    if (actual.format != target || actual.channels != info.channels ||
                        !AudioFingerprint.durationCandidate(info.durationUs, actual.durationUs)) continue
                }
                if (info.format == target) {
                    if (!hashed) {
                        inputHash = LocalAudioFingerprint.packetHash(context,source)
                        hashed = true
                    }
                    val otherHash = inputHash?.let { LocalAudioFingerprint.packetHash(context,candidate.document.uri) }
                    if (inputHash != null && otherHash != null && inputHash.contentEquals(otherHash))
                        return Match(candidate.document.path,false,candidate.document.uri)
                }
                if (!decodeAttempted) {
                    decoded = LocalAudioFingerprint.decode(context,source,sourcePcm)
                    decodeAttempted = true
                }
                val input = decoded ?: continue
                val before = LocalDocuments.stamp(context,candidate.document.uri)
                val other = LocalAudioFingerprint.decode(context,candidate.document.uri,destPcm) ?: continue
                try {
                    if (AudioFingerprint.matches(input,other) { ctx.ensureActive() })
                        return Match(candidate.document.path,false,candidate.document.uri,
                            before?.takeIf { LocalDocuments.stamp(context,candidate.document.uri) == it })
                } finally { destPcm.delete() }
            }
            return null
        } finally { sourcePcm.delete(); destPcm.delete() }
    }

    fun added(uri: Uri, path: String, info: LocalAudioFingerprint.Info) {
        val stamp = LocalDocuments.stamp(context, uri)
        val document = LibraryOutput.Existing(uri, path, stamp)
        if (!probes.claim(document)) return
        key(stamp)?.let { cache.put(uri.toString(), DestinationInfoCache.Entry(it, info.format, info.channels, info.durationUs)) }
        index.getOrPut(bucket(info.durationUs)) { ArrayList() }.add(Candidate(document, info))
    }

    fun saveCache() = cache.save()

    private fun sameDocument(a: Uri,b: Uri): Boolean =
        a == b || a.authority == b.authority && runCatching {
            DocumentsContract.getDocumentId(a) == DocumentsContract.getDocumentId(b)
        }.getOrDefault(false)
}
