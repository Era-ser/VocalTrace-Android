package com.vocaltrace.android.ui

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.os.Process
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import android.provider.OpenableColumns
import com.vocaltrace.android.BuildConfig
import com.vocaltrace.android.engine.AudioTransport
import com.vocaltrace.android.engine.ChordMap
import com.vocaltrace.android.engine.ChordQuality
import com.vocaltrace.android.engine.LyricAligner
import com.vocaltrace.android.engine.LyricAlignmentKind
import com.vocaltrace.android.engine.LyricTrack
import com.vocaltrace.android.engine.LiveInputSource
import com.vocaltrace.android.engine.LivePitchFrame
import com.vocaltrace.android.engine.LivePitchTrack
import com.vocaltrace.android.engine.MdxSeparator
import com.vocaltrace.android.engine.MicrophoneMonitor
import com.vocaltrace.android.engine.MidiExporter
import com.vocaltrace.android.engine.MidiTrackInfo
import com.vocaltrace.android.engine.NeuralPitch
import com.vocaltrace.android.engine.PitchSession
import com.vocaltrace.android.engine.PlayOrderMode
import com.vocaltrace.android.engine.PlaybackCaptureBridge
import com.vocaltrace.android.engine.PlaybackCaptureService
import com.vocaltrace.android.engine.PlaylistItem
import com.vocaltrace.android.engine.PlaylistItemState
import com.vocaltrace.android.engine.PlaylistStore
import com.vocaltrace.android.engine.ReferenceScore
import com.vocaltrace.android.engine.RmvpeSession
import com.vocaltrace.android.engine.ScaleGuide
import com.vocaltrace.android.engine.Song
import com.vocaltrace.android.engine.SongAnalysis
import com.vocaltrace.android.engine.SongMetadata
import com.vocaltrace.android.engine.SwiftF0Session
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

data class PendingMidiImport(
    val bytes: ByteArray,
    val fileName: String,
    val tracks: List<MidiTrackInfo>,
    val suggestedMelodyTrack: Int,
    val suggestedChordTrack: Int
)

class VocalTraceViewModel(application: Application) : AndroidViewModel(application) {
    private val transport = AudioTransport()
    private val mic = MicrophoneMonitor()
    private var analysisJob: Job? = null
    private var bgJob: Job? = null
    private val cancelFlag = AtomicBoolean(false)
    private val bgCancelFlag = AtomicBoolean(false)
    private var bgUriString: String? = null
    private var pendingPlayIndex = -1
    private var autoPlayAfterLoad = false

    var song by mutableStateOf<Song?>(null)
        private set
    var session by mutableStateOf<PitchSession?>(null)
        private set
    var lyrics by mutableStateOf<LyricTrack?>(null)
        private set

    val playlist = mutableStateListOf<PlaylistItem>()
    var activePlaylistIndex by mutableIntStateOf(-1)
        private set
    var orderMode by mutableStateOf(PlayOrderMode.Sequential)
        private set
    var showPlaylist by mutableStateOf(false)
        private set
    var cacheSizeLabel by mutableStateOf("缓存: 计算中…")
        private set

    var playing by mutableStateOf(false)
        private set
    var position by mutableDoubleStateOf(0.0)
        private set
    var trackMode by mutableIntStateOf(0) // 0=mix, 1=voice, 2=acc
        private set
    var speed by mutableDoubleStateOf(1.0)
        private set
    var transpose by mutableIntStateOf(0)
        private set
    var windowSeconds by mutableDoubleStateOf(8.0)
        private set
    var showJianpu by mutableStateOf(false)
        private set
    var keyRoot by mutableIntStateOf(0)
        private set
    var showPianoKeys by mutableStateOf(true)
        private set
    var showChords by mutableStateOf(true)
        private set
    var showFretboard by mutableStateOf(true)
        private set
    var showRhythm by mutableStateOf(true)
        private set
    var showReference by mutableStateOf(true)
        private set
    var showNoteLyrics by mutableStateOf(true)
        private set
    var guitarCapo by mutableIntStateOf(0)
        private set
    var micActive by mutableStateOf(false)
        private set
    var liveMode by mutableStateOf(false)
        private set
    var liveSource by mutableStateOf(LiveInputSource.Microphone)
        private set
    var loopbackVocalFocus by mutableStateOf(true)
        private set
    var dualOctaveEquivalent by mutableStateOf(false)
        private set
    var micDelayMs by mutableIntStateOf(0)
        private set
    val loopbackSupported: Boolean get() = PlaybackCaptureService.isSupported()
    var livePaused by mutableStateOf(false)
        private set
    var liveSeconds by mutableDoubleStateOf(0.0)
        private set
    var scaleGuide by mutableStateOf(ScaleGuide.Off)
        private set
    var scaleRoot by mutableIntStateOf(0)
        private set
    val liveTrack = LivePitchTrack()
    val liveRefTrack = LivePitchTrack()
    var liveUserMidi by mutableFloatStateOf(Float.NaN)
        private set
    var liveRefMidi by mutableFloatStateOf(Float.NaN)
        private set
    var liveDualScore by mutableIntStateOf(-1)
        private set
    val liveDuration: Double
        get() = if (liveSource == LiveInputSource.Dual) {
            kotlin.math.max(liveTrack.duration, liveRefTrack.duration)
        } else {
            liveTrack.duration
        }
    val liveOrigin: Double
        get() = if (liveSource == LiveInputSource.Dual) {
            kotlin.math.min(liveTrack.originSeconds, liveRefTrack.originSeconds)
        } else {
            liveTrack.originSeconds
        }
    var loopStart by mutableStateOf<Double?>(null)
        private set
    var loopEnd by mutableStateOf<Double?>(null)
        private set
    var pendingMidiDialog by mutableStateOf<PendingMidiImport?>(null)
        private set

    private var scaleUserTouched = false
    private var liveElapsedBase = 0.0
    private var liveClockStartSec = 0.0
    private var loopbackStartWallSec = 0.0
    private var dualScoreSum = 0.0
    private var dualScoredFrames = 0
    private val pendingMicFrames = ArrayList<LivePitchFrame>(16)
    private val pendingLoopbackFrames = ArrayList<LivePitchFrame>(16)

    val senseVoiceAvailable: Boolean by lazy { LyricAligner.isSenseVoiceAvailable(getApplication()) }

