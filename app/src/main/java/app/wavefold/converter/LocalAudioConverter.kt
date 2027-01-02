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
import kotlinx.coroutines.sync.withLock

/** Private per-file encoding, serialized SAF export and explicit post-export cleanup. */
internal object LocalAudioConverter {
    private val serial = Mutex()
    private const val RESERVE_BYTES = 64L * 1024 * 1024
    enum class State { SAVED, DESTINATION_EXISTS, SAME_FORMAT, UNSUPPORTED, FAILED }
    data class Result(val song: Track, val state: State, val output: String? = null, val reason: String? = null,
                      val cleanupRequested: Boolean = false, val originalRemoved: Boolean = false,
                      val cleanupReceipt:LocalDocuments.CleanupReceipt?=null)
    data class Progress(val index: Int, val total: Int, val song: Track, val fraction: Float)
    private data class Audio(val format: AudioConversionPolicy.Format, val channels: Int, val sampleRate: Int, val durationUs: Long)
    private data class Prepared(val uri: Uri,val name:String,val size:Long,val audio:Audio,val stamp:LocalDocuments.Stamp?)
    private sealed interface Validation {
        data class Ready(val prepared: Prepared) : Validation
        data class Finished(val result: Result) : Validation
    }

    fun available(context: Context): Boolean =
        File(context.applicationInfo.nativeLibraryDir, "libwavefoldconvert.so").canExecute()

    suspend fun convert(
        context: Context, songs: List<Track>, target: AudioConversionPolicy.Format, tree: Uri,
        onProgress: suspend (Progress) -> Unit, onResult: suspend (Result) -> Unit,
        organizeLibrary: Boolean = false, shouldProcess: (Track) -> Boolean = { true },
        cleanupVerifiedFlac: Boolean = false, beforeTrack: suspend () -> Unit = {},
        skipExistingNames:Boolean=false,onIndexProgress:suspend(Int)->Unit={},onIndexFinished:suspend()->Unit={},
    ) = withContext(Dispatchers.IO) {
        check(serial.tryLock()) { "A conversion is already running" }
        val folder = File(context.cacheDir,"audio-conversion")
        var temp: File? = null
        var names:OutputNameIndex?=null
        val timing=BatchTiming()
        try {
            require(available(context)) { "Audio converter unavailable on this device" }
            require(LibraryOutput.allowedTree(tree)) { "Choose an on-device folder" }
            val destination=LibraryOutput(context,tree)
            folder.mkdirs()
            folder.listFiles()?.filter { it.isDirectory && it.name.startsWith("job-") &&
                System.currentTimeMillis()-it.lastModified()>24L*60*60*1000 }?.forEach { it.deleteRecursively() }
            // Retire only our old, disposable library comparison caches. No user files.
            File(context.cacheDir,"destination-index").deleteRecursively()
            File(context.cacheDir,"destination-audio-index.v1").delete()
            val batchDir=java.nio.file.Files.createTempDirectory(folder.toPath(),"job-").toFile()
            temp=batchDir
            val tracks=songs.distinctBy{it.localUri}
            if(skipExistingNames){
                val index=OutputNameIndex(destination,File(batchDir,"names.sqlite"))
                names=index
                index.scan(target,onIndexProgress)
            }
            onIndexFinished()
            val exports=Mutex()
            val ledger=Mutex()
            val copyBuffer=ByteArray(512*1024)
            BatchQueue(File(batchDir,"queue.sqlite"),tracks.size).use { queue ->
                suspend fun report(i:Int,value:Float)=onProgress(Progress(i+1,tracks.size,tracks[i],value))
                suspend fun publish(i:Int,result:Result) = withContext(NonCancellable) {
                    if(result.state==State.SAVED)report(i,1f)
                    onResult(result)
                    ledger.withLock { queue.finish(i) }
                }
                suspend fun runOne(i:Int,p:Prepared) {
                    val lane=File(batchDir,"encode-$i")
                    val song=tracks[i]
                    val result=try {
                        check(lane.mkdirs() || lane.isDirectory)
                        val staged=timing.measure(BatchTiming.Stage.ENCODING) {
                            stageOne(context,target,lane,p,{report(i,it)}) { tags ->
                                val name=LibraryPathPolicy.destinationName(LibraryPathPolicy.exportName(
                                    organizeLibrary,p.name,tags.title,tags.track,target),target)
                                exports.withLock {
                                    if(skipExistingNames){
                                        names?.match(name)
                                            ?.let{throw LibraryOutput.DestinationExists(it)}
                                    }
                                }
                            }
                        }
                        exports.withLock {
                            timing.measure(BatchTiming.Stage.WRITING) {
                                exportOne(context,song,target,destination,organizeLibrary,copyBuffer,p,staged,
                                    cleanupVerifiedFlac,names,skipExistingNames){report(i,it)}
                            }
                        }
                    } catch(e:CancellationException){throw e}
                    catch(e:LibraryOutput.DestinationExists){Result(song,State.DESTINATION_EXISTS,e.path)}
                    catch(e:Exception){Result(song,State.FAILED,reason=e.localizedMessage?.take(240))}
                    finally {lane.deleteRecursively()}
                    publish(i,result)
                }
                while(true) {
                    coroutineContext.ensureActive()
                    // Pause only when ALL claimed workers have completed their writes.
                    beforeTrack()
                    coroutineContext.ensureActive()
                    val count=adaptiveWorkers(context,batchDir)
                    val pending=queue.claim(count)
                    if(pending.isEmpty())break
                    val ready=ArrayList<Pair<Int,Prepared>>(count)
                    for(i in pending) {
                        if(!shouldProcess(tracks[i])) {queue.finish(i);continue}
                        report(i,0f)
                        if(!shouldProcess(tracks[i])) {queue.finish(i);continue}
                        val validation=try {
                            timing.measure(BatchTiming.Stage.VALIDATION){prepareOne(context,tracks[i],target,organizeLibrary)}
                        } catch(e:CancellationException){throw e}
                        catch(e:Exception){Validation.Finished(Result(tracks[i],State.FAILED,reason=e.localizedMessage?.take(240)))}
                        when(validation){
                            is Validation.Finished->publish(i,validation.result)
                            is Validation.Ready->ready.add(i to validation.prepared)
                        }
                    }
                    // Similar duration/title no longer limits parallelism. Resource and
                    // temporary-space estimates are the only scheduling constraints.
                    val sizes=ready.map{(_,p)->AdaptiveConversionPolicy.estimatedScratch(
                        AdaptiveConversionPolicy.Input(p.audio.durationUs,p.audio.channels,p.audio.sampleRate,p.size))}
                    val parallel=ready.size>1 && adaptiveWorkers(context,batchDir)>=ready.size &&
                        AdaptiveConversionPolicy.fit(sizes,batchDir.usableSpace)
                    if(parallel)timing.usedWorkers(ready.size)
                    runEncodingGroup(ready,parallel){(i,p)->runOne(i,p)}
                }
            }
        } finally {
            try {
                runCatching {android.util.Log.i("WavefoldConverterPerf",timing.summary())}
                runCatching{names?.close()}
                temp?.deleteRecursively()
            } finally {serial.unlock()}
        }
    }

