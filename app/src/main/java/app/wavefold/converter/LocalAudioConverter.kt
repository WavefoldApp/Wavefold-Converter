package app.wavefold.converter

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.DocumentsContract
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex

/** Converts one track at a time to bounded temporary files, then exports a new SAF document.
 * Never opens an original for writing; optional cleanup is explicit and limited to verified existing MP3 copies.
 * Never starts a shell, network download or remote service.
 */
internal object LocalAudioConverter {
    private val serial = Mutex()
    private const val RESERVE_BYTES = 64L * 1024 * 1024
    enum class State { SAVED, ALREADY_CONVERTED, DESTINATION_CONFLICT, SAME_FORMAT, UNSUPPORTED, FAILED }
    data class Result(val song: Track, val state: State, val output: String? = null, val reason: String? = null, val reviewOriginal: Boolean = false, val cleanupRequested: Boolean = false, val originalRemoved: Boolean = false, val cleanupEligible:Boolean=false)
    data class Progress(val index: Int, val total: Int, val song: Track, val fraction: Float, val checking: Boolean = false, val checkedFiles: Int = 0)
    private data class Audio(val format: AudioConversionPolicy.Format, val channels: Int, val sampleRate: Int, val durationUs: Long)

    private data class Prepared(
        val uri: Uri, val name: String, val size: Long, val audio: Audio,
        val hints: DestinationSearchHints, val stamp: LocalDocuments.Stamp?, val sourceKey:String?,
    )
    private sealed interface Validation {
        data class Ready(val prepared: Prepared) : Validation
        data class Finished(val result: Result) : Validation
    }

    fun available(context: Context): Boolean =
        File(context.applicationInfo.nativeLibraryDir, "libwavefoldconvert.so").canExecute()

