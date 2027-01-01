package com.vocaltrace.android

import android.Manifest
import android.app.Activity
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color as AndroidColor
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.vocaltrace.android.engine.LiveInputSource
import com.vocaltrace.android.engine.LyricTokenizer
import com.vocaltrace.android.engine.PitchMap
import com.vocaltrace.android.engine.PitchSession
import com.vocaltrace.android.engine.PlaylistItemState
import com.vocaltrace.android.engine.ScaleGuide
import com.vocaltrace.android.ui.ActivitySeekBar
import com.vocaltrace.android.ui.ChordLongPressDialog
import com.vocaltrace.android.ui.GuitarFretboardSideCard
import com.vocaltrace.android.ui.KEY_NAMES
import com.vocaltrace.android.ui.LiveCentGaugeBar
import com.vocaltrace.android.ui.MelodyLongPressDialog
import com.vocaltrace.android.ui.MidiTrackPickerDialog
import com.vocaltrace.android.ui.PasteLyricsDialog
import com.vocaltrace.android.ui.PasteReferenceDialog
import com.vocaltrace.android.ui.PitchChartCanvas
import com.vocaltrace.android.ui.ReferenceMetricsDialog
import com.vocaltrace.android.ui.ReferenceOffsetDialog
import com.vocaltrace.android.ui.SearchReferenceDialog
import com.vocaltrace.android.ui.VocalTraceViewModel
import com.vocaltrace.android.ui.VtColors
import com.vocaltrace.android.ui.formatTime
import kotlin.math.abs
import kotlin.math.roundToInt
import java.io.File

class MainActivity : ComponentActivity() {
    private val vm: VocalTraceViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        installCrashLogger()
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT)
        )
        try {
            handleIncomingIntent(intent)
        } catch (_: Throwable) {}
        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    background = VtColors.Page,
                    surface = VtColors.Surface,
                    primary = VtColors.Gold,
                    secondary = VtColors.Mint,
                    onBackground = VtColors.Ink,
                    onSurface = VtColors.Ink
                )
            ) {
                VocalTraceScreen(vm)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIncomingIntent(intent)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
            level == ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN
        ) {
            vm.releaseInferenceCaches()
        }
    }

    private fun installCrashLogger() {
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        if (prev?.javaClass?.name?.startsWith("com.vocaltrace.") == true) return
        val appDir = filesDir
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                File(appDir, "last_crash.txt").writeText(
                    "Thread=${thread.name}\n${throwable.stackTraceToString()}",
                    Charsets.UTF_8
                )
            } catch (_: Throwable) {}
            prev?.uncaughtException(thread, throwable)
        }
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent?.action == Intent.ACTION_VIEW) {
            val uri: Uri = intent.data ?: return
            vm.enqueueUris(listOf(uri), separate = true, forcePlayFirst = true)
        }
    }
}