    private fun prepareOne(context:Context,song:Track,target:AudioConversionPolicy.Format,
        organizeLibrary:Boolean):Validation {
        fun finished(state:State,reason:String?=null)=Validation.Finished(Result(song,state,reason=reason))
        val uri=Uri.parse(song.localUri)
        if(!LocalDocuments.allowed(uri))return finished(State.UNSUPPORTED,"Choose on-device audio")
        val info=LocalDocuments.sourceInfo(context,uri)
        val audio=inspect(context,uri)?:return finished(State.UNSUPPORTED)
        if(audio.format==target && !organizeLibrary)return finished(State.SAME_FORMAT)
        if(audio.format!=target && target==AudioConversionPolicy.Format.MP3 && audio.channels !in 1..2)
            return finished(State.UNSUPPORTED,"MP3 supports mono and stereo only")
        return Validation.Ready(Prepared(uri,info?.name?.takeIf{it.isNotBlank()}?:song.title,
            info?.size?:0L,audio,info?.stamp?:LocalDocuments.stamp(context,uri)))
    }

    private data class StagedOutput(val output:File,val original:Metadata,val audio:Audio)
    private fun adaptiveWorkers(context:Context,dir:File):Int = runCatching {
        val am=context.getSystemService(android.app.ActivityManager::class.java)
        val mem=android.app.ActivityManager.MemoryInfo().also(am::getMemoryInfo)
        val power=context.getSystemService(android.os.PowerManager::class.java)
        val thermal=if(android.os.Build.VERSION.SDK_INT>=29)power.currentThermalStatus else 0
        AdaptiveConversionPolicy.workers(AdaptiveConversionPolicy.Resources(Runtime.getRuntime().availableProcessors(),
            mem.totalMem,mem.availMem,dir.usableSpace,mem.lowMemory||am.isLowRamDevice,power.isPowerSaveMode,thermal))
    }.getOrDefault(1)

    /** Private stage: no destination writes, no shared buffer, no SQLite or collision state. */
    private suspend fun stageOne(context:Context,target:AudioConversionPolicy.Format,dir:File,
                                 prepared:Prepared,progress:suspend(Float)->Unit,beforeEncode:suspend(Metadata)->Unit):StagedOutput {
        val uri=prepared.uri
        val audio=prepared.audio
        val cr=context.contentResolver
        val copyBuffer=ByteArray(512*1024)
        val stagedSource=File(dir,"source")
        val output=File(dir,"result.${target.extension}")
        val log=File(dir,"progress.log")
        var success=false
        try {
            require(dir.usableSpace > RESERVE_BYTES) { "Not enough free storage" }
            check(prepared.stamp==null || LocalDocuments.stamp(context,uri)==prepared.stamp) { "Source changed before conversion" }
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
                        beforeEncode(directMetadata)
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
                beforeEncode(original)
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
            success=true
            return StagedOutput(output,originalMetadata,converted)
        } finally {
            stagedSource.delete();log.delete()
            if(!success)output.delete()
        }
    }