    suspend fun convert(
        context: Context,
        songs: List<Track>,
        target: AudioConversionPolicy.Format,
        tree: Uri,
        onProgress: suspend (Progress) -> Unit,
        onResult: suspend (Result) -> Unit,
        organizeLibrary: Boolean = false,
        shouldProcess: (Track) -> Boolean = { true },
        cleanupVerifiedFlac: Boolean = false,
        beforeTrack: suspend () -> Unit = {},
        onValidated: suspend (Int, Track) -> Unit = { _, _ -> },
        onValidationFinished: suspend () -> Unit = {},
    ) = withContext(Dispatchers.IO) {
        if (!serial.tryLock()) throw IllegalStateException("A conversion is already running")
        val folder = File(context.cacheDir, "audio-conversion")
        var temp: File? = null
        var batchIndex: DestinationDuplicates? = null
        try {
            val warmGeneration=DestinationIndexWarmup.stopAndAwait(tree,target)
            require(available(context)) { "Audio converter unavailable on this device" }
            require(LibraryOutput.allowedTree(tree)) { "Choose an on-device folder" }
            val destination = LibraryOutput(context, tree)
            folder.mkdirs()
            // Only remove abandoned converter directories, never user data.
            folder.listFiles()?.filter { it.isDirectory && it.name.startsWith("job-") &&
                System.currentTimeMillis() - it.lastModified() > 24L * 60 * 60 * 1000 }?.forEach { it.deleteRecursively() }
            val batchDir = java.nio.file.Files.createTempDirectory(folder.toPath(), "job-").toFile()
            temp = batchDir
            val tracks = songs.distinctBy { it.localUri }
            // One reusable buffer for the serial batch, avoiding per-track large allocations.
            val copyBuffer = ByteArray(512 * 1024)
            val duplicates = DestinationDuplicates(context, destination, target, batchDir, warmGeneration, organizeLibrary).also { batchIndex = it }
            // Validate every selected track against a shared destination generation. No
            // encoder starts before the validation pass finishes; only unresolved items
            // enter the second pass. Pauses/removals work at both kinds of file boundary.
            suspend fun report(index: Int, song: Track, value: Float = 0f, checking: Boolean = true,
                               count: Int = 0) {
                onProgress(Progress(index + 1, tracks.size, song, value, checking, count))
            }
            suspend fun claim(index: Int, song: Track): Boolean {
                coroutineContext.ensureActive()
                if (!shouldProcess(song)) return false
                beforeTrack()
                coroutineContext.ensureActive()
                if (!shouldProcess(song)) return false
                report(index, song)
                return shouldProcess(song)
            }
            suspend fun publish(index: Int, result: Result) {
                if (result.state == State.SAVED || result.originalRemoved) {
                    withContext(NonCancellable) {
                        if (result.state == State.SAVED) report(index, result.song, 1f, checking = false)
                        onResult(result)
                    }
                } else onResult(result)
                check(duplicates.healthy) { "Destination index could not be updated" }
            }
            suspend fun <T> attempt(song: Track, failed: (Result) -> T, block: suspend () -> T): T =
                try { block() }
                catch (e: CancellationException) { throw e }
                catch (e: android.database.sqlite.SQLiteException) { throw e }
                catch (e: LibraryOutput.Collision) { failed(Result(song, State.DESTINATION_CONFLICT, output = e.path)) }
                catch (e: Exception) { failed(Result(song, State.FAILED, reason = e.localizedMessage?.take(240))) }

            runBatchPhases(tracks,
                validate = { index, song ->
                    if (!claim(index, song)) null else {
                        val validation = attempt<Validation>(song, { Validation.Finished(it) }) {
                            validateOne(context, song, target, duplicates, organizeLibrary, cleanupVerifiedFlac,
                                onChecked = { count -> report(index, song, count = count) })
                        }
                        when (validation) {
                            is Validation.Ready -> validation.prepared
                            is Validation.Finished -> { publish(index, validation.result); null }
                        }
                    }
                },
                convert = { index, song, prepared ->
                    if (claim(index, song)) {
                        val result = attempt(song, { it }) {
                            // No old destination rows need to be matched twice for an unchanged
                            // source. Revalidate changed/unreliably stamped sources conservatively.
                            val unchanged = prepared.stamp != null && LocalDocuments.stamp(context, prepared.uri) == prepared.stamp
                            val current = if (unchanged) Validation.Ready(prepared) else validateOne(context, song, target, duplicates, organizeLibrary,
                                    cleanupVerifiedFlac, onChecked = { count -> report(index, song, count = count) })
                            when (current) {
                                is Validation.Finished -> current.result
                                is Validation.Ready -> {
                                    val p = current.prepared
                                    // Earlier exports in this same batch can make another
                                    // queued source redundant; compare only these new rows.
                                    val duplicate = if (unchanged) checkExisting(context, song, p, target, duplicates, cleanupVerifiedFlac,
                                        newOnly = true, onChecked = { count -> report(index, song, count = count) }) else null
                                    duplicate ?: convertOne(context, song, target, destination, duplicates, organizeLibrary, batchDir, copyBuffer, p) {
                                            value -> report(index, song, value, checking = false)
                                        }
                                }
                            }
                        }
                        publish(index, result)
                    }
                },
                onValidated = onValidated, onValidationFinished = onValidationFinished)

        } finally {
            // Even a failed cache close must not permanently lock future conversions.
            try {
                runCatching { batchIndex?.saveCache() }
                temp?.deleteRecursively()
            } finally { serial.unlock() }
        }
    }

    private suspend fun validateOne(
        context: Context, song: Track, target: AudioConversionPolicy.Format,
        duplicates: DestinationDuplicates, organizeLibrary: Boolean, cleanupVerifiedFlac: Boolean,
        onChecked: suspend (Int) -> Unit,
    ): Validation {
        fun finished(state: State, reason: String? = null) = Validation.Finished(Result(song, state, reason = reason))
        val uri = Uri.parse(song.localUri)
        if (!LocalDocuments.allowed(uri)) return finished(State.UNSUPPORTED, "Choose on-device audio")
        val info = LocalDocuments.sourceInfo(context, uri)
        val before = info?.stamp ?: LocalDocuments.stamp(context, uri)
        val name = info?.name?.takeIf { it.isNotBlank() } ?: song.title
        val audio = inspect(context, uri) ?: return finished(State.UNSUPPORTED)
        if (audio.format == target && !organizeLibrary) return finished(State.SAME_FORMAT)
        if (audio.format != target && target == AudioConversionPolicy.Format.MP3 && audio.channels !in 1..2)
            return finished(State.UNSUPPORTED, "MP3 supports mono and stereo only")
        val prepared = Prepared(uri, name, info?.size ?: 0L, audio, searchHints(context, uri, song, name), before, LocalAudioFingerprint.identity(context,uri))
        val duplicate = try { checkExisting(context, song, prepared, target, duplicates, cleanupVerifiedFlac, onChecked = onChecked) }
        finally { prepared.hints.clearScores() }
        if (duplicate != null) return Validation.Finished(duplicate)
        return Validation.Ready(prepared.copy(stamp = before?.takeIf { LocalDocuments.stamp(context, uri) == it }))
    }

