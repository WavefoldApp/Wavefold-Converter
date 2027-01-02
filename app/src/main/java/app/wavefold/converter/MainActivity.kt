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
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.expand
import androidx.compose.ui.semantics.collapse
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.foundation.progressSemantics
import androidx.core.view.WindowCompat
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext

private data class Colors(val palette: ConverterPalette) {
    val primary = Color(palette.primary)
    val onPrimary = Color(palette.onPrimary)
    val background = Color(palette.background)
    val surface = Color(palette.surface)
    val surfaceVariant = Color(palette.surfaceVariant)
    val onSurface = Color(palette.onSurface)
    val onSurfaceVariant = Color(palette.onSurfaceVariant)
    val outline = Color(palette.outline)
    val error = primary
}
private val LocalPalette = staticCompositionLocalOf { Colors(ConverterPalette.Light) }
internal enum class Page {
    CONVERTER, QUEUE, SETTINGS, ABOUT, UPDATES;

    val tab: Page get() = if (this == ABOUT || this == UPDATES) SETTINGS else this
    val isSettingsDetail: Boolean get() = this == ABOUT || this == UPDATES
    val showsConversionActions: Boolean get() = tab != SETTINGS
    fun showsPrimaryAction(running: Boolean): Boolean = this == CONVERTER || (this == QUEUE && running)

    companion object {
        val tabs = listOf(CONVERTER, QUEUE, SETTINGS)
    }
}

class MainActivity : ComponentActivity() {
    private var updatePolling: Job? = null

    override fun onResume() {
        super.onResume()
        updatePolling?.cancel()
        updatePolling = AppUpdates.foreground(applicationContext)
    }

    override fun onPause() {
        updatePolling?.cancel()
        updatePolling = null
        super.onPause()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        intent.getStringExtra(AppUpdates.EXTRA_UPDATE_TAG)?.let(AppUpdates::requestPopup)
        intent.removeExtra(AppUpdates.EXTRA_UPDATE_TAG)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        AppUpdates.initialize(applicationContext)
        intent.getStringExtra(AppUpdates.EXTRA_UPDATE_TAG)?.let(AppUpdates::requestPopup)
        intent.removeExtra(AppUpdates.EXTRA_UPDATE_TAG)
        val preferences = getSharedPreferences("appearance", MODE_PRIVATE)
        setContent {
            var theme by remember { mutableStateOf(ConverterTheme.parse(preferences.getString("theme", null))) }
            val dark = theme.isDark(isSystemInDarkTheme())
            val palette = remember(dark) { Colors(if (dark) ConverterPalette.Dark else ConverterPalette.Light) }
            SideEffect {
                WindowCompat.getInsetsController(window, window.decorView).apply {
                    isAppearanceLightStatusBars = !dark
                    isAppearanceLightNavigationBars = !dark
                }
            }
            CompositionLocalProvider(LocalPalette provides palette) {
                ConverterScreen(viewModel(), theme) {
                    theme = it
                    preferences.edit().putString("theme", it.name).apply()
                }
            }
        }
    }
}

private class LocalFolderPicker : ActivityResultContracts.OpenDocumentTree() {
    override fun createIntent(context: Context, input: Uri?): Intent =
        super.createIntent(context, input).putExtra(Intent.EXTRA_LOCAL_ONLY, true)
}

private class LocalAudioPicker : ActivityResultContracts.OpenMultipleDocuments() {
    override fun createIntent(context: Context, input: Array<String>): Intent =
        super.createIntent(context, input).putExtra(Intent.EXTRA_LOCAL_ONLY, true)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
}

