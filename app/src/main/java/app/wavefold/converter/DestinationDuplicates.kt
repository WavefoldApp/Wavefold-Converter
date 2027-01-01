package app.wavefold.converter

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import java.io.File
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.ensureActive

/** Batch-scoped recursive SAF index. Inspect only target-format candidates near the source duration. */
internal class DestinationDuplicates(
    private val context: Context,
    private val destination: LibraryOutput,
    private val target: AudioConversionPolicy.Format,
    private val dir: File,
) {
    private data class Candidate(val document: LibraryOutput.Existing, val info: LocalAudioFingerprint.Info)
    data class Match(val path: String, val sameDocument: Boolean, val uri: Uri, val stamp: LocalDocuments.Stamp? = null)
    private val index = mutableMapOf<Long, MutableList<Candidate>>()
    private val indexed = HashSet<Uri>()
    private fun bucket(durationUs: Long) = durationUs / AudioFingerprint.DURATION_TOLERANCE_US

    private fun remember(document: LibraryOutput.Existing): Candidate? {
        if (!indexed.add(document.uri)) return null
        val actual = LocalAudioFingerprint.info(context, document.uri)
        if (actual?.format != target) return null
        return Candidate(document, actual).also {
            index.getOrPut(bucket(actual.durationUs)) { ArrayList() }.add(it)
        }
    }

    suspend fun find(source: Uri, info: LocalAudioFingerprint.Info, hints: DestinationSearchHints): Match? {
        val ctx = coroutineContext
        val key = bucket(info.durationUs)
        // Look in the existing duration index first; only walk previously unvisited folders
        // when needed. Prioritize all artist/album/title paths, but never exclude other paths.
        val nearby = (-1L..1L).flatMap { index[key+it].orEmpty() }
            .sortedByDescending { hints.fileScore(it.document.path) }
        val candidates = sequence {
            yieldAll(nearby)
            for (documents in destination.existingAudio(target, hints) { ctx.ensureActive() }) {
                // Index the complete folder before yielding, so an early match cannot lose
                // remaining files when the next song starts another traversal.
                val entries = documents.mapNotNull {
                    ctx.ensureActive()
                    remember(it)
                }
                yieldAll(entries.filter { AudioFingerprint.durationCandidate(info.durationUs, it.info.durationUs) })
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
                // SAF tree and single-document URI may identify the very same file.
                if (sameDocument(source,candidate.document.uri)) return Match(candidate.document.path,true,candidate.document.uri)
                if (candidate.info.channels != info.channels ||
                    !AudioFingerprint.durationCandidate(info.durationUs,candidate.info.durationUs)) continue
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

    fun added(uri: Uri, path: String) {
        remember(LibraryOutput.Existing(uri,path))
    }

    private fun sameDocument(a: Uri,b: Uri): Boolean =
        a == b || a.authority == b.authority && runCatching {
            DocumentsContract.getDocumentId(a) == DocumentsContract.getDocumentId(b)
        }.getOrDefault(false)
}
