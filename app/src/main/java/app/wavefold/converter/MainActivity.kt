package app.wavefold.converter

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.LruCache
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val dark = isSystemInDarkTheme()
            val p = if (dark) ConverterPalette.Dark else ConverterPalette.Light
            val palette = if (dark) darkColorScheme(
                primary = Color(p.primary), onPrimary = Color(p.onPrimary), background = Color(p.background),
                surface = Color(p.surface), surfaceVariant = Color(p.surfaceVariant),
                onBackground = Color(p.onSurface), onSurface = Color(p.onSurface),
                onSurfaceVariant = Color(p.onSurfaceVariant), outline = Color(p.outline)
            ) else lightColorScheme(
                primary = Color(p.primary), onPrimary = Color(p.onPrimary), background = Color(p.background),
                surface = Color(p.surface), surfaceVariant = Color(p.surfaceVariant),
                onBackground = Color(p.onSurface), onSurface = Color(p.onSurface),
                onSurfaceVariant = Color(p.onSurfaceVariant), outline = Color(p.outline)
            )
            MaterialTheme(colorScheme = palette) {
                Surface(Modifier.fillMaxSize(), color = palette.background, contentColor = palette.onBackground) {
                    ConverterScreen(viewModel())
                }
            }
        }
    }
}

private class LocalAudioPicker : ActivityResultContracts.OpenMultipleDocuments() {
    override fun createIntent(context: Context, input: Array<String>): Intent =
        super.createIntent(context, input).putExtra(Intent.EXTRA_LOCAL_ONLY, true)
}

