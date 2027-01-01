package app.wavefold.converter

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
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
 * Never opens an original for writing; never starts a shell, network download or remote service.
 */
internal object LocalAudioConverter {
    private val serial = Mutex()
    private const val RESERVE_BYTES = 64L * 1024 * 1024
    enum class State { SAVED, ALREADY_CONVERTED, SAME_FORMAT, UNSUPPORTED, FAILED }
    data class Result(val song: Track, val state: State, val output: String? = null, val reason: String? = null, val reviewOriginal: Boolean = false)
    data class Progress(val index: Int, val total: Int, val song: Track, val fraction: Float, val checking: Boolean = false)
    private data class Audio(val format: AudioConversionPolicy.Format, val channels: Int, val sampleRate: Int, val durationUs: Long)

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
    ) = withContext(Dispatchers.IO) {
        if (!serial.tryLock()) throw IllegalStateException("A conversion is already running")
        val folder = File(context.cacheDir, "audio-conversion")
        var temp: File? = null
        try {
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
            val duplicates = DestinationDuplicates(context, destination, target, batchDir)
            for ((index, song) in tracks.withIndex()) {
                coroutineContext.ensureActive()
                onProgress(Progress(index + 1, tracks.size, song, 0f, checking = true))
                val result = try {
                    convertOne(context, song, target, destination, duplicates, organizeLibrary, batchDir, copyBuffer) { value ->
                        onProgress(Progress(index + 1, tracks.size, song, value))
                    }
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { Result(song, State.FAILED, reason = e.localizedMessage?.take(240)) }
                if (result.state == State.SAVED) {
                    // Once a complete file is exported, publish that result even if cancellation
                    // arrives just before the UI update. No next track is started after cancellation.
                    withContext(NonCancellable) {
                        onProgress(Progress(index + 1, tracks.size, song, 1f))
                        onResult(result)
                    }
                } else onResult(result)
            }
        } finally {
            temp?.deleteRecursively()
            serial.unlock()
        }
    }

    private suspend fun convertOne(
        context: Context, song: Track, target: AudioConversionPolicy.Format, destination: LibraryOutput,
        duplicates: DestinationDuplicates, organizeLibrary: Boolean, dir: File, copyBuffer: ByteArray, progress: suspend (Float) -> Unit,
    ): Result {
        val uri = Uri.parse(song.localUri)
        if (!LocalDocuments.allowed(uri)) return Result(song, State.UNSUPPORTED, reason = "Choose on-device audio")
        val cr = context.contentResolver
        val source = File(dir, "source")
        val output = File(dir, "result.${target.extension}")
        val log = File(dir, "progress.log")
        var created: Uri? = null
        var committed = false
        try {
            val info = runCatching {
                cr.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use {
                    if (it.moveToFirst()) it.getString(0) to (if (it.isNull(1)) 0L else it.getLong(1)) else null
                }
            }.getOrNull()
            val name = info?.first?.takeIf { it.isNotBlank() } ?: song.title
            // Query actual format; a matching format is only exported unchanged in library mode.
            val audio = inspect(context, uri) ?: return Result(song, State.UNSUPPORTED)
            val duplicate = duplicates.find(uri, LocalAudioFingerprint.Info(audio.format, audio.channels, audio.durationUs))
            if (duplicate != null) return Result(song, State.ALREADY_CONVERTED, duplicate.path,
                reviewOriginal = !duplicate.sameDocument && !(audio.format == AudioConversionPolicy.Format.FLAC && target == AudioConversionPolicy.Format.MP3))
            if (audio.format == target && !organizeLibrary) return Result(song, State.SAME_FORMAT)
            if (audio.format != target && target == AudioConversionPolicy.Format.MP3 && audio.channels !in 1..2)
                return Result(song, State.UNSUPPORTED, reason = "MP3 supports mono and stereo only")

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
                val size = info?.second ?: 0L
                val input = cr.openInputStream(uri) ?: error("Cannot open local audio")
                input.use { incoming ->
                    source.outputStream().use { staged ->
                        copy(incoming, staged, copyBuffer, dir) { count ->
                            if (size > 0) progress((count.toDouble() / size).toFloat().coerceIn(0f, 1f) * if (audio.format == target) 0.95f else 0.05f)
                        }
                    }
                }
                require(dir.usableSpace > RESERVE_BYTES) { "Not enough free storage" }
                coroutineContext.ensureActive()
                original = metadata(source)
                if (audio.format == target) {
                    if (size > 0) check(source.length() == size) { "Incomplete source copy" }
                    check(source.renameTo(output)) { "Cannot prepare unchanged audio" }
                } else {
                    check(encode(context, source, output, log, audio, target, allowInputFallback = false) {
                        progress(0.05f + it * (0.90f / 0.95f))
                    }) { "Audio encoding failed" }
                }
                // No further source read is needed once metadata has been captured and the
                // encoder has exited; release temporary storage before SAF export.
                source.delete()
            }
            val originalMetadata = requireNotNull(original)
            val converted = inspect(context, Uri.fromFile(output)) ?: error("Converted file is not valid audio")
            if (converted.format != target || converted.channels != audio.channels) error("Unexpected output audio")
            val convertedTags = metadata(output)
            // Refuse a conversion that silently drops standard tags or the primary embedded image.
            if (originalMetadata.tags.any { (key, value) -> convertedTags.tags[key] != value } ||
                (originalMetadata.cover != null && !originalMetadata.cover.contentEquals(convertedTags.cover)))
                error("Output could not preserve metadata or cover")
            coroutineContext.ensureActive()
            val folder = destination.folder(organizeLibrary,
                originalMetadata.albumArtist, originalMetadata.artist, originalMetadata.album)
            val exportName = LibraryPathPolicy.exportName(organizeLibrary, name,
                originalMetadata.title, originalMetadata.track, target)
            val (newUri, relativeName) = destination.create(folder, exportName, target)
            created = newUri
            val outputSize = output.length()
            progress(0.95f)
            cr.openOutputStream(newUri, "w")?.use { destinationStream ->
                output.inputStream().use { encoded ->
                    copy(encoded, destinationStream, copyBuffer) { count ->
                        progress(0.95f + (count.toDouble() / outputSize).toFloat().coerceIn(0f, 1f) * 0.04f)
                    }
                }
            } ?: error("Cannot write destination file")
            committed = true
            duplicates.added(newUri, relativeName)
            return Result(song, State.SAVED, relativeName)
        } finally {
            if (!committed) created?.let {
                if (runCatching { DocumentsContract.deleteDocument(cr, it) }.getOrDefault(false)) destination.forget(it)
            }
            source.delete(); output.delete(); log.delete()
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
            var emitted = 0f
            while (!process.waitFor(125, TimeUnit.MILLISECONDS)) {
                coroutineContext.ensureActive()
                require(output.parentFile!!.usableSpace > RESERVE_BYTES) { "Not enough free storage" }
                val size = output.length() + log.length()
                if (size != lastSize) { lastActivity = System.nanoTime(); lastSize = size }
                require(System.nanoTime() - lastActivity < TimeUnit.MINUTES.toNanos(2)) { "Audio conversion stalled" }
                val micros = readProgress(log)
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
    ) {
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
        val tags: Map<LocalMetadataEdit.Field, String>, val cover: ByteArray?,
        val albumArtist: String?, val artist: String?, val album: String?, val title: String?, val track: String?,
    )
    private fun metadata(file: File): Metadata {
        val reader = MediaMetadataRetriever()
        try {
            reader.setDataSource(file.absolutePath)
            val tags = RandomAccessFile(file, "r").use { random ->
                LocalMetadataEdit.open(random.length()) { offset, length ->
                    if (offset < 0 || length < 0 || offset > random.length() - length) null
                    else ByteArray(length).also { random.seek(offset); random.readFully(it) }
                }?.snapshot?.values.orEmpty().filterValues { it.isNotBlank() }
            }
            val cover = reader.embeddedPicture
            require(cover == null || cover.size <= 16 * 1024 * 1024) { "Embedded cover is too large" }
            return Metadata(tags, cover,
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
