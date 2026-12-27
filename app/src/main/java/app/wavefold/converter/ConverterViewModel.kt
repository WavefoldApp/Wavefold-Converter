package app.wavefold.converter

import android.app.Application
import android.net.Uri
import android.provider.OpenableColumns
import androidx.compose.runtime.*
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class ConverterViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application
    var tracks by mutableStateOf<List<Track>>(emptyList())
        private set
    var target by mutableStateOf(AudioConversionPolicy.Format.FLAC)
        private set
    var loading by mutableStateOf(false)
        private set
    var running by mutableStateOf(false)
        private set
    var current by mutableStateOf<LocalAudioConverter.Progress?>(null)
        private set
    val results = mutableStateListOf<LocalAudioConverter.Result>()
    var error by mutableStateOf<String?>(null)
        private set
    var cancelled by mutableStateOf(false)
        private set
    private var job: Job? = null
    val available get() = LocalAudioConverter.available(app)
    fun choose(format: AudioConversionPolicy.Format) { if (!running) target = format }
    fun remove(track: Track) {
        if (!running && !loading) { tracks = tracks.filterNot { it.localUri == track.localUri }; results.clear() }
    }
    fun clear() {
        if (!running && !loading) { tracks = emptyList(); results.clear(); current = null; error = null; cancelled = false }
    }
    fun select(uris: List<Uri>) {
        if (running || loading || uris.isEmpty()) return
        loading = true
        error = null
        viewModelScope.launch {
            try {
                val (selected, rejected) = withContext(Dispatchers.IO) {
                    val candidates = uris.distinct()
                    val accepted = candidates.filter(LocalDocuments::allowed).map { uri ->
                        val title = runCatching {
                            app.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                                ?.use { if (it.moveToFirst()) it.getString(0) else null }
                        }.getOrNull() ?: app.getString(R.string.untitled)
                        Track(title, uri.toString())
                    }
                    accepted to (candidates.size - accepted.size)
                }
                tracks = (tracks + selected).distinctBy { it.localUri }
                results.clear(); current = null; cancelled = false
                if (rejected > 0) error = app.getString(R.string.local_only_rejected, rejected)
            } finally { loading = false }
        }
    }
    fun start(tree: Uri) {
        if (running || loading || tracks.isEmpty() || !available) return
        val snapshot = tracks
        val format = target
        running = true; cancelled = false; error = null; current = null; results.clear()
        job = viewModelScope.launch {
            try {
                LocalAudioConverter.convert(app, snapshot, format, tree,
                    onProgress = { progress -> withContext(Dispatchers.Main.immediate) { current = progress } },
                    onResult = { result -> withContext(Dispatchers.Main.immediate) { results.add(result) } })
            } catch (e: CancellationException) {
                cancelled = true
                throw e
            } catch (e: Exception) {
                error = e.localizedMessage ?: app.getString(R.string.failed)
            } finally { running = false }
        }
    }
    fun cancel() { job?.cancel() }
}