@Composable
fun VocalTraceScreen(vm: VocalTraceViewModel) {
    val context = LocalContext.current
    val song = vm.song

    // Lock scrolling position updates directly to Android Choreographer VSync (120 Hz on Find X9s).
    // Paused + mic off => 0% polling CPU!
    LaunchedEffect(vm.playing, vm.micActive, vm.liveMode, vm.livePaused) {
        if (!vm.playing && !vm.micActive && !(vm.liveMode && !vm.livePaused)) return@LaunchedEffect
        while (true) {
            withFrameNanos {
                vm.syncPlaybackFrame()
            }
        }
    }

    val openSongsLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) vm.enqueueUris(uris, separate = true, forcePlayFirst = false)
    }
    val openDryLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) vm.enqueueUris(uris, separate = false, forcePlayFirst = false)
    }
    // Use GetContent("*/*") instead of OpenDocument(arrayOf("*/*")) so OPPO ColorOS file picker
    // does not grey out .lab / .lrc / .txt / .mxl / .mid files in LANDrop / Downloads / WeChat.
    val openLrcLauncher = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) vm.importLyrics(uri)
    }
    val openRefLauncher = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) vm.importReferenceUri(uri)
    }
    val saveMidiLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("audio/midi")) { uri ->
        if (uri != null) vm.exportMidi(uri)
    }
    val saveDualMidiLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("audio/midi")) { uri ->
        if (uri != null) vm.exportDualMidi(uri)
    }
    val saveSheetLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri != null) vm.exportChordSheet(uri)
    }
    val saveEnhancedLrcLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri != null) vm.exportEnhancedLrc(uri)
    }
    var pendingMicMode by remember { mutableIntStateOf(0) } // 0 = follow-along, 1 = live mic, 2 = live system loopback, 3 = live dual
    val loopbackProjectionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        if (res.resultCode == Activity.RESULT_OK && res.data != null) {
            if (pendingMicMode == 3) vm.enterDualLiveMode(res.resultCode, res.data!!)
            else vm.enterSystemLoopbackMode(res.resultCode, res.data!!)
        } else {
            vm.onLoopbackPermissionDenied()
        }
    }

    fun launchLoopbackConsent() {
        val mpm = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
        if (mpm != null) {
            loopbackProjectionLauncher.launch(mpm.createScreenCaptureIntent())
        }
    }

    val micPermLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            when (pendingMicMode) {
                1 -> vm.enterLivePitchMode()
                2 -> launchLoopbackConsent()
                3 -> launchLoopbackConsent()
                else -> vm.toggleMic()
            }
        }
    }

    fun requestOrToggleMic() {
        if (vm.micActive && !vm.liveMode) vm.toggleMic()
        else if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) vm.toggleMic()
        else { pendingMicMode = 0; micPermLauncher.launch(Manifest.permission.RECORD_AUDIO) }
    }

    fun requestStartLiveMic() {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) vm.enterLivePitchMode()
        else { pendingMicMode = 1; micPermLauncher.launch(Manifest.permission.RECORD_AUDIO) }
    }

    fun requestStartLoopback() {
        if (!vm.loopbackSupported) return
        pendingMicMode = 2
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) launchLoopbackConsent()
        else micPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
    }

    fun requestStartDualLive() {
        if (!vm.loopbackSupported) return
        pendingMicMode = 3
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) launchLoopbackConsent()
        else micPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
    }

    var showImportMenu by remember { mutableStateOf(false) }
    var showLiveMenu by remember { mutableStateOf(false) }
    var showGuitarMenu by remember { mutableStateOf(false) }
    var showRefMenu by remember { mutableStateOf(false) }
    var showLyricMenu by remember { mutableStateOf(false) }
    var showSpeedMenu by remember { mutableStateOf(false) }
    var showKeyMenu by remember { mutableStateOf(false) }
    var showDisplayMenu by remember { mutableStateOf(false) }
    var showScaleDialog by remember { mutableStateOf(false) }
    var showMicDelayDialog by remember { mutableStateOf(false) }
    var showZoomMenu by remember { mutableStateOf(false) }
    var showClearCacheDialog by remember { mutableStateOf(false) }
    var showSearchRefDialog by remember { mutableStateOf(false) }
    var showPasteRefDialog by remember { mutableStateOf(false) }
    var showRefOffsetDialog by remember { mutableStateOf(false) }
    var showRefMetricsDialog by remember { mutableStateOf(false) }
    var showPasteLyricsDialog by remember { mutableStateOf(false) }
    var chordEditTarget by remember { mutableStateOf<Pair<Int, Double>?>(null) }
    var melodyEditTime by remember { mutableStateOf<Double?>(null) }

    val audioMimeFilter = remember { arrayOf("audio/*", "application/ogg") }

    val abLabel = when {
        vm.loopStart == null -> "AB: 设A"
        vm.loopEnd == null -> "AB: 设B"
        else -> "AB: 清除"
    }

    if (showClearCacheDialog) {
        AlertDialog(
            onDismissRequest = { showClearCacheDialog = false },
            containerColor = VtColors.Surface,
            title = { Text("清理本地缓存", color = VtColors.Ink, fontWeight = FontWeight.Bold) },
            text = {
                Text(
                    "当前 ${vm.cacheSizeLabel}。\n清理后将释放空间（正在播放的歌曲缓存会保留；其他歌曲再次播放时会重新分析）。",
                    color = VtColors.Muted,
                    fontSize = 13.sp
                )
            },
            confirmButton = {
                TextButton(onClick = { showClearCacheDialog = false; vm.clearCache() }) {
                    Text("确认清理", color = VtColors.Coral, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearCacheDialog = false }) {
                    Text("取消", color = VtColors.Muted)
                }
            }
        )
    }

    if (showSearchRefDialog) {
        val meta = remember(song) { vm.getSongMetadata() }
        if (meta != null) {
            SearchReferenceDialog(metadata = meta, onDismiss = { showSearchRefDialog = false })
        } else {
            showSearchRefDialog = false
        }
    }
    if (showPasteRefDialog) {
        PasteReferenceDialog(
            onConfirm = { vm.pasteReferenceChords(it) },
            onDismiss = { showPasteRefDialog = false }
        )
    }
    if (showRefOffsetDialog && song?.reference != null) {
        ReferenceOffsetDialog(
            currentOffset = song.reference.timeOffset,
            onAdjust = { vm.adjustReferenceOffset(it) },
            onAutoAlign = { vm.autoAlignReference() },
            onDismiss = { showRefOffsetDialog = false }
        )
    }
    if (showRefMetricsDialog) {
        val summary = vm.referenceMetricsSummary()
        if (summary != null) {
            ReferenceMetricsDialog(summary = summary, onDismiss = { showRefMetricsDialog = false })
        } else {
            showRefMetricsDialog = false
        }
    }
    vm.pendingMidiDialog?.let { pending ->
        MidiTrackPickerDialog(
            pending = pending,
            onConfirm = { mel, ch, align -> vm.confirmMidiImport(mel, ch, align) },
            onDismiss = { vm.dismissMidiImport() }
        )
    }
    if (showPasteLyricsDialog) {
        PasteLyricsDialog(
            senseVoiceAvailable = vm.senseVoiceAvailable,
            onConfirm = { text, neural -> vm.pasteLyrics(text, neural) },
            onDismiss = { showPasteLyricsDialog = false }
        )
    }
    chordEditTarget?.let { (segIdx, t) ->
        ChordLongPressDialog(
            vm = vm,
            segIndex = segIdx,
            clickedTime = t,
            onDismiss = { chordEditTarget = null }
        )
    }
    melodyEditTime?.let { t ->
        MelodyLongPressDialog(
            vm = vm,
            clickedTime = t,
            onDismiss = { melodyEditTime = null }
        )
    }
    if (showScaleDialog) {
        ScaleGuideDialog(
            currentGuide = vm.scaleGuide,
            currentRoot = vm.scaleRoot,
            hasSongChords = song != null && song.chords.segments.isNotEmpty(),
            onApply = { guide, root, syncJianpu -> vm.updateScaleGuide(guide, root, syncJianpu) },
            onFollowSong = { vm.applySongKeyToScale(); showScaleDialog = false },
            onDismiss = { showScaleDialog = false }
        )
    }
    if (showMicDelayDialog) {
        MicDelayDialog(
            currentMs = vm.micDelayMs,
            onSelect = { vm.updateMicDelayMs(it); showMicDelayDialog = false },
            onDismiss = { showMicDelayDialog = false }
        )
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(VtColors.Page)
            .windowInsetsPadding(WindowInsets.safeDrawing)
    ) {
        BoxWithConstraints(
            modifier = Modifier.fillMaxSize()
        ) {
            val isLandscape = maxWidth > maxHeight
            val padH = if (isLandscape) 8.dp else 12.dp
            val padV = if (isLandscape) 4.dp else 8.dp

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = padH, vertical = padV)
            ) {
                // 1. Top Header Bar (Landscape merges live pitch & score inline to maximize chart height!)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.weight(1f).padding(end = 6.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(if (isLandscape) 22.dp else 28.dp)
                                .clip(RoundedCornerShape(6.dp))
                                .background(VtColors.Mint),
                            contentAlignment = Alignment.Center
                        ) {
                            Text("♪", color = VtColors.Page, fontWeight = FontWeight.ExtraBold, fontSize = if (isLandscape) 13.sp else 16.sp)
                        }
                        Text(
                            text = if (vm.liveMode) {
                                when (vm.liveSource) {
                                    LiveInputSource.Dual -> "双路跟唱"
                                    LiveInputSource.SystemLoopback -> "内录测音"
                                    else -> "实时测音"
                                }
                            } else if (isLandscape && song != null) song.name else "声迹",
                            color = VtColors.Ink,
                            fontWeight = FontWeight.Bold,
                            fontSize = if (isLandscape) 13.5.sp else 17.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                        if (isLandscape) {
                            if (vm.liveMode) InlineLiveTunerBadge(vm) else InlineLandscapePitchBadge(vm)
                        } else {
                            Text(
                                text = if (BuildConfig.IS_LITE) "2.3 轻量" else "2.3",
                                color = VtColors.Mint,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (isLandscape && song != null && !vm.liveMode) {
                            TrackSwitcher(vm, compact = true)
                        }
                        VtPillButton(
                            text = if (vm.playlist.isNotEmpty()) "列表(${vm.playlist.size})" else "列表",
                            selected = vm.showPlaylist,
                            compact = isLandscape,
                            onClick = { vm.togglePlaylist() }
                        )
                        Box {
                            val liveText = when {
                                vm.liveMode && vm.liveSource == LiveInputSource.Dual -> "双路●"
                                vm.liveMode && vm.liveSource == LiveInputSource.SystemLoopback -> "内录●"
                                vm.liveMode -> "麦测音●"
                                else -> "测音 ▾"
                            }
                            VtPillButton(
                                text = liveText,
                                selected = vm.liveMode,
                                enabled = !vm.analyzing,
                                compact = isLandscape,
                                onClick = { showLiveMenu = true }
                            )
                            DropdownMenu(expanded = showLiveMenu, onDismissRequest = { showLiveMenu = false }) {
                                if (vm.liveMode) {
                                    DropdownMenuItem(
                                        text = { Text("停止实时测音", color = VtColors.Coral) },
                                        onClick = { showLiveMenu = false; vm.exitLivePitchMode(true) }
                                    )
                                    HorizontalDivider()
                                    DropdownMenuItem(
                                        text = { Text((if (vm.liveSource == LiveInputSource.Dual) "✓ " else "") + "输入源：内录 + 麦克风（双路 · 请戴耳机）") },
                                        enabled = vm.loopbackSupported,
                                        onClick = { showLiveMenu = false; requestStartDualLive() }
                                    )
                                    DropdownMenuItem(
                                        text = { Text((if (vm.liveSource == LiveInputSource.Microphone) "✓ " else "") + "输入源：麦克风") },
                                        onClick = { showLiveMenu = false; requestStartLiveMic() }
                                    )
                                    DropdownMenuItem(
                                        text = { Text((if (vm.liveSource == LiveInputSource.SystemLoopback) "✓ " else "") + "输入源：手机内录（系统声音）") },
                                        enabled = vm.loopbackSupported,
                                        onClick = { showLiveMenu = false; requestStartLoopback() }
                                    )
                                } else {
                                    DropdownMenuItem(
                                        text = { Text("双路跟唱：内录 + 麦克风（请戴耳机）") },
                                        enabled = vm.loopbackSupported,
                                        onClick = { showLiveMenu = false; requestStartDualLive() }
                                    )
                                    DropdownMenuItem(
                                        text = { Text("麦克风实时测音（纯 YIN）") },
                                        onClick = { showLiveMenu = false; requestStartLiveMic() }
                                    )
                                    DropdownMenuItem(
                                        text = { Text("手机内录测音（系统声音·B站/网页等）") },
                                        enabled = vm.loopbackSupported,
                                        onClick = { showLiveMenu = false; requestStartLoopback() }
                                    )
                                }
                                HorizontalDivider()
                                DropdownMenuItem(
                                    text = { Text((if (vm.loopbackVocalFocus) "✓ " else "") + "内录快速人声分离") },
                                    onClick = { showLiveMenu = false; vm.toggleLoopbackVocalFocus() }
                                )
                                DropdownMenuItem(
                                    text = { Text((if (vm.dualOctaveEquivalent) "✓ " else "") + "双路八度等效（忽略 ±12 半音）") },
                                    onClick = { showLiveMenu = false; vm.toggleDualOctaveEquivalent() }
                                )
                                DropdownMenuItem(
                                    text = { Text("跟唱延迟补偿：${vm.micDelayMs} ms…") },
                                    onClick = { showLiveMenu = false; showMicDelayDialog = true }
                                )
                            }
                        }
                        VtPillButton(
                            text = if (vm.micActive && !vm.liveMode) "跟唱●" else "跟唱",
                            selected = vm.micActive && !vm.liveMode,
                            enabled = !vm.analyzing,
                            compact = isLandscape,
                            onClick = { requestOrToggleMic() }
                        )
                        Box {
                            VtPillButton(
                                text = "导入 ▾",
                                accent = true,
                                compact = isLandscape,
                                onClick = { showImportMenu = true }
                            )
                            DropdownMenu(expanded = showImportMenu, onDismissRequest = { showImportMenu = false }) {
                                if (BuildConfig.IS_LITE) {
                                    DropdownMenuItem(
                                        text = { Text("导入音频（快速直出·MP3/FLAC/OGG/WAV）") },
                                        onClick = { showImportMenu = false; openDryLauncher.launch(audioMimeFilter) }
                                    )
                                } else {
                                    DropdownMenuItem(
                                        text = { Text("添加歌曲（支持多选·MP3/FLAC/OGG/WAV）") },
                                        onClick = { showImportMenu = false; openSongsLauncher.launch(audioMimeFilter) }
                                    )
                                    DropdownMenuItem(
                                        text = { Text("添加干声（支持多选·清唱跳过分离）") },
                                        onClick = { showImportMenu = false; openDryLauncher.launch(audioMimeFilter) }
                                    )
                                }
                                DropdownMenuItem(
                                    text = { Text("导入歌词 (.lrc / .ass / .txt)") },
                                    onClick = { showImportMenu = false; openLrcLauncher.launch("*/*") }
                                )
                                DropdownMenuItem(
                                    text = { Text("导入吉他谱 / 标准对照谱 (.lab/.txt/.mid/.mxl)") },
                                    enabled = song != null && !vm.analyzing,
                                    onClick = { showImportMenu = false; openRefLauncher.launch("*/*") }
                                )
                                HorizontalDivider()
                                DropdownMenuItem(
                                    text = { Text("导出吉他和弦伴奏谱 (.txt)") },
                                    enabled = song != null && song.chords.segments.isNotEmpty(),
                                    onClick = {
                                        showImportMenu = false
                                        saveSheetLauncher.launch("${song?.name ?: "song"}-吉他和弦谱.txt")
                                    }
                                )
                                DropdownMenuItem(
                                    text = { Text("导出人声+吉他双轨 MIDI (.mid)") },
                                    enabled = song != null && song.chords.segments.isNotEmpty(),
                                    onClick = {
                                        showImportMenu = false
                                        saveDualMidiLauncher.launch("${song?.name ?: "song"}-人声与吉他和弦.mid")
                                    }
                                )
                                DropdownMenuItem(
                                    text = { Text("导出纯人声旋律 MIDI (.mid)") },
                                    enabled = song != null && song.map.notes.isNotEmpty(),
                                    onClick = {
                                        showImportMenu = false
                                        saveMidiLauncher.launch("${song?.name ?: "melody"}-人声旋律.mid")
                                    }
                                )
                            }
                        }
                    }
                }

                // 2. Portrait Song Title & Live Pitch Strip (hidden in landscape to give ~3x taller melody plot!)
                if (!isLandscape) {
                    Spacer(Modifier.height(6.dp))
                    if (vm.liveMode) {
                        LiveTunerStrip(vm, onScaleClick = { showScaleDialog = true })
                    } else {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                                val chordCnt = song?.chords?.segments?.count { !it.isRest } ?: 0
                                val subtitle = if (song == null) {
                                    if (BuildConfig.IS_LITE) "纯 YIN 实时测音 · 内录 · SwiftF0 · 吉他和弦 · 音阶参考线"
                                    else "MDX-Net · RMVPE+SwiftF0 · 吉他和弦扫弦 · 逐字歌词"
                                } else {
                                    buildString {
                                        append(song.chords.keySummary(vm.transpose)).append("调 · ")
                                        append(chordCnt).append("和弦")
                                        if (song.rhythm.bpm > 0.0) append(" · ").append(song.rhythm.bpm.roundToInt()).append("BPM")
                                        if (song.reference != null) append(" · 对照谱")
                                        if (vm.lyrics?.hasSyllables == true) append(" · 逐字")
                                    }
                                }
                                Text(
                                    text = subtitle,
                                    color = VtColors.Mint,
                                    fontSize = 11.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = song?.name ?: "未导入歌曲",
                                    color = VtColors.Ink,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 18.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            TrackSwitcher(vm)
                        }
                        Spacer(Modifier.height(5.dp))
                        PitchReadoutStrip(vm)
                    }
                }

                // 3. Main Content Area (Landscape: Full-Height Chart + Dedicated Right Fretboard or Playlist)
                Spacer(Modifier.height(if (isLandscape) 4.dp else 5.dp))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    horizontalArrangement = Arrangement.spacedBy(if (isLandscape) 6.dp else 8.dp)
                ) {
                    Column(modifier = Modifier.weight(1f).fillMaxHeight()) {
                        PitchChartCanvas(
                            map = song?.map,
                            chords = song?.chords,
                            rhythm = song?.rhythm,
                            reference = song?.reference,
                            lyrics = vm.lyrics,
                            session = vm.session,
                            secondsProvider = { vm.position },
                            windowSeconds = vm.windowSeconds,
                            transpose = vm.transpose,
                            guitarCapo = vm.guitarCapo,
                            showChords = vm.showChords,
                            showFretboard = vm.showFretboard,
                            showRhythm = vm.showRhythm,
                            showReference = vm.showReference,
                            showNoteLyrics = vm.showNoteLyrics,
                            showJianpu = vm.showJianpu,
                            keyRoot = vm.keyRoot,
                            showPianoKeys = vm.showPianoKeys,
                            compactMode = isLandscape,
                            micActive = vm.micActive,
                            liveMode = vm.liveMode,
                            liveDualMode = vm.liveSource == LiveInputSource.Dual,
                            liveDualOctaveEquiv = vm.dualOctaveEquivalent,
                            livePaused = vm.livePaused,
                            liveTrack = vm.liveTrack,
                            liveRefTrack = vm.liveRefTrack,
                            liveSecondsProvider = { vm.liveSeconds },
                            scaleGuide = vm.scaleGuide,
                            scaleRoot = vm.scaleRoot,
                            liveUserMidiProvider = { vm.liveUserMidi },
                            liveRefMidiProvider = { vm.liveRefMidi },
                            traceVersionProvider = { vm.traceVersion },
                            loopStart = vm.loopStart,
                            loopEnd = vm.loopEnd,
                            emptyTitle = if (vm.analyzing) "正在分析歌曲…" else "点击右上角「导入」或「测音」",
                            emptyDetail = if (vm.analyzing) vm.statusText else "无需导入歌曲也可点「测音」实时清唱 · 支持音阶参考线",
                            onSeek = { vm.seekTo(it) },
                            onLiveSeek = { vm.seekLive(it) },
                            onChordLongPress = { idx, t -> chordEditTarget = idx to t },
                            onMelodyLongPress = { t -> melodyEditTime = t },
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f)
                        )

                        if (!isLandscape) {
                            if (vm.liveMode) {
                                if (vm.livePaused && vm.liveDuration > 0.2) {
                                    LiveSeekSlider(vm, modifier = Modifier.fillMaxWidth().height(28.dp))
                                }
                            } else {
                                // Portrait: Karaoke Lyrics Banner + Activity SeekBar stacked cleanly
                                val lrc = vm.lyrics
                                if (lrc != null && lrc.lines.isNotEmpty()) {
                                    KaraokeLyricLineView(
                                        vm = vm,
                                        showNextLine = true,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(top = 3.dp)
                                    )
                                }
                                Spacer(Modifier.height(3.dp))
                                ActivitySeekBar(
                                    map = song?.map,
                                    secondsProvider = { vm.position },
                                    loopStart = vm.loopStart,
                                    loopEnd = vm.loopEnd,
                                    onSeek = { vm.seekTo(it) },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(28.dp)
                                )
                            }
                        }
                    }

                    // Landscape dedicated right-side Panel: Playlist (if toggled) OR non-overlapping Guitar Fretboard Card
                    if (isLandscape) {
                        if (vm.showPlaylist) {
                            PlaylistCard(
                                vm = vm,
                                onAddClick = { openSongsLauncher.launch(audioMimeFilter) },
                                onClearCacheClick = { showClearCacheDialog = true },
                                onClose = null,
                                modifier = Modifier
                                    .width(220.dp)
                                    .fillMaxHeight()
                            )
                        } else if (!vm.liveMode && vm.showFretboard && song != null && song.chords.segments.isNotEmpty()) {
                            GuitarFretboardSideCard(
                                chords = song.chords,
                                rhythm = song.rhythm,
                                secondsProvider = { vm.position },
                                transpose = vm.transpose,
                                capo = vm.guitarCapo,
                                modifier = Modifier
                                    .width(124.dp)
                                    .fillMaxHeight()
                            )
                        }
                    }
                }

                // 4. Transport & Practice Controls
                if (isLandscape) {
                    // Slim Landscape Strip: Progress/SeekBar + Inline Karaoke Lyric (or Status)
                    Spacer(Modifier.height(3.dp))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(20.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        if (vm.analyzing) {
                            LinearProgressIndicator(
                                progress = { vm.progressPercent / 100f },
                                modifier = Modifier.weight(1f).height(5.dp).clip(RoundedCornerShape(3.dp)),
                                color = VtColors.Mint,
                                trackColor = VtColors.Surface
                            )
                            Text(
                                text = vm.statusText,
                                color = VtColors.Muted,
                                fontSize = 10.5.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(0.9f)
                            )
                            VtPillButton(text = "取消", compact = true, onClick = { vm.cancelAnalysis() })
                        } else if (vm.liveMode) {
                            if (vm.livePaused && vm.liveDuration > 0.2) {
                                LiveSeekSlider(vm, modifier = Modifier.weight(1f).height(20.dp))
                            } else {
                                Text(
                                    text = vm.statusText,
                                    color = VtColors.Muted,
                                    fontSize = 10.5.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                            }
                        } else {
                            ActivitySeekBar(
                                map = song?.map,
                                secondsProvider = { vm.position },
                                loopStart = vm.loopStart,
                                loopEnd = vm.loopEnd,
                                onSeek = { vm.seekTo(it) },
                                modifier = Modifier
                                    .weight(1f)
                                    .height(20.dp)
                            )
                            val lrc = vm.lyrics
                            if (lrc != null && lrc.lines.isNotEmpty()) {
                                KaraokeLyricLineView(
                                    vm = vm,
                                    showNextLine = false,
                                    modifier = Modifier.weight(1.05f)
                                )
                            } else {
                                Text(
                                    text = vm.statusText,
                                    color = VtColors.Muted,
                                    fontSize = 10.5.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(0.95f)
                                )
                            }
                        }
                    }

                    // Slim Landscape Bottom Controls Row (27.dp pills)
                    Spacer(Modifier.height(3.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        if (vm.liveMode) {
                            VtPillButton(
                                text = if (vm.livePaused) "继续" else "冻结",
                                accent = true,
                                compact = true,
                                onClick = { vm.toggleLivePause() }
                            )
                            LiveTimeReadoutText(vm, fontSizeSp = 11f)
                            VtPillButton(text = "清屏", compact = true, onClick = { vm.clearLiveTrace() })
                        } else {
                            VtPillButton(
                                text = if (vm.playing) "暂停" else "播放",
                                accent = true,
                                enabled = song != null && !vm.analyzing,
                                compact = true,
                                onClick = { vm.togglePlay() }
                            )
                            TimeReadoutText(vm, fontSizeSp = 11f)
                        }
                        Row(
                            modifier = Modifier
                                .weight(1f)
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.End)
                        ) {
                            PracticeChipsRow(
                                vm = vm,
                                abLabel = if (vm.liveMode) null else abLabel,
                                compact = true,
                                showGuitarMenu = showGuitarMenu,
                                onGuitarMenu = { showGuitarMenu = it },
                                showRefMenu = showRefMenu,
                                onRefMenu = { showRefMenu = it },
                                showLyricMenu = showLyricMenu,
                                onLyricMenu = { showLyricMenu = it },
                                showSpeedMenu = showSpeedMenu,
                                onSpeedMenu = { showSpeedMenu = it },
                                showKeyMenu = showKeyMenu,
                                onKeyMenu = { showKeyMenu = it },
                                showDisplayMenu = showDisplayMenu,
                                onDisplayMenu = { showDisplayMenu = it },
                                showZoomMenu = showZoomMenu,
                                onZoomMenu = { showZoomMenu = it },
                                onOpenScaleDialog = { showScaleDialog = true },
                                onSearchRef = { showSearchRefDialog = true },
                                onImportRef = { openRefLauncher.launch("*/*") },
                                onPasteRef = { showPasteRefDialog = true },
                                onRefOffset = { showRefOffsetDialog = true },
                                onRefMetrics = { showRefMetricsDialog = true },
                                onImportLyrics = { openLrcLauncher.launch("*/*") },
                                onPasteLyrics = { showPasteLyricsDialog = true },
                                onExportEnhancedLrc = { saveEnhancedLrcLauncher.launch("${song?.name ?: "lyrics"}-逐字歌词.lrc") },
                                onExportSheet = { saveSheetLauncher.launch("${song?.name ?: "song"}-吉他和弦谱.txt") },
                                onExportDualMidi = { saveDualMidiLauncher.launch("${song?.name ?: "song"}-人声与吉他和弦.mid") }
                            )
                        }
                    }
                } else {
                    Spacer(Modifier.height(6.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        if (vm.liveMode) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                VtPillButton(
                                    text = if (vm.livePaused) "继续" else "冻结",
                                    accent = true,
                                    onClick = { vm.toggleLivePause() }
                                )
                                LiveTimeReadoutText(vm, fontSizeSp = 12.5f)
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                                VtPillButton("清屏") { vm.clearLiveTrace() }
                                VtPillButton("退出测音") { vm.exitLivePitchMode(true) }
                            }
                        } else {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                VtPillButton(
                                    text = if (vm.playing) "暂停" else "播放",
                                    accent = true,
                                    enabled = song != null && !vm.analyzing,
                                    onClick = { vm.togglePlay() }
                                )
                                TimeReadoutText(vm, fontSizeSp = 12.5f)
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                                if (vm.playlist.size > 1) {
                                    VtPillButton("下一首", enabled = !vm.analyzing) { vm.stepPlaylist(1) }
                                }
                                VtPillButton(
                                    text = abLabel,
                                    selected = vm.loopStart != null && vm.loopEnd != null,
                                    enabled = song != null && !vm.analyzing,
                                    onClick = { vm.cycleLoop() }
                                )
                            }
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        PracticeChipsRow(
                            vm = vm,
                            abLabel = null,
                            compact = false,
                            showGuitarMenu = showGuitarMenu,
                            onGuitarMenu = { showGuitarMenu = it },
                            showRefMenu = showRefMenu,
                            onRefMenu = { showRefMenu = it },
                            showLyricMenu = showLyricMenu,
                            onLyricMenu = { showLyricMenu = it },
                            showSpeedMenu = showSpeedMenu,
                            onSpeedMenu = { showSpeedMenu = it },
                            showKeyMenu = showKeyMenu,
                            onKeyMenu = { showKeyMenu = it },
                            showDisplayMenu = showDisplayMenu,
                            onDisplayMenu = { showDisplayMenu = it },
                            showZoomMenu = showZoomMenu,
                            onZoomMenu = { showZoomMenu = it },
                            onOpenScaleDialog = { showScaleDialog = true },
                            onSearchRef = { showSearchRefDialog = true },
                            onImportRef = { openRefLauncher.launch("*/*") },
                            onPasteRef = { showPasteRefDialog = true },
                            onRefOffset = { showRefOffsetDialog = true },
                            onRefMetrics = { showRefMetricsDialog = true },
                            onImportLyrics = { openLrcLauncher.launch("*/*") },
                            onPasteLyrics = { showPasteLyricsDialog = true },
                            onExportEnhancedLrc = { saveEnhancedLrcLauncher.launch("${song?.name ?: "lyrics"}-逐字歌词.lrc") },
                            onExportSheet = { saveSheetLauncher.launch("${song?.name ?: "song"}-吉他和弦谱.txt") },
                            onExportDualMidi = { saveDualMidiLauncher.launch("${song?.name ?: "song"}-人声与吉他和弦.mid") }
                        )
                    }

                    // Portrait Progress / Status Footer
                    Spacer(Modifier.height(5.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        if (vm.analyzing) {
                            LinearProgressIndicator(
                                progress = { vm.progressPercent / 100f },
                                modifier = Modifier.weight(1f).height(6.dp).clip(RoundedCornerShape(3.dp)),
                                color = VtColors.Mint,
                                trackColor = VtColors.Surface
                            )
                            VtPillButton(text = "取消", onClick = { vm.cancelAnalysis() })
                        } else {
                            Text(
                                text = vm.statusText,
                                color = VtColors.Muted,
                                fontSize = 11.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }
                }
            }

            // Portrait Overlay Bottom Playlist Drawer
            if (!isLandscape && vm.showPlaylist) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color(0x99060B10))
                        .clickable { vm.closePlaylist() },
                    contentAlignment = Alignment.BottomCenter
                ) {
                    PlaylistCard(
                        vm = vm,
                        onAddClick = { openSongsLauncher.launch(audioMimeFilter) },
                        onClearCacheClick = { showClearCacheDialog = true },
                        onClose = { vm.closePlaylist() },
                        modifier = Modifier
                            .fillMaxWidth()
                            .fillMaxHeight(0.58f)
                            .clickable(enabled = false) {}
                    )
                }
            }
        }
    }
}