    private suspend fun checkExisting(
        context: Context, song: Track, prepared: Prepared, target: AudioConversionPolicy.Format,
        duplicates: DestinationDuplicates, cleanupVerifiedFlac: Boolean, newOnly: Boolean = false,
        onChecked: suspend (Int) -> Unit,
    ): Result? {
        val audio=prepared.audio
        val uri=prepared.uri
        val clean = cleanupVerifiedFlac && audio.format == AudioConversionPolicy.Format.FLAC && target == AudioConversionPolicy.Format.MP3
        val sourceStamp = if (clean) prepared.stamp else null
        val duplicate = duplicates.find(uri, LocalAudioFingerprint.Info(audio.format, audio.channels, audio.durationUs),
            prepared.hints, onChecked, newOnly, prepared.sourceKey) ?: return null
        coroutineContext.ensureActive()
        val removed = clean && !duplicate.sameDocument &&
            LocalDocuments.deleteVerifiedFlac(context,uri,sourceStamp,duplicate.uri,duplicate.stamp)
        return Result(song, State.ALREADY_CONVERTED, duplicate.path,
            reviewOriginal = !duplicate.sameDocument && !clean && !(audio.format == AudioConversionPolicy.Format.FLAC && target == AudioConversionPolicy.Format.MP3),
            cleanupRequested = clean, originalRemoved = removed,
            cleanupEligible = !duplicate.sameDocument && audio.format == AudioConversionPolicy.Format.FLAC && target == AudioConversionPolicy.Format.MP3)
    }

