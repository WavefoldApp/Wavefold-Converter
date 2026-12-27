package app.wavefold.converter

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.compose.BackHandler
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val dark = isSystemInDarkTheme()
            val accent = if (dark) Color(0xFFFF6075) else Color(0xFFCD2946)
            val palette = if (dark) darkColorScheme(
                primary = accent, onPrimary = Color.White, background = Color(0xFF101012),
                surface = Color(0xFF19191D), surfaceVariant = Color(0xFF25252B),
                onBackground = Color(0xFFF5F4F7), onSurface = Color(0xFFF5F4F7),
                onSurfaceVariant = Color(0xFFB9B6BF)
            ) else lightColorScheme(
                primary = accent, onPrimary = Color.White, background = Color(0xFFF4F3F6),
                surface = Color.White, surfaceVariant = Color(0xFFECEBF0),
                onBackground = Color(0xFF16161A), onSurface = Color(0xFF16161A),
                onSurfaceVariant = Color(0xFF66646C)
            )
            MaterialTheme(colorScheme = palette) { ConverterScreen(viewModel()) }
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
    val files = rememberLauncherForActivityResult(LocalAudioPicker()) { vm.select(it) }
    val folder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        uri?.let(vm::start)
    }
    var askCancel by remember { mutableStateOf(false) }
    BackHandler(vm.running) { askCancel = true }
    if (askCancel) AlertDialog(
        onDismissRequest = { askCancel = false },
        title = { Text(stringResource(R.string.cancel_job)) },
        text = { Text(stringResource(R.string.wavefold_convert_cancelled)) },
        confirmButton = { TextButton(onClick = { askCancel = false; vm.cancel() }) { Text(stringResource(R.string.cancel)) } },
        dismissButton = { TextButton(onClick = { askCancel = false }) { Text(stringResource(R.string.keep_working)) } },
    )

    Column(Modifier.fillMaxSize().background(colors.background).safeDrawingPadding()) {
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), contentPadding = PaddingValues(20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    Text("Wavefold", color = colors.primary, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                    Text(stringResource(R.string.converter_title), fontSize = 36.sp, letterSpacing = (-1).sp,
                        fontWeight = FontWeight.Bold, color = colors.onBackground)
                    Text(stringResource(R.string.converter_subtitle), color = colors.onSurfaceVariant)
                }
            }
            item {
                Column(Modifier.fillMaxWidth().background(colors.surface, RoundedCornerShape(26.dp)).padding(18.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(stringResource(R.string.source_files), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                    Text(stringResource(R.string.wavefold_convert_track_count, vm.tracks.size), color = colors.onSurfaceVariant)
                    Button(onClick = { files.launch(arrayOf("audio/mpeg","audio/mp3","audio/flac","audio/x-flac","application/octet-stream")) },
                        enabled = !vm.running && !vm.loading, modifier = Modifier.fillMaxWidth().height(54.dp),
                        shape = RoundedCornerShape(28.dp)) {
                        Text(stringResource(R.string.choose_audio), fontWeight = FontWeight.SemiBold)
                    }
                    if (vm.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
                    if (vm.tracks.isNotEmpty()) TextButton(onClick = vm::clear, enabled = !vm.running && !vm.loading) {
                        Text(stringResource(R.string.clear_selection))
                    }
                }
            }
            items(vm.tracks, key = { "track:" + it.localUri }) { track ->
                Row(Modifier.fillMaxWidth().background(colors.surface, RoundedCornerShape(18.dp)).padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text(track.title, Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis,
                        color = colors.onSurface)
                    TextButton(onClick = { vm.remove(track) }, enabled = !vm.running && !vm.loading) {
                        Text(stringResource(R.string.remove))
                    }
                }
            }
            item {
                Column(Modifier.fillMaxWidth().background(colors.surface, RoundedCornerShape(26.dp)).padding(18.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(stringResource(R.string.wavefold_convert_format), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        AudioConversionPolicy.Format.entries.forEach { format ->
                            val selected = format == vm.target
                            OutlinedButton(onClick = { vm.choose(format) }, enabled = !vm.running,
                                modifier = Modifier.weight(1f).height(56.dp), shape = RoundedCornerShape(20.dp),
                                colors = ButtonDefaults.outlinedButtonColors(
                                    containerColor = if (selected) colors.primary.copy(alpha = 0.12f) else colors.surface,
                                    contentColor = if (selected) colors.primary else colors.onSurface)) {
                                Text(format.name, fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                    Text(stringResource(if (vm.target == AudioConversionPolicy.Format.FLAC)
                        R.string.wavefold_convert_flac_note else R.string.wavefold_convert_mp3_note),
                        style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                    Text(stringResource(R.string.wavefold_convert_preserve), style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant)
                }
            }
            if (vm.running) item {
                val p = vm.current
                Column(Modifier.fillMaxWidth().background(colors.surface, RoundedCornerShape(22.dp)).padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.converting), fontWeight = FontWeight.Bold)
                    if (p != null) {
                        Text("${p.index}/${p.total} · ${p.song.title}", maxLines = 2, overflow = TextOverflow.Ellipsis)
                        LinearProgressIndicator(progress = { p.fraction }, modifier = Modifier.fillMaxWidth())
                    } else LinearProgressIndicator(Modifier.fillMaxWidth())
                }
            }
            vm.error?.let { error -> item { Text(error, color = colors.error) } }
            if (!vm.available) item { Text(stringResource(R.string.wavefold_convert_unavailable), color = colors.error) }
            if (vm.cancelled) item { Text(stringResource(R.string.wavefold_convert_cancelled), color = colors.onSurfaceVariant) }
            if (vm.results.isNotEmpty()) {
                item {
                    Text(stringResource(R.string.wavefold_convert_result, vm.results.count { it.state == LocalAudioConverter.State.SAVED },
                        vm.results.size), fontWeight = FontWeight.Bold, color = colors.onBackground)
                }
                items(vm.results, key = { "result:" + it.song.localUri }) { result ->
                    val label = when (result.state) {
                        LocalAudioConverter.State.SAVED -> result.output.orEmpty()
                        LocalAudioConverter.State.SAME_FORMAT -> stringResource(R.string.wavefold_convert_same_format)
                        LocalAudioConverter.State.UNSUPPORTED -> stringResource(R.string.wavefold_convert_unsupported)
                        LocalAudioConverter.State.FAILED -> stringResource(R.string.failed)
                    }
                    Column(Modifier.fillMaxWidth().background(colors.surface, RoundedCornerShape(18.dp)).padding(14.dp)) {
                        Text(result.song.title, maxLines = 2, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.SemiBold)
                        Text(label, color = if (result.state == LocalAudioConverter.State.FAILED) colors.error else colors.onSurfaceVariant)
                        result.reason?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant) }
                    }
                }
            }
        }
        Surface(color = colors.surface, shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { if (vm.running) askCancel = true else folder.launch(null) },
                    enabled = vm.running || (!vm.loading && vm.tracks.isNotEmpty() && vm.available),
                    modifier = Modifier.fillMaxWidth().height(56.dp), shape = RoundedCornerShape(28.dp)) {
                    Text(stringResource(if (vm.running) R.string.cancel else R.string.wavefold_convert_choose_folder))
                }
                Text(stringResource(R.string.offline_footer), style = MaterialTheme.typography.labelSmall,
                    color = colors.onSurfaceVariant, modifier = Modifier.align(Alignment.CenterHorizontally))
            }
        }
    }
}
