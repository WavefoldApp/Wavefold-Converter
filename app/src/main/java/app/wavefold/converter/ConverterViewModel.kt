package app.wavefold.converter

import android.app.Application
import android.content.Intent
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class ConverterViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application
    val state = ConversionSession.state
    val available get() = LocalAudioConverter.available(app)
    fun choose(format: AudioConversionPolicy.Format) {
        ConversionSession.update { if (!it.running && it.target != format) it.copy(target = format, results = emptyMap(), cancelled = false, error = null) else it }
    }

    private fun release(uri: String) {
        runCatching { app.contentResolver.releasePersistableUriPermission(Uri.parse(uri), Intent.FLAG_GRANT_READ_URI_PERMISSION) }
    }

    fun remove(track: Track) {
        if (state.value.running || state.value.loading) return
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

    fun start(tree: Uri, organizeLibrary: Boolean = false) {
        val snapshot = state.value
        if (snapshot.running || snapshot.loading || snapshot.tracks.isEmpty() || !available) return
        // Retain only the explicitly picked local destination for the lifetime of the batch.
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        val already = app.contentResolver.persistedUriPermissions.any { it.uri == tree && it.isReadPermission && it.isWritePermission }
        if (!LibraryOutput.allowedTree(tree) ||
            !runCatching { app.contentResolver.takePersistableUriPermission(tree, flags) }.isSuccess) {
            ConversionSession.update { it.copy(error = app.getString(R.string.queue_destination_error)) }
            return
        }
        val destinationKey = "$organizeLibrary:$tree"
        val previous = snapshot.results.takeIf { snapshot.destinationKey == destinationKey }.orEmpty()
        val active = snapshot.tracks.filter { previous[it.localUri]?.state != LocalAudioConverter.State.SAVED }
        if (active.isEmpty()) {
            if (!already) runCatching { app.contentResolver.releasePersistableUriPermission(tree, flags) }
            return
        }
        ConversionSession.cancelPending = false
        ConversionSession.pending = BatchRequest(active, snapshot.target, tree, !already, organizeLibrary)
        ConversionSession.update { s -> s.copy(running = true, cancelled = false, error = null, current = null,
            destinationKey = destinationKey, results = previous.filterValues { it.state == LocalAudioConverter.State.SAVED }) }
        try { app.startForegroundService(Intent(app, ConversionService::class.java)) }
        catch (_: Exception) {
            ConversionSession.pending = null
            if (!already) runCatching { app.contentResolver.releasePersistableUriPermission(tree, flags) }
            ConversionSession.update { it.copy(running = false, error = app.getString(R.string.failed)) }
        }
    }
    fun cancel() {
        ConversionSession.cancel?.invoke() ?: run {
            if (state.value.running) ConversionSession.cancelPending = true
        }
    }
}