@Composable
private fun ConverterScreen(vm: ConverterViewModel, theme: ConverterTheme, changeTheme: (ConverterTheme) -> Unit) {
    val c = LocalPalette.current
    val s by vm.state.collectAsState()
    val skipExistingNames by vm.skipExistingNames.collectAsState()
    val context = LocalContext.current
    val updates by AppUpdates.state.collectAsState()
    var page by rememberSaveable { mutableStateOf(Page.CONVERTER) }
    // Keep each section independent across navigation, recomposition and activity recreation.
    var queueExpanded by rememberSaveable { mutableStateOf(true) }
    var convertedExpanded by rememberSaveable { mutableStateOf(true) }
    var unconvertedExpanded by rememberSaveable { mutableStateOf(true) }
    BackHandler(enabled = page.isSettingsDetail) { page = Page.SETTINGS }
    var organize by rememberSaveable { mutableStateOf(false) }
    var pickedMode by rememberSaveable { mutableStateOf(false) }
    var pendingStartMode by rememberSaveable { mutableStateOf(false) }
    var cleanupOptIn by rememberSaveable { mutableStateOf(false) }
    var pendingCleanup by rememberSaveable { mutableStateOf(false) }
    var askCleanup by rememberSaveable { mutableStateOf(false) }
    val destinations by vm.destinations.collectAsState()
    val selected = destinations[organize]
    val files = rememberLauncherForActivityResult(LocalAudioPicker()) { vm.select(it) }
    val folder = rememberLauncherForActivityResult(LocalFolderPicker()) { uri ->
        if (uri != null) vm.selectDestination(uri, pickedMode)
    }
    fun pickFolder(mode: Boolean) {
        pickedMode = mode
        folder.launch(destinations[mode]?.uri?.let(Uri::parse))
    }
    val noticePermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        if (vm.startSelected(pendingStartMode,pendingCleanup)) page = Page.QUEUE
        pendingCleanup = false
        cleanupOptIn = false
    }
    fun startBatch(cleanup: Boolean) {
        pendingStartMode = organize
        pendingCleanup = cleanup
        cleanupOptIn = false
        if (Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            noticePermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        else {
            if (vm.startSelected(organize,cleanup)) page = Page.QUEUE
            pendingCleanup = false
        }
    }
    if (askCleanup) Dialog(onDismissRequest = { askCleanup = false }) {
        CardBlock {
            Heading(stringResource(R.string.flac_cleanup))
            WaveText(stringResource(R.string.flac_cleanup_warning), secondary = true)
            Action(stringResource(R.string.flac_cleanup)) { askCleanup = false; startBatch(true) }
            Action(stringResource(R.string.cancel),primary = false) { askCleanup = false }
        }
    }
    var askCancel by rememberSaveable { mutableStateOf(false) }
    if (askCancel) Dialog(onDismissRequest = { askCancel = false }) {
        CardBlock {
            Heading(stringResource(R.string.cancel_job))
            WaveText(stringResource(R.string.wavefold_convert_cancelled), secondary = true)
            Action(stringResource(R.string.keep_working)) { askCancel = false }
            Action(stringResource(R.string.cancel), primary = false) { askCancel = false; vm.cancel() }
        }
    }
    var manualCleanup by remember { mutableStateOf<List<Track>?>(null) }
    manualCleanup?.let { tracks ->
        Dialog(onDismissRequest={manualCleanup=null}) {
            CardBlock {
                Heading(stringResource(R.string.flac_cleanup))
                WaveText(if(tracks.size==1)tracks.first().title else stringResource(R.string.queue_converted)+" · "+tracks.size,bold=true,maxLines=3)
                WaveText(stringResource(R.string.flac_cleanup_warning),secondary=true)
                Action(stringResource(R.string.flac_cleanup)) {manualCleanup=null;vm.removeConvertedOriginals(tracks)}
                Action(stringResource(R.string.cancel),primary=false){manualCleanup=null}
            }
        }
    }
    var deleteOriginals by remember { mutableStateOf<List<Track>?>(null) }
    deleteOriginals?.let { tracks ->
        Dialog(onDismissRequest={deleteOriginals=null}) {
            CardBlock {
                Heading(stringResource(R.string.delete_original_file))
                WaveText(if(tracks.size==1)tracks.first().title else stringResource(R.string.queue_not_converted)+" · "+tracks.size,bold=true,maxLines=3)
                WaveText(stringResource(R.string.delete_original_warning),secondary=true)
                Action(stringResource(R.string.delete_original_file)){deleteOriginals=null;vm.deleteUnconvertedOriginals(tracks)}
                Action(stringResource(R.string.cancel),primary=false){deleteOriginals=null}
            }
        }
    }
    val popupOffer=UpdatePolicy.popupOffer(updates.newest,updates.installed,updates.beta,updates.enabled,
        updates.dismissedTags,updates.requestedTag,s.running || s.loading || askCleanup || askCancel || manualCleanup!=null || deleteOriginals!=null ||
            (page==Page.UPDATES && updates.requestedTag!=updates.newest?.tag))
    popupOffer?.let { offer ->
        UpdateOfferDialog(updates,offer) { AppUpdates.dismissPopup(context,offer.tag) }
    }
    val progressCache = remember { BatchProgress.Companion.Cache() }
    val batch = progressCache.from(s)
    val groups = remember(s.tracks, s.results, s.running, s.cancelled, s.batchFailed, s.error) {
        s.tracks.groupBy {
            when (s.phase(it)) {
                QueuePhase.SAVED -> 1
                QueuePhase.EXISTS, QueuePhase.SKIPPED, QueuePhase.FAILED, QueuePhase.UNSUPPORTED, QueuePhase.STOPPED -> 2
                else -> 0
            }
        }
    }
    val waiting = groups[0].orEmpty()
    val converted = groups[1].orEmpty()
    val skipped = groups[2].orEmpty()
    Column(Modifier.fillMaxSize().background(c.background).safeDrawingPadding()) {
        val listState = key(page) { androidx.compose.foundation.lazy.rememberLazyListState() }
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = listState, contentPadding = PaddingValues(horizontal = 18.dp, vertical = 20.dp),
            verticalArrangement = Arrangement.spacedBy(13.dp)) {
            item {
                Column(Modifier.padding(bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (page.isSettingsDetail) {
                        Row(Modifier.clip(RoundedCornerShape(18.dp))
                            .clickable(role = Role.Button) { page = Page.SETTINGS }
                            .padding(horizontal = 8.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Glyph("back", c.primary)
                            WaveText(stringResource(R.string.settings_title), color = c.primary, bold = true)
                        }
                    } else WavefoldSymbol(Modifier.size(width = 40.dp, height = 26.dp))
                    WaveText(stringResource(when(page) {
                        Page.CONVERTER -> R.string.converter_title
                        Page.QUEUE -> R.string.nav_queue
                        Page.SETTINGS -> R.string.settings_title
                        Page.ABOUT -> R.string.about_title
                        Page.UPDATES -> R.string.update_title
                    }), size = 34, bold = true)
                    if (page == Page.CONVERTER) WaveText(stringResource(R.string.converter_subtitle), secondary = true)
                }
            }
            if (page == Page.CONVERTER) {
                updates.newest?.let { offer ->
                    item {
                        CardBlock {
                            WaveText(stringResource(R.string.update_available, offer.tag), color = c.primary, bold = true)
                            Action(stringResource(R.string.update_show), primary = false, enabled = !s.running && !s.loading) {
                                AppUpdates.requestPopup(offer.tag)
                            }
                        }
                    }
                }
                item {
                    CardBlock {
                        Heading(stringResource(R.string.source_files))
                        WaveText(stringResource(R.string.wavefold_convert_track_count, s.tracks.size), secondary = true)
                        Action(stringResource(R.string.choose_audio), enabled = !s.running && !s.loading, icon = "plus") {
                            files.launch(arrayOf("audio/mpeg","audio/mp3","audio/flac","audio/x-flac","application/octet-stream"))
                        }
                        if (s.loading) Progress(null)
                        if (s.tracks.isNotEmpty()) {
                            if (!s.running) Action(stringResource(R.string.clear_selection), primary = false, enabled = !s.loading, onClick = vm::clear)
                        }
                    }
                }
                item {
                    CardBlock {
                        Heading(stringResource(R.string.wavefold_convert_format))
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            AudioConversionPolicy.Format.entries.forEach { format ->
                                Choice(format.name, format == s.target, !s.running, Modifier.weight(1f)) { vm.choose(format) }
                            }
                        }
                        WaveText(stringResource(if (s.target == AudioConversionPolicy.Format.FLAC)
                            R.string.wavefold_convert_flac_note else R.string.wavefold_convert_mp3_note), secondary = true)
                        WaveText(stringResource(R.string.wavefold_convert_preserve), secondary = true, size = 13)
                        Toggle(stringResource(R.string.skip_existing_names),stringResource(R.string.skip_existing_hint),
                            skipExistingNames,!s.running && !s.loading,vm::setSkipExistingNames)
                        if (s.target == AudioConversionPolicy.Format.MP3)
                            Toggle(stringResource(R.string.flac_cleanup),stringResource(R.string.flac_cleanup_warning),
                                cleanupOptIn, !s.running && !s.loading) { cleanupOptIn = it }
                    }
                }
                item {
                    CardBlock {
                        Heading(stringResource(R.string.destination_title))
                        Choice(stringResource(R.string.destination_local_folder), !organize, !s.running, Modifier.fillMaxWidth()) { organize = false }
                        Choice(stringResource(R.string.library_destination), organize, !s.running, Modifier.fillMaxWidth()) {
                            organize = true
                            if (destinations[true] == null) pickFolder(true)
                        }
                        if (organize) WaveText(stringResource(R.string.library_destination_hint), secondary = true, size = 13)
                        selected?.let { WaveText(it.label, color = c.primary, size = 13, maxLines = 3) }
                        Action(stringResource(if (selected == null) R.string.destination_folder else R.string.destination_change_folder), primary = false, enabled = !s.running) {
                            pickFolder(organize)
                        }
                    }
                }
            }
            if (page == Page.QUEUE || s.running && page == Page.CONVERTER) {
                item {
                    CardBlock {
                        val label = stringResource(when {
                            s.paused -> R.string.queue_paused
                            s.pauseRequested -> R.string.queue_pausing
                            s.indexing -> R.string.indexing_destination
                            s.running -> R.string.converting
                            else -> R.string.nav_queue
                        })
                        Heading(if(s.indexing) "$label · "+java.text.NumberFormat.getIntegerInstance().format(s.indexedNames) else label)
                        if (s.running) WaveText(stringResource(if (s.pauseRequested) R.string.queue_pause_hint else R.string.queue_background_info),
                            secondary = true, size = 14)
                        if (batch.total > 0) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                WaveText(percent(batch.percent / 100f),
                                    size = 28, bold = true, modifier = Modifier.weight(1f))
                                WaveText("${batch.processed} / ${batch.total}", secondary = true)
                            }
                            Progress(if(s.indexing)null else batch.fraction, tall = true, active = s.running && !s.paused)
                            WaveText(stringResource(R.string.wavefold_convert_result, batch.saved, batch.processed), secondary = true)
                        } else WaveText(stringResource(R.string.queue_empty), secondary = true)
                    }
                }
            }
            if (page.showsConversionActions) {
                s.error?.let { error -> item { WaveText(error, color = c.error) } }
                s.cleanupError?.let { error -> item {WaveText(error,color=c.error)} }
                if (!vm.available) item { WaveText(stringResource(R.string.wavefold_convert_unavailable), color = c.error) }
                if (s.cancelled) item { WaveText(stringResource(R.string.wavefold_convert_cancelled), secondary = true) }
            }
            if (page == Page.QUEUE) {
                listOf(R.string.queue_title to waiting, R.string.queue_converted to converted, R.string.queue_not_converted to skipped).forEach { (title, tracks) ->
                    if (tracks.isNotEmpty()) {
                        val expanded = when (title) {
                            R.string.queue_title -> queueExpanded
                            R.string.queue_converted -> convertedExpanded
                            R.string.queue_not_converted -> unconvertedExpanded
                            else -> true
                        }
                        item(key = "queue-section-$title") {
                            when (title) {
                                R.string.queue_title -> ExpandableSectionTitle(title, tracks.size, queueExpanded) {
                                    queueExpanded = !queueExpanded
                                }
                                R.string.queue_converted -> ExpandableSectionTitle(title, tracks.size, convertedExpanded) {
                                    convertedExpanded = !convertedExpanded
                                }
                                R.string.queue_not_converted -> ExpandableSectionTitle(title,tracks.size,unconvertedExpanded) {
                                    unconvertedExpanded=!unconvertedExpanded
                                }
                                else -> SectionTitle(title, tracks.size)
                            }
                        }
                        if(expanded && title==R.string.queue_not_converted && !s.running) item(key="clear-unconverted") {
                            Column(verticalArrangement=Arrangement.spacedBy(6.dp)){
                                Action(stringResource(R.string.clear_unconverted),primary=false,enabled=!s.loading){vm.clearUnconverted()}
                                if(tracks.any{it.selectedStamp!=null})
                                    Action(stringResource(R.string.delete_original_file),primary=false,enabled=!s.loading){
                                        deleteOriginals=tracks.filter{it.selectedStamp!=null}
                                    }
                            }
                        }
                        if(expanded && title==R.string.queue_converted && !s.running &&
                            tracks.any{s.results[it.localUri]?.cleanupReceipt!=null}) item(key="cleanup-converted") {
                            Action(stringResource(R.string.flac_cleanup),primary=false,enabled=!s.loading) {
                                manualCleanup=tracks.filter{s.results[it.localUri]?.cleanupReceipt!=null}
                            }
                        }
                        // Keep the rows lazy, and leave conversion state untouched when hidden.
                        if (expanded) items(tracks, key = { it.localUri }) { track ->
                            QueueRow(track, s.phase(track), s.fraction(track), s.results[track.localUri], s.canRemove(track),
                                canCleanup=!s.running && !s.loading && s.results[track.localUri]?.cleanupReceipt!=null,
                                cleanup={manualCleanup=listOf(track)},
                                canDeleteOriginal=!s.loading && s.phase(track).unconverted && track.selectedStamp!=null &&
                                    (!s.running || track.localUri in s.results) && s.progressFor(track)==null,
                                deleteOriginal={deleteOriginals=listOf(track)},remove={vm.remove(track)})
                        }
                    }
                }
            }
            if (page == Page.SETTINGS) {
                item {
                    CardBlock {
                        Heading(stringResource(R.string.theme_title))
                        ConverterTheme.entries.forEach { mode ->
                            Choice(stringResource(when(mode) {
                                ConverterTheme.SYSTEM -> R.string.theme_system
                                ConverterTheme.LIGHT -> R.string.theme_light
                                ConverterTheme.DARK -> R.string.theme_dark
                            }), theme == mode, true, Modifier.fillMaxWidth()) { changeTheme(mode) }
                        }
                    }
                }
                item {
                    CardBlock {
                        SettingsRow(stringResource(R.string.update_title), "update", updates.newest?.tag) { page = Page.UPDATES }
                        Spacer(Modifier.fillMaxWidth().height(1.dp).background(c.outline.copy(alpha = .25f)))
                        SettingsRow(stringResource(R.string.about_title), "info") { page = Page.ABOUT }
                    }
                }
            }
            if (page == Page.ABOUT) item { AboutCard(updates.installed) }
            if (page == Page.UPDATES) item { UpdatesCard(s.running) }
        }
        if (page.showsPrimaryAction(s.running)) Column(Modifier.fillMaxWidth().padding(start = 18.dp, end = 18.dp, bottom = 10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)) {
            val hasWork = remember(s.tracks, s.results, s.destinationKey, selected, organize,cleanupOptIn) {
                s.hasWorkFor(selected?.uri, organize)
            }
            if (s.running) {
                Action(stringResource(if (s.pauseRequested) R.string.queue_resume else R.string.queue_pause), onClick = vm::togglePause)
                Action(stringResource(R.string.cancel), primary = false) { askCancel = true }
            } else Action(stringResource(R.string.wavefold_convert_audio),
                enabled = selected != null && !s.loading && hasWork && vm.available) {
                if (selected != null) {
                    if (cleanupOptIn && s.target == AudioConversionPolicy.Format.MP3) askCleanup = true
                    else startBatch(false)
                }
            }
        }
        FloatingNav(page) { page = it }
    }
}

