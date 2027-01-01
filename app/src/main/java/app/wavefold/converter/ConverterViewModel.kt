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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class DestinationSelection(val uri: String, val label: String)

internal class ConverterViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application
    val state = ConversionSession.state
    private val destinationPrefs = app.getSharedPreferences("destinations", android.content.Context.MODE_PRIVATE)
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
        prepareDestination(organizeLibrary)
    }

    fun prepareDestination(organizeLibrary: Boolean) {
        val tree = mutableDestinations.value[organizeLibrary]?.uri?.let(Uri::parse) ?: return
        if (hasTreeGrant(tree)) DestinationIndexWarmup.prepare(viewModelScope,app,tree,state.value.target)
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
        DestinationIndexWarmup.cancel()
        start(tree, organizeLibrary, cleanupVerifiedFlac)
        return state.value.running
    }

    val available get() = LocalAudioConverter.available(app)
    fun choose(format: AudioConversionPolicy.Format) {
        ConversionSession.update { if (!it.running && it.target != format) it.copy(target = format, results = emptyMap(), cancelled = false, error = null) else it }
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

    fun clear() {
        if (state.value.running || state.value.loading) return
        state.value.tracks.forEach { release(it.localUri) }
        ConversionSession.update { QueueSnapshot(target = it.target) }
    }

    fun select(uris: List<Uri>) {
        if (state.value.running || state.value.loading || uris.isEmpty()) return
        val selectedBefore = state.value.tracks.map { it.localUri }.toSet()
        ConversionSession.update { it.copy(loading = true, error = null) }
        viewModelScope.launch {
            try {
                val (selected, rejected) = withContext(Dispatchers.IO) {
                    val candidates = uris.distinct().filterNot { it.toString() in selectedBefore }
                    val accepted = candidates.mapNotNull { uri ->
                        if (!LocalDocuments.allowed(uri)) return@mapNotNull null
                        val persisted = runCatching {
                            app.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }.isSuccess
                        if (!persisted) return@mapNotNull null
                        // Only this individually selected document; providers may deny write access.
                        runCatching { app.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_WRITE_URI_PERMISSION) }
                        val fileName = runCatching {
                            app.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                                ?.use { if (it.moveToFirst()) it.getString(0) else null }
                        }.getOrNull()?.substringBeforeLast('.') ?: app.getString(R.string.untitled)
                        val metadata = MediaMetadataRetriever()
                        try {
                            metadata.setDataSource(app, uri)
                            val title = metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)
                                ?.trim()?.takeIf(String::isNotEmpty) ?: fileName
                            val artist = metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)
                                ?.trim()?.takeIf(String::isNotEmpty)
                                ?: metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST)?.trim()?.takeIf(String::isNotEmpty)
                            Track(title, uri.toString(), artist)
                        } catch (_: Exception) { Track(fileName, uri.toString()) }
                        finally { runCatching { metadata.release() } }
                    }
                    accepted to (candidates.size - accepted.size)
                }
                ConversionSession.update { s ->
                    s.copy(tracks = (s.tracks + selected).distinctBy { it.localUri },
                        error = if (rejected > 0) app.getString(R.string.local_only_rejected, rejected) else null)
                }
            } finally { ConversionSession.update { it.copy(loading = false) } }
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
        val previous = snapshot.results.takeIf { snapshot.destinationKey == destinationKey }.orEmpty()
        val active = snapshot.tracks.filter { previous[it.localUri]?.state !in completedStates }
        if (active.isEmpty()) {
            if (!already) runCatching { app.contentResolver.releasePersistableUriPermission(tree, flags) }
            return
        }
        ConversionSession.cancelPending = false
        ConversionSession.pending = BatchRequest(active, snapshot.target, tree, !already, organizeLibrary, cleanupVerifiedFlac)
        ConversionSession.update { s -> s.copy(running = true, pauseRequested = false, paused = false, cancelled = false, error = null, current = null,
            destinationKey = destinationKey, validating = true, validationTotal = active.size, validated = 0, results = previous.filterValues { it.state in completedStates }) }
        try { app.startForegroundService(Intent(app, ConversionService::class.java)) }
        catch (_: Exception) {
            ConversionSession.pending = null
            if (!already) runCatching { app.contentResolver.releasePersistableUriPermission(tree, flags) }
            ConversionSession.update { it.copy(running = false, pauseRequested = false, paused = false, validating = false, error = app.getString(R.string.failed)) }
        }
    }
    fun togglePause() = ConversionSession.requestPause(!state.value.pauseRequested)

    fun cancel() {
        ConversionSession.cancel?.invoke() ?: run {
            if (state.value.running) ConversionSession.cancelPending = true
        }
    }
}
