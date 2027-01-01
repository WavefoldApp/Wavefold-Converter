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
    data class Match(val path: String, val sameDocument: Boolean)
    private var index: MutableMap<Long, MutableList<Candidate>>? = null
    private fun bucket(durationUs: Long) = durationUs / 300_000L

    suspend fun find(source: Uri, info: LocalAudioFingerprint.Info): Match? {
        val ctx = coroutineContext
        val entries = index ?: mutableMapOf<Long, MutableList<Candidate>>().also { fresh ->
            for (document in destination.existingAudio(target) { ctx.ensureActive() }) {
                ctx.ensureActive()
                val actual = LocalAudioFingerprint.info(context,document.uri)
                if (actual?.format == target)
                    fresh.getOrPut(bucket(actual.durationUs)) { ArrayList() }.add(Candidate(document,actual))
            }
            index = fresh
        }
        val key = bucket(info.durationUs)
        val nearby = (-1L..1L).flatMap { entries[key+it].orEmpty() }
        val sourcePcm = File(dir,"source.fingerprint")
        val destPcm = File(dir,"destination.fingerprint")
        try {
            var decoded: AudioFingerprint.Signature? = null
            var decodeAttempted = false
            var hashed = false
            var inputHash: ByteArray? = null
            for (candidate in nearby) {
                ctx.ensureActive()
                // SAF tree and single-document URI may identify the very same file.
                if (sameDocument(source,candidate.document.uri)) return Match(candidate.document.path,true)
                if (candidate.info.channels != info.channels ||
                    !AudioFingerprint.durationCandidate(info.durationUs,candidate.info.durationUs)) continue
                if (info.format == target) {
                    if (!hashed) {
                        inputHash = LocalAudioFingerprint.packetHash(context,source)
                        hashed = true
                    }
                    val otherHash = inputHash?.let { LocalAudioFingerprint.packetHash(context,candidate.document.uri) }
                    if (inputHash != null && otherHash != null && inputHash.contentEquals(otherHash))
                        return Match(candidate.document.path,false)
                }
                if (!decodeAttempted) {
                    decoded = LocalAudioFingerprint.decode(context,source,sourcePcm)
                    decodeAttempted = true
                }
                val input = decoded ?: continue
                val other = LocalAudioFingerprint.decode(context,candidate.document.uri,destPcm) ?: continue
                try {
                    if (AudioFingerprint.matches(input,other) { ctx.ensureActive() })
                        return Match(candidate.document.path,false)
                } finally { destPcm.delete() }
            }
            return null
        } finally { sourcePcm.delete(); destPcm.delete() }
    }

    fun added(uri: Uri, path: String) {
        val info = LocalAudioFingerprint.info(context,uri) ?: return
        if (info.format == target) index?.getOrPut(bucket(info.durationUs)) { ArrayList() }?.add(Candidate(LibraryOutput.Existing(uri,path),info))
    }

    private fun sameDocument(a: Uri,b: Uri): Boolean =
        a == b || a.authority == b.authority && runCatching {
            DocumentsContract.getDocumentId(a) == DocumentsContract.getDocumentId(b)
        }.getOrDefault(false)
}