    var analyzing by mutableStateOf(false)
        private set
    var progressPercent by mutableIntStateOf(0)
        private set
    private val bgExecutor = Executors.newSingleThreadExecutor { r ->
        Thread({
            try { Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND) } catch (_: Exception) {}
            r.run()
        }, "VocalTrace-BgAnalysis").apply { isDaemon = true }
    }
    private val bgDispatcher = bgExecutor.asCoroutineDispatcher()
    private var lastRecordedMicMidi = Float.NaN

    var statusText by mutableStateOf(
        if (BuildConfig.IS_LITE)
            "轻量版就绪：点击右上角「测音 ▾」即可实时麦克风/手机内录测音；也可导入音频快速识别音高与和弦。"
        else
            "点击「导入」选择 MP3 / FLAC / OGG / WAV，支持 MDX-Net 人声分离、RMVPE+SwiftF0 音高、吉他和弦扫弦、标准对照谱与 AI 逐字歌词对齐。"
    )
        private set

    var traceVersion by mutableIntStateOf(0)
        private set

    var frameTick by mutableIntStateOf(0)
        private set

    init {
        PlaybackCaptureBridge.onExternalStop = { msg ->
            viewModelScope.launch(Dispatchers.Main) {
                if (liveMode && liveSource == LiveInputSource.SystemLoopback) {
                    exitLivePitchMode(stopMic = true, customMessage = msg ?: "手机内录测音已停止。")
                } else if (liveMode && liveSource == LiveInputSource.Dual) {
                    if (mic.active) {
                        PlaybackCaptureService.stop(getApplication())
                        liveRefTrack.reset()
                        liveSource = LiveInputSource.Microphone
                        liveRefMidi = Float.NaN
                        liveDualScore = -1
                        dualScoreSum = 0.0
                        dualScoredFrames = 0
                        statusText = msg ?: "系统内录已停止，已保留麦克风实时测音。"
                        traceVersion++
                        frameTick++
                    } else {
                        exitLivePitchMode(stopMic = true, customMessage = msg ?: "双路实时测音已停止。")
                    }
                }
            }
        }
        loadSavedPlaylist()
        refreshCacheSize()
    }

    /**
     * Driven directly by Compose Choreographer withFrameNanos (120 Hz VSync locked)
     * only while playing or recording mic; zero polling CPU when idle.
     */
    fun syncPlaybackFrame() {
        if (liveMode) {
            val nowSec = System.nanoTime() / 1_000_000_000.0
            if (liveSource == LiveInputSource.Dual) {
                val capActive = PlaybackCaptureBridge.active
                val micUp = mic.active
                if (!capActive && (nowSec - loopbackStartWallSec) > 1.2) {
                    if (micUp) {
                        PlaybackCaptureService.stop(getApplication())
                        liveRefTrack.reset()
                        liveSource = LiveInputSource.Microphone
                        liveRefMidi = Float.NaN
                        liveDualScore = -1
                        dualScoreSum = 0.0
                        dualScoredFrames = 0
                        statusText = "手机内录已停止，已保留麦克风实时测音。"
                        traceVersion++
                        frameTick++
                    } else {
                        exitLivePitchMode(stopMic = true, customMessage = "双路实时测音已停止，请检查权限与设备。")
                        return
                    }
                } else if (!micUp) {
                    if (capActive) {
                        mic.stop()
                        liveTrack.copyFrom(liveRefTrack)
                        liveRefTrack.reset()
                        liveSource = LiveInputSource.SystemLoopback
                        liveUserMidi = liveTrack.lastMidi
                        lastRecordedMicMidi = liveTrack.lastMidi
                        liveRefMidi = Float.NaN
                        liveDualScore = -1
                        dualScoreSum = 0.0
                        dualScoredFrames = 0
                        statusText = "麦克风已停止，已切换为仅手机内录测音。"
                        traceVersion++
                        frameTick++
                    } else {
                        exitLivePitchMode(stopMic = true, customMessage = "双路实时测音已停止。")
                        return
                    }
                }

                if (liveSource == LiveInputSource.Dual) {
                    if (!livePaused) {
                        val cur = kotlin.math.max(0.0, liveElapsedBase + (nowSec - liveClockStartSec))
                        liveSeconds = cur
                        var anyChanged = false

                        pendingLoopbackFrames.clear()
                        PlaybackCaptureBridge.drainFrames(pendingLoopbackFrames)
                        var gotLoop = false
                        for (i in pendingLoopbackFrames.indices) {
                            val f = pendingLoopbackFrames[i]
                            val tFrame = kotlin.math.max(0.0, cur - kotlin.math.max(0.0, nowSec - f.timeSec))
                            liveRefTrack.record(tFrame, f.midi)
                            gotLoop = true
                        }
                        if (gotLoop) {
                            liveRefMidi = liveRefTrack.lastMidi
                            anyChanged = true
                        } else if (capActive && PlaybackCaptureBridge.lastDataTimeSec > 0.0 &&
                            (nowSec - PlaybackCaptureBridge.lastDataTimeSec) > 0.15
                        ) {
                            liveRefTrack.record(cur, Float.NaN)
                            liveRefMidi = Float.NaN
                            anyChanged = true
                        }

                        pendingMicFrames.clear()
                        mic.drainFrames(pendingMicFrames)
                        var gotMic = false
                        for (i in pendingMicFrames.indices) {
                            val f = pendingMicFrames[i]
                            val tFrame = alignDualMicTime(cur, nowSec, f.timeSec, micDelayMs)
                            if (tFrame < 0.0) continue
                            liveTrack.record(tFrame, f.midi)
                            if (!f.midi.isNaN()) {
                                val rp = liveRefTrack.atNearest(tFrame, 0.030)
                                if (!rp.isNaN()) {
                                    val acc = PitchSession.frameAccuracy(f.midi, rp, dualOctaveEquivalent)
                                    if (!acc.isNaN()) {
                                        dualScoreSum += acc
                                        dualScoredFrames++
                                        liveDualScore = if (dualScoredFrames >= 8) {
                                            ((100.0 * dualScoreSum / dualScoredFrames) + 0.5).toInt()
                                        } else -1
                                    }
                                }
                            }
                            gotMic = true
                        }
                        if (gotMic) {
                            liveUserMidi = liveTrack.lastMidi
                            lastRecordedMicMidi = liveTrack.lastMidi
                            anyChanged = true
                        }
                        if (anyChanged) traceVersion++
                    } else {
                        pendingMicFrames.clear()
                        mic.drainFrames(pendingMicFrames)
                        pendingLoopbackFrames.clear()
                        PlaybackCaptureBridge.drainFrames(pendingLoopbackFrames)
                    }
                    return
                }
            }
            if (liveSource == LiveInputSource.SystemLoopback) {
                val capActive = PlaybackCaptureBridge.active
                if (!capActive && (nowSec - loopbackStartWallSec) > 1.2) {
                    exitLivePitchMode(stopMic = false, customMessage = "手机内录已停止，请检查授权或目标应用是否允许内录。")
                    return
                }
                if (!livePaused) {
                    val cur = kotlin.math.max(0.0, liveElapsedBase + (nowSec - liveClockStartSec))
                    liveSeconds = cur
                    pendingMicFrames.clear()
                    PlaybackCaptureBridge.drainFrames(pendingMicFrames)
                    var gotFrame = false
                    for (i in pendingMicFrames.indices) {
                        val f = pendingMicFrames[i]
                        val tFrame = kotlin.math.max(0.0, cur - kotlin.math.max(0.0, nowSec - f.timeSec))
                        liveTrack.record(tFrame, f.midi)
                        gotFrame = true
                    }
                    if (gotFrame) {
                        liveUserMidi = liveTrack.lastMidi
                        lastRecordedMicMidi = liveTrack.lastMidi
                        traceVersion++
                    } else if (capActive && PlaybackCaptureBridge.lastDataTimeSec > 0.0 &&
                        (nowSec - PlaybackCaptureBridge.lastDataTimeSec) > 0.15
                    ) {
                        liveTrack.record(cur, Float.NaN)
                        liveUserMidi = Float.NaN
                        lastRecordedMicMidi = Float.NaN
                        traceVersion++
                    }
                } else {
                    pendingMicFrames.clear()
                    PlaybackCaptureBridge.drainFrames(pendingMicFrames)
                }
                return
            }

            if (!livePaused && mic.active) {
                val cur = kotlin.math.max(0.0, liveElapsedBase + (nowSec - liveClockStartSec))
                liveSeconds = cur
                pendingMicFrames.clear()
                mic.drainFrames(pendingMicFrames)
                var gotFrame = false
                for (i in pendingMicFrames.indices) {
                    val f = pendingMicFrames[i]
                    val tFrame = kotlin.math.max(0.0, cur - kotlin.math.max(0.0, nowSec - f.timeSec))
                    liveTrack.record(tFrame, f.midi)
                    gotFrame = true
                }
                if (gotFrame) {
                    liveUserMidi = liveTrack.lastMidi
                    lastRecordedMicMidi = liveTrack.lastMidi
                    traceVersion++
                }
            } else if (livePaused && mic.active) {
                pendingMicFrames.clear()
                mic.drainFrames(pendingMicFrames)
            } else if (!mic.active) {
                exitLivePitchMode(stopMic = false)
                statusText = "麦克风输入已停止，请检查录音权限。"
            }
            return
        }
        if (transport.playing) {
            transport.checkLoop()
            val pos = transport.position
            position = pos
            val stillPlaying = transport.playing
            playing = stillPlaying
            if (mic.active) {
                val u = mic.currentMidi
                if (u != lastRecordedMicMidi) {
                    liveUserMidi = u
                    lastRecordedMicMidi = u
                }
                val s = song
                val sess = session
                if (s != null && sess != null) {
                    val alignedPos = (pos - micDelayMs / 1000.0).coerceAtLeast(0.0)
                    val raw = s.map.at(alignedPos)
                    val ref = if (raw.isNaN()) Float.NaN else raw + transpose
                    sess.record(alignedPos, u, ref)
                    if (!u.isNaN()) traceVersion++
                }
            }
            if (!stillPlaying) {
                val s = song
                if (s != null && !analyzing && !transport.loopActive && abs(pos - s.map.duration) < 0.12) {
                    handleTrackFinished()
                }
            }
        } else if (playing) {
            playing = false
            val pos = transport.position
            position = pos
            val s = song
            if (s != null && !analyzing && !transport.loopActive && abs(pos - s.map.duration) < 0.12) {
                handleTrackFinished()
            }
        } else if (mic.active) {
            val u = mic.currentMidi
            if (u != lastRecordedMicMidi) {
                liveUserMidi = u
                lastRecordedMicMidi = u
                traceVersion++
            }
        }
    }

    fun releaseInferenceCaches() {
        MdxSeparator.clearCache()
        RmvpeSession.clearCache()
        SwiftF0Session.clearCache()
    }

    private fun loadSavedPlaylist() {
        val ctx = getApplication<Application>()
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val saved = PlaylistStore.load(ctx)
                if (saved.isEmpty()) return@launch
                val checked = saved.map { it ->
                    val cached = try { SongAnalysis.isCached(ctx, it.uri, it.separate) } catch (_: Throwable) { false }
                    if (cached) it.copy(state = PlaylistItemState.Ready, progress = 100) else it
                }
                withContext(Dispatchers.Main) {
                    playlist.clear()
                    playlist.addAll(checked)
                }
            } catch (_: Throwable) {}
        }
    }

    fun refreshCacheSize() {
        val ctx = getApplication<Application>()
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val bytes = SongAnalysis.getCacheSizeBytes(ctx)
                val text = "缓存: ${SongAnalysis.formatBytes(bytes)}"
                withContext(Dispatchers.Main) { cacheSizeLabel = text }
            } catch (_: Throwable) {}
        }
    }

    fun clearCache() {
        cancelBackgroundJob()
        val ctx = getApplication<Application>()
        val keep = song?.folder
        viewModelScope.launch(Dispatchers.IO) {
            val removed = SongAnalysis.clearCache(ctx, keep)
            val bytes = SongAnalysis.getCacheSizeBytes(ctx)
            withContext(Dispatchers.Main) {
                val activeUri = song?.sourceUri?.toString()
                for (i in playlist.indices) {
                    if (playlist[i].uriString != activeUri) {
                        playlist[i] = playlist[i].copy(state = PlaylistItemState.Queued, progress = 0, metaInfo = "")
                    }
                }
                cacheSizeLabel = "缓存: ${SongAnalysis.formatBytes(bytes)}"
                statusText = "已清理 $removed 首歌曲的本地缓存。"
            }
        }
    }

    fun togglePlaylist() {
        showPlaylist = !showPlaylist
        if (showPlaylist) refreshCacheSize()
    }

    fun closePlaylist() {
        showPlaylist = false
    }

    fun toggleOrderMode() {
        orderMode = orderMode.next()
        statusText = "播放模式已切换为：${orderMode.label()}。"
    }

    private fun tryTakePersistablePermission(uri: Uri) {
        try {
            getApplication<Application>().contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        } catch (_: Exception) {
        }
    }

    private fun findOrAddPlaylistItem(uri: Uri, separate: Boolean): Int {
        val uriStr = uri.toString()
        val existing = playlist.indexOfFirst { it.uriString == uriStr && it.separate == separate }
        if (existing >= 0) return existing
        tryTakePersistablePermission(uri)
        val ctx = getApplication<Application>()
        val name = SongAnalysis.resolveDisplayName(ctx, uri)
        val item = PlaylistItem(uriStr, name, separate, PlaylistItemState.Queued)
        playlist.add(item)
        PlaylistStore.save(ctx, playlist.toList())
        return playlist.lastIndex
    }

    fun enqueueUris(uris: List<Uri>, separate: Boolean, forcePlayFirst: Boolean = false) {
        if (uris.isEmpty()) return
        var firstIdx = -1
        var added = 0
        for (u in uris) {
            val before = playlist.size
            val idx = findOrAddPlaylistItem(u, separate)
            if (firstIdx < 0) firstIdx = idx
            if (playlist.size > before) added++
        }
        if ((song == null && !analyzing) || (forcePlayFirst && uris.size == 1 && !playing && !analyzing)) {
            playPlaylistIndex(firstIdx, autoPlay = false)
        } else {
            statusText = "已加入播放列表（新增 ${if (added > 0) added else uris.size} 首），不影响当前播放，正在后台预分析…"
            pumpBackgroundQueue()
        }
    }

    fun importAudio(uri: Uri, separate: Boolean) {
        enqueueUris(listOf(uri), separate, forcePlayFirst = true)
    }

    fun activatePlaylistItem(index: Int) {
        if (index !in playlist.indices) return
        if (index == activePlaylistIndex && song != null && !analyzing) {
            togglePlay()
            return
        }
        playPlaylistIndex(index, autoPlay = true)
    }

    fun stepPlaylist(delta: Int, autoPlay: Boolean = true) {
        if (playlist.isEmpty()) return
        val cur = if (activePlaylistIndex < 0) 0 else activePlaylistIndex
        val next = (cur + delta + playlist.size) % playlist.size
        playPlaylistIndex(next, autoPlay)
    }

    fun removePlaylistItem(index: Int) {
        if (index !in playlist.indices) return
        val removed = playlist.removeAt(index)
        if (bgUriString == removed.uriString) cancelBackgroundJob()
        if (activePlaylistIndex == index) activePlaylistIndex = -1
        else if (activePlaylistIndex > index) activePlaylistIndex--
        if (pendingPlayIndex == index) pendingPlayIndex = -1
        else if (pendingPlayIndex > index) pendingPlayIndex--
        PlaylistStore.save(getApplication(), playlist.toList())
        pumpBackgroundQueue()
    }

    fun clearPlaylist() {
        cancelBackgroundJob()
        playlist.clear()
        activePlaylistIndex = -1
        pendingPlayIndex = -1
        PlaylistStore.save(getApplication(), emptyList())
        statusText = "已清空播放列表。"
    }

    private fun handleTrackFinished() {
        if (orderMode == PlayOrderMode.LoopSingle) {
            transport.seek(0.0)
            transport.play()
            playing = true
            return
        }
        if (playlist.size <= 1) return
        var nextIdx = activePlaylistIndex + 1
        if (nextIdx >= playlist.size) {
            if (orderMode == PlayOrderMode.LoopList) nextIdx = 0 else return
        }
        if (nextIdx in playlist.indices) {
            playPlaylistIndex(nextIdx, autoPlay = true)
        }
    }

    private fun playPlaylistIndex(index: Int, autoPlay: Boolean) {
        if (index !in playlist.indices) return
        val item = playlist[index]
        if (analyzing) {
            pendingPlayIndex = index
            autoPlayAfterLoad = autoPlay
            statusText = "将在当前分析完成后切换到：${item.name}"
            return
        }
        if (bgJob != null && bgUriString != item.uriString) {
            cancelBackgroundJob()
        } else if (bgJob != null && bgUriString == item.uriString) {
            pendingPlayIndex = index
            autoPlayAfterLoad = autoPlay
            statusText = "正在完成「${item.name}」的后台分析（${item.progress}%），完成后自动切歌…"
            return
        }
        activePlaylistIndex = index
        autoPlayAfterLoad = autoPlay
        openSongForeground(index, item.uri, item.separate)
    }

    private fun openSongForeground(itemIndex: Int, uri: Uri, separate: Boolean) {
        if (analyzing) return
        cancelBackgroundJob()
        transport.pause()
        playing = false
        analyzing = true
        progressPercent = 0
        cancelFlag.set(false)
        if (itemIndex in playlist.indices) {
            playlist[itemIndex] = playlist[itemIndex].copy(state = PlaylistItemState.Analyzing, progress = 0)
        }
        statusText = if (separate) "正在准备本地人声与伴奏分离…" else "正在准备干声分析…"

        val shouldAutoPlay = autoPlayAfterLoad
        autoPlayAfterLoad = false

        analysisJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                val loaded = SongAnalysis.run(
                    context = getApplication(),
                    uri = uri,
                    separate = separate,
                    isCancelled = { cancelFlag.get() },
                    onProgress = { pct, stage ->
                        viewModelScope.launch(Dispatchers.Main) {
                            val clamped = pct.coerceIn(0, 100)
                            progressPercent = clamped
                            statusText = "$stage  $clamped%"
                            if (itemIndex in playlist.indices && playlist[itemIndex].uriString == uri.toString()) {
                                playlist[itemIndex] = playlist[itemIndex].copy(progress = clamped)
                            }
                        }
                    }
                )
                withContext(Dispatchers.Main) {
                    val meta = formatItemMeta(loaded)
                    if (itemIndex in playlist.indices && playlist[itemIndex].uriString == uri.toString()) {
                        playlist[itemIndex] = playlist[itemIndex].copy(
                            state = PlaylistItemState.Ready,
                            progress = 100,
                            metaInfo = meta,
                            errorMessage = null
                        )
                        PlaylistStore.save(getApplication(), playlist.toList())
                    }
                    useSong(loaded)
                    refreshCacheSize()
                    if (shouldAutoPlay) {
                        transport.play()
                        playing = true
                    }
                    statusText = if (loaded.map.notes.isEmpty()) {
                        "未提取到稳定人声音符，可切换音轨试听或导入更清晰的干声。"
                    } else {
                        val engineTag = if (loaded.map.neural) "${NeuralPitch.engineName(getApplication())}+YIN" else "YIN"
                        val sepTag = if (loaded.isolated && MdxSeparator.isAvailable(getApplication())) " · MDX-${MdxSeparator.lastBackendLabel}" else ""
                        val bpmTag = if (loaded.rhythm.bpm > 0.0) " · ${loaded.rhythm.bpm.toInt()} BPM" else ""
                        "分析完成（$engineTag$sepTag · ${loaded.chords.keySummary()} 调$bpmTag · 已缓存秒开）。长按谱面可手动微调和弦或八度。"
                    }
                }
            } catch (_: InterruptedException) {
                withContext(Dispatchers.Main) {
                    if (itemIndex in playlist.indices) {
                        playlist[itemIndex] = playlist[itemIndex].copy(state = PlaylistItemState.Queued, progress = 0)
                    }
                    statusText = "分析已取消。"
                }
            } catch (e: Throwable) {
                withContext(Dispatchers.Main) {
                    if (itemIndex in playlist.indices) {
                        playlist[itemIndex] = playlist[itemIndex].copy(
                            state = PlaylistItemState.Failed,
                            progress = 0,
                            errorMessage = e.message
                        )
                    }
                    statusText = "分析失败：${e.message ?: "请检查音频文件格式"}"
                }
            } finally {
                withContext(Dispatchers.Main) {
                    analyzing = false
                    if (pendingPlayIndex in playlist.indices) {
                        val nextIdx = pendingPlayIndex
                        pendingPlayIndex = -1
                        playPlaylistIndex(nextIdx, autoPlay = true)
                    } else {
                        pumpBackgroundQueue()
                    }
                }
            }
        }
    }

    private fun cancelBackgroundJob() {
        bgCancelFlag.set(true)
        bgJob?.cancel()
        bgJob = null
        bgUriString = null
    }

    private fun pumpBackgroundQueue() {
        if (analyzing || bgJob != null) return
        val nextIdx = if (pendingPlayIndex in playlist.indices && playlist[pendingPlayIndex].state == PlaylistItemState.Queued) {
            pendingPlayIndex
        } else {
            playlist.indexOfFirst { it.state == PlaylistItemState.Queued }
        }
        if (nextIdx < 0) return

        val item = playlist[nextIdx]
        bgCancelFlag.set(false)
        bgUriString = item.uriString
        playlist[nextIdx] = item.copy(state = PlaylistItemState.Analyzing, progress = 0)

        bgJob = viewModelScope.launch(bgDispatcher) {
            var preloaded: Song? = null
            try {
                preloaded = SongAnalysis.run(
                    context = getApplication(),
                    uri = item.uri,
                    separate = item.separate,
                    isCancelled = { bgCancelFlag.get() },
                    onProgress = { pct, _ ->
                        viewModelScope.launch(Dispatchers.Main) {
                            val idx = playlist.indexOfFirst { it.uriString == item.uriString && it.separate == item.separate }
                            if (idx >= 0) playlist[idx] = playlist[idx].copy(progress = pct.coerceIn(0, 100))
                        }
                    },
                    background = true
                )
                val loaded = preloaded
                withContext(Dispatchers.Main) {
                    val idx = playlist.indexOfFirst { it.uriString == item.uriString && it.separate == item.separate }
                    if (idx >= 0) {
                        playlist[idx] = playlist[idx].copy(
                            state = PlaylistItemState.Ready,
                            progress = 100,
                            metaInfo = formatItemMeta(loaded),
                            errorMessage = null
                        )
                        PlaylistStore.save(getApplication(), playlist.toList())
                    }
                    refreshCacheSize()
                    if (idx >= 0 && pendingPlayIndex == idx && !analyzing) {
                        pendingPlayIndex = -1
                        activePlaylistIndex = idx
                        useSong(loaded)
                        if (autoPlayAfterLoad) {
                            transport.play()
                            playing = true
                        }
                    }
                }
            } catch (_: InterruptedException) {
                withContext(Dispatchers.Main) {
                    val idx = playlist.indexOfFirst { it.uriString == item.uriString && it.separate == item.separate }
                    if (idx >= 0 && playlist[idx].state == PlaylistItemState.Analyzing) {
                        playlist[idx] = playlist[idx].copy(state = PlaylistItemState.Queued, progress = 0)
                    }
                }
            } catch (e: Throwable) {
                withContext(Dispatchers.Main) {
                    val idx = playlist.indexOfFirst { it.uriString == item.uriString && it.separate == item.separate }
                    if (idx >= 0) {
                        playlist[idx] = playlist[idx].copy(state = PlaylistItemState.Failed, progress = 0, errorMessage = e.message)
                    }
                }
            } finally {
                withContext(Dispatchers.Main) {
                    bgJob = null
                    bgUriString = null
                    pumpBackgroundQueue()
                }
            }
        }
    }

    private fun formatItemMeta(s: Song): String {
        val bpm = if (s.rhythm.bpm > 0.0) " · ${s.rhythm.bpm.toInt()} BPM" else ""
        return "${s.chords.keySummary()} 调$bpm · ${formatTime(s.map.duration, false)}"
    }

    fun cancelAnalysis() {
        if (!analyzing) return
        cancelFlag.set(true)
        statusText = "正在取消任务…"
    }

    private fun useSong(loaded: Song) {
        if (liveMode) exitLivePitchMode(stopMic = true)
        transport.load(loaded.mixFile, loaded.map.duration)
        song = loaded
        session = PitchSession(loaded.map.pitches.size)
        lyrics = loaded.lyrics
        trackMode = 0
        guitarCapo = 0
        position = 0.0
        playing = false
        loopStart = null
        loopEnd = null
        frameTick++
    }

    private fun resolveFileNameWithExt(uri: Uri): String {
        val ctx = getApplication<Application>()
        ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val raw = c.getString(0)
                if (!raw.isNullOrBlank()) return raw
            }
        }
        val seg = uri.lastPathSegment ?: "file"
        val slash = seg.lastIndexOf('/')
        return if (slash >= 0) seg.substring(slash + 1) else seg
    }

    // ==================== LYRICS & SCHEME A+B ALIGNMENT ====================

    fun importLyrics(uri: Uri) {
        val currentSong = song
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val fileName = resolveFileNameWithExt(uri)
                val parsed = LyricTrack.loadFromUri(getApplication(), uri, fileName)
                if (parsed.lines.isEmpty()) {
                    withContext(Dispatchers.Main) {
                        statusText = "歌词文件中未识别到有效歌词内容。"
                    }
                    return@launch
                }
                if (currentSong == null) {
                    withContext(Dispatchers.Main) {
                        lyrics = parsed
                        statusText = "已加载歌词（共 ${parsed.lines.size} 句）。"
                    }
                    return@launch
                }
                when {
                    parsed.hasSyllables -> {
                        val attached = parsed.withAttachedPitches(currentSong.map)
                        applyLyrics(attached, "已加载精确逐字歌词（${attached.syllables.size} 音节）并自动挂载人声音高。")
                    }
                    parsed.hasTimedLines -> {
                        val aligned = LyricAligner.alignAcousticDP(parsed, currentSong.voiceFile, currentSong.map, { false })
                        applyLyrics(
                            aligned,
                            "已加载 LRC 歌词并完成快速声学逐字对齐（${aligned.syllables.size} 音节）。可在「歌词 ▾」运行 SenseVoice AI 精准对齐。"
                        )
                    }
                    else -> {
                        val aligned = LyricAligner.alignAcousticDP(parsed, currentSong.voiceFile, currentSong.map, { false })
                        val tip = if (senseVoiceAvailable) "（如需 AI 语音精准对齐，请点「歌词 ▾ → AI 语音精准逐字对齐」）" else ""
                        applyLyrics(aligned, "已导入纯文本歌词并完成快速逐字对齐（${aligned.syllables.size} 音节）$tip")
                    }
                }
            } catch (e: Throwable) {
                withContext(Dispatchers.Main) { statusText = "无法读取歌词：${e.message ?: e::class.simpleName}" }
            }
        }
    }

    fun pasteLyrics(text: String, runNeural: Boolean) {
        val currentSong = song
        if (currentSong == null) {
            statusText = "请先导入一首歌曲，再粘贴歌词。"
            return
        }
        val parsed = LyricTrack.parse(text, "粘贴歌词")
        if (parsed.lines.isEmpty()) {
            statusText = "未在粘贴内容中识别到有效歌词。"
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            try {
                when {
                    parsed.hasSyllables -> {
                        val attached = parsed.withAttachedPitches(currentSong.map)
                        applyLyrics(attached, "已粘贴精确逐字歌词（${attached.syllables.size} 音节）。")
                    }
                    runNeural && senseVoiceAvailable -> {
                        withContext(Dispatchers.Main) {
                            lyrics = parsed
                            song = currentSong.copy(lyrics = parsed)
                            runNeuralLyricAlignment("auto")
                        }
                    }
                    else -> {
                        val aligned = LyricAligner.alignAcousticDP(parsed, currentSong.voiceFile, currentSong.map, { false })
                        applyLyrics(aligned, "已完成声学逐字对齐（${aligned.syllables.size} 音节）。")
                    }
                }
            } catch (e: Throwable) {
                withContext(Dispatchers.Main) { statusText = "粘贴歌词对齐失败：${e.message ?: e::class.simpleName}" }
            }
        }
    }

    fun runAcousticLyricAlignment() {
        val currentSong = song ?: return
        val base = lyrics
        if (base == null || base.lines.isEmpty()) {
            statusText = "请先导入或粘贴歌词文本，再执行逐字对齐。"
            return
        }
        if (analyzing) return
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val aligned = LyricAligner.alignAcousticDP(base, currentSong.voiceFile, currentSong.map, { false })
                applyLyrics(aligned, "快速声学逐字对齐完成（${aligned.syllables.size} 音节），已缓存。")
            } catch (e: Throwable) {
                withContext(Dispatchers.Main) { statusText = "声学对齐失败：${e.message}" }
            }
        }
    }

    fun runNeuralLyricAlignment(langCode: String = "auto") {
        val currentSong = song ?: return
        val base = lyrics
        if (base == null || base.lines.isEmpty()) {
            statusText = "请先导入或粘贴歌词，或使用「AI 自动听写歌词」。"
            return
        }
        if (!senseVoiceAvailable) {
            statusText = "未检测到内置 SenseVoice 语音模型，将改用快速声学对齐。"
            runAcousticLyricAlignment()
            return
        }
        if (analyzing) return
        analyzing = true
        progressPercent = 0
        cancelFlag.set(false)
        statusText = "正在启动 SenseVoice 本地语音模型逐字对齐…"

        analysisJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                val aligned = LyricAligner.alignNeuralCTC(
                    context = getApplication(),
                    input = base,
                    voiceWav = currentSong.voiceFile,
                    pitchMap = currentSong.map,
                    languageCode = langCode,
                    isCancelled = { cancelFlag.get() }
                ) { frac ->
                    val pct = (frac * 100.0).toInt().coerceIn(0, 100)
                    viewModelScope.launch(Dispatchers.Main) {
                        progressPercent = pct
                        statusText = "SenseVoice AI 语音强制对齐中…  $pct%"
                    }
                }
                applyLyrics(aligned, "AI 语音精准逐字对齐完成（${aligned.syllables.size} 音节 · 已缓存）。")
            } catch (_: InterruptedException) {
                withContext(Dispatchers.Main) { statusText = "已取消 AI 歌词对齐。" }
            } catch (e: Throwable) {
                withContext(Dispatchers.Main) { statusText = "AI 语音对齐失败：${e.message}" }
            } finally {
                withContext(Dispatchers.Main) { analyzing = false }
            }
        }
    }

    fun runAutoTranscribeLyrics(langCode: String = "auto") {
        val currentSong = song ?: return
        if (!senseVoiceAvailable) {
            statusText = "未检测到内置 SenseVoice 语音模型，无法自动听写。"
            return
        }
        if (analyzing) return
        analyzing = true
        progressPercent = 0
        cancelFlag.set(false)
        statusText = "正在使用 SenseVoice 本地模型听写人声歌词…"

        analysisJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                val transcribed = LyricAligner.autoTranscribe(
                    context = getApplication(),
                    voiceWav = currentSong.voiceFile,
                    pitchMap = currentSong.map,
                    languageCode = langCode,
                    isCancelled = { cancelFlag.get() }
                ) { frac ->
                    val pct = (frac * 100.0).toInt().coerceIn(0, 100)
                    viewModelScope.launch(Dispatchers.Main) {
                        progressPercent = pct
                        statusText = "AI 语音自动听写歌词中…  $pct%"
                    }
                }
                if (transcribed.syllables.isEmpty()) {
                    withContext(Dispatchers.Main) { statusText = "AI 未在人声轨中识别到清晰的歌词语音。" }
                } else {
                    applyLyrics(transcribed, "AI 听写完成（${transcribed.lines.size} 句 / ${transcribed.syllables.size} 音节 · 已缓存）。")
                }
            } catch (_: InterruptedException) {
                withContext(Dispatchers.Main) { statusText = "已取消 AI 自动听写。" }
            } catch (e: Throwable) {
                withContext(Dispatchers.Main) { statusText = "AI 自动听写失败：${e.message}" }
            } finally {
                withContext(Dispatchers.Main) { analyzing = false }
            }
        }
    }

    private suspend fun applyLyrics(track: LyricTrack, message: String) {
        val currentSong = song ?: return
        val updatedSong = currentSong.copy(lyrics = track)
        SongAnalysis.saveLyricsEdit(updatedSong)
        withContext(Dispatchers.Main) {
            song = updatedSong
            lyrics = track
            statusText = message
            frameTick++
        }
    }

    fun shiftLyricsOffset(deltaSec: Double) {
        val currentSong = song ?: return
        val cur = lyrics ?: return
        viewModelScope.launch(Dispatchers.IO) {
            val shifted = cur.withTimeOffset(deltaSec, currentSong.map)
            val sign = if (deltaSec >= 0) "+" else ""
            applyLyrics(shifted, String.format("已将歌词整体偏移 %s%.2f 秒并更新音高关联。", sign, deltaSec))
        }
    }

    fun editSyllable(index: Int, newStart: Double, newEnd: Double, newText: String) {
        val currentSong = song ?: return
        val cur = lyrics ?: return
        viewModelScope.launch(Dispatchers.IO) {
            val edited = cur.withEditedSyllable(index, newStart, newEnd, newText, currentSong.map)
            applyLyrics(edited, "已更新音节「$newText」的位置与音高并保存缓存。")
        }
    }

    fun clearLyrics() {
        val currentSong = song
        lyrics = null
        if (currentSong != null) {
            val updated = currentSong.copy(lyrics = null)
            song = updated
            viewModelScope.launch(Dispatchers.IO) { SongAnalysis.saveLyricsEdit(updated) }
        }
        statusText = "已清除当前歌曲歌词。"
        frameTick++
    }

    fun toggleNoteLyrics() {
        showNoteLyrics = !showNoteLyrics
        frameTick++
    }

    fun exportEnhancedLrc(uri: Uri) {
        val lrc = lyrics
        if (lrc == null || !lrc.hasSyllables) {
            statusText = "当前暂无逐字对齐歌词可导出，请先运行 AI 或声学逐字对齐。"
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val content = lrc.exportEnhancedLrc()
                getApplication<Application>().contentResolver.openOutputStream(uri)?.use { out ->
                    out.write(content.toByteArray(Charsets.UTF_8))
                }
                withContext(Dispatchers.Main) { statusText = "已导出逐字增强 LRC 歌词文件 (.lrc)。" }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) { statusText = "导出逐字 LRC 失败：${e.message}" }
            }
        }
    }

    // ==================== STANDARD REFERENCE SCORE ====================

    fun getSongMetadata(): SongMetadata? {
        val s = song ?: return null
        return SongMetadata.read(getApplication(), s.sourceUri, s.name)
    }

    fun importReferenceUri(uri: Uri) {
        val currentSong = song
        if (currentSong == null) {
            statusText = "请先导入一首音频歌曲，再导入吉他对照谱。"
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val fileName = resolveFileNameWithExt(uri)
                val bytes = getApplication<Application>().contentResolver.openInputStream(uri)?.use { inp ->
                    val out = java.io.ByteArrayOutputStream()
                    val buf = ByteArray(16384)
                    var total = 0
                    while (true) {
                        val n = inp.read(buf)
                        if (n <= 0) break
                        total += n
                        if (total > 20 * 1024 * 1024) {
                            throw IllegalArgumentException("对照谱文件超过 20 MB，请确认选择的是曲谱文件（.lab / .txt / .mid / .mxl / .xml）")
                        }
                        out.write(buf, 0, n)
                    }
                    out.toByteArray()
                } ?: throw IllegalArgumentException("无法读取对照谱文件")

                if (bytes.isEmpty()) throw IllegalArgumentException("所选对照谱文件为空")

                val low = fileName.lowercase()
                val isMidiMagic = bytes.size >= 4 &&
                    bytes[0] == 'M'.code.toByte() && bytes[1] == 'T'.code.toByte() &&
                    bytes[2] == 'h'.code.toByte() && bytes[3] == 'd'.code.toByte()
                val isZipMagic = bytes.size >= 2 && bytes[0] == 0x50.toByte() && bytes[1] == 0x4B.toByte()
                val headStr = String(bytes, 0, minOf(bytes.size, 256), Charsets.UTF_8).trimStart('\uFEFF', ' ', '\t', '\r', '\n')
                val isXmlMagic = headStr.startsWith("<?xml", ignoreCase = true) || headStr.contains("<score-partwise", ignoreCase = true)
                val isGuitarPro = low.endsWith(".gp") || low.endsWith(".gp3") || low.endsWith(".gp4") ||
                    low.endsWith(".gp5") || low.endsWith(".gpx") ||
                    headStr.contains("FICHIER GUITAR PRO") || headStr.startsWith("BCFZ")

                when {
                    isMidiMagic || low.endsWith(".mid") || low.endsWith(".midi") -> {
                        val (tracks, sugMel, sugCh) = ReferenceScore.inspectMidiTracks(bytes)
                        if (tracks.isEmpty()) {
                            withContext(Dispatchers.Main) { statusText = "MIDI 文件中未检测到任何有效音符轨道。" }
                        } else {
                            withContext(Dispatchers.Main) {
                                pendingMidiDialog = PendingMidiImport(bytes, fileName, tracks, sugMel, sugCh)
                            }
                        }
                    }
                    isGuitarPro -> {
                        withContext(Dispatchers.Main) {
                            statusText = "暂不支持直接解析 Guitar Pro 二进制文件（.gp/.gp5/.gpx），请导出为 .mxl/.mid，或使用文本和弦谱 / .lab 文件导入。"
                        }
                    }
                    isZipMagic || isXmlMagic || low.endsWith(".xml") || low.endsWith(".musicxml") || low.endsWith(".mxl") -> {
                        val rs = ReferenceScore.loadMusicXmlBytes(bytes, fileName, currentSong.map, currentSong.chords, autoAlign = true)
                        applyReferenceScore(rs)
                    }
                    else -> {
                        val text = LyricTrack.decodeBytes(bytes)
                        val rs = ReferenceScore.parseChordText(text, currentSong.map.duration, lyrics, fileName)
                        applyReferenceScore(rs)
                    }
                }
            } catch (e: Throwable) {
                withContext(Dispatchers.Main) { statusText = "导入对照谱失败：${e.message ?: e::class.simpleName}" }
            }
        }
    }

    fun confirmMidiImport(melodyTrack: Int, chordTrack: Int, autoAlign: Boolean) {
        val pending = pendingMidiDialog ?: return
        val currentSong = song ?: return
        pendingMidiDialog = null
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val rs = ReferenceScore.loadMidiBytes(
                    bytes = pending.bytes,
                    sourceName = pending.fileName,
                    melodyTrack = melodyTrack,
                    chordTrack = chordTrack,
                    aiPitch = currentSong.map,
                    aiChords = currentSong.chords,
                    autoAlign = autoAlign
                )
                applyReferenceScore(rs)
            } catch (e: Throwable) {
                withContext(Dispatchers.Main) { statusText = "导入 MIDI 对照谱失败：${e.message}" }
            }
        }
    }

    fun dismissMidiImport() {
        pendingMidiDialog = null
    }

    fun pasteReferenceChords(text: String) {
        val currentSong = song ?: return
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val rs = ReferenceScore.parseChordText(text, currentSong.map.duration, lyrics, "粘贴和弦谱")
                applyReferenceScore(rs)
            } catch (e: Throwable) {
                withContext(Dispatchers.Main) { statusText = "解析和弦谱失败：${e.message}" }
            }
        }
    }

    private suspend fun applyReferenceScore(rs: ReferenceScore) {
        val currentSong = song ?: return
        var nextLyrics = lyrics
        var lyricHint = ""
        if (rs.hasLyrics) {
            val importedLrc = rs.toLyricTrack()?.withAttachedPitches(currentSong.map)
            if (importedLrc != null && importedLrc.hasSyllables) {
                nextLyrics = importedLrc
                lyricHint = " · 已同步导入 ${importedLrc.syllables.size} 音节歌词"
            }
        }
        val updatedSong = currentSong.copy(reference = rs, lyrics = nextLyrics)
        SongAnalysis.saveReferenceEdit(updatedSong)
        if (lyricHint.isNotEmpty()) SongAnalysis.saveLyricsEdit(updatedSong)
        val summary = rs.evaluate(currentSong.map, currentSong.chords).formatSummary()
        val alignHint = if (rs.usedLyricAlignment) "（已按歌词自动对齐）" else if (abs(rs.timeOffset) > 0.01) String.format("（偏移 %+.2fs）", rs.timeOffset) else ""
        withContext(Dispatchers.Main) {
            song = updatedSong
            lyrics = nextLyrics
            showReference = true
            statusText = "已加载对照谱「${rs.sourceName}」$alignHint：$summary$lyricHint"
            frameTick++
        }
    }

    fun adjustReferenceOffset(newOffset: Double) {
        val currentSong = song ?: return
        val rs = currentSong.reference ?: return
        rs.timeOffset = newOffset.coerceIn(-30.0, 30.0)
        viewModelScope.launch(Dispatchers.IO) { SongAnalysis.saveReferenceEdit(currentSong) }
        val summary = rs.evaluate(currentSong.map, currentSong.chords).formatSummary()
        statusText = String.format("对照谱时间偏移：%+.2f 秒 · %s", rs.timeOffset, summary)
        frameTick++
    }

    fun autoAlignReference() {
        val currentSong = song ?: return
        val rs = currentSong.reference ?: return
        viewModelScope.launch(Dispatchers.IO) {
            val best = rs.estimateBestOffset(currentSong.map, currentSong.chords)
            rs.timeOffset = best
            SongAnalysis.saveReferenceEdit(currentSong)
            val summary = rs.evaluate(currentSong.map, currentSong.chords).formatSummary()
            withContext(Dispatchers.Main) {
                statusText = String.format("已自动对齐对照谱（偏移 %+.2f 秒）：%s", best, summary)
                frameTick++
            }
        }
    }

    fun clearReference() {
        val currentSong = song ?: return
        val updated = currentSong.copy(reference = null)
        song = updated
        viewModelScope.launch(Dispatchers.IO) { SongAnalysis.saveReferenceEdit(updated) }
        statusText = "已清除标准对照谱。"
        frameTick++
    }

    fun toggleReference() {
        showReference = !showReference
        frameTick++
    }

    fun referenceMetricsSummary(): String? {
        val currentSong = song ?: return null
        val rs = currentSong.reference ?: return null
        val m = rs.evaluate(currentSong.map, currentSong.chords)
        return buildString {
            append("来源：").append(rs.sourceName).append('\n')
            append(String.format("时间偏移：%+.2f 秒\n", rs.timeOffset))
            append("对照人声音符：").append(rs.notes.size).append(" 个  |  对照和弦：").append(rs.chordCount).append(" 段\n\n")
            append(m.formatSummary())
        }
    }

    // ==================== MANUAL IN-CHART EDITING ====================

    fun editChordReplace(segIndex: Int, root: Int, quality: ChordQuality) {
        val currentSong = song ?: return
        val nextChords = currentSong.chords.withReplacedSegment(segIndex, root, quality)
        val updated = currentSong.copy(chords = nextChords)
        song = updated
        viewModelScope.launch(Dispatchers.IO) { SongAnalysis.saveChordEdit(updated) }
        val label = if (root < 0) "N.C." else ChordMap.formatChord(root, quality, transpose, guitarCapo)
        statusText = "已手动修改和弦段为「$label」并保存到缓存。"
        frameTick++
    }

    fun editChordSplit(segIndex: Int, splitTime: Double) {
        val currentSong = song ?: return
        val nextChords = currentSong.chords.withSplitAt(segIndex, splitTime)
        val updated = currentSong.copy(chords = nextChords)
        song = updated
        viewModelScope.launch(Dispatchers.IO) { SongAnalysis.saveChordEdit(updated) }
        statusText = "已在 ${formatTime(splitTime)} 处拆分和弦段。"
        frameTick++
    }

    fun editChordMergeNext(segIndex: Int) {
        val currentSong = song ?: return
        val nextChords = currentSong.chords.withMergedNext(segIndex)
        val updated = currentSong.copy(chords = nextChords)
        song = updated
        viewModelScope.launch(Dispatchers.IO) { SongAnalysis.saveChordEdit(updated) }
        statusText = "已合并相邻和弦段。"
        frameTick++
    }

    fun resetAutoChords() {
        val currentSong = song ?: return
        if (analyzing) return
        analyzing = true
        progressPercent = 40
        cancelFlag.set(false)
        statusText = "正在重新识别伴奏吉他和弦…"
        analysisJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                val fresh = SongAnalysis.recomputeChords(currentSong) { cancelFlag.get() }
                withContext(Dispatchers.Main) {
                    song = currentSong.copy(chords = fresh)
                    statusText = "已还原 AI 自动识别和弦（${fresh.keySummary()} 调）。"
                    frameTick++
                }
            } catch (_: InterruptedException) {
                withContext(Dispatchers.Main) { statusText = "已取消还原和弦。" }
            } catch (e: Throwable) {
                withContext(Dispatchers.Main) { statusText = "还原和弦失败：${e.message}" }
            } finally {
                withContext(Dispatchers.Main) { analyzing = false }
            }
        }
    }

    fun editMelodyShift(start: Double, end: Double, semitones: Int) {
        val currentSong = song ?: return
        val nextMap = currentSong.map.withShiftedRange(start, end, semitones)
        val nextLrc = lyrics?.withAttachedPitches(nextMap)
        val updated = currentSong.copy(map = nextMap, lyrics = nextLrc)
        song = updated
        lyrics = nextLrc
        viewModelScope.launch(Dispatchers.IO) {
            SongAnalysis.savePitchEdit(updated)
            if (nextLrc != null) SongAnalysis.saveLyricsEdit(updated)
        }
        val dir = if (semitones > 0) "升 +$semitones" else "降 $semitones"
        statusText = "已将区间 ${formatTime(start)}–${formatTime(end)} 的人声曲线${dir}半音并保存缓存。"
        frameTick++
    }

    fun editMelodyClear(start: Double, end: Double) {
        val currentSong = song ?: return
        val nextMap = currentSong.map.withClearedRange(start, end)
        val nextLrc = lyrics?.withAttachedPitches(nextMap)
        val updated = currentSong.copy(map = nextMap, lyrics = nextLrc)
        song = updated
        lyrics = nextLrc
        viewModelScope.launch(Dispatchers.IO) {
            SongAnalysis.savePitchEdit(updated)
            if (nextLrc != null) SongAnalysis.saveLyricsEdit(updated)
        }
        statusText = "已清除区间 ${formatTime(start)}–${formatTime(end)} 的误检音符并保存缓存。"
        frameTick++
    }

    fun resetAutoPitch() {
        val currentSong = song ?: return
        if (analyzing) return
        analyzing = true
        progressPercent = 30
        cancelFlag.set(false)
        statusText = "正在重新提取人声旋律曲线…"
        analysisJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                val fresh = SongAnalysis.recomputePitch(getApplication(), currentSong) { cancelFlag.get() }
                val nextLrc = lyrics?.withAttachedPitches(fresh)
                val updated = currentSong.copy(map = fresh, lyrics = nextLrc)
                if (nextLrc != null) SongAnalysis.saveLyricsEdit(updated)
                withContext(Dispatchers.Main) {
                    song = updated
                    lyrics = nextLrc
                    statusText = "已还原 AI 自动提取的人声旋律。"
                    frameTick++
                }
            } catch (_: InterruptedException) {
                withContext(Dispatchers.Main) { statusText = "已取消还原人声曲线。" }
            } catch (e: Throwable) {
                withContext(Dispatchers.Main) { statusText = "还原人声曲线失败：${e.message}" }
            } finally {
                withContext(Dispatchers.Main) { analyzing = false }
            }
        }
    }

    fun toggleRhythm() {
        showRhythm = !showRhythm
        frameTick++
    }

    fun exportMidi(uri: Uri) {
        val currentSong = song ?: return
        if (currentSong.map.notes.isEmpty()) return
        viewModelScope.launch(Dispatchers.IO) {
            try {
                getApplication<Application>().contentResolver.openOutputStream(uri)?.use { out ->
                    MidiExporter.write(currentSong.map, out, lyrics)
                }
                val lrcHint = if (lyrics?.hasSyllables == true) "（含逐字歌词事件）" else ""
                withContext(Dispatchers.Main) { statusText = "已导出标准人声 MIDI 文件$lrcHint。" }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) { statusText = "导出 MIDI 失败：${e.message}" }
            }
        }
    }

    fun exportDualMidi(uri: Uri) {
        val currentSong = song ?: return
        viewModelScope.launch(Dispatchers.IO) {
            try {
                getApplication<Application>().contentResolver.openOutputStream(uri)?.use { out ->
                    MidiExporter.writeWithChords(currentSong.map, currentSong.chords, transpose, out, lyrics)
                }
                val lrcHint = if (lyrics?.hasSyllables == true) "（含逐字歌词事件）" else ""
                withContext(Dispatchers.Main) { statusText = "已导出人声旋律 + 钢弦吉他伴奏双轨 MIDI$lrcHint。" }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) { statusText = "导出双轨 MIDI 失败：${e.message}" }
            }
        }
    }

    fun exportChordSheet(uri: Uri) {
        val currentSong = song ?: return
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val text = currentSong.chords.exportSheet(currentSong.name, transpose, guitarCapo, lyrics)
                getApplication<Application>().contentResolver.openOutputStream(uri)?.use { out ->
                    out.write(text.toByteArray(Charsets.UTF_8))
                }
                withContext(Dispatchers.Main) { statusText = "已导出吉他和弦伴奏谱 (.txt)。" }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) { statusText = "导出和弦谱失败：${e.message}" }
            }
        }
    }

    fun togglePlay() {
        if (liveMode) { toggleLivePause(); return }
        if (song == null || analyzing) return
        if (transport.playing) {
            transport.pause()
            playing = false
            position = transport.position
        } else {
            transport.play()
            playing = true
        }
    }

    fun seekTo(seconds: Double) {
        if (song == null) return
        transport.seek(seconds)
        position = transport.position
        frameTick++
    }

    fun switchTrack(mode: Int) {
        val s = song ?: return
        if (trackMode == mode) return
        if ((mode == 1 || mode == 2) && !s.isolated) return
        val target = when (mode) {
            1 -> s.voiceFile
            2 -> s.accompanimentFile ?: return
            else -> s.mixFile
        }
        trackMode = mode
        transport.switchSource(target)
        position = transport.position
    }

    fun cycleLoop() {
        if (song == null) return
        val t = position
        if (loopStart == null) {
            loopStart = t
            loopEnd = null
            transport.loopStart = t
            transport.loopEnd = null
            statusText = "已设循环起点 A (${formatTime(t)})，定位到终点后再点一次设 B 点。"
        } else if (loopEnd == null) {
            if (t <= loopStart!! + 0.25) {
                statusText = "B 点需要晚于 A 点至少 0.3 秒。"
                return
            }
            loopEnd = t
            transport.loopEnd = t
            statusText = "AB 循环已开启：${formatTime(loopStart!!)} — ${formatTime(t)}。"
        } else {
            loopStart = null
            loopEnd = null
            transport.clearLoop()
            statusText = "已清除 AB 循环。"
        }
        frameTick++
    }

    fun updateSpeed(rate: Double) {
        speed = rate
        transport.speed = rate
    }

    fun updateTranspose(semi: Int) {
        transpose = semi
        transport.transpose = semi
        frameTick++
    }

    fun updateWindow(sec: Double) {
        windowSeconds = sec
        frameTick++
    }

    fun setDisplayMode(jianpu: Boolean, root: Int = keyRoot) {
        showJianpu = jianpu
        keyRoot = root
        frameTick++
    }

    fun togglePianoKeys() {
        showPianoKeys = !showPianoKeys
        frameTick++
    }

    fun toggleChords() {
        showChords = !showChords
        frameTick++
    }

    fun toggleFretboard() {
        showFretboard = !showFretboard
        frameTick++
    }

    fun setCapo(fret: Int, recommended: Boolean = false) {
        guitarCapo = fret.coerceIn(0, 11)
        val s = song
        if (s != null) {
            val shaped = (((s.chords.keyRoot + transpose - guitarCapo) % 12) + 12) % 12
            val shapedName = ChordMap.rootName(shaped) + if (s.chords.keyMinor) "m" else ""
            statusText = if (guitarCapo == 0) {
                "已切换为免变调夹（按实际调显示吉他指法）。"
            } else {
                "${if (recommended) "已应用推荐" else "已设置"}变调夹 Capo $guitarCapo 品（采用 $shapedName 调开放指法）。"
            }
        }
        frameTick++
    }

    fun applyRecommendedCapo() {
        val s = song ?: return
        setCapo(s.chords.recommendCapo(transpose), recommended = true)
    }

    fun clearUserTrace() {
        session?.reset()
        statusText = "已清除本次跟唱轨迹与评分。"
        traceVersion++
        frameTick++
    }

    fun toggleLivePitchMode() {
        if (analyzing) return
        if (liveMode) exitLivePitchMode(stopMic = true)
        else enterLivePitchMode()
    }

    fun enterLivePitchMode() {
        if (analyzing) return
        if (transport.playing) {
            transport.pause()
            playing = false
        }
        PlaybackCaptureService.stop(getApplication())
        try {
            mic.start()
        } catch (e: Exception) {
            statusText = "无法开启麦克风：${e.message}"
            return
        }
        liveSource = LiveInputSource.Microphone
        liveMode = true
        livePaused = false
        micActive = true
        liveTrack.reset()
        liveRefTrack.reset()
        dualScoreSum = 0.0
        dualScoredFrames = 0
        liveDualScore = -1
        liveElapsedBase = 0.0
        liveClockStartSec = System.nanoTime() / 1_000_000_000.0
        liveSeconds = 0.0
        liveUserMidi = Float.NaN
        liveRefMidi = Float.NaN
        lastRecordedMicMidi = Float.NaN
        if (scaleGuide == ScaleGuide.Off && !scaleUserTouched) {
            scaleGuide = ScaleGuide.Major
            scaleRoot = keyRoot
        }
        statusText = "实时测音已开启（纯 YIN 极低延迟）：无需播放音频，直接对着麦克风发声即可。"
        traceVersion++
        frameTick++
    }

    fun enterSystemLoopbackMode(resultCode: Int, resultData: Intent) {
        if (analyzing) return
        if (!PlaybackCaptureService.isSupported()) {
            statusText = "手机内录需要 Android 10 及以上系统。"
            return
        }
        if (transport.playing) {
            transport.pause()
            playing = false
        }
        mic.stop()
        try {
            PlaybackCaptureService.start(getApplication(), resultCode, resultData, loopbackVocalFocus)
        } catch (e: Exception) {
            statusText = "无法启动手机内录：${e.message}"
            return
        }
        liveSource = LiveInputSource.SystemLoopback
        liveMode = true
        livePaused = false
        micActive = true
        liveTrack.reset()
        liveRefTrack.reset()
        dualScoreSum = 0.0
        dualScoredFrames = 0
        liveDualScore = -1
        val now = System.nanoTime() / 1_000_000_000.0
        loopbackStartWallSec = now
        liveElapsedBase = 0.0
        liveClockStartSec = now
        liveSeconds = 0.0
        liveUserMidi = Float.NaN
        liveRefMidi = Float.NaN
        lastRecordedMicMidi = Float.NaN
        if (scaleGuide == ScaleGuide.Off && !scaleUserTouched) {
            scaleGuide = ScaleGuide.Major
            scaleRoot = keyRoot
        }
        statusText = "手机内录已开启：可用分屏/小窗播放 B站/浏览器声音实时测音（版权音乐 App 可能禁止内录）。"
        traceVersion++
        frameTick++
    }

    fun enterDualLiveMode(resultCode: Int, resultData: Intent) {
        if (analyzing) return
        if (!PlaybackCaptureService.isSupported()) {
            statusText = "双路实时跟唱（含手机内录）需要 Android 10 及以上系统。"
            return
        }
        if (transport.playing) {
            transport.pause()
            playing = false
        }
        try {
            if (!mic.active) mic.start()
            PlaybackCaptureService.start(getApplication(), resultCode, resultData, loopbackVocalFocus)
        } catch (e: Exception) {
            mic.stop()
            PlaybackCaptureService.stop(getApplication())
            statusText = "无法启动双路实时跟唱：${e.message}"
            return
        }
        liveSource = LiveInputSource.Dual
        liveMode = true
        livePaused = false
        micActive = true
        liveTrack.reset()
        liveRefTrack.reset()
        dualScoreSum = 0.0
        dualScoredFrames = 0
        liveDualScore = -1
        val now = System.nanoTime() / 1_000_000_000.0
        loopbackStartWallSec = now
        liveElapsedBase = 0.0
        liveClockStartSec = now
        liveSeconds = 0.0
        liveUserMidi = Float.NaN
        liveRefMidi = Float.NaN
        lastRecordedMicMidi = Float.NaN
        if (scaleGuide == ScaleGuide.Off && !scaleUserTouched) {
            scaleGuide = ScaleGuide.Major
            scaleRoot = keyRoot
        }
        statusText = "双路实时跟唱已开启（请戴耳机防串音）：金色宽带/菱形 ◇ = 手机内录，青绿/珊瑚红细线/圆点 ● = 你的麦克风。"
        traceVersion++
        frameTick++
    }

    fun onLoopbackPermissionDenied() {
        statusText = "已取消系统内录授权。"
    }

    fun toggleLoopbackVocalFocus() {
        loopbackVocalFocus = !loopbackVocalFocus
        PlaybackCaptureBridge.vocalFocus = loopbackVocalFocus
        statusText = if (loopbackVocalFocus) {
            "已开启内录快速人声分离：测音时会根据频谱和谐波特征减弱伴奏干扰。"
        } else {
            "已关闭内录快速人声分离：内录将直接测量原始混音的音高。"
        }
        frameTick++
    }

    fun toggleDualOctaveEquivalent() {
        dualOctaveEquivalent = !dualOctaveEquivalent
        if (liveMode && liveSource == LiveInputSource.Dual) {
            recalculateDualScore()
            traceVersion++
        }
        statusText = if (dualOctaveEquivalent) {
            "已开启双路八度等效：相差整数八度时仍按音准计分与着色。"
        } else {
            "已关闭双路八度等效：双路跟唱按绝对音高严格计分与着色。"
        }
        frameTick++
    }

    fun updateMicDelayMs(ms: Int) {
        val clamped = ms.coerceIn(0, 300)
        micDelayMs = clamped
        session?.breakPhrase()
        if (liveMode && liveSource == LiveInputSource.Dual) {
            liveTrack.breakPhrase()
        }
        statusText = "跟唱与双路测音轨迹将额外提前 $clamped ms，适用于耳机或蓝牙延迟。"
        frameTick++
    }

    internal fun recalculateDualScore() {
        dualScoreSum = 0.0
        dualScoredFrames = 0
        if (liveTrack.count > 0 && liveRefTrack.count > 0) {
            var t = liveTrack.originSeconds
            val end = liveTrack.duration + 1e-9
            while (t <= end) {
                val u = liveTrack.at(t)
                if (!u.isNaN()) {
                    val rp = liveRefTrack.atNearest(t, 0.030)
                    if (!rp.isNaN()) {
                        val acc = PitchSession.frameAccuracy(u, rp, dualOctaveEquivalent)
                        if (!acc.isNaN()) {
                            dualScoreSum += acc
                            dualScoredFrames++
                        }
                    }
                }
                t += 0.020
            }
        }
        liveDualScore = if (dualScoredFrames >= 8) {
            ((100.0 * dualScoreSum / dualScoredFrames) + 0.5).toInt()
        } else -1
    }

    companion object {
        fun alignDualMicTime(cur: Double, nowSec: Double, frameTimeSec: Double, delayMs: Int): Double =
            cur - kotlin.math.max(0.0, nowSec - (frameTimeSec - delayMs / 1000.0))
    }

    fun exitLivePitchMode(stopMic: Boolean = true, customMessage: String? = null) {
        if (!liveMode) return
        liveMode = false
        livePaused = false
        liveUserMidi = Float.NaN
        liveRefMidi = Float.NaN
        liveDualScore = -1
        dualScoreSum = 0.0
        dualScoredFrames = 0
        lastRecordedMicMidi = Float.NaN
        if (stopMic) {
            mic.stop()
            PlaybackCaptureService.stop(getApplication())
            micActive = false
        } else {
            micActive = false
        }
        if (customMessage != null) {
            statusText = customMessage
        } else if (song != null) {
            position = transport.position
            statusText = "已退出实时测音，返回歌曲视图。"
        } else {
            statusText = "已退出实时测音。"
        }
        traceVersion++
        frameTick++
    }

    fun toggleLivePause() {
        if (!liveMode) return
        livePaused = !livePaused
        if (livePaused) {
            liveElapsedBase = liveSeconds
            liveTrack.breakPhrase()
            liveRefTrack.breakPhrase()
            liveUserMidi = Float.NaN
            liveRefMidi = Float.NaN
            lastRecordedMicMidi = Float.NaN
            statusText = "已冻结实时曲线：点击谱面或拖动底部进度条可回看刚才的音高。"
        } else {
            val dur = liveDuration
            liveElapsedBase = dur
            liveSeconds = dur
            liveClockStartSec = System.nanoTime() / 1_000_000_000.0
            statusText = "已恢复实时测音。"
        }
        traceVersion++
        frameTick++
    }

    fun clearLiveTrace() {
        if (!liveMode) return
        liveTrack.reset()
        liveRefTrack.reset()
        dualScoreSum = 0.0
        dualScoredFrames = 0
        liveDualScore = -1
        liveElapsedBase = 0.0
        liveClockStartSec = System.nanoTime() / 1_000_000_000.0
        liveSeconds = 0.0
        liveUserMidi = Float.NaN
        liveRefMidi = Float.NaN
        lastRecordedMicMidi = Float.NaN
        statusText = "已清空实时测音曲线。"
        traceVersion++
        frameTick++
    }

    fun seekLive(seconds: Double) {
        if (!liveMode || !livePaused) return
        liveSeconds = seconds.coerceIn(liveOrigin, kotlin.math.max(liveOrigin, liveDuration))
        frameTick++
    }

    fun updateScaleGuide(guide: ScaleGuide, root: Int = scaleRoot, syncJianpu: Boolean = false) {
        scaleUserTouched = true
        val normRoot = ((root % 12) + 12) % 12
        scaleGuide = guide
        scaleRoot = normRoot
        if (syncJianpu) {
            showJianpu = true
            keyRoot = normRoot
        }
        statusText = if (guide == ScaleGuide.Off) "已关闭音阶参考线。"
        else "已开启音阶参考线：${guide.fullLabel(normRoot)}。"
        frameTick++
    }

    fun applySongKeyToScale() {
        val s = song ?: return
        val effRoot = (((s.chords.keyRoot + transpose) % 12) + 12) % 12
        val target = if (s.chords.keyMinor) ScaleGuide.Minor else ScaleGuide.Major
        updateScaleGuide(target, effRoot)
    }

    fun toggleMic() {
        if (liveMode) {
            exitLivePitchMode(stopMic = true)
            return
        }
        if (micActive) {
            mic.stop()
            micActive = false
            liveUserMidi = Float.NaN
            lastRecordedMicMidi = Float.NaN
            statusText = "已关闭麦克风跟唱。"
        } else {
            try {
                mic.start()
                micActive = true
                statusText = "麦克风已开启：播放并跟唱，谱面将实时绘制音高曲线并打分。"
            } catch (e: Exception) {
                statusText = "无法开启麦克风：${e.message}"
            }
        }
        traceVersion++
        frameTick++
    }

    override fun onCleared() {
        PlaybackCaptureBridge.onExternalStop = null
        PlaybackCaptureService.stop(getApplication())
        cancelFlag.set(true)
        bgCancelFlag.set(true)
        analysisJob?.cancel()
        bgJob?.cancel()
        bgExecutor.shutdownNow()
        mic.close()
        transport.close()
        releaseInferenceCaches()
        super.onCleared()
    }
}
