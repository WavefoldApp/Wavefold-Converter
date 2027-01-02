package app.wavefold.converter

import android.app.Application
import android.content.Intent
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class DestinationSelection(val uri: String, val label: String)

internal class ConverterViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application
    val state = ConversionSession.state
    private val destinationPrefs = app.getSharedPreferences("destinations", android.content.Context.MODE_PRIVATE)
    init {destinationPrefs.edit().remove("verify_duplicates").apply()}
    private val mutableSkipExisting=MutableStateFlow(destinationPrefs.getBoolean("skip_existing_names",false))
    val skipExistingNames=mutableSkipExisting.asStateFlow()
    fun setSkipExistingNames(value:Boolean){
        if(state.value.running || state.value.loading)return
        mutableSkipExisting.value=value
        destinationPrefs.edit().putBoolean("skip_existing_names",value).apply()
    }
    private val destinationFlags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
    private fun destinationPreference(organize: Boolean) = if (organize) "wavefold_library" else "folder"
    private fun hasTreeGrant(tree: Uri) = app.contentResolver.persistedUriPermissions.any {
        it.uri == tree && it.isReadPermission && it.isWritePermission
    }
    private fun describe(tree: Uri): DestinationSelection {
        val id = DocumentsContract.getTreeDocumentId(tree)
        // Show the selected local relative path where the provider supplies one.
        val label = if (tree.authority == "com.android.externalstorage.documents") id.substringAfter(':', id).ifBlank { id } else id
        return DestinationSelection(tree.toString(), label)
    }
    private fun loadDestinations(): Map<Boolean, DestinationSelection> = buildMap {
        for (mode in listOf(false, true)) {
            val saved = destinationPrefs.getString(destinationPreference(mode), null) ?: continue
            val selection = runCatching {
                val uri = Uri.parse(saved)
                if (LibraryOutput.allowedTree(uri) && hasTreeGrant(uri)) describe(uri) else null
            }.getOrNull()
            if (selection != null) put(mode, selection)
            else destinationPrefs.edit().remove(destinationPreference(mode)).apply()
        }
    }
    private val mutableDestinations = MutableStateFlow(loadDestinations())
    val destinations = mutableDestinations.asStateFlow()

    fun selectDestination(tree: Uri, organizeLibrary: Boolean) {
        if (state.value.running) return
        if (!LibraryOutput.allowedTree(tree)) {
            ConversionSession.update { it.copy(error = app.getString(R.string.queue_destination_error)) }
            return
        }
        val already = hasTreeGrant(tree)
        val selection = runCatching {
            if (!already) app.contentResolver.takePersistableUriPermission(tree, destinationFlags)
            check(hasTreeGrant(tree))
            describe(tree)
        }.getOrNull()
        if (selection == null) {
            if (!already) runCatching { app.contentResolver.releasePersistableUriPermission(tree, destinationFlags) }
            ConversionSession.update { it.copy(error = app.getString(R.string.queue_destination_error)) }
            return
        }
        val old = mutableDestinations.value[organizeLibrary]
        val next = mutableDestinations.value + (organizeLibrary to selection)
        destinationPrefs.edit().putString(destinationPreference(organizeLibrary), selection.uri).apply()
        mutableDestinations.value = next
        // A folder shared by both modes remains authorized; release only a replaced grant.
        if (old != null && next.values.none { it.uri == old.uri }) {
            runCatching { app.contentResolver.releasePersistableUriPermission(Uri.parse(old.uri), destinationFlags) }
        }
        ConversionSession.update { it.copy(error = null) }
    }

    fun startSelected(organizeLibrary: Boolean, cleanupVerifiedFlac: Boolean = false): Boolean {
        val selection = mutableDestinations.value[organizeLibrary] ?: return false
        val tree = Uri.parse(selection.uri)
        if (!hasTreeGrant(tree)) {
            mutableDestinations.value = mutableDestinations.value - organizeLibrary
            destinationPrefs.edit().remove(destinationPreference(organizeLibrary)).apply()
            ConversionSession.update { it.copy(error = app.getString(R.string.queue_destination_error)) }
            return false
        }
        start(tree, organizeLibrary, cleanupVerifiedFlac)
        return state.value.running
    }

    val available get() = LocalAudioConverter.available(app)
    fun choose(format: AudioConversionPolicy.Format) {
        ConversionSession.update { if (!it.running && it.target != format) it.copy(target = format, results = it.results.filterValues { r -> r.originalRemoved }, cancelled = false, batchFailed=false, error = null) else it }
    }

    private fun release(uri: String) {
        runCatching { app.contentResolver.releasePersistableUriPermission(Uri.parse(uri), Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        runCatching { app.contentResolver.releasePersistableUriPermission(Uri.parse(uri), Intent.FLAG_GRANT_WRITE_URI_PERMISSION) }
    }

    fun remove(track: Track) {
        if (!state.value.canRemove(track)) return
        release(track.localUri)
        ConversionSession.update {
            it.copy(tracks = it.tracks.filterNot { t -> t.localUri == track.localUri },
                results = it.results - track.localUri, error = null)
        }
    }

    fun removeConvertedOriginals(tracks:List<Track>) {
        val s=state.value
        if(s.running || s.loading)return
        val eligible=tracks.mapNotNull { track ->
            s.results[track.localUri]?.takeIf { it.state==LocalAudioConverter.State.SAVED &&
                !it.originalRemoved && it.cleanupReceipt!=null }
        }
        if(eligible.isEmpty())return
        ConversionSession.update { it.copy(loading=true) }
        viewModelScope.launch(start=CoroutineStart.UNDISPATCHED) {
            try {
                withContext(Dispatchers.IO+NonCancellable) {
                    for(result in eligible) {
                        val receipt=requireNotNull(result.cleanupReceipt)
                        val removed=LocalDocuments.cleanupConvertedFlac(app,Uri.parse(result.song.localUri),receipt)
                        withContext(Dispatchers.Main.immediate) {
                            ConversionSession.update { current ->
                                current.copy(results=current.results+(result.song.localUri to result.copy(cleanupRequested=true,
                                    originalRemoved=removed,cleanupReceipt=receipt.takeUnless{removed})))
                            }
                        }
                    }
                }
            } finally {ConversionSession.update{it.copy(loading=false)}}
        }
    }

    fun deleteUnconvertedOriginals(tracks:List<Track>) {
        val s=state.value
        if(s.loading)return
        val wanted=tracks.mapTo(HashSet()){it.localUri}
        val eligible=s.tracks.filter{it.localUri in wanted && s.phase(it).unconverted &&
            (!s.running || it.localUri in s.results) && s.progressFor(it)==null}
        if(eligible.isEmpty())return
        ConversionSession.update {it.copy(loading=true,cleanupError=null)}
        viewModelScope.launch(start=CoroutineStart.UNDISPATCHED) {
            val deleted=HashSet<String>()
            try {
                withContext(Dispatchers.IO+NonCancellable) {
                    for(track in eligible) {
                        if(LocalDocuments.deleteSelectedOriginal(app,Uri.parse(track.localUri),track.selectedStamp)){
                            deleted.add(track.localUri)
                            release(track.localUri)
                        }
                    }
                }
            } finally {
                ConversionSession.update {it.copy(tracks=it.tracks.filterNot{t->t.localUri in deleted},
                    results=it.results.filterKeys{k->k !in deleted},loading=false,
                    cleanupError=if(deleted.size<eligible.size)app.getString(R.string.delete_original_retained)else null)}
            }
        }
    }

    fun clearUnconverted() {
        val s=state.value
        if(s.running || s.loading)return
        val remove=s.tracks.filter { s.phase(it).unconverted }
        if(remove.isEmpty())return
        val ids=remove.mapTo(HashSet()){it.localUri}
        ConversionSession.update { it.copy(tracks=it.tracks.filterNot{t->t.localUri in ids},results=it.results.filterKeys{k->k !in ids},loading=true) }
        viewModelScope.launch(start=CoroutineStart.UNDISPATCHED) {
            try {withContext(Dispatchers.IO+NonCancellable){remove.forEach{release(it.localUri)}}}
            finally {ConversionSession.update{it.copy(loading=false)}}
        }
    }

    fun clear() {
        if (state.value.running || state.value.loading) return
        val tracks=state.value.tracks
        ConversionSession.update { QueueSnapshot(target=it.target,loading=tracks.isNotEmpty()) }
        if(tracks.isNotEmpty())viewModelScope.launch(start=CoroutineStart.UNDISPATCHED) {
            try {withContext(Dispatchers.IO+NonCancellable){tracks.forEach{release(it.localUri)}}}
            finally {ConversionSession.update{it.copy(loading=false)}}
        }
    }

    fun select(uris: List<Uri>) {
        if (state.value.running || state.value.loading || uris.isEmpty()) return
        val selectedBefore = state.value.tracks.map { it.localUri }.toSet()
        ConversionSession.update { it.copy(loading = true, error = null) }
        viewModelScope.launch {
            val acquired=ConcurrentHashMap<Uri,Int>()
            var committed=false
            try {
                val (selected, rejected) = withContext(Dispatchers.IO) {
                    val candidates = uris.distinct().filterNot { it.toString() in selectedBefore }
                    val existingGrants=app.contentResolver.persistedUriPermissions.associate {
                        it.uri to ((if(it.isReadPermission)Intent.FLAG_GRANT_READ_URI_PERMISSION else 0) or
                            (if(it.isWritePermission)Intent.FLAG_GRANT_WRITE_URI_PERMISSION else 0))
                    }
                    suspend fun importOne(uri:Uri):Track? {
                        coroutineContext.ensureActive()
                        if (!LocalDocuments.allowed(uri)) return null
                        val old=existingGrants[uri]?:0
                        fun ensureGrant(flag:Int):Boolean {
                            if(old and flag != 0)return true
                            return runCatching {
                                app.contentResolver.takePersistableUriPermission(uri,flag)
                                acquired.merge(uri,flag){x,y->x or y}
                            }.isSuccess
                        }
                        if(!ensureGrant(Intent.FLAG_GRANT_READ_URI_PERMISSION))return null
                        ensureGrant(Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                        val sourceInfo=LocalDocuments.sourceInfo(app,uri)
                        val fileName=sourceInfo?.name?.substringBeforeLast('.')
                            ?.takeIf{it.isNotBlank()}?:app.getString(R.string.untitled)
                        val metadata=MediaMetadataRetriever()
                        return try {
                            metadata.setDataSource(app,uri)
                            val title=metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)
                                ?.trim()?.takeIf(String::isNotEmpty)?:fileName
                            val albumArtist=metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST)?.trim()?.takeIf(String::isNotEmpty)
                            val artist=metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)
                                ?.trim()?.takeIf(String::isNotEmpty) ?:albumArtist
                            Track(title,uri.toString(),artist,sourceInfo?.stamp)
                        } catch(_:OutOfMemoryError){Track(fileName,uri.toString(),selectedStamp=sourceInfo?.stamp)}
                        catch(_:Exception){Track(fileName,uri.toString(),selectedStamp=sourceInfo?.stamp)}
                        finally {runCatching{metadata.release()}}
                    }
                    // Two limited workers keep SAF/metadata requests moving while
                    // preserving picker order and avoiding a swarm of decoder instances.
                    val accepted=coroutineScope {
                        candidates.withIndex().groupBy{it.index%2}.values.map{group->
                            async(Dispatchers.IO) {
                                group.mapNotNull{(index,uri)->importOne(uri)?.let{index to it}}
                            }
                        }.awaitAll().flatten().sortedBy{it.first}.map{it.second}
                    }
                    accepted to (candidates.size-accepted.size)
                }
                ConversionSession.update { s ->
                    s.copy(tracks = (s.tracks + selected).distinctBy { it.localUri },
                        error = if (rejected > 0) app.getString(R.string.local_only_rejected, rejected) else null)
                }
                committed=true
            } catch(e:kotlinx.coroutines.CancellationException) {throw e}
            catch(_:Exception){ConversionSession.update{it.copy(error=app.getString(R.string.failed))}}
            finally {
                // An interrupted import must not leak grants or revoke pre-existing
                // grants belonging to other queue entries/folder selections.
                if(!committed)withContext(Dispatchers.IO+NonCancellable) {
                    acquired.forEach{(uri,flags)->runCatching{app.contentResolver.releasePersistableUriPermission(uri,flags)}}
                }
                ConversionSession.update { it.copy(loading = false) }
            }
        }
    }

    fun start(tree: Uri, organizeLibrary: Boolean = false, cleanupVerifiedFlac: Boolean = false) {
        val snapshot = state.value
        if (snapshot.running || snapshot.loading || snapshot.tracks.isEmpty() || !available) return
        // Retain only the explicitly picked local destination for the lifetime of the batch.
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        val already = app.contentResolver.persistedUriPermissions.any { it.uri == tree && it.isReadPermission && it.isWritePermission }
        if (!LibraryOutput.allowedTree(tree) ||
            (!already && !runCatching { app.contentResolver.takePersistableUriPermission(tree, flags) }.isSuccess)) {
            ConversionSession.update { it.copy(error = app.getString(R.string.queue_destination_error)) }
            return
        }
        val destinationKey = "$organizeLibrary:$tree"
        val cleanup=cleanupVerifiedFlac && snapshot.target==AudioConversionPolicy.Format.MP3
        val previous = snapshot.resultsFor(tree.toString(),organizeLibrary)
        val active = snapshot.tracks.filter { !completeFor(previous[it.localUri]) }
        if (active.isEmpty()) {
            if (!already) runCatching { app.contentResolver.releasePersistableUriPermission(tree, flags) }
            return
        }
        ConversionSession.cancelPending = false
        ConversionSession.pending = BatchRequest(active, snapshot.target, tree, !already, organizeLibrary, cleanup,mutableSkipExisting.value)
        ConversionSession.update { s -> s.copy(running = true, pauseRequested = false, paused = false, cancelled = false, batchFailed=false, error = null, cleanupError=null,current = null, activeProgress = emptyMap(),
            destinationKey = destinationKey, indexing=mutableSkipExisting.value,indexedNames=0, results = previous.filterValues { completeFor(it) }) }
        try { app.startForegroundService(Intent(app, ConversionService::class.java)) }
        catch (_: Exception) {
            ConversionSession.pending = null
            if (!already) runCatching { app.contentResolver.releasePersistableUriPermission(tree, flags) }
            ConversionSession.update { it.batchFailure(app.getString(R.string.failed)).copy(running = false, pauseRequested = false, paused = false,indexing=false) }
        }
    }
    fun togglePause() = ConversionSession.requestPause(!state.value.pauseRequested)

    fun cancel() {
        ConversionSession.cancel?.invoke() ?: run {
            if (state.value.running) ConversionSession.cancelPending = true
        }
    }
}
