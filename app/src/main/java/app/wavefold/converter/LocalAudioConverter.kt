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
    enum class State { SAVED, ALREADY_CONVERTED, DESTINATION_CONFLICT, SAME_FORMAT, UNSUPPORTED, FAILED, CANCELLED_FILE }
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
        onDeferred: suspend (Track) -> Unit = {},
        onValidated: suspend (Int, Track) -> Unit = { _, _ -> },
        onValidationFinished: suspend () -> Unit = {},
        verifyDuplicates:Boolean=true,
        resolveConflict:suspend(DirectConflict)->ConflictChoice={ConflictChoice.SKIP},
    ) = withContext(Dispatchers.IO) {
        if (!serial.tryLock()) throw IllegalStateException("A conversion is already running")
        val folder = File(context.cacheDir, "audio-conversion")
        var temp: File? = null
        var batchIndex: DestinationDuplicates? = null
        val timing=BatchTiming()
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
            // Destination writes and catalog decisions stay serial; only independent,
            // already validated encoder jobs may use two private staging directories.
            val copyBuffer = ByteArray(512 * 1024)
            if(!verifyDuplicates) {
                convertDirect(context,tracks,target,destination,batchDir,copyBuffer,organizeLibrary,
                    shouldProcess,beforeTrack,onProgress,onResult,onValidationFinished,resolveConflict)
                return@withContext
            }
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

            suspend fun preflight(index:Int,song:Track,prepared:Prepared):Prepared? {
                if(!claim(index,song))return null
                val validation=timing.measure(BatchTiming.Stage.VALIDATION) {
                    attempt<Validation>(song,{Validation.Finished(it)}) {
                        val unchanged=prepared.stamp!=null && LocalDocuments.stamp(context,prepared.uri)==prepared.stamp
                        val current=if(unchanged)Validation.Ready(prepared) else validateOne(context,song,target,duplicates,
                            organizeLibrary,cleanupVerifiedFlac,onChecked={count->report(index,song,count=count)})
                        when(current){
                            is Validation.Finished->current
                            is Validation.Ready->{
                                val p=current.prepared
                                val duplicate=if(unchanged)checkExisting(context,song,p,target,duplicates,cleanupVerifiedFlac,
                                    newOnly=true,onChecked={count->report(index,song,count=count)})else null
                                if(duplicate==null)current else Validation.Finished(duplicate)
                            }
                        }
                    }
                }
                return when(validation){
                    is Validation.Ready->validation.prepared
                    is Validation.Finished->{publish(index,validation.result);null}
                }
            }
            fun input(p:Prepared)=AdaptiveConversionPolicy.Input(p.audio.durationUs,p.audio.channels,p.audio.sampleRate,
                p.size,p.stamp!=null,p.sourceKey)
            runPrioritizedBatchPhases(tracks,
                precheck = { index, song ->
                    if (!claim(index, song)) null else {
                        val validation = attempt<Validation>(song, { Validation.Finished(it) }) {
                            timing.measure(BatchTiming.Stage.VALIDATION) {
                                validateOne(context, song, target, duplicates, organizeLibrary, cleanupVerifiedFlac,
                                    onChecked = { count -> report(index, song, count = count) },fastOnly=true)
                            }
                        }
                        when (validation) {
                            is Validation.Ready -> validation.prepared
                            is Validation.Finished -> { publish(index, validation.result); null }
                        }
                    }
                },
                validate = { index,song,prepared ->
                    if(!claim(index,song))null else {
                        val validation=attempt<Validation>(song,{Validation.Finished(it)}) {
                            timing.measure(BatchTiming.Stage.VALIDATION) {
                                if(prepared.stamp!=null && LocalDocuments.stamp(context,prepared.uri)==prepared.stamp)
                                    validatePrepared(context,song,target,duplicates,cleanupVerifiedFlac,prepared,
                                        onChecked={count->report(index,song,count=count)})
                                else validateOne(context,song,target,duplicates,organizeLibrary,cleanupVerifiedFlac,
                                    onChecked={count->report(index,song,count=count)})
                            }
                        }
                        when(validation){
                            is Validation.Ready->validation.prepared
                            is Validation.Finished->{publish(index,validation.result);null}
                        }
                    }
                },
                onDeferred=onDeferred,
                onValidated = onValidated, onValidationFinished = onValidationFinished,
                convertBatch = { pending ->
                    suspend fun stages(items:List<Pair<Int,Prepared>>) {
                        timing.usedWorkers(items.size)
                        val staged=stageIndependent(items) { (index,prepared) ->
                            val track=tracks[index]
                            val lane=File(batchDir,"encode-$index")
                            val result=attempt<Encoding>(track,{Encoding.Finished(it)}) {
                                check(lane.mkdirs() || lane.isDirectory)
                                Encoding.Ready(timing.measure(BatchTiming.Stage.ENCODING) {
                                    stageOne(context,target,lane,prepared,progress={ value ->
                                        report(index,track,value,checking=false)
                                    })
                                })
                            }
                            Triple(index,prepared,result)
                        }
                        for((index,prepared,result) in staged){
                            val track=tracks[index]
                            // All SAF creation, writes, collision checks and catalog
                            // updates are serialized, even when both encoders finish together.
                            val terminal=when(result){
                                is Encoding.Finished->result.result
                                is Encoding.Ready->try {
                                    attempt(track,{it}) {
                                        timing.measure(BatchTiming.Stage.WRITING){
                                            exportOne(context,track,target,destination,duplicates,organizeLibrary,
                                                copyBuffer,prepared,result.staged){value->report(index,track,value,checking=false)}
                                        }
                                    }
                                } finally { result.staged.output.parentFile?.deleteRecursively() }
                            }
                            publish(index,terminal)
                            File(batchDir,"encode-$index").deleteRecursively()
                        }
                    }
                    var cursor=0
                    while(cursor<pending.size){
                        coroutineContext.ensureActive()
                        val (i,p)=pending[cursor++]
                        val song=tracks[i]
                        val first=preflight(i,song,p)?:continue
                        val group=mutableListOf(i to first)
                        // Group only clearly distinct recordings, and recheck resource limits
                        // at every boundary. Pause/remove behavior remains at claims.
                        if(cursor<pending.size && adaptiveWorkers(context,batchDir)==2){
                            val (j,next)=pending[cursor]
                            if(AdaptiveConversionPolicy.independent(input(first),input(next),batchDir.usableSpace)){
                                cursor++
                                val second=preflight(j,tracks[j],next)
                                // If an input changed since first validation, do not overlap
                                // it with a possible duplicate. Process it after the first.
                                if(second!=null)group.add(j to second)
                            }
                        }
                        // A changed second input may now be a candidate of the first.
                        // Serial export/recheck prevents redundant encoding in that case.
                        if(group.size==2 && (adaptiveWorkers(context,batchDir)<2 ||
                            !AdaptiveConversionPolicy.independent(input(group[0].second),input(group[1].second),batchDir.usableSpace))){
                            stages(listOf(group[0]))
                            val (j,q)=group[1]
                            beforeTrack()
                            coroutineContext.ensureActive()
                            val duplicate=attempt<Result?>(tracks[j],{it}) {
                                checkExisting(context,tracks[j],q,target,duplicates,cleanupVerifiedFlac,newOnly=true,onChecked={})
                            }
                            if(duplicate!=null)publish(j,duplicate) else stages(listOf(group[1]))
                        } else stages(group)
                    }
                })

        } finally {
            // Even a failed cache close must not permanently lock future conversions.
            try {
                runCatching { android.util.Log.i("WavefoldConverterPerf",timing.summary()+" "+(batchIndex?.timingSummary()?:"")) }
                runCatching { batchIndex?.saveCache() }
                temp?.deleteRecursively()
            } finally { serial.unlock() }
        }
    }

    private suspend fun prepareOne(
        context: Context, song: Track, target: AudioConversionPolicy.Format,
        organizeLibrary: Boolean, verifyDuplicates:Boolean,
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
        val prepared = Prepared(uri, name, info?.size ?: 0L, audio, if(verifyDuplicates)searchHints(context, uri, song, name,before) else DestinationSearchHints(), before, if(verifyDuplicates)LocalAudioFingerprint.identity(context,uri) else null)
        return Validation.Ready(prepared)
    }

    private suspend fun validateOne(
        context: Context, song: Track, target: AudioConversionPolicy.Format,
        duplicates: DestinationDuplicates, organizeLibrary: Boolean, cleanupVerifiedFlac: Boolean,
        onChecked: suspend (Int) -> Unit, fastOnly:Boolean=false,
    ): Validation = when(val prepared=prepareOne(context,song,target,organizeLibrary,true)) {
        is Validation.Finished -> prepared
        is Validation.Ready -> validatePrepared(context,song,target,duplicates,cleanupVerifiedFlac,prepared.prepared,onChecked,fastOnly)
    }

    private suspend fun validatePrepared(context:Context,song:Track,target:AudioConversionPolicy.Format,
        duplicates:DestinationDuplicates,cleanupVerifiedFlac:Boolean,prepared:Prepared,
        onChecked:suspend(Int)->Unit,fastOnly:Boolean=false):Validation {
        val duplicate=try {checkExisting(context,song,prepared,target,duplicates,cleanupVerifiedFlac,onChecked=onChecked,fastOnly=fastOnly)}
        finally {prepared.hints.clearScores()}
        if(duplicate!=null)return Validation.Finished(duplicate)
        return Validation.Ready(prepared.copy(stamp=prepared.stamp?.takeIf{LocalDocuments.stamp(context,prepared.uri)==it}))
    }

    private suspend fun checkExisting(
        context: Context, song: Track, prepared: Prepared, target: AudioConversionPolicy.Format,
        duplicates: DestinationDuplicates, cleanupVerifiedFlac: Boolean, newOnly: Boolean = false,
        onChecked: suspend (Int) -> Unit,
        fastOnly:Boolean=false,
    ): Result? {
        val audio=prepared.audio
        val uri=prepared.uri
        val clean = cleanupVerifiedFlac && audio.format == AudioConversionPolicy.Format.FLAC && target == AudioConversionPolicy.Format.MP3
        val sourceStamp = if (clean) prepared.stamp else null
        val duplicate = duplicates.find(uri, LocalAudioFingerprint.Info(audio.format, audio.channels, audio.durationUs),
            prepared.hints, onChecked, newOnly, prepared.sourceKey,fastOnly) ?: return null
        coroutineContext.ensureActive()
        val removed = clean && !duplicate.sameDocument &&
            LocalDocuments.deleteVerifiedFlac(context,uri,sourceStamp,duplicate.uri,duplicate.stamp)
        return Result(song, State.ALREADY_CONVERTED, duplicate.path,
            reviewOriginal = !duplicate.sameDocument && !clean && !(audio.format == AudioConversionPolicy.Format.FLAC && target == AudioConversionPolicy.Format.MP3),
            cleanupRequested = clean, originalRemoved = removed,
            cleanupEligible = !duplicate.sameDocument && audio.format == AudioConversionPolicy.Format.FLAC && target == AudioConversionPolicy.Format.MP3)
    }

    private data class StagedOutput(val output:File,val original:Metadata,val audio:Audio)
    private sealed interface Encoding {
        data class Ready(val staged:StagedOutput):Encoding
        data class Finished(val result:Result):Encoding
    }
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
                                 prepared:Prepared,progress:suspend(Float)->Unit,beforeEncode:suspend(Metadata)->Unit={}):StagedOutput {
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

    /** Serial export from an independently validated stage. */
    private suspend fun exportOne(context:Context,song:Track,target:AudioConversionPolicy.Format,
                                  destination:LibraryOutput,duplicates:DestinationDuplicates,organizeLibrary:Boolean,
                                  copyBuffer:ByteArray,prepared:Prepared,staged:StagedOutput,progress:suspend(Float)->Unit):Result {
        val tags=staged.original
        val planned=destination.plan(destination.folder(organizeLibrary,tags.albumArtist,tags.artist,tags.album),
            LibraryPathPolicy.exportName(organizeLibrary,prepared.name,tags.title,tags.track,target),target,duplicates::indexedCollision)
        return writeExport(context,song,target,destination,copyBuffer,prepared,staged,planned,false,progress) { newUri, relativeName, persisted ->
            duplicates.added(newUri, relativeName, LocalAudioFingerprint.Info(persisted.format,persisted.channels,persisted.durationUs),
                planned.folder.uri,prepared.uri,prepared.sourceKey)
        }
    }

    private suspend fun writeExport(context:Context,song:Track,target:AudioConversionPolicy.Format,
        destination:LibraryOutput,copyBuffer:ByteArray,prepared:Prepared,staged:StagedOutput,planned:LibraryOutput.Plan,
        exactOnly:Boolean,progress:suspend(Float)->Unit, onCommitted:suspend(Uri,String,Audio)->Unit):Result {
        val uri=prepared.uri
        val cr=context.contentResolver
        val output=staged.output
        val converted=staged.audio
        var created:Uri?=null
        var committed=false
        try {
            check(prepared.stamp==null || LocalDocuments.stamp(context,uri)==prepared.stamp) {"Source changed before export"}
            val (newUri, relativeName) = destination.create(planned, target, uri,exactOnly)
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
            onCommitted(newUri,relativeName,persisted)
            return Result(song, State.SAVED, relativeName)
        } finally {
            if (!committed) created?.takeUnless { destination.sameDocument(uri,it) }?.let {
                if (runCatching { DocumentsContract.deleteDocument(cr, it) }.getOrDefault(false)) destination.forget(it)
            }
        }
    }

    private class DirectSkip(val path:String?):Exception()

    /** Direct mode never uses acoustic matching or automatic original deletion. The
     * only destination walk is a names-only inventory shared by the whole queue. */
    private suspend fun convertDirect(context:Context,tracks:List<Track>,target:AudioConversionPolicy.Format,
        destination:LibraryOutput,batchDir:File,copyBuffer:ByteArray,organize:Boolean,
        shouldProcess:(Track)->Boolean,beforeTrack:suspend()->Unit,onProgress:suspend(Progress)->Unit,
        onResult:suspend(Result)->Unit,onValidationFinished:suspend()->Unit,
        resolveConflict:suspend(DirectConflict)->ConflictChoice) {
        DirectNameIndex(destination,File(batchDir,"names.sqlite")).use { names ->
            val first=tracks.firstOrNull{shouldProcess(it)} ?: return
            names.scan(target){count->onProgress(Progress(1,tracks.size,first,0f,true,count))}
            onValidationFinished()
            for((index,song) in tracks.withIndex()) {
                coroutineContext.ensureActive()
                if(!shouldProcess(song))continue
                beforeTrack()
                if(!shouldProcess(song))continue
                val lane=File(batchDir,"direct-$index")
                suspend fun report(value:Float)=onProgress(Progress(index+1,tracks.size,song,value))
                val result=try {
                    report(0f)
                    when(val validation=prepareOne(context,song,target,organize,false)) {
                        is Validation.Finished->validation.result
                        is Validation.Ready->{
                            val prepared=validation.prepared
                            check(lane.mkdirs() || lane.isDirectory)
                            var plannedFolder:LibraryOutput.Folder?=null
                            var plannedName:String?=null
                            var selectedMatch:DirectNameIndex.Match?=null
                            var selectedStamp:LocalDocuments.Stamp?=null
                            var selectedDecision:ConflictChoice?=null
                            val staged=stageOne(context,target,lane,prepared,::report) { tags ->
                                val folder=destination.folder(organize,tags.albumArtist,tags.artist,tags.album)
                                val name=LibraryPathPolicy.destinationName(
                                    LibraryPathPolicy.exportName(organize,prepared.name,tags.title,tags.track,target),target)
                                if(plannedFolder!=null) {
                                    // An encoder fallback must not prompt twice or silently change its plan.
                                    check(plannedFolder==folder && plannedName==name){"Source metadata changed"}
                                } else {
                                    plannedFolder=folder
                                    plannedName=name
                                    val match=names.match(folder,name)
                                    val oldStamp=match?.let{LocalDocuments.stamp(context,it.uri)}
                                    val canReplace=match!=null && oldStamp!=null && prepared.audio.format!=target &&
                                        tracks.none{destination.sameDocument(Uri.parse(it.localUri),match.uri)} &&
                                        destination.canReplace(match.uri)
                                    selectedMatch=match
                                    selectedStamp=oldStamp
                                    selectedDecision=if(match==null)null else resolveConflict(DirectConflict(song,match.path,canReplace))
                                    if(selectedDecision==ConflictChoice.SKIP)throw DirectSkip(match?.path)
                                    if(selectedDecision==ConflictChoice.REPLACE)check(canReplace)
                                }
                            }
                            val folder=requireNotNull(plannedFolder)
                            val name=requireNotNull(plannedName)
                            val match=selectedMatch
                            val oldStamp=selectedStamp
                            val decision=selectedDecision
                            when(decision) {
                                ConflictChoice.SKIP->Result(song,State.CANCELLED_FILE,match?.path)
                                ConflictChoice.REPLACE->{
                                    check(match!=null && oldStamp!=null)
                                    val originalName=match.path.substringAfterLast('/')
                                    val tempName="Wavefold-${java.util.UUID.randomUUID()}.${target.extension}"
                                    var finalUri:Uri?=null
                                    val result=writeExport(context,song,target,destination,copyBuffer,prepared,staged,
                                        LibraryOutput.Plan(match.folder,tempName),true,::report) { fresh,_,_ ->
                                        // Rename only after the new encoded file passed persisted validation.
                                        // If rename fails, keep/restore the original; neither source is deleted.
                                        finalUri=replaceVerified(context,destination,match,fresh,oldStamp,originalName,tempName,staged.output.length())
                                    }
                                    val replaced=requireNotNull(finalUri)
                                    names.saved(replaced,match.folder,match.path,match.uri)
                                    result.copy(output=match.path)
                                }
                                else->{
                                    val outputName=if(decision==ConflictChoice.KEEP_BOTH) names.nextName(name) else name
                                    writeExport(context,song,target,destination,copyBuffer,prepared,staged,
                                        LibraryOutput.Plan(folder,outputName),true,::report) { fresh,path,_ ->
                                        names.saved(fresh,folder,path)
                                    }
                                }
                            }
                        }
                    }
                } catch(e:CancellationException){throw e}
                catch(e:DirectSkip){Result(song,State.CANCELLED_FILE,e.path)}
                catch(e:android.database.sqlite.SQLiteException){throw e}
                catch(e:LibraryOutput.Collision){Result(song,State.DESTINATION_CONFLICT,e.path)}
                catch(e:Exception){Result(song,State.FAILED,reason=e.localizedMessage?.take(240))}
                finally{lane.deleteRecursively()}
                withContext(NonCancellable) {
                    if(result.state==State.SAVED)report(1f)
                    onResult(result)
                }
            }
        }
    }

    private suspend fun replaceVerified(context:Context,destination:LibraryOutput,match:DirectNameIndex.Match,
        fresh:Uri,expected:LocalDocuments.Stamp,originalName:String,temporaryName:String,expectedSize:Long):Uri=withContext(NonCancellable) {
        check(LocalDocuments.stamp(context,match.uri)==expected && destination.canReplace(match.uri)) {
            "Existing destination changed; replacement cancelled"
        }
        SafeReplacement.swap(match.uri,fresh,originalName,temporaryName,
            "Wavefold-backup-${java.util.UUID.randomUUID()}.bak",
            destination::rename,destination::hasName,destination::sameDocument,
            verify={LocalDocuments.documentSize(context,it)==expectedSize},
            deleteBackup={DocumentsContract.deleteDocument(context.contentResolver,it)})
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

    private fun searchHints(context: Context, uri: Uri, song: Track, filename: String,stamp:LocalDocuments.Stamp?): DestinationSearchHints {
        val imported=song.hints
        if(stamp!=null && imported!=null && imported.stamp==stamp){
            return DestinationSearchHints(listOf(song.artist,imported.albumArtist),imported.album,
                listOf(filename,numberedTitle(imported.track,song.title),song.title))
        }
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
        val numbered=numberedTitle(track,title?:song.title)
        return DestinationSearchHints(listOf(artist, albumArtist, song.artist), album, listOf(filename,numbered,title,song.title))
    }
    private fun numberedTitle(track:String?,title:String):String? = track?.substringBefore('/')?.trim()?.toIntOrNull()?.takeIf{it>0}?.let{
        it.toString().padStart(2,'0')+". "+title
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