@Composable private fun SettingsRow(title: String, icon: String, badge: String? = null, open: () -> Unit) {
    val c = LocalPalette.current
    Row(Modifier.fillMaxWidth().heightIn(min = 52.dp).clip(RoundedCornerShape(14.dp))
        .clickable(role = Role.Button, onClick = open).padding(horizontal = 6.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Glyph(icon, c.primary)
        WaveText(title, Modifier.weight(1f), bold = true)
        if (badge != null) WaveText(badge, color = c.primary, size = 12, maxLines = 1)
        Glyph("forward", c.onSurfaceVariant, Modifier.size(18.dp))
    }
}

@Composable private fun WavefoldSymbol(modifier: Modifier = Modifier) {
    Image(painterResource(R.drawable.ic_wavefold_symbol), contentDescription = null,
        modifier = modifier, colorFilter = ColorFilter.tint(LocalPalette.current.primary))
}

@Composable private fun AboutCard(version: String) {
    val context = LocalContext.current
    CardBlock {
        WavefoldSymbol(Modifier.size(width = 84.dp, height = 54.dp).align(Alignment.CenterHorizontally))
        WaveText(stringResource(R.string.app_name), Modifier.fillMaxWidth(), size = 24, bold = true, center = true)
        WaveText(stringResource(R.string.update_current, version), Modifier.fillMaxWidth(), secondary = true, center = true)
        WaveText(stringResource(R.string.converter_subtitle), Modifier.fillMaxWidth(), secondary = true, center = true)
        Action("GitHub", primary = false) {
            runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/WavefoldApp/Wavefold-Converter"))) }
        }
        WaveText(stringResource(R.string.offline_footer), Modifier.fillMaxWidth(), size = 12, secondary = true, center = true)
    }
}

/** The same verified download/installer controls are used in the settings and floating offer. */
@Composable private fun UpdateOfferControls(up: UpdateSnapshot, converting: Boolean) {
    val context = LocalContext.current
    if (up.progress != null) {
        Progress(up.progress)
        WaveText(percent(up.progress), secondary = true, size = 13)
    } else Action(stringResource(if (up.ready) R.string.update_install else R.string.update_download),
        enabled = !converting && !up.checking) {
        if (up.ready) AppUpdates.install(context) else AppUpdates.download(context)
    }
    if (up.installBlocked) WaveText(stringResource(R.string.update_permission), secondary = true)
}

@Composable private fun UpdateOfferDialog(up: UpdateSnapshot,offer: UpdatePolicy.Candidate,dismiss: () -> Unit) {
    val c = LocalPalette.current
    val context = LocalContext.current
    Dialog(onDismissRequest = dismiss) {
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(28.dp)).background(c.surface)
            .verticalScroll(rememberScrollState()).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(13.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            WavefoldSymbol(Modifier.size(width = 70.dp, height = 46.dp))
            WaveText(stringResource(R.string.update_title),size=24,bold=true,center=true)
            WaveText(stringResource(R.string.update_available,offer.tag), color=c.primary,bold=true,center=true)
            WaveText("${stringResource(R.string.update_current,up.installed)} · ${android.text.format.Formatter.formatShortFileSize(context,offer.bytes)}",
                secondary=true,center=true)
            UpdateOfferControls(up,converting=false)
            if(up.failed) WaveText(stringResource(R.string.update_failed),color=c.error,center=true)
            Action(stringResource(R.string.update_hide),primary=false,onClick=dismiss)
        }
    }
}