@Composable
private fun PlaylistCard(
    vm: VocalTraceViewModel,
    onAddClick: () -> Unit,
    onClearCacheClick: () -> Unit,
    onClose: (() -> Unit)?,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(12.dp),
        color = Color(0xFF152635),
        border = BorderStroke(1.dp, VtColors.Border)
    ) {
        Column(modifier = Modifier.fillMaxSize().padding(10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "播放列表 (${vm.playlist.size})",
                    color = VtColors.Ink,
                    fontWeight = FontWeight.Bold,
                    fontSize = 14.sp
                )
                Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    VtPillButton("+添加", selected = true, onClick = onAddClick)
                    VtPillButton("清空", enabled = vm.playlist.isNotEmpty()) { vm.clearPlaylist() }
                    if (onClose != null) {
                        VtPillButton("收起", onClick = onClose)
                    }
                }
            }

            Spacer(Modifier.height(6.dp))
            HorizontalDivider(color = VtColors.Border)
            Spacer(Modifier.height(4.dp))

            if (vm.playlist.isEmpty()) {
                Box(modifier = Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    Text(
                        text = "点击「+添加」一次多选歌曲\n播放中可后台排队预分析",
                        color = VtColors.Muted,
                        fontSize = 12.sp,
                        lineHeight = 18.sp
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    itemsIndexed(vm.playlist) { idx, item ->
                        val active = idx == vm.activePlaylistIndex
                        val bg = if (active) Color(0xFF284A4E) else Color(0xFF1A2D3D)
                        val border = if (active) VtColors.Mint else Color.Transparent
                        Surface(
                            shape = RoundedCornerShape(7.dp),
                            color = bg,
                            border = BorderStroke(1.dp, border),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { vm.activatePlaylistItem(idx) }
                        ) {
                            Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = if (active) "▶" else String.format("%02d", idx + 1),
                                        color = if (active) VtColors.Gold else VtColors.Muted,
                                        fontFamily = FontFamily.Monospace,
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 11.sp,
                                        modifier = Modifier.width(22.dp)
                                    )
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = item.name,
                                            color = if (active) VtColors.Gold else VtColors.Ink,
                                            fontWeight = FontWeight.SemiBold,
                                            fontSize = 12.5.sp,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        val (subTxt, subCol) = when (item.state) {
                                            PlaylistItemState.Ready -> (item.metaInfo.ifEmpty { "就绪 · 秒开" }) to VtColors.Mint
                                            PlaylistItemState.Analyzing -> "后台分析中 ${item.progress}%" to VtColors.Gold
                                            PlaylistItemState.Failed -> "分析失败（点此重试）" to VtColors.Coral
                                            PlaylistItemState.Queued -> (if (item.separate) "排队等待后台分析" else "干声 · 待分析") to VtColors.Muted
                                        }
                                        Text(subTxt, color = subCol, fontSize = 10.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                    Text(
                                        text = "×",
                                        color = VtColors.Muted,
                                        fontSize = 16.sp,
                                        fontWeight = FontWeight.Bold,
                                        modifier = Modifier
                                            .clickable { vm.removePlaylistItem(idx) }
                                            .padding(horizontal = 6.dp, vertical = 2.dp)
                                    )
                                }
                                if (item.state == PlaylistItemState.Analyzing && item.progress > 0) {
                                    Spacer(Modifier.height(3.dp))
                                    LinearProgressIndicator(
                                        progress = { item.progress / 100f },
                                        modifier = Modifier.fillMaxWidth().height(2.5.dp).clip(RoundedCornerShape(2.dp)),
                                        color = VtColors.Gold,
                                        trackColor = VtColors.Page
                                    )
                                }
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.height(6.dp))
            HorizontalDivider(color = VtColors.Border)
            Spacer(Modifier.height(6.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(5.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                VtPillButton("上一首", enabled = vm.playlist.isNotEmpty()) { vm.stepPlaylist(-1) }
                VtPillButton("下一首", enabled = vm.playlist.isNotEmpty()) { vm.stepPlaylist(1) }
                Spacer(Modifier.weight(1f))
                VtPillButton(
                    text = vm.orderMode.label(),
                    selected = vm.orderMode != com.vocaltrace.android.engine.PlayOrderMode.Sequential,
                    onClick = { vm.toggleOrderMode() }
                )
            }
            Spacer(Modifier.height(6.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(vm.cacheSizeLabel, color = VtColors.Muted, fontSize = 11.sp)
                VtPillButton("清理缓存", onClick = onClearCacheClick)
            }
        }
    }
}

@Composable
private fun TrackSwitcher(vm: VocalTraceViewModel, compact: Boolean = false) {
    val s = vm.song
    val avail = s != null && !vm.analyzing
    Row(horizontalArrangement = Arrangement.spacedBy(if (compact) 3.dp else 4.dp)) {
        VtPillButton("原曲", selected = avail && vm.trackMode == 0, enabled = avail, compact = compact) { vm.switchTrack(0) }
        VtPillButton("人声", selected = avail && vm.trackMode == 1, enabled = avail && s?.isolated == true, compact = compact) { vm.switchTrack(1) }
        VtPillButton("伴奏", selected = avail && vm.trackMode == 2, enabled = avail && s?.isolated == true, compact = compact) { vm.switchTrack(2) }
    }
}

@Composable
private fun TimeReadoutText(vm: VocalTraceViewModel, fontSizeSp: Float) {
    val label by remember(vm) {
        derivedStateOf {
            "${formatTime(vm.position, false)} / ${formatTime(vm.song?.map?.duration ?: 0.0, false)}"
        }
    }
    Text(
        text = label,
        color = VtColors.Ink,
        fontFamily = FontFamily.Monospace,
        fontSize = fontSizeSp.sp,
        maxLines = 1
    )
}

@Composable
private fun InlineLandscapePitchBadge(vm: VocalTraceViewModel) {
    val refMidi by remember(vm) {
        derivedStateOf {
            val raw = vm.song?.map?.at(vm.position) ?: Float.NaN
            if (raw.isNaN()) -1 else (raw + vm.transpose).roundToInt()
        }
    }
    val userInfo by remember(vm) {
        derivedStateOf {
            if (!vm.micActive) Triple("", VtColors.Muted, false) else {
                val u = vm.liveUserMidi
                val raw = vm.song?.map?.at(vm.position) ?: Float.NaN
                val refPitch = if (raw.isNaN()) Float.NaN else raw + vm.transpose
                if (u.isNaN()) Triple("我:—", VtColors.Muted, true) else {
                    val m = u.roundToInt()
                    val n = if (vm.showJianpu) PitchMap.jianpu(m, vm.keyRoot) else PitchMap.name(m)
                    if (!refPitch.isNaN()) {
                        val cents = ((u - refPitch) * 100f).roundToInt()
                        when {
                            abs(cents) <= 35 -> Triple("我:$n✓", VtColors.Mint, true)
                            cents > 0 -> Triple("我:$n+${cents}¢", VtColors.Coral, true)
                            else -> Triple("我:$n${cents}¢", VtColors.Coral, true)
                        }
                    } else Triple("我:$n", VtColors.Sky, true)
                }
            }
        }
    }
    val scoreVal by remember(vm) {
        derivedStateOf {
            val unused = vm.traceVersion
            val sess = vm.session
            if (unused >= 0 && sess != null && sess.hasScore) sess.score else -1
        }
    }
    val refLabel = if (refMidi < 0) "—" else if (vm.showJianpu) PitchMap.jianpu(refMidi, vm.keyRoot) else PitchMap.name(refMidi)
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("原唱 $refLabel", color = VtColors.Gold, fontWeight = FontWeight.Bold, fontSize = 11.5.sp, maxLines = 1)
        if (userInfo.third) {
            Text(userInfo.first, color = userInfo.second, fontWeight = FontWeight.Bold, fontSize = 11.5.sp, maxLines = 1)
        }
        if (scoreVal >= 0) {
            val scCol = if (scoreVal >= 80) VtColors.Mint else if (scoreVal >= 60) VtColors.Gold else VtColors.Coral
            Text("${scoreVal}分", color = scCol, fontWeight = FontWeight.Bold, fontSize = 11.sp, maxLines = 1)
        }
    }
}

@Composable
private fun KaraokeLyricLineView(
    vm: VocalTraceViewModel,
    showNextLine: Boolean,
    modifier: Modifier = Modifier
) {
    val lrc = vm.lyrics ?: return
    if (lrc.lines.isEmpty()) return
    // Recompose ONLY when active line index or active syllable state changes!
    val lyricKey by remember(lrc, vm) {
        derivedStateOf {
            val pos = vm.position
            val (curLine, nextLine, lineIdx) = lrc.getAtWithIndex(pos)
            val lineSylls = if (lineIdx in lrc.lines.indices) lrc.lines[lineIdx].syllables else emptyList()
            var syllState = -1
            for (k in lineSylls.indices) {
                val sy = lineSylls[k]
                if (pos >= sy.start && pos < sy.end) { syllState = k * 2; break }
                if (pos >= sy.end) syllState = k * 2 + 1
            }
            listOf(lineIdx, syllState, curLine, nextLine)
        }
    }
    val lineIdx = lyricKey[0] as Int
    val syllState = lyricKey[1] as Int
    val curLine = lyricKey[2] as String
    val nextLine = lyricKey[3] as String
    val lineSylls = if (lineIdx in lrc.lines.indices) lrc.lines[lineIdx].syllables else emptyList()
    val fontSize = if (showNextLine) 13.5.sp else 12.sp

    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        if (lineSylls.isNotEmpty()) {
            val styled = buildAnnotatedString {
                for (k in lineSylls.indices) {
                    val sy = lineSylls[k]
                    if (k > 0 && sy.text.isNotEmpty() &&
                        LyricTokenizer.isLatinLetter(sy.text.first()) &&
                        lineSylls[k - 1].text.isNotEmpty() &&
                        LyricTokenizer.isLatinLetter(lineSylls[k - 1].text.last())
                    ) {
                        append(' ')
                    }
                    val col = when {
                        syllState == k * 2 -> VtColors.Gold
                        syllState > k * 2 -> VtColors.Mint
                        else -> VtColors.Ink
                    }
                    withStyle(SpanStyle(color = col, fontWeight = FontWeight.Bold)) {
                        append(sy.text)
                    }
                }
            }
            Text(
                text = styled,
                fontSize = fontSize,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        } else {
            Text(
                text = if (curLine.isNotEmpty()) curLine else if (nextLine.isNotEmpty()) "♪ $nextLine" else "♪",
                color = VtColors.Ink,
                fontWeight = FontWeight.Bold,
                fontSize = fontSize,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        if (showNextLine && curLine.isNotEmpty() && nextLine.isNotEmpty()) {
            Text(
                text = nextLine,
                color = VtColors.Muted,
                fontSize = 11.5.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun PitchReadoutStrip(vm: VocalTraceViewModel) {
    val refBucket by remember(vm) {
        derivedStateOf {
            val raw = vm.song?.map?.at(vm.position) ?: Float.NaN
            if (raw.isNaN()) Int.MIN_VALUE else ((raw + vm.transpose) * 10f).roundToInt()
        }
    }
    val userInfo by remember(vm) {
        derivedStateOf {
            if (!vm.micActive) Triple("", VtColors.Muted, false) else {
                val u = vm.liveUserMidi
                val raw = vm.song?.map?.at(vm.position) ?: Float.NaN
                val refPitch = if (raw.isNaN()) Float.NaN else raw + vm.transpose
                if (u.isNaN()) Triple("我: —", VtColors.Muted, true) else {
                    val m = u.roundToInt()
                    val n = if (vm.showJianpu) PitchMap.jianpu(m, vm.keyRoot) else PitchMap.name(m)
                    if (!refPitch.isNaN()) {
                        val cents = ((u - refPitch) * 100f).roundToInt()
                        when {
                            abs(cents) <= 35 -> Triple("我: $n 准确", VtColors.Mint, true)
                            cents > 0 -> Triple("我: $n +${cents}¢", VtColors.Coral, true)
                            else -> Triple("我: $n ${cents}¢", VtColors.Coral, true)
                        }
                    } else Triple("我: $n", VtColors.Sky, true)
                }
            }
        }
    }
    val scoreVal by remember(vm) {
        derivedStateOf {
            val unused = vm.traceVersion
            val sess = vm.session
            if (unused >= 0 && sess != null && sess.hasScore) sess.score else -1
        }
    }
    val refPitch = if (refBucket == Int.MIN_VALUE) Float.NaN else refBucket / 10f
    val refLabel = if (refPitch.isNaN()) "—" else {
        val m = refPitch.roundToInt()
        if (vm.showJianpu) PitchMap.jianpu(m, vm.keyRoot) else PitchMap.name(m)
    }
    val hzLabel = if (refPitch.isNaN()) "" else String.format("%.1f Hz", PitchMap.hz(refPitch.toDouble()))

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("原唱 $refLabel", color = VtColors.Gold, fontWeight = FontWeight.Bold, fontSize = 14.sp)
            if (hzLabel.isNotEmpty()) {
                Text(hzLabel, color = VtColors.Muted, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
            }
        }

        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (userInfo.third) {
                Text(userInfo.first, color = userInfo.second, fontWeight = FontWeight.Bold, fontSize = 13.sp)
            }
            if (scoreVal >= 0) {
                val scCol = if (scoreVal >= 80) VtColors.Mint else if (scoreVal >= 60) VtColors.Gold else VtColors.Coral
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = scCol.copy(alpha = 0.16f),
                    border = BorderStroke(1.dp, scCol)
                ) {
                    Text(
                        text = "$scoreVal 分",
                        color = scCol,
                        fontWeight = FontWeight.Bold,
                        fontSize = 12.sp,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun PracticeChipsRow(
    vm: VocalTraceViewModel,
    abLabel: String?,
    compact: Boolean = false,
    showGuitarMenu: Boolean,
    onGuitarMenu: (Boolean) -> Unit,
    showRefMenu: Boolean,
    onRefMenu: (Boolean) -> Unit,
    showLyricMenu: Boolean,
    onLyricMenu: (Boolean) -> Unit,
    showSpeedMenu: Boolean,
    onSpeedMenu: (Boolean) -> Unit,
    showKeyMenu: Boolean,
    onKeyMenu: (Boolean) -> Unit,
    showDisplayMenu: Boolean,
    onDisplayMenu: (Boolean) -> Unit,
    showZoomMenu: Boolean,
    onZoomMenu: (Boolean) -> Unit,
    onOpenScaleDialog: () -> Unit,
    onSearchRef: () -> Unit,
    onImportRef: () -> Unit,
    onPasteRef: () -> Unit,
    onRefOffset: () -> Unit,
    onRefMetrics: () -> Unit,
    onImportLyrics: () -> Unit,
    onPasteLyrics: () -> Unit,
    onExportEnhancedLrc: () -> Unit,
    onExportSheet: () -> Unit,
    onExportDualMidi: () -> Unit
) {
    val avail = vm.song != null && !vm.analyzing && !vm.liveMode
    val hasRef = vm.song?.reference != null
    val hasLyrics = vm.lyrics != null && vm.lyrics!!.lines.isNotEmpty()
    val hasSyllables = vm.lyrics?.hasSyllables == true

    val scaleStr = if (vm.scaleGuide == ScaleGuide.Off) "音阶 ▾" else "${vm.scaleGuide.shortTag(vm.scaleRoot)} ▾"
    VtPillButton(
        text = scaleStr,
        selected = vm.scaleGuide != ScaleGuide.Off,
        enabled = !vm.analyzing,
        compact = compact,
        onClick = onOpenScaleDialog
    )

    if (abLabel != null) {
        VtPillButton(
            text = abLabel,
            selected = vm.loopStart != null && vm.loopEnd != null,
            enabled = avail,
            compact = compact,
            onClick = { vm.cycleLoop() }
        )
    }

    Box {
        val gStr = if (vm.guitarCapo > 0) "Capo${vm.guitarCapo} ▾" else "吉他 ▾"
        VtPillButton(gStr, selected = vm.guitarCapo > 0, enabled = avail, compact = compact) { onGuitarMenu(true) }
        DropdownMenu(expanded = showGuitarMenu, onDismissRequest = { onGuitarMenu(false) }) {
            DropdownMenuItem(
                text = { Text("导入吉他谱 / 标准对照谱 (.lab/.txt/.mid/.mxl)") },
                onClick = { onGuitarMenu(false); onImportRef() }
            )
            DropdownMenuItem(
                text = { Text("粘贴吉他和弦谱 / ChordPro") },
                onClick = { onGuitarMenu(false); onPasteRef() }
            )
            HorizontalDivider()
            DropdownMenuItem(
                text = { Text(if (vm.showChords) "✓ 显示顶部吉他和弦轨" else "显示顶部吉他和弦轨") },
                onClick = { onGuitarMenu(false); vm.toggleChords() }
            )
            DropdownMenuItem(
                text = { Text(if (vm.showFretboard) "✓ 显示实时六线指法图" else "显示实时六线指法图") },
                onClick = { onGuitarMenu(false); vm.toggleFretboard() }
            )
            val rhythmInfo = vm.song?.rhythm?.let { r ->
                if (r.bpm > 0.0) " (${r.bpm.roundToInt()} BPM · ${r.strums.size}扫弦)" else ""
            } ?: ""
            DropdownMenuItem(
                text = { Text((if (vm.showRhythm) "✓ " else "") + "显示拍点与扫弦方向$rhythmInfo") },
                onClick = { onGuitarMenu(false); vm.toggleRhythm() }
            )
            HorizontalDivider()
            val rec = vm.song?.chords?.recommendCapo(vm.transpose) ?: 0
            DropdownMenuItem(
                text = { Text(if (rec == 0) "智能推荐：免夹 (Capo 0)" else "智能推荐：夹 Capo $rec 品") },
                onClick = { onGuitarMenu(false); vm.applyRecommendedCapo() }
            )
            for (c in 0..7) {
                DropdownMenuItem(
                    text = { Text((if (vm.guitarCapo == c) "✓ " else "") + if (c == 0) "免夹 (Capo 0)" else "Capo $c 品") },
                    onClick = { onGuitarMenu(false); vm.setCapo(c) }
                )
            }
            HorizontalDivider()
            DropdownMenuItem(
                text = { Text("导出吉他和弦伴奏谱 (.txt)") },
                onClick = { onGuitarMenu(false); onExportSheet() }
            )
            DropdownMenuItem(
                text = { Text("导出人声+吉他双轨 MIDI") },
                onClick = { onGuitarMenu(false); onExportDualMidi() }
            )
        }
    }

    Box {
        VtPillButton(
            text = if (hasRef) "对照● ▾" else "对照 ▾",
            selected = hasRef && vm.showReference,
            enabled = avail,
            compact = compact,
            onClick = { onRefMenu(true) }
        )
        DropdownMenu(expanded = showRefMenu, onDismissRequest = { onRefMenu(false) }) {
            DropdownMenuItem(
                text = { Text("在线搜索原谱 (6 大曲谱站)") },
                onClick = { onRefMenu(false); onSearchRef() }
            )
            DropdownMenuItem(
                text = { Text("导入对照谱 (.mid/.mxl/.xml/.lab/.txt)") },
                onClick = { onRefMenu(false); onImportRef() }
            )
            DropdownMenuItem(
                text = { Text("粘贴文本和弦谱 / ChordPro") },
                onClick = { onRefMenu(false); onPasteRef() }
            )
            if (hasRef) {
                HorizontalDivider()
                DropdownMenuItem(
                    text = { Text(if (vm.showReference) "✓ 显示对照谱叠加层" else "显示对照谱叠加层") },
                    onClick = { onRefMenu(false); vm.toggleReference() }
                )
                DropdownMenuItem(
                    text = { Text("对照时间偏移微调 / 自动对齐") },
                    onClick = { onRefMenu(false); onRefOffset() }
                )
                DropdownMenuItem(
                    text = { Text("查看 AI 与对照谱匹配统计") },
                    onClick = { onRefMenu(false); onRefMetrics() }
                )
                DropdownMenuItem(
                    text = { Text("清除标准对照谱", color = VtColors.Coral) },
                    onClick = { onRefMenu(false); vm.clearReference() }
                )
            }
        }
    }

    Box {
        VtPillButton(
            text = if (hasSyllables) "歌词● ▾" else "歌词 ▾",
            selected = hasSyllables && vm.showNoteLyrics,
            enabled = avail,
            compact = compact,
            onClick = { onLyricMenu(true) }
        )
        DropdownMenu(expanded = showLyricMenu, onDismissRequest = { onLyricMenu(false) }) {
            DropdownMenuItem(
                text = { Text("导入歌词文件 (.lrc / .ass / .txt)") },
                onClick = { onLyricMenu(false); onImportLyrics() }
            )
            DropdownMenuItem(
                text = { Text("粘贴歌词文本（支持纯文本/假名注音）") },
                onClick = { onLyricMenu(false); onPasteLyrics() }
            )
            HorizontalDivider()
            DropdownMenuItem(
                text = { Text("AI 语音精准逐字对齐 (SenseVoice)") },
                enabled = hasLyrics && vm.senseVoiceAvailable,
                onClick = { onLyricMenu(false); vm.runNeuralLyricAlignment("auto") }
            )
            DropdownMenuItem(
                text = { Text("快速声学逐字对齐 (音符 DP)") },
                enabled = hasLyrics,
                onClick = { onLyricMenu(false); vm.runAcousticLyricAlignment() }
            )
            DropdownMenuItem(
                text = { Text("AI 自动听写歌词 (自动识别语种)") },
                enabled = vm.senseVoiceAvailable,
                onClick = { onLyricMenu(false); vm.runAutoTranscribeLyrics("auto") }
            )
            DropdownMenuItem(
                text = { Text("AI 自动听写 · 指定日语 / 中文 / 英语") },
                enabled = false,
                onClick = {}
            )
            DropdownMenuItem(
                text = { Text("   └ 听写日语歌词 (ja)") },
                enabled = vm.senseVoiceAvailable,
                onClick = { onLyricMenu(false); vm.runAutoTranscribeLyrics("ja") }
            )
            DropdownMenuItem(
                text = { Text("   └ 听写中文歌词 (zh)") },
                enabled = vm.senseVoiceAvailable,
                onClick = { onLyricMenu(false); vm.runAutoTranscribeLyrics("zh") }
            )
            DropdownMenuItem(
                text = { Text("   └ 听写英语歌词 (en)") },
                enabled = vm.senseVoiceAvailable,
                onClick = { onLyricMenu(false); vm.runAutoTranscribeLyrics("en") }
            )
            if (hasLyrics) {
                HorizontalDivider()
                DropdownMenuItem(
                    text = { Text(if (vm.showNoteLyrics) "✓ 谱面音符上方显示逐字歌词" else "谱面音符上方显示逐字歌词") },
                    onClick = { onLyricMenu(false); vm.toggleNoteLyrics() }
                )
                DropdownMenuItem(
                    text = { Text("歌词整体提前 0.10 秒") },
                    onClick = { onLyricMenu(false); vm.shiftLyricsOffset(-0.10) }
                )
                DropdownMenuItem(
                    text = { Text("歌词整体延后 0.10 秒") },
                    onClick = { onLyricMenu(false); vm.shiftLyricsOffset(0.10) }
                )
                DropdownMenuItem(
                    text = { Text("导出逐字增强 LRC (.lrc)") },
                    enabled = hasSyllables,
                    onClick = { onLyricMenu(false); onExportEnhancedLrc() }
                )
                DropdownMenuItem(
                    text = { Text("清除当前歌词", color = VtColors.Coral) },
                    onClick = { onLyricMenu(false); vm.clearLyrics() }
                )
            }
        }
    }

    Box {
        val spStr = if (abs(vm.speed - 1.0) < 0.001) "1.0x ▾" else "${vm.speed}x ▾"
        VtPillButton(spStr, selected = abs(vm.speed - 1.0) > 0.001, enabled = avail, compact = compact) { onSpeedMenu(true) }
        DropdownMenu(expanded = showSpeedMenu, onDismissRequest = { onSpeedMenu(false) }) {
            listOf(0.6, 0.75, 0.85, 1.0, 1.15, 1.25).forEach { r ->
                DropdownMenuItem(
                    text = { Text("${r}x 速度") },
                    onClick = { onSpeedMenu(false); vm.updateSpeed(r) }
                )
            }
        }
    }

    Box {
        val kStr = when {
            vm.transpose == 0 -> "原调 ▾"
            vm.transpose > 0 -> "+${vm.transpose}半音 ▾"
            else -> "${vm.transpose}半音 ▾"
        }
        VtPillButton(kStr, selected = vm.transpose != 0, enabled = avail, compact = compact) { onKeyMenu(true) }
        DropdownMenu(expanded = showKeyMenu, onDismissRequest = { onKeyMenu(false) }) {
            for (st in 6 downTo -6) {
                val lbl = if (st == 0) "原调 (0)" else if (st > 0) "升 $st 半音 (+$st)" else "降 ${-st} 半音 ($st)"
                DropdownMenuItem(
                    text = { Text(lbl) },
                    onClick = { onKeyMenu(false); vm.updateTranspose(st) }
                )
            }
        }
    }

    Box {
        val dStr = if (vm.showJianpu) "1=${KEY_NAMES[vm.keyRoot]} ▾" else "音名 ▾"
        VtPillButton(dStr, selected = vm.showJianpu, compact = compact) { onDisplayMenu(true) }
        DropdownMenu(expanded = showDisplayMenu, onDismissRequest = { onDisplayMenu(false) }) {
            DropdownMenuItem(
                text = { Text("音名显示 (C4 / D4)") },
                onClick = { onDisplayMenu(false); vm.setDisplayMode(false) }
            )
            KEY_NAMES.forEachIndexed { idx, keyName ->
                DropdownMenuItem(
                    text = { Text("简谱 1 = $keyName") },
                    onClick = { onDisplayMenu(false); vm.setDisplayMode(true, idx) }
                )
            }
            HorizontalDivider()
            DropdownMenuItem(
                text = { Text(if (vm.showPianoKeys) "隐藏左侧钢琴键" else "显示左侧钢琴键") },
                onClick = { onDisplayMenu(false); vm.togglePianoKeys() }
            )
            DropdownMenuItem(
                text = { Text("清除跟唱轨迹") },
                onClick = { onDisplayMenu(false); vm.clearUserTrace() }
            )
        }
    }

    Box {
        VtPillButton("${vm.windowSeconds.toInt()}秒 ▾", enabled = vm.liveMode || avail, compact = compact) { onZoomMenu(true) }
        DropdownMenu(expanded = showZoomMenu, onDismissRequest = { onZoomMenu(false) }) {
            listOf(4.0, 8.0, 16.0).forEach { w ->
                DropdownMenuItem(
                    text = { Text("视窗 ${w.toInt()} 秒") },
                    onClick = { onZoomMenu(false); vm.updateWindow(w) }
                )
            }
        }
    }
}

@Composable
private fun LiveTimeReadoutText(vm: VocalTraceViewModel, fontSizeSp: Float) {
    val label by remember(vm) {
        derivedStateOf { formatTime(vm.liveSeconds, true) }
    }
    Text(
        text = label,
        color = VtColors.Ink,
        fontFamily = FontFamily.Monospace,
        fontSize = fontSizeSp.sp,
        maxLines = 1
    )
}

@Composable
private fun LiveSeekSlider(vm: VocalTraceViewModel, modifier: Modifier = Modifier) {
    val minSec = vm.liveOrigin.toFloat()
    val maxSec = vm.liveDuration.toFloat().coerceAtLeast(minSec + 0.1f)
    val curSec by remember(vm) {
        derivedStateOf { vm.liveSeconds.toFloat().coerceIn(minSec, maxSec) }
    }
    Slider(
        value = curSec,
        onValueChange = { vm.seekLive(it.toDouble()) },
        valueRange = minSec..maxSec,
        colors = SliderDefaults.colors(
            thumbColor = VtColors.Mint,
            activeTrackColor = VtColors.Mint,
            inactiveTrackColor = VtColors.Border
        ),
        modifier = modifier
    )
}

@Composable
private fun LiveTunerStrip(vm: VocalTraceViewModel, onScaleClick: () -> Unit) {
    if (vm.liveSource == LiveInputSource.Dual) {
        val dual by remember(vm) {
            derivedStateOf {
                val u = vm.liveUserMidi
                val r = vm.liveRefMidi
                val uVoiced = !u.isNaN()
                val rVoiced = !r.isNaN()
                val refNote = if (!rVoiced) "—" else {
                    val nearest = r.roundToInt()
                    if (vm.showJianpu) PitchMap.jianpu(nearest, vm.keyRoot) else PitchMap.name(nearest)
                }
                val micNote: String
                val micCol: Color
                val badgeTxt: String
                val badgeCol: Color
                if (uVoiced && rVoiced) {
                    val uEval = vm.scaleGuide.evaluatePitch(u, vm.scaleRoot)
                    micNote = if (vm.showJianpu) PitchMap.jianpu(uEval.nearestMidi, vm.keyRoot) else PitchMap.name(uEval.nearestMidi)
                    val diff = PitchSession.pitchDeltaCents(u, r, vm.dualOctaveEquivalent)
                    val dInt = diff.roundToInt()
                    val ok = abs(diff) <= PitchSession.IN_TUNE_CENTS
                    micCol = if (ok) VtColors.Mint else VtColors.Coral
                    badgeCol = micCol
                    badgeTxt = formatDualDelta(dInt, compact = false)
                } else if (uVoiced) {
                    val ev = vm.scaleGuide.evaluatePitch(u, vm.scaleRoot)
                    val ac = abs(ev.cents)
                    micNote = if (vm.showJianpu) PitchMap.jianpu(ev.nearestMidi, vm.keyRoot) else PitchMap.name(ev.nearestMidi)
                    micCol = when {
                        !ev.inScale || ac > 40.0 -> VtColors.Coral
                        ac <= 25.0 -> VtColors.Mint
                        else -> VtColors.Sky
                    }
                    val cInt = ev.cents.roundToInt()
                    badgeCol = micCol
                    badgeTxt = if (!ev.inScale) "调外" else if (abs(cInt) <= 10) "准确" else if (cInt > 0) "+${cInt}¢" else "${cInt}¢"
                } else {
                    micNote = "—"
                    micCol = VtColors.Muted
                    badgeCol = if (rVoiced) VtColors.Gold else VtColors.Muted
                    badgeTxt = if (rVoiced) "等待跟唱" else "等待发声"
                }
                val score = vm.liveDualScore
                Pair(Pair(refNote, micNote), Triple(micCol, badgeTxt to badgeCol, score))
            }
        }
        Surface(
            shape = RoundedCornerShape(10.dp),
            color = VtColors.Surface,
            border = BorderStroke(1.dp, VtColors.Border),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 7.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Column {
                            Text("◆ 内录(金带)", color = VtColors.Gold, fontSize = 9.5.sp, fontWeight = FontWeight.SemiBold)
                            Text(dual.first.first, color = VtColors.Gold, fontWeight = FontWeight.ExtraBold, fontSize = 18.sp)
                        }
                        Column {
                            Text("● 麦克风(细线)", color = VtColors.Mint, fontSize = 9.5.sp, fontWeight = FontWeight.SemiBold)
                            Text(dual.first.second, color = dual.second.first, fontWeight = FontWeight.ExtraBold, fontSize = 18.sp)
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        if (dual.second.third >= 0) {
                            val sc = dual.second.third
                            val scCol = when {
                                sc >= 80 -> VtColors.Mint
                                sc >= 60 -> VtColors.Gold
                                else -> VtColors.Coral
                            }
                            Surface(
                                shape = RoundedCornerShape(6.dp),
                                color = scCol.copy(alpha = 0.16f),
                                border = BorderStroke(1.dp, scCol.copy(alpha = 0.65f))
                            ) {
                                Text(
                                    text = "${sc}分",
                                    color = scCol,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 11.sp,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                )
                            }
                        }
                        Surface(
                            shape = RoundedCornerShape(6.dp),
                            color = dual.second.second.second.copy(alpha = 0.16f),
                            border = BorderStroke(1.dp, dual.second.second.second.copy(alpha = 0.65f))
                        ) {
                            Text(
                                text = dual.second.second.first,
                                color = dual.second.second.second,
                                fontWeight = FontWeight.Bold,
                                fontSize = 11.sp,
                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                            )
                        }
                        VtPillButton(
                            text = if (vm.scaleGuide == ScaleGuide.Off) "音阶 ▾" else "${vm.scaleGuide.shortTag(vm.scaleRoot)} ▾",
                            selected = vm.scaleGuide != ScaleGuide.Off,
                            compact = true,
                            onClick = onScaleClick
                        )
                    }
                }
                Spacer(Modifier.height(5.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text("-50¢", color = VtColors.Muted, fontFamily = FontFamily.Monospace, fontSize = 9.5.sp)
                    LiveCentGaugeBar(
                        liveUserMidiProvider = { vm.liveUserMidi },
                        scaleGuide = vm.scaleGuide,
                        scaleRoot = vm.scaleRoot,
                        liveDualMode = true,
                        liveDualOctaveEquiv = vm.dualOctaveEquivalent,
                        liveRefMidiProvider = { vm.liveRefMidi },
                        modifier = Modifier.weight(1f).height(14.dp)
                    )
                    Text("+50¢", color = VtColors.Muted, fontFamily = FontFamily.Monospace, fontSize = 9.5.sp)
                }
                Spacer(Modifier.height(3.dp))
                Text(
                    text = when {
                        vm.livePaused -> "❚❚ 已冻结回看"
                        vm.dualOctaveEquivalent -> "八度等效已开启 · 建议戴耳机防串音 · 金带=内录 · 细线=麦克风"
                        else -> "建议戴耳机防串音 · 内录=金色宽带/菱形 ◇ · 麦克风=青/红细线/圆点 ●"
                    },
                    color = if (vm.livePaused) VtColors.Gold else VtColors.Muted,
                    fontSize = 9.5.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        return
    }
    val info by remember(vm) {
        derivedStateOf {
            val u = vm.liveUserMidi
            if (u.isNaN()) Triple("—", "", Triple("等待发声", VtColors.Muted, false))
            else {
                val ev = vm.scaleGuide.evaluatePitch(u, vm.scaleRoot)
                val ac = abs(ev.cents)
                val note = if (vm.showJianpu) PitchMap.jianpu(ev.nearestMidi, vm.keyRoot) else PitchMap.name(ev.nearestMidi)
                val hz = String.format("%.1f Hz", PitchMap.hz(u.toDouble()))
                val cInt = ev.cents.roundToInt()
                val (txt, col) = when {
                    !ev.inScale -> "调外" to VtColors.Coral
                    abs(cInt) <= 10 -> "准确" to VtColors.Mint
                    ac <= 25.0 -> (if (cInt > 0) "+${cInt}¢" else "${cInt}¢") to VtColors.Mint
                    ac <= 40.0 -> (if (cInt > 0) "+${cInt}¢" else "${cInt}¢") to VtColors.Gold
                    else -> (if (cInt > 0) "+${cInt}¢" else "${cInt}¢") to VtColors.Coral
                }
                Triple(note, hz, Triple(txt, col, true))
            }
        }
    }
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = VtColors.Surface,
        border = BorderStroke(1.dp, VtColors.Border),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 7.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = info.first,
                        color = info.third.second,
                        fontWeight = FontWeight.ExtraBold,
                        fontSize = 24.sp
                    )
                    Column {
                        Text(
                            text = when {
                                info.second.isNotEmpty() -> info.second
                                vm.liveSource == LiveInputSource.SystemLoopback && vm.loopbackVocalFocus -> "快速人声分离 + YIN"
                                else -> "纯 YIN 极低延迟"
                            },
                            color = VtColors.Muted,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp
                        )
                        Text(
                            text = when {
                                vm.livePaused -> "❚❚ 已冻结回看"
                                vm.liveSource == LiveInputSource.SystemLoopback ->
                                    if (vm.loopbackVocalFocus) "● 手机内录监测中 · 快速人声分离" else "● 手机内录监测中 · 原始混音"
                                else -> "● 麦克风实时监测中"
                            },
                            color = if (vm.livePaused) VtColors.Gold else VtColors.Mint,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 10.5.sp
                        )
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = info.third.second.copy(alpha = 0.16f),
                        border = BorderStroke(1.dp, info.third.second.copy(alpha = 0.65f))
                    ) {
                        Text(
                            text = info.third.first,
                            color = info.third.second,
                            fontWeight = FontWeight.Bold,
                            fontSize = 12.sp,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                        )
                    }
                    VtPillButton(
                        text = if (vm.scaleGuide == ScaleGuide.Off) "音阶 ▾" else "${vm.scaleGuide.shortTag(vm.scaleRoot)} ▾",
                        selected = vm.scaleGuide != ScaleGuide.Off,
                        compact = true,
                        onClick = onScaleClick
                    )
                }
            }
            Spacer(Modifier.height(6.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text("-50¢", color = VtColors.Muted, fontFamily = FontFamily.Monospace, fontSize = 9.5.sp)
                LiveCentGaugeBar(
                    liveUserMidiProvider = { vm.liveUserMidi },
                    scaleGuide = vm.scaleGuide,
                    scaleRoot = vm.scaleRoot,
                    modifier = Modifier.weight(1f).height(14.dp)
                )
                Text("+50¢", color = VtColors.Muted, fontFamily = FontFamily.Monospace, fontSize = 9.5.sp)
            }
        }
    }
}

@Composable
private fun InlineLiveTunerBadge(vm: VocalTraceViewModel) {
    if (vm.liveSource == LiveInputSource.Dual) {
        val dual by remember(vm) {
            derivedStateOf {
                val u = vm.liveUserMidi
                val r = vm.liveRefMidi
                val rTxt = if (r.isNaN()) "—" else {
                    val nr = r.roundToInt()
                    if (vm.showJianpu) PitchMap.jianpu(nr, vm.keyRoot) else PitchMap.name(nr)
                }
                val uTxt: String
                val uCol: Color
                val diffTxt: String
                if (!u.isNaN() && !r.isNaN()) {
                    val ev = vm.scaleGuide.evaluatePitch(u, vm.scaleRoot)
                    uTxt = if (vm.showJianpu) PitchMap.jianpu(ev.nearestMidi, vm.keyRoot) else PitchMap.name(ev.nearestMidi)
                    val d = PitchSession.pitchDeltaCents(u, r, vm.dualOctaveEquivalent)
                    val dInt = d.roundToInt()
                    uCol = if (abs(d) <= PitchSession.IN_TUNE_CENTS) VtColors.Mint else VtColors.Coral
                    diffTxt = formatDualDelta(dInt, compact = true)
                } else if (!u.isNaN()) {
                    val ev = vm.scaleGuide.evaluatePitch(u, vm.scaleRoot)
                    val ac = abs(ev.cents)
                    uTxt = if (vm.showJianpu) PitchMap.jianpu(ev.nearestMidi, vm.keyRoot) else PitchMap.name(ev.nearestMidi)
                    uCol = when {
                        !ev.inScale || ac > 40.0 -> VtColors.Coral
                        ac <= 25.0 -> VtColors.Mint
                        else -> VtColors.Sky
                    }
                    diffTxt = ""
                } else {
                    uTxt = "—"
                    uCol = VtColors.Muted
                    diffTxt = ""
                }
                Triple("◆$rTxt", "●$uTxt" to uCol, diffTxt)
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(dual.first, color = VtColors.Gold, fontWeight = FontWeight.ExtraBold, fontSize = 11.5.sp, maxLines = 1)
            Text(dual.second.first, color = dual.second.second, fontWeight = FontWeight.ExtraBold, fontSize = 11.5.sp, maxLines = 1)
            LiveCentGaugeBar(
                liveUserMidiProvider = { vm.liveUserMidi },
                scaleGuide = vm.scaleGuide,
                scaleRoot = vm.scaleRoot,
                liveDualMode = true,
                liveDualOctaveEquiv = vm.dualOctaveEquivalent,
                liveRefMidiProvider = { vm.liveRefMidi },
                modifier = Modifier.width(64.dp).height(10.dp)
            )
            if (dual.third.isNotEmpty()) {
                Text(dual.third, color = dual.second.second, fontWeight = FontWeight.Bold, fontSize = 10.5.sp, maxLines = 1)
            }
        }
        return
    }
    val info by remember(vm) {
        derivedStateOf {
            val u = vm.liveUserMidi
            if (u.isNaN()) Triple("—", "", VtColors.Muted)
            else {
                val ev = vm.scaleGuide.evaluatePitch(u, vm.scaleRoot)
                val ac = abs(ev.cents)
                val note = if (vm.showJianpu) PitchMap.jianpu(ev.nearestMidi, vm.keyRoot) else PitchMap.name(ev.nearestMidi)
                val cInt = ev.cents.roundToInt()
                val col = when {
                    !ev.inScale || ac > 40.0 -> VtColors.Coral
                    ac > 25.0 -> VtColors.Gold
                    else -> VtColors.Mint
                }
                val centsTxt = when {
                    !ev.inScale -> "调外"
                    abs(cInt) <= 10 -> "✓"
                    cInt > 0 -> "+${cInt}¢"
                    else -> "${cInt}¢"
                }
                Triple(note, centsTxt, col)
            }
        }
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        Text(info.first, color = info.third, fontWeight = FontWeight.ExtraBold, fontSize = 12.5.sp, maxLines = 1)
        LiveCentGaugeBar(
            liveUserMidiProvider = { vm.liveUserMidi },
            scaleGuide = vm.scaleGuide,
            scaleRoot = vm.scaleRoot,
            modifier = Modifier.width(68.dp).height(10.dp)
        )
        if (info.second.isNotEmpty()) {
            Text(info.second, color = info.third, fontWeight = FontWeight.Bold, fontSize = 11.sp, maxLines = 1)
        }
    }
}

@Composable
private fun ScaleGuideDialog(
    currentGuide: ScaleGuide,
    currentRoot: Int,
    hasSongChords: Boolean,
    onApply: (ScaleGuide, Int, Boolean) -> Unit,
    onFollowSong: () -> Unit,
    onDismiss: () -> Unit
) {
    var selectedGuide by remember { mutableStateOf(currentGuide) }
    var selectedRoot by remember { mutableIntStateOf(currentRoot) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = VtColors.Surface,
        title = {
            Text("音阶参考线", color = VtColors.Ink, fontWeight = FontWeight.Bold, fontSize = 16.sp)
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("音阶类型", color = VtColors.Muted, fontSize = 12.sp)
                val presets = ScaleGuide.entries.toList()
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (rowStart in presets.indices step 2) {
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            for (c in 0..1) {
                                val g = presets[rowStart + c]
                                val sel = selectedGuide == g
                                OutlinedButton(
                                    onClick = { selectedGuide = g },
                                    shape = RoundedCornerShape(7.dp),
                                    border = BorderStroke(1.dp, if (sel) VtColors.Mint else VtColors.Border),
                                    colors = ButtonDefaults.outlinedButtonColors(
                                        containerColor = if (sel) VtColors.MintBg else VtColors.Page,
                                        contentColor = if (sel) VtColors.Mint else VtColors.Ink
                                    ),
                                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp),
                                    modifier = Modifier.weight(1f).height(32.dp)
                                ) {
                                    Text(g.displayName, fontSize = 11.5.sp, maxLines = 1)
                                }
                            }
                        }
                    }
                }
                Text("主音 (Root)", color = VtColors.Muted, fontSize = 12.sp)
                Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    for (rowStart in 0 until 12 step 4) {
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                            for (c in 0..3) {
                                val r = rowStart + c
                                val sel = selectedRoot == r
                                OutlinedButton(
                                    onClick = {
                                        selectedRoot = r
                                        if (selectedGuide == ScaleGuide.Off) selectedGuide = ScaleGuide.Major
                                    },
                                    shape = RoundedCornerShape(6.dp),
                                    border = BorderStroke(1.dp, if (sel) VtColors.Gold else VtColors.Border),
                                    colors = ButtonDefaults.outlinedButtonColors(
                                        containerColor = if (sel) Color(0x33FFCA7A) else VtColors.Page,
                                        contentColor = if (sel) VtColors.Gold else VtColors.Ink
                                    ),
                                    contentPadding = PaddingValues(0.dp),
                                    modifier = Modifier.weight(1f).height(30.dp)
                                ) {
                                    Text(ScaleGuide.ROOT_NAMES[r], fontSize = 11.5.sp, fontWeight = FontWeight.Bold)
                                }
                            }
                        }
                    }
                }
                if (hasSongChords) {
                    TextButton(onClick = onFollowSong, contentPadding = PaddingValues(0.dp)) {
                        Text("自动跟随当前歌曲调性", color = VtColors.Mint, fontSize = 12.sp)
                    }
                }
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = { onApply(selectedGuide, selectedRoot, true); onDismiss() }) {
                    Text("应用并同步简谱", color = VtColors.Mint, fontWeight = FontWeight.Bold, fontSize = 12.sp)
                }
                TextButton(onClick = { onApply(selectedGuide, selectedRoot, false); onDismiss() }) {
                    Text("应用", color = VtColors.Gold, fontWeight = FontWeight.Bold, fontSize = 12.sp)
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("取消", color = VtColors.Muted, fontSize = 12.sp)
            }
        }
    )
}

@Composable
private fun VtPillButton(
    text: String,
    accent: Boolean = false,
    selected: Boolean = false,
    enabled: Boolean = true,
    compact: Boolean = false,
    onClick: () -> Unit
) {
    val bg = when {
        !enabled -> Color(0xFF19252E)
        accent -> VtColors.Gold
        selected -> VtColors.MintBg
        else -> VtColors.Surface
    }
    val fg = when {
        !enabled -> Color(0xFF73838D)
        accent -> VtColors.Page
        selected -> VtColors.Mint
        else -> VtColors.Ink
    }
    val borderColor = when {
        !enabled -> VtColors.Border.copy(alpha = 0.4f)
        accent -> VtColors.Gold
        selected -> VtColors.Mint
        else -> VtColors.Border
    }

    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(if (compact) 6.dp else 7.dp),
        border = BorderStroke(1.dp, borderColor),
        colors = ButtonDefaults.outlinedButtonColors(
            containerColor = bg,
            contentColor = fg,
            disabledContainerColor = bg,
            disabledContentColor = fg
        ),
        contentPadding = PaddingValues(horizontal = if (compact) 7.dp else 9.dp, vertical = if (compact) 2.dp else 4.dp),
        modifier = Modifier.height(if (compact) 27.dp else 33.dp)
    ) {
        Text(text, fontSize = if (compact) 10.5.sp else 11.5.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
    }
}

private fun formatDualDelta(centsInt: Int, compact: Boolean = false): String {
    val absC = abs(centsInt)
    return when {
        absC <= 10 -> if (compact) "✓" else "准确"
        absC >= 995 -> {
            val st = (centsInt / 100.0).roundToInt()
            if (st > 0) "+${st}st" else "${st}st"
        }
        absC >= 100 -> {
            val stTenths = (centsInt / 10.0).roundToInt()
            val sign = if (stTenths > 0) "+" else ""
            String.format("%s%.1fst", sign, stTenths / 10.0)
        }
        centsInt > 0 -> "+${centsInt}¢"
        else -> "${centsInt}¢"
    }
}

@Composable
private fun MicDelayDialog(
    currentMs: Int,
    onSelect: (Int) -> Unit,
    onDismiss: () -> Unit
) {
    val options = remember { listOf(0, 25, 50, 75, 100, 125, 150, 175, 200, 250, 300) }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = VtColors.Surface,
        title = { Text("跟唱延迟补偿", color = VtColors.Ink, fontWeight = FontWeight.Bold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    "将麦克风跟唱与双路测音轨迹提前指定毫秒数，适用于有线/蓝牙耳机或系统音频延迟。",
                    color = VtColors.Muted,
                    fontSize = 12.sp
                )
                Spacer(Modifier.height(4.dp))
                options.chunked(4).forEach { row ->
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        row.forEach { ms ->
                            VtPillButton(
                                text = if (ms == 0) "0 ms" else "${ms}ms",
                                selected = ms == currentMs,
                                compact = true,
                                onClick = { onSelect(ms) }
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("关闭", color = VtColors.Mint) }
        }
    )
}