    private suspend fun convertOne(
        context: Context, song: Track, target: AudioConversionPolicy.Format, destination: LibraryOutput,
        duplicates: DestinationDuplicates, organizeLibrary: Boolean, dir: File, copyBuffer: ByteArray,
        prepared: Prepared, progress: suspend (Float) -> Unit,
    ): Result {
        val uri=prepared.uri
        val name=prepared.name
        val audio=prepared.audio
        val cr = context.contentResolver
        val stagedSource = File(dir, "source")
        val output = File(dir, "result.${target.extension}")
        val log = File(dir, "progress.log")
        var created: Uri? = null
        var committed = false
        try {
            fun plan(tags: Metadata): LibraryOutput.Plan = destination.plan(
                destination.folder(organizeLibrary, tags.albumArtist, tags.artist, tags.album),
                LibraryPathPolicy.exportName(organizeLibrary,name,tags.title,tags.track,target),target,duplicates::indexedCollision)
            var planned: LibraryOutput.Plan? = null
            require(dir.usableSpace > RESERVE_BYTES) { "Not enough free storage" }
            coroutineContext.ensureActive()
            progress(0f)

            // A regular, seekable local SAF descriptor can be read directly by the native encoder.
            // The descriptor is opened read-only and kept alive while the child reads its own UID's
            // /proc fd path. Pipe-backed or restricted providers retain the previous staging path.
            var original: Metadata? = null
            if (audio.format != target) runCatching { cr.openFileDescriptor(uri, "r") }.getOrNull()?.use { descriptor ->
                val regular = runCatching { Os.fstat(descriptor.fileDescriptor) }.getOrNull()
                    ?.let { OsConstants.S_ISREG(it.st_mode) && it.st_size > 0 } == true
                if (regular) {
                    val direct = File("/proc/${android.os.Process.myPid()}/fd/${descriptor.fd}")
                    val directMetadata = runCatching { metadata(direct) }.getOrNull()
                    if (directMetadata != null) {
                        planned = plan(directMetadata)
                        coroutineContext.ensureActive()
                        // A blocked /proc path typically exits before writing even a header. Retry
                        // only an early failure; storage errors, cancellation and mid-encode errors
                        // must not silently restart an expensive conversion.
                        if (encode(context, direct, output, log, audio, target, allowInputFallback = true, progress = progress)) {
                            original = directMetadata
                        }
                    }
                }
            }

            if (original == null) {
                coroutineContext.ensureActive()
                output.delete(); log.delete()
                val size = prepared.size
                val input = cr.openInputStream(uri) ?: error("Cannot open local audio")
                input.use { incoming ->
                    stagedSource.outputStream().use { staged ->
                        copy(incoming, staged, copyBuffer, dir) { count ->
                            if (size > 0) progress((count.toDouble() / size).toFloat().coerceIn(0f, 1f) * if (audio.format == target) 0.95f else 0.05f)
                        }
                    }
                }
                require(dir.usableSpace > RESERVE_BYTES) { "Not enough free storage" }
                if (size > 0) check(stagedSource.length() == size) { "Incomplete source copy" }
                coroutineContext.ensureActive()
                original = metadata(stagedSource)
                planned = plan(original)
                if (audio.format == target) {
                    check(stagedSource.renameTo(output)) { "Cannot prepare unchanged audio" }
                } else {
                    check(encode(context, stagedSource, output, log, audio, target, allowInputFallback = false) {
                        progress(0.05f + it * (0.90f / 0.95f))
                    }) { "Audio encoding failed" }
                }
                // No further source read is needed once metadata has been captured and the
                // encoder has exited; release temporary storage before SAF export.
                stagedSource.delete()
            }
            val originalMetadata = requireNotNull(original)
            val converted = inspect(context, Uri.fromFile(output)) ?: error("Converted file is not valid audio")
            if (converted.format != target || converted.channels != audio.channels ||
                !ExportIntegrity.durationMatches(audio.durationUs,converted.durationUs))
                error("Unexpected output audio or duration")
            check(prepared.stamp==null || LocalDocuments.stamp(context,uri)==prepared.stamp) { "Source changed during conversion" }
            val convertedTags = metadata(output)
            // Refuse a conversion that silently drops standard tags or the primary embedded image.
            if (originalMetadata.tags.any { (key, value) -> convertedTags.tags[key] != value } ||
                (originalMetadata.coverDigest != null && !originalMetadata.coverDigest.contentEquals(convertedTags.coverDigest)))
                error("Output could not preserve metadata or cover")
            coroutineContext.ensureActive()
            val (newUri, relativeName) = destination.create(requireNotNull(planned), target, uri)
            created = newUri
            val outputSize = output.length()
            progress(0.95f)
            val copied=cr.openOutputStream(newUri, "w")?.use { destinationStream ->
                output.inputStream().use { encoded ->
                    copy(encoded, destinationStream, copyBuffer) { count ->
                        progress(0.95f + (count.toDouble() / outputSize).toFloat().coerceIn(0f, 1f) * 0.04f)
                    }
                }
            } ?: error("Cannot write destination file")
            check(copied==outputSize) { "Incomplete destination copy" }
            // Check the persisted, newly created document after closing the writer.
            // Reject provider truncation and malformed data before marking it saved.
            val storedSize=LocalDocuments.documentSize(context,newUri) ?: cr.openInputStream(newUri)?.use { incoming ->
                // Pipe-backed local provider: bounded streaming count only when stat is unavailable.
                var count=0L
                while(true){
                    coroutineContext.ensureActive()
                    val n=incoming.read(copyBuffer)
                    if(n<0)break
                    check(n>0){"Destination read made no progress"}
                    count+=n
                    if(count>outputSize)break
                }
                count
            }
            check(storedSize==outputSize) { "Destination file size could not be verified" }
            // Header and actual audio track must be readable through the destination
            // provider; this uses bounded metadata reads, not a second full conversion.
            val persisted=inspect(context,newUri)?:error("Cannot read exported audio")
            check(persisted.format==converted.format && persisted.channels==converted.channels &&
                ExportIntegrity.durationMatches(converted.durationUs,persisted.durationUs)) { "Exported audio differs from converted file" }
            committed = true
            duplicates.added(newUri, relativeName, LocalAudioFingerprint.Info(persisted.format, persisted.channels, persisted.durationUs),
                requireNotNull(planned).folder.uri,uri,prepared.sourceKey)
            return Result(song, State.SAVED, relativeName)
        } finally {
            if (!committed) created?.takeUnless { destination.sameDocument(uri,it) }?.let {
                if (runCatching { DocumentsContract.deleteDocument(cr, it) }.getOrDefault(false)) destination.forget(it)
            }
            stagedSource.delete(); output.delete(); log.delete()
        }
    }