@Composable private fun UpdatesCard(converting: Boolean) {
    val context = LocalContext.current
    val up by AppUpdates.state.collectAsState()
    val c = LocalPalette.current
    val requestNotice = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { AppUpdates.manual(context) }
    CardBlock {
        WaveText(stringResource(R.string.update_current, up.installed), secondary = true)
        up.newest?.let { offer ->
            WaveText(stringResource(R.string.update_available, offer.tag), color = c.primary, bold = true)
            UpdateOfferControls(up,converting)
        }
        Toggle(stringResource(R.string.update_auto), stringResource(R.string.update_privacy), up.enabled) {
            AppUpdates.enable(context, it)
            if (it && Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
                requestNotice.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        Toggle(stringResource(R.string.update_beta), null, up.beta, up.progress == null) { AppUpdates.beta(context, it) }
        Action(stringResource(R.string.update_check), primary = false, enabled = !up.checking && up.progress == null) {
            if (Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED && up.enabled)
                requestNotice.launch(Manifest.permission.POST_NOTIFICATIONS)
            else AppUpdates.manual(context)
        }
        if (up.checking) Progress(null)
        else if (up.checked && up.newest == null && !up.failed) WaveText(stringResource(R.string.update_latest), secondary = true)
        Action("GitHub", primary = false) {
            runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/WavefoldApp/Wavefold-Converter/releases"))) }
        }
        if (up.failed) WaveText(stringResource(R.string.update_failed), color = c.error)
    }
}

@Composable private fun WaveText(text: String, modifier: Modifier = Modifier, size: Int = 16, color: Color = Color.Unspecified,
                                 secondary: Boolean = false, bold: Boolean = false, center: Boolean = false, maxLines: Int = Int.MAX_VALUE) {
    val c = LocalPalette.current
    BasicText(text, modifier, style = TextStyle(
        color = if (color != Color.Unspecified) color else if (secondary) c.onSurfaceVariant else c.onSurface,
        fontSize = size.sp, lineHeight = (size * 1.28f).sp,
        fontWeight = if (bold) FontWeight.SemiBold else FontWeight.Normal,
        textAlign = if (center) TextAlign.Center else TextAlign.Start),
        maxLines = maxLines, overflow = TextOverflow.Ellipsis)
}

@Composable private fun Heading(text: String) = WaveText(text, size = 21, bold = true)
@Composable private fun SectionTitle(res: Int, count: Int) =
    Heading("${stringResource(res)} · $count")

@Composable private fun ExpandableSectionTitle(res: Int, count: Int, expanded: Boolean, toggle: () -> Unit) {
    val c = LocalPalette.current
    val rotation by animateFloatAsState(if (expanded) 180f else 0f, animationSpec = tween(180), label = "sectionChevron")
    Row(Modifier.fillMaxWidth().heightIn(min = 54.dp).clip(RoundedCornerShape(20.dp))
        .background(c.surface).clickable(role = Role.Button, onClick = toggle)
        .semantics {
            if (expanded) collapse { toggle(); true } else expand { toggle(); true }
        }.padding(horizontal = 16.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        WaveText("${stringResource(res)} · $count", Modifier.weight(1f), size = 21, bold = true)
        Glyph("down", c.onSurfaceVariant, Modifier.size(20.dp).rotate(rotation))
    }
}

@Composable private fun CardBlock(content: @Composable ColumnScope.() -> Unit) {
    val c = LocalPalette.current
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(24.dp)).background(c.surface).padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(11.dp), content = content)
}

@Composable private fun Action(text: String, primary: Boolean = true, enabled: Boolean = true,
                              icon: String? = null, onClick: () -> Unit) {
    val c = LocalPalette.current
    val bg = if (!enabled || !primary) c.surfaceVariant else c.primary
    val fg = if (!enabled) c.onSurfaceVariant else if (primary) c.onPrimary else c.onSurface
    Row(Modifier.fillMaxWidth().heightIn(min = 50.dp).clip(RoundedCornerShape(20.dp)).background(bg)
        .clickable(enabled = enabled, role = Role.Button, onClick = onClick).padding(horizontal = 14.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
        if (icon != null) { Glyph(icon, fg); Spacer(Modifier.width(9.dp)) }
        WaveText(text, color = fg, bold = true, center = true)
    }
}

@Composable private fun Choice(text: String, selected: Boolean, enabled: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val c = LocalPalette.current
    val shape = RoundedCornerShape(16.dp)
    Row(modifier.heightIn(min = 48.dp).clip(shape).background(c.surfaceVariant)
        .border(1.dp, if (selected) c.primary else Color.Transparent, shape)
        .selectable(selected, enabled = enabled, role = Role.RadioButton, onClick = onClick)
        .padding(horizontal = 13.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        WaveText(text, modifier = Modifier.weight(1f), color = if (selected) c.primary else c.onSurface, bold = selected)
        if (selected) Glyph("check", c.primary, Modifier.size(19.dp))
    }
}

@Composable private fun Toggle(title: String, hint: String?, checked: Boolean, enabled: Boolean = true, change: (Boolean) -> Unit) {
    val c = LocalPalette.current
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(RoundedCornerShape(16.dp))
        .toggleable(checked, enabled = enabled, role = Role.Switch, onValueChange = change)
        .padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f)) {
            WaveText(title)
            if (hint != null) WaveText(hint, secondary = true, size = 12)
        }
        Box(Modifier.size(width = 48.dp, height = 28.dp).clip(RoundedCornerShape(16.dp))
            .background(if (checked) c.primary else c.surfaceVariant).border(1.dp, if (checked) c.primary else c.outline, RoundedCornerShape(16.dp))) {
            Box(Modifier.padding(4.dp).size(20.dp).align(if (checked) Alignment.CenterEnd else Alignment.CenterStart)
                .clip(RoundedCornerShape(16.dp)).background(if (checked) c.onPrimary else c.onSurfaceVariant))
        }
    }
}