@Composable
private fun ConverterScreen(vm: ConverterViewModel) {
    val colors = MaterialTheme.colorScheme
    val s by vm.state.collectAsState()
    val context = LocalContext.current
    val files = rememberLauncherForActivityResult(LocalAudioPicker()) { vm.select(it) }
    val folder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri -> uri?.let(vm::start) }
    val noticePermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { folder.launch(null) }
    var askCancel by remember { mutableStateOf(false) }
    // Back/Home never cancels the batch: only explicit cancellation in app or notification does.
    if (askCancel) AlertDialog(
        onDismissRequest = { askCancel = false },
        title = { Text(stringResource(R.string.cancel_job), color = colors.onSurface) },
        text = { Text(stringResource(R.string.wavefold_convert_cancelled), color = colors.onSurfaceVariant) },
        confirmButton = { TextButton(onClick = { askCancel = false; vm.cancel() }) { Text(stringResource(R.string.cancel)) } },
        dismissButton = { TextButton(onClick = { askCancel = false }) { Text(stringResource(R.string.keep_working)) } },
    )

    val groups = remember(s.tracks, s.results, s.running, s.cancelled, s.error) {
        s.tracks.groupBy {
            when (s.phase(it)) {
                QueuePhase.SAVED -> 1
                QueuePhase.SKIPPED, QueuePhase.FAILED, QueuePhase.UNSUPPORTED, QueuePhase.STOPPED -> 2
                else -> 0
            }
        }
    }
    val waiting = groups[0].orEmpty()
    val converted = groups[1].orEmpty()
    val skipped = groups[2].orEmpty()

    Column(Modifier.fillMaxSize().background(colors.background).safeDrawingPadding()) {
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), contentPadding = PaddingValues(horizontal = 16.dp, vertical = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Wavefold", color = colors.primary, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                    Text(stringResource(R.string.converter_title), fontSize = 34.sp, lineHeight = 40.sp,
                        fontWeight = FontWeight.Bold, color = colors.onBackground)
                    Text(stringResource(R.string.converter_subtitle), style = MaterialTheme.typography.bodyLarge, color = colors.onSurfaceVariant)
                }
            }
            item {
                CardBlock {
                    Text(stringResource(R.string.source_files), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold, color = colors.onSurface)
                    Text(stringResource(R.string.wavefold_convert_track_count, s.tracks.size), color = colors.onSurfaceVariant)
                    Button(onClick = { files.launch(arrayOf("audio/mpeg","audio/mp3","audio/flac","audio/x-flac","application/octet-stream")) },
                        enabled = !s.running && !s.loading, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
                        shape = RoundedCornerShape(26.dp), colors = actionColors()) {
                        Text(stringResource(R.string.choose_audio), fontWeight = FontWeight.SemiBold)
                    }
                    if (s.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
                    if (s.tracks.isNotEmpty() && !s.running) TextButton(onClick = vm::clear, enabled = !s.loading) {
                        Text(stringResource(R.string.clear_selection))
                    }
                }
            }
            item {
                CardBlock {
                    Text(stringResource(R.string.wavefold_convert_format), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold, color = colors.onSurface)
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        AudioConversionPolicy.Format.entries.forEach { format ->
                            val selected = format == s.target
                            OutlinedButton(onClick = { vm.choose(format) }, enabled = !s.running,
                                modifier = Modifier.weight(1f).heightIn(min = 52.dp), shape = RoundedCornerShape(18.dp),
                                colors = ButtonDefaults.outlinedButtonColors(
                                    containerColor = if (selected) colors.primary.copy(alpha = 0.14f) else colors.surface,
                                    contentColor = if (selected) colors.primary else colors.onSurface,
                                    disabledContainerColor = if (selected) colors.primary.copy(alpha = 0.14f) else colors.surface,
                                    disabledContentColor = if (selected) colors.primary else colors.onSurfaceVariant),
                                border = androidx.compose.foundation.BorderStroke(1.dp, if (selected) colors.primary else colors.outline)) {
                                Text(format.name, fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                    Text(stringResource(if (s.target == AudioConversionPolicy.Format.FLAC)
                        R.string.wavefold_convert_flac_note else R.string.wavefold_convert_mp3_note),
                        style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                    Text(stringResource(R.string.wavefold_convert_preserve), style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                }
            }
            if (s.running) item {
                CardBlock {
                    Text(stringResource(R.string.converting), fontWeight = FontWeight.Bold, color = colors.onSurface)
                    Text(stringResource(R.string.queue_background_info), color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
                    val finished = s.results.size
                    val progress = ((finished + (s.current?.takeUnless { s.results.containsKey(it.song.localUri) }?.fraction ?: 0f).coerceIn(0f, 0.99f)) / s.tracks.size.coerceAtLeast(1)).coerceIn(0f, 1f)
                    LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
                    Text(stringResource(R.string.wavefold_convert_result, converted.size, finished), color = colors.onSurfaceVariant)
                }
            }
            s.error?.let { error -> item { Text(error, color = colors.error) } }
            if (!vm.available) item { Text(stringResource(R.string.wavefold_convert_unavailable), color = colors.error) }
            if (s.cancelled) item { Text(stringResource(R.string.wavefold_convert_cancelled), color = colors.onSurfaceVariant) }

            if (waiting.isNotEmpty()) {
                item { SectionTitle(R.string.queue_title, waiting.size) }
                items(waiting, key = { it.localUri }) { track ->
                    QueueRow(track, s.phase(track), s.fraction(track), s.results[track.localUri], !s.running && !s.loading) { vm.remove(track) }
                }
            }
            if (converted.isNotEmpty()) {
                item { SectionTitle(R.string.queue_converted, converted.size) }
                items(converted, key = { it.localUri }) { track ->
                    QueueRow(track, s.phase(track), s.fraction(track), s.results[track.localUri], !s.running && !s.loading) { vm.remove(track) }
                }
            }
            if (skipped.isNotEmpty()) {
                item { SectionTitle(R.string.queue_not_converted, skipped.size) }
                items(skipped, key = { it.localUri }) { track ->
                    QueueRow(track, s.phase(track), s.fraction(track), s.results[track.localUri], !s.running && !s.loading) { vm.remove(track) }
                }
            }
        }
        Surface(color = colors.surface, contentColor = colors.onSurface, shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = {
                    if (s.running) askCancel = true
                    else if (Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
                        noticePermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                    else folder.launch(null)
                }, enabled = s.running || (!s.loading && (waiting.isNotEmpty() || skipped.isNotEmpty()) && vm.available),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp), shape = RoundedCornerShape(27.dp), colors = actionColors()) {
                    Text(stringResource(if (s.running) R.string.cancel else R.string.wavefold_convert_choose_folder),
                        modifier = Modifier.padding(vertical = 6.dp), fontWeight = FontWeight.SemiBold)
                }
                Text(stringResource(R.string.offline_footer), style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant, modifier = Modifier.align(Alignment.CenterHorizontally))
            }
        }
    }
}

@Composable
private fun actionColors(): ButtonColors {
    val c = MaterialTheme.colorScheme
    return ButtonDefaults.buttonColors(containerColor = c.primary, contentColor = c.onPrimary,
        disabledContainerColor = c.surfaceVariant, disabledContentColor = c.onSurfaceVariant)
}

@Composable
private fun CardBlock(content: @Composable ColumnScope.() -> Unit) {
    val c = MaterialTheme.colorScheme
    Surface(color = c.surface, contentColor = c.onSurface, shape = RoundedCornerShape(24.dp)) {
        Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp), content = content)
    }
}

