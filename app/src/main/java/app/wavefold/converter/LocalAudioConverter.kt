package app.wavefold.converter

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex

/** Converts one track at a time to bounded temporary files, then exports a new SAF document.
 * Never opens an original for writing; never starts a shell, network download or remote service.
 */
internal object LocalAudioConverter {
    private val serial = Mutex()
    private const val RESERVE_BYTES = 64L * 1024 * 1024
    enum class State { SAVED, SAME_FORMAT, UNSUPPORTED, FAILED }
    data class Result(val song: Track, val state: State, val output: String? = null, val reason: String? = null)
    data class Progress(val index: Int, val total: Int, val song: Track, val fraction: Float)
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
    ) = withContext(Dispatchers.IO) {
        if (!serial.tryLock()) throw IllegalStateException("A conversion is already running")
        val folder = File(context.cacheDir, "audio-conversion")
        var temp: File? = null
        try {
            require(available(context)) { "Audio converter unavailable on this device" }
            require(tree.authority == "com.android.externalstorage.documents" ||
                tree.authority == "com.android.providers.downloads.documents") { "Choose an on-device folder" }
            val parentId = DocumentsContract.getTreeDocumentId(tree)
            val parent = DocumentsContract.buildDocumentUriUsingTree(tree, parentId)
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentId)
            val occupied = HashSet<String>()
            context.contentResolver.query(children, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                null, null, null)?.use { c -> while (c.moveToNext()) occupied.add(c.getString(0)) }
                ?: error("Cannot read destination folder")
            folder.mkdirs()
            // Only remove abandoned converter directories, never user data.
            folder.listFiles()?.filter { it.isDirectory && it.name.startsWith("job-") &&
                System.currentTimeMillis() - it.lastModified() > 24L * 60 * 60 * 1000 }?.forEach { it.deleteRecursively() }
            val batchDir = java.nio.file.Files.createTempDirectory(folder.toPath(), "job-").toFile()
            temp = batchDir
            val tracks = songs.distinctBy { it.localUri }
            for ((index, song) in tracks.withIndex()) {
                coroutineContext.ensureActive()
                onProgress(Progress(index + 1, tracks.size, song, 0f))
                val result = try {
                    convertOne(context, song, target, parent, occupied, batchDir) { value ->
                        onProgress(Progress(index + 1, tracks.size, song, value))
                    }
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { Result(song, State.FAILED, reason = e.localizedMessage?.take(240)) }
                onResult(result)
            }
        } finally {
            temp?.deleteRecursively()
            serial.unlock()
        }
    }

    private suspend fun convertOne(
        context: Context, song: Track, target: AudioConversionPolicy.Format, parent: Uri,
        occupied: MutableSet<String>, dir: File, progress: suspend (Float) -> Unit,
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
            val display = if (uri.scheme == "file") File(uri.path.orEmpty()).name else
                cr.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                    if (it.moveToFirst()) it.getString(0) else null
                }
            val name = display?.takeIf { it.isNotBlank() } ?: song.title
            // Query real format before copying; unsupported or identical formats never create output.
            val audio = inspect(context, uri) ?: return Result(song, State.UNSUPPORTED)
            if (audio.format == target) return Result(song, State.SAME_FORMAT)
            if (target == AudioConversionPolicy.Format.MP3 && audio.channels !in 1..2)
                return Result(song, State.UNSUPPORTED, reason = "MP3 supports mono and stereo only")
            val input = cr.openInputStream(uri) ?: error("Cannot open local audio")
            input.use { incoming -> source.outputStream().use { copy(incoming, it, dir) } }
            require(dir.usableSpace > RESERVE_BYTES) { "Not enough free storage" }
            coroutineContext.ensureActive()
            val original = metadata(source)
            val executable = File(context.applicationInfo.nativeLibraryDir, "libwavefoldconvert.so")
            val cmd = AudioConversionPolicy.arguments(executable.absolutePath, source.absolutePath,
                output.absolutePath, audio.format, target, audio.sampleRate)
            val process = ProcessBuilder(cmd).redirectErrorStream(true).redirectOutput(log).start()
            try {
                var lastActivity = System.nanoTime()
                var lastSize = -1L
                while (!process.waitFor(250, TimeUnit.MILLISECONDS)) {
                    coroutineContext.ensureActive()
                    require(dir.usableSpace > RESERVE_BYTES) { "Not enough free storage" }
                    val size = output.length() + log.length()
                    if (size != lastSize) { lastActivity = System.nanoTime(); lastSize = size }
                    require(System.nanoTime() - lastActivity < TimeUnit.MINUTES.toNanos(2)) { "Audio conversion stalled" }
                    val micros = readProgress(log)
                    if (audio.durationUs > 0 && micros != null)
                        progress((micros.toDouble() / audio.durationUs).toFloat().coerceIn(0f, 0.95f))
                }
                coroutineContext.ensureActive()
                if (process.exitValue() != 0 || !output.isFile || output.length() == 0L)
                    error("Audio encoding failed")
            } finally {
                if (process.isAlive) {
                    process.destroyForcibly()
                    process.waitFor(2, TimeUnit.SECONDS)
                }
            }
            val converted = inspect(context, Uri.fromFile(output)) ?: error("Converted file is not valid audio")
            if (converted.format != target || converted.channels != audio.channels) error("Unexpected output audio")
            val convertedTags = metadata(output)
            // Refuse a conversion that silently drops standard tags or the primary embedded image.
            if (original.tags.any { (key, value) -> convertedTags.tags[key] != value } ||
                (original.cover != null && !original.cover.contentEquals(convertedTags.cover)))
                error("Output could not preserve metadata or cover")
            coroutineContext.ensureActive()
            val filename = AudioConversionPolicy.fileName(name, target, occupied)
            created = DocumentsContract.createDocument(cr, parent, target.mime, filename)
                ?: error("Cannot create destination file")
            val destination = requireNotNull(created)
            cr.openOutputStream(destination, "w")?.use { destinationStream ->
                output.inputStream().use { copy(it, destinationStream) }
            } ?: error("Cannot write destination file")
            committed = true
            val savedName = runCatching { cr.query(destination, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) else null
            } }.getOrNull() ?: filename
            occupied.add(savedName)
            progress(1f)
            return Result(song, State.SAVED, savedName)
        } finally {
            if (!committed) created?.let { runCatching { DocumentsContract.deleteDocument(cr, it) } }
            source.delete(); output.delete(); log.delete()
        }
    }

    private suspend fun copy(input: InputStream, output: OutputStream, storage: File? = null) {
        val buffer = ByteArray(128 * 1024)
        var checkedBytes = 0L
        while (true) {
            coroutineContext.ensureActive()
            if (storage != null && checkedBytes % (4L * 1024 * 1024) < buffer.size)
                require(storage.usableSpace > RESERVE_BYTES) { "Not enough free storage" }
            val n = input.read(buffer)
            if (n < 0) break
            if (n > 0) { output.write(buffer, 0, n); checkedBytes += n }
        }
        output.flush()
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

    private data class Metadata(val tags: Map<LocalMetadataEdit.Field, String>, val cover: ByteArray?)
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
            return Metadata(tags, cover)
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