private fun percent(value: Float) = java.text.NumberFormat.getPercentInstance().format(value.coerceIn(0f, 1f).toDouble())
@Composable private fun Progress(value: Float?, tall: Boolean = false, active: Boolean = false) {
    val c = LocalPalette.current
    val target = value?.coerceIn(0f, 1f) ?: 0f
    val displayed by animateFloatAsState(target, animationSpec = tween(200), label = "conversionProgress")
    val semantics = if (value == null) Modifier.progressSemantics() else Modifier.progressSemantics(target)
    // The moving highlight is clipped to the actual filled area. It never predicts progress.
    // No repeating animation for waiting or completed rows.
    val animate = value == null || active && target > 0f && target < 1f
    val sweep = if (animate) {
        val transition = rememberInfiniteTransition(label = "progressActivity")
        transition.animateFloat(-.35f, 1.35f, infiniteRepeatable(tween(1200, easing = LinearEasing)), label = "progressSweep")
    } else null
    val shape = RoundedCornerShape(10.dp)
    Box(Modifier.fillMaxWidth().height(if (tall) 9.dp else 5.dp).then(semantics)
        .clip(shape).background(c.surfaceVariant)) {
        if (value != null) {
            Box(Modifier.fillMaxHeight().fillMaxWidth(displayed.coerceIn(0f, 1f)).clip(shape).background(c.primary)) {
                if (sweep != null) Canvas(Modifier.matchParentSize()) {
                    val center = size.width * sweep.value
                    val span = size.width * .22f
                    if (span > 0f) drawRect(Brush.horizontalGradient(
                        listOf(Color.Transparent, c.onPrimary.copy(alpha = .24f), Color.Transparent),
                        startX = center - span, endX = center + span))
                }
            }
        } else if (sweep != null) {
            Canvas(Modifier.matchParentSize()) {
                val width = size.width * .24f
                drawRoundRect(c.primary, topLeft = Offset(size.width * sweep.value, 0f),
                    size = androidx.compose.ui.geometry.Size(width, size.height),
                    cornerRadius = androidx.compose.ui.geometry.CornerRadius(size.height / 2))
            }
        }
    }
}