    /** Serialize export; optional name-only skip never overwrites or deletes existing audio. */
    private suspend fun exportOne(context:Context,song:Track,target:AudioConversionPolicy.Format,
        destination:LibraryOutput,organize:Boolean,copyBuffer:ByteArray,prepared:Prepared,
        staged:StagedOutput,cleanup:Boolean,names:OutputNameIndex?,skipExisting:Boolean,progress:suspend(Float)->Unit):Result {
        val tags=staged.original
        val folder=destination.folder(organize,tags.albumArtist,tags.artist,tags.album)
        val name=LibraryPathPolicy.destinationName(
            LibraryPathPolicy.exportName(organize,prepared.name,tags.title,tags.track,target),target)
        val uri=prepared.uri
        val cr=context.contentResolver
        val output=staged.output
        var created:Uri?=null
        var committed=false
        val clean=cleanup && prepared.audio.format==AudioConversionPolicy.Format.FLAC &&
            target==AudioConversionPolicy.Format.MP3
        try {
            check(prepared.stamp==null || LocalDocuments.stamp(context,uri)==prepared.stamp) {"Source changed before export"}
            names?.match(name)?.let{throw LibraryOutput.DestinationExists(it)}
            val (newUri,relativeName)=destination.create(folder,name,target,uri,skipExisting)
            created=newUri
            val outputSize=output.length()
            progress(.95f)
            val copied=cr.openOutputStream(newUri,"w")?.use { stream ->
                output.inputStream().use { encoded ->
                    copy(encoded,stream,copyBuffer){count->
                        progress(.95f+(count.toDouble()/outputSize).toFloat().coerceIn(0f,1f)*.04f)
                    }
                }
            }?:error("Cannot write destination file")
            check(copied==outputSize){"Incomplete destination copy"}
            val storedSize=LocalDocuments.documentSize(context,newUri)?:cr.openInputStream(newUri)?.use { input ->
                var count=0L
                while(true){
                    coroutineContext.ensureActive()
                    val n=input.read(copyBuffer)
                    if(n<0)break
                    check(n>0){"Destination read made no progress"}
                    count+=n
                    if(count>outputSize)break
                }
                count
            }
            check(storedSize==outputSize){"Destination file size could not be verified"}
            val persisted=inspect(context,newUri)?:error("Cannot read exported audio")
            check(persisted.format==staged.audio.format && persisted.channels==staged.audio.channels &&
                ExportIntegrity.durationMatches(staged.audio.durationUs,persisted.durationUs)){"Exported audio differs from converted file"}
            // Before destructive cleanup, compare all bytes of the NEW staged/exported
            // MP3 only. A file elsewhere, its name, tags, or duration cannot trigger deletion.
            // The verified export is now complete. Optional receipt creation or
            // cancellation during cleanup must not throw away that completed file.
            committed=true
            runCatching{names?.saved(newUri,relativeName)}
            var receipt:LocalDocuments.CleanupReceipt?=null
            var removed=false
            try {
                if(prepared.audio.format==AudioConversionPolicy.Format.FLAC &&
                    target==AudioConversionPolicy.Format.MP3 && prepared.stamp!=null) {
                    LocalDocuments.stamp(context,newUri)?.let { stamp ->
                        val ctx=coroutineContext
                        val expected=output.inputStream().use{VerifiedContent.hash(it,outputSize){ctx.ensureActive()}}
                        receipt=expected?.let {LocalDocuments.CleanupReceipt(newUri.toString(),prepared.stamp,stamp,it)}
                    }
                }
                coroutineContext.ensureActive()
                if(clean)receipt?.let {removed=LocalDocuments.cleanupConvertedFlac(context,uri,it)}
            } catch(_:CancellationException) {
                // Parent remains cancelled. Publish the already saved result;
                // no new work or cleanup starts on cancellation.
            } catch(_:Exception) {
                // Leave both files if an optional integrity check cannot run.
            }
            return Result(song,State.SAVED,relativeName,cleanupRequested=clean,originalRemoved=removed,
                cleanupReceipt=receipt?.takeUnless{removed})
        } finally {
            if(!committed)created?.takeUnless{destination.sameDocument(uri,it)}?.let{
                runCatching{DocumentsContract.deleteDocument(cr,it)}
            }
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
        // Direct kernel-assisted copying when both descriptors are actual file streams.
        // Pipe-backed SAF providers and unsupported transferTo fall back to the existing
        // checked copy loop. A mid-transfer exception is never retried as a partial write.
        if(storage==null && input is java.io.FileInputStream && output is java.io.FileOutputStream) {
            copied=FileTransfer.direct(input.channel,output.channel){count->
                val now=System.nanoTime()
                if(onBytes!=null && now-lastReport>=TimeUnit.MILLISECONDS.toNanos(125)){
                    lastReport=now;onBytes(count)
                }
            }
        }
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