@Composable
private fun SectionTitle(res: Int, count: Int) {
    Text("${stringResource(res)} · $count", style = MaterialTheme.typography.titleLarge,
        fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onBackground)
}

@Composable
private fun QueueRow(track: Track, phase: QueuePhase, progress: Float, result: LocalAudioConverter.Result?,
                     canRemove: Boolean, remove: () -> Unit) {
    val c = MaterialTheme.colorScheme
    val stateLabel = stringResource(when (phase) {
        QueuePhase.READY, QueuePhase.WAITING -> R.string.queue_waiting
        QueuePhase.CONVERTING -> R.string.converting
        QueuePhase.SAVED -> R.string.queue_saved
        QueuePhase.SKIPPED -> R.string.wavefold_convert_same_format
        QueuePhase.UNSUPPORTED -> R.string.wavefold_convert_unsupported
        QueuePhase.FAILED -> R.string.failed
        QueuePhase.STOPPED -> R.string.queue_stopped
    })
    Surface(color = c.surface, contentColor = c.onSurface, shape = RoundedCornerShape(18.dp)) {
        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                TrackArt(track)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(track.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold,
                        color = c.onSurface, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(track.artist ?: stringResource(R.string.queue_unknown_artist), style = MaterialTheme.typography.bodyMedium,
                        color = c.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                if (canRemove) TextButton(onClick = remove, contentPadding = PaddingValues(horizontal = 8.dp)) {
                    Text(stringResource(R.string.remove), style = MaterialTheme.typography.labelMedium)
                }
            }
            LinearProgressIndicator(progress = { progress.coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth(),
                color = c.primary, trackColor = c.surfaceVariant)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stateLabel, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall,
                    color = if (phase == QueuePhase.FAILED) c.error else c.onSurfaceVariant)
                if (phase == QueuePhase.CONVERTING || phase == QueuePhase.SAVED)
                    Text(java.text.NumberFormat.getPercentInstance().format(progress.toDouble()), style = MaterialTheme.typography.labelMedium, color = c.onSurface)
            }
            result?.output?.takeIf { it.isNotBlank() }?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

private object Artwork {
    private val cache = object : LruCache<String, Bitmap>(6 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }
    private val io = Dispatchers.IO.limitedParallelism(2)
    suspend fun load(context: Context, uri: String): Bitmap? = withContext(io) {
        cache.get(uri)?.let { return@withContext it }
        val reader = MediaMetadataRetriever()
        try {
            val local = Uri.parse(uri)
            if (!LocalDocuments.allowed(local)) return@withContext null
            reader.setDataSource(context, local)
            val data = reader.embeddedPicture ?: return@withContext null
            if (data.size > 16 * 1024 * 1024) return@withContext null
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(data, 0, data.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@withContext null
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 320) sample *= 2
            val image = BitmapFactory.decodeByteArray(data, 0, data.size,
                BitmapFactory.Options().apply { inSampleSize = sample; inPreferredConfig = Bitmap.Config.RGB_565 })
            image?.also { cache.put(uri, it) }
        } catch (_: Exception) { null }
        finally { runCatching { reader.release() } }
    }
}

@Composable
private fun TrackArt(track: Track) {
    val context = LocalContext.current.applicationContext
    val art by produceState<Bitmap?>(null, track.localUri) { value = Artwork.load(context, track.localUri) }
    val c = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(12.dp)
    Box(Modifier.size(58.dp).clip(shape).background(c.surfaceVariant), contentAlignment = Alignment.Center) {
        val bitmap = art
        if (bitmap != null) Image(bitmap.asImageBitmap(), contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
        else Canvas(Modifier.size(25.dp)) {
            drawLine(c.onSurfaceVariant, Offset(size.width * .44f, size.height * .12f), Offset(size.width * .44f, size.height * .75f),
                strokeWidth = 2.dp.toPx(), cap = StrokeCap.Round)
            drawLine(c.onSurfaceVariant, Offset(size.width * .44f, size.height * .12f), Offset(size.width * .82f, size.height * .25f),
                strokeWidth = 2.dp.toPx(), cap = StrokeCap.Round)
            drawOval(c.onSurfaceVariant, topLeft = Offset(size.width*.11f,size.height*.65f),
                size = androidx.compose.ui.geometry.Size(size.width*.38f,size.height*.28f))
        }
    }
}