@Composable private fun FloatingNav(page: Page, choose: (Page) -> Unit) {
    val c = LocalPalette.current
    val capsule = RoundedCornerShape(30.dp)
    Row(Modifier.fillMaxWidth().padding(start = 18.dp, end = 18.dp, bottom = 10.dp)
        .shadow(10.dp, capsule).clip(capsule).background(c.surface).border(1.dp, c.outline.copy(alpha = .25f), capsule).padding(5.dp),
        horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        Page.tabs.forEach { item ->
            val label = stringResource(when (item) {
                Page.CONVERTER -> R.string.converter_title
                Page.QUEUE -> R.string.nav_queue
                Page.SETTINGS, Page.ABOUT, Page.UPDATES -> R.string.settings_title
            })
            val selected = item == page.tab
            val fg = if (selected) c.primary else c.onSurfaceVariant
            Column(Modifier.weight(1f).heightIn(min = 58.dp).clip(RoundedCornerShape(25.dp))
                .background(if (selected) c.surfaceVariant else Color.Transparent)
                .selectable(selected, role = Role.Tab) { choose(item) }.padding(horizontal = 3.dp, vertical = 8.dp),
                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Glyph(when(item) { Page.CONVERTER -> "convert"; Page.QUEUE -> "queue"; Page.SETTINGS, Page.ABOUT, Page.UPDATES -> "settings" }, fg)
                WaveText(label, color = fg, size = 12, bold = selected, center = true, maxLines = 3)
            }
        }
    }
}