    /** Returns false only for an early native input failure where a staged retry is safe. */
    private suspend fun encode(
        context: Context, input: File, output: File, log: File, audio: Audio,
        target: AudioConversionPolicy.Format, allowInputFallback: Boolean, progress: suspend (Float) -> Unit,
    ): Boolean {
        val executable = File(context.applicationInfo.nativeLibraryDir, "libwavefoldconvert.so")
        val cmd = AudioConversionPolicy.arguments(executable.absolutePath, input.absolutePath,
            output.absolutePath, audio.format, target, audio.sampleRate)
        val process = ProcessBuilder(cmd).redirectErrorStream(true).redirectOutput(log).start()
        try {
            // No input is supplied to the child; close its stdin immediately.
            process.outputStream.close()
            var lastActivity = System.nanoTime()
            var lastSize = -1L
            var lastMicros = -1L
            var emitted = 0f
            while (!process.waitFor(125, TimeUnit.MILLISECONDS)) {
                coroutineContext.ensureActive()
                require(output.parentFile!!.usableSpace > RESERVE_BYTES) { "Not enough free storage" }
                val size = output.length()
                val micros = readProgress(log)
                if (size > lastSize || (micros != null && micros > lastMicros)) {
                    lastActivity = System.nanoTime()
                    lastSize=maxOf(lastSize,size)
                    if(micros!=null)lastMicros=maxOf(lastMicros,micros)
                }
                require(System.nanoTime() - lastActivity < TimeUnit.MINUTES.toNanos(2)) { "Audio conversion stalled" }
                if (audio.durationUs > 0 && micros != null) {
                    val fraction = (micros.toDouble() / audio.durationUs).toFloat().coerceIn(0f, 0.95f)
                    if (fraction > emitted) { emitted = fraction; progress(fraction) }
                }
            }
            coroutineContext.ensureActive()
            if (process.exitValue() != 0 || !output.isFile || output.length() == 0L) {
                if (allowInputFallback && emitted == 0f && output.length() == 0L) return false
                error("Audio encoding failed")
            }
            return true
        } finally {
            if (process.isAlive) {
                process.destroyForcibly()
                process.waitFor(2, TimeUnit.SECONDS)
            }
        }
    }

    private suspend fun copy(
        input: InputStream, output: OutputStream, buffer: ByteArray, storage: File? = null,
        onBytes: (suspend (Long) -> Unit)? = null,
    ): Long {
        var copied = 0L
        var nextStorageCheck = 0L
        var lastReport = System.nanoTime()
        while (true) {
            coroutineContext.ensureActive()
            if (storage != null && copied >= nextStorageCheck) {
                require(storage.usableSpace > RESERVE_BYTES) { "Not enough free storage" }
                nextStorageCheck = copied + 4L * 1024 * 1024
            }
            val n = input.read(buffer)
            if (n < 0) break
            check(n>0) { "Local audio read made no progress" }
            if (n > 0) {
                output.write(buffer, 0, n)
                copied += n
                val now = System.nanoTime()
                if (onBytes != null && now - lastReport >= TimeUnit.MILLISECONDS.toNanos(125)) {
                    lastReport = now
                    onBytes(copied)
                }
            }
        }
        output.flush()
        onBytes?.invoke(copied)
        return copied
    }