@Composable private fun Glyph(kind: String, color: Color, modifier: Modifier = Modifier.size(22.dp)) {
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        val line = 1.8.dp.toPx()
        fun l(x: Float, y: Float, e: Float, f: Float) = drawLine(color, Offset(w*x,h*y),Offset(w*e,h*f),line,StrokeCap.Round)
        when (kind) {
            "back", "forward" -> {
                val left = (kind == "back") != (layoutDirection == LayoutDirection.Rtl)
                val edge = if (left) .24f else .76f
                val inner = if (left) .68f else .32f
                l(inner,.18f,edge,.5f); l(edge,.5f,inner,.82f)
            }
            "info" -> {
                drawCircle(color, w*.40f, Offset(w*.5f,h*.5f),style=Stroke(line))
                drawCircle(color, line*.65f, Offset(w*.5f,h*.29f))
                l(.5f,.43f,.5f,.72f)
            }
            "update" -> {
                drawArc(color, -55f, 305f, false, topLeft=Offset(w*.14f,h*.14f), size=androidx.compose.ui.geometry.Size(w*.72f,h*.72f),style=Stroke(line,cap=StrokeCap.Round))
                l(.76f,.14f,.89f,.37f); l(.89f,.37f,.63f,.38f)
            }
            "down" -> { l(.22f,.36f,.5f,.64f); l(.5f,.64f,.78f,.36f) }
            "plus" -> { l(.2f,.5f,.8f,.5f); l(.5f,.2f,.5f,.8f) }
            "check" -> { l(.18f,.47f,.42f,.72f); l(.42f,.72f,.84f,.28f) }
            "convert" -> { l(.15f,.32f,.85f,.32f); l(.70f,.17f,.85f,.32f); l(.85f,.32f,.70f,.47f); l(.85f,.68f,.15f,.68f); l(.30f,.53f,.15f,.68f); l(.15f,.68f,.30f,.83f) }
            "queue" -> { for (y in listOf(.24f,.50f,.76f)) { drawCircle(color, line*.63f, Offset(w*.13f,h*y)); l(.32f,y,.85f,y) } }
            "settings" -> {
                for ((y,x) in listOf(.25f to .4f,.5f to .65f,.75f to .48f)) { l(.12f,y,x-.12f,y); l(x+.12f,y,.88f,y); drawCircle(color, w*.07f, Offset(w*x,h*y),style=Stroke(line)) }
            }
        }
    }
}

@Composable private fun QueueRow(track: Track, phase: QueuePhase, progress: Float, result: LocalAudioConverter.Result?,
                     canRemove: Boolean, canCleanup:Boolean=false, cleanup:()->Unit={},
                     canDeleteOriginal:Boolean=false,deleteOriginal:()->Unit={},remove: () -> Unit) {
    val c = LocalPalette.current
    val stateLabel = stringResource(when (phase) {
        QueuePhase.READY, QueuePhase.WAITING -> R.string.queue_waiting
        QueuePhase.CONVERTING -> R.string.converting
        QueuePhase.SAVED -> R.string.queue_saved
        QueuePhase.EXISTS -> R.string.destination_exists
        QueuePhase.SKIPPED -> R.string.wavefold_convert_same_format
        QueuePhase.UNSUPPORTED -> R.string.wavefold_convert_unsupported
        QueuePhase.FAILED -> R.string.failed
        QueuePhase.STOPPED -> R.string.queue_stopped
    })
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(c.surface).padding(13.dp),
        verticalArrangement = Arrangement.spacedBy(9.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            TrackArt(track)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                WaveText(track.title, bold = true, maxLines = 2)
                WaveText(track.artist ?: stringResource(R.string.queue_unknown_artist), secondary = true, size = 14, maxLines = 2)
            }
        }
        Progress(progress, active = phase == QueuePhase.CONVERTING)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            WaveText(stateLabel, Modifier.weight(1f), size = 13, color = if (phase == QueuePhase.FAILED) c.error else c.onSurfaceVariant)
            if (phase == QueuePhase.CONVERTING || phase == QueuePhase.SAVED) WaveText(percent(if (phase == QueuePhase.SAVED) 1f else (progress.coerceIn(0f,1f) * 100f).toInt().coerceAtMost(99) / 100f), size = 13, bold = true)
        }
        result?.output?.takeIf { it.isNotBlank() }?.let { WaveText(it, secondary = true, size = 12, maxLines = 2) }
        if(phase==QueuePhase.FAILED)result?.reason?.takeIf{it.isNotBlank()}?.let{WaveText(it,secondary=true,size=12,maxLines=3)}
        if (result?.cleanupRequested == true) {
            WaveText(stringResource(if(result.originalRemoved) R.string.flac_original_removed
                else R.string.flac_original_retained),secondary=true,size=12)
        }
        if(canDeleteOriginal)Action(stringResource(R.string.delete_original_file),primary=false,onClick=deleteOriginal)
        if(canCleanup)Action(stringResource(R.string.flac_cleanup),primary=false,onClick=cleanup)
        if (canRemove) Action(stringResource(R.string.remove_from_queue), primary = false, onClick = remove)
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
        } catch (_: OutOfMemoryError) { cache.evictAll(); null }
        catch (_: Exception) { null }
        finally { runCatching { reader.release() } }
    }
}

@Composable
private fun TrackArt(track: Track) {
    val context = LocalContext.current.applicationContext
    val art by produceState<Bitmap?>(null, track.localUri) { value = Artwork.load(context, track.localUri) }
    val c = LocalPalette.current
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