    private fun searchHints(context: Context, uri: Uri, song: Track, filename: String): DestinationSearchHints {
        // Read tags without extracting the cover or opening/staging the entire source.
        val reader = MediaMetadataRetriever()
        var artist: String? = null
        var albumArtist: String? = null
        var title: String? = null
        var album: String? = null
        var track: String? = null
        try {
            reader.setDataSource(context, uri)
            artist = reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)
            albumArtist = reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST)
            title = reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)
            album = reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM)
            track = reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CD_TRACK_NUMBER)
        } catch (_: Exception) {
            // Missing/broken tags only reduce prioritization, never duplicate coverage.
        } finally { reader.release() }
        val numbered=track?.substringBefore('/')?.trim()?.toIntOrNull()?.takeIf{it>0}?.let{
            it.toString().padStart(2,'0')+". "+(title ?: song.title)
        }
        return DestinationSearchHints(listOf(artist, albumArtist, song.artist), album, listOf(filename,numbered,title,song.title))
    }

    private fun inspect(context: Context, uri: Uri): Audio? {
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(context, uri, null)
            for (track in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(track)
                val type = AudioConversionPolicy.fromMime(format.getString(MediaFormat.KEY_MIME)) ?: continue
                val channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                val duration = if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) else 0L
                return Audio(type, channels, format.getInteger(MediaFormat.KEY_SAMPLE_RATE), duration)
            }
            null
        } catch (_: Exception) { null }
        finally { extractor.release() }
    }

    private data class Metadata(
        val tags: Map<LocalMetadataEdit.Field, String>, val coverDigest: ByteArray?,
        val albumArtist: String?, val artist: String?, val album: String?, val title: String?, val track: String?,
    )
    private fun metadata(file: File): Metadata {
        val reader = MediaMetadataRetriever()
        try {
            reader.setDataSource(file.absolutePath)
            val parsed = RandomAccessFile(file, "r").use { random ->
                LocalMetadataEdit.open(random.length()) { offset, length ->
                    if (offset < 0 || length < 0 || offset > random.length() - length) null
                    else ByteArray(length).also { random.seek(offset); random.readFully(it) }
                }?.snapshot?.values.orEmpty().filterValues { it.isNotBlank() }
            }
            // Even when a large or unusual metadata block exceeds the bounded editor,
            // compare the standard tags that Android actually reads instead of silently
            // treating an unsupported parser as an empty tag set.
            val fields=mapOf(
                LocalMetadataEdit.Field.TITLE to MediaMetadataRetriever.METADATA_KEY_TITLE,
                LocalMetadataEdit.Field.ARTIST to MediaMetadataRetriever.METADATA_KEY_ARTIST,
                LocalMetadataEdit.Field.ALBUM to MediaMetadataRetriever.METADATA_KEY_ALBUM,
                LocalMetadataEdit.Field.ALBUM_ARTIST to MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST,
                LocalMetadataEdit.Field.GENRE to MediaMetadataRetriever.METADATA_KEY_GENRE,
                LocalMetadataEdit.Field.DATE to MediaMetadataRetriever.METADATA_KEY_DATE,
                LocalMetadataEdit.Field.TRACK to MediaMetadataRetriever.METADATA_KEY_CD_TRACK_NUMBER,
                LocalMetadataEdit.Field.DISC to MediaMetadataRetriever.METADATA_KEY_DISC_NUMBER,
            )
            val tags=buildMap {
                putAll(parsed)
                fields.forEach { (field,key) -> if(!containsKey(field))
                    reader.extractMetadata(key)?.takeIf(String::isNotBlank)?.let { put(field,it) } }
            }
            val coverDigest=try {
                reader.embeddedPicture?.let { cover ->
                    require(cover.size<=16*1024*1024){"Embedded cover is too large"}
                    java.security.MessageDigest.getInstance("SHA-256").digest(cover)
                }
            } catch (_:OutOfMemoryError) { error("Embedded cover is too large to verify") }
            // Keep only the 32-byte hash; original and output artwork are never
            // simultaneously retained in the conversion state.
            return Metadata(tags, coverDigest,
                tags[LocalMetadataEdit.Field.ALBUM_ARTIST] ?: reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST),
                tags[LocalMetadataEdit.Field.ARTIST] ?: reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST),
                tags[LocalMetadataEdit.Field.ALBUM] ?: reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM),
                tags[LocalMetadataEdit.Field.TITLE] ?: reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE),
                tags[LocalMetadataEdit.Field.TRACK] ?: reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CD_TRACK_NUMBER),
            )
        } finally { reader.release() }
    }

    private fun readProgress(log: File): Long? = runCatching {
        RandomAccessFile(log, "r").use {
            val len = it.length()
            val start = (len - 8192).coerceAtLeast(0)
            it.seek(start)
            val bytes = ByteArray((len - start).toInt())
            it.readFully(bytes)
            bytes.toString(Charsets.UTF_8).lineSequence().filter { line -> line.startsWith("out_time_us=") }
                .mapNotNull { line -> line.substringAfter('=').toLongOrNull() }.lastOrNull()
        }
    }.getOrNull()
}
