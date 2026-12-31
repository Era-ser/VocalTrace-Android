package com.vocaltrace.android.engine

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

data class Song(
    val name: String,
    val sourceUri: Uri,
    val folder: File,
    val mixFile: File,
    val voiceFile: File,
    val accompanimentFile: File?,
    val isolated: Boolean,
    val cached: Boolean,
    val map: PitchMap,
    val chords: ChordMap,
    val rhythm: RhythmMap = RhythmMap(map.duration, 0.0, DoubleArray(0), emptyArray()),
    val reference: ReferenceScore? = null,
    val lyrics: LyricTrack? = null
)

object SongAnalysis {
    private const val CACHE_VERSION = "v3"
    private const val PITCH_CACHE = "pitch_v7.bin"
    private const val CHORD_CACHE = "chords_v3.bin"
    private const val RHYTHM_CACHE = "rhythm_v2.bin"
    private const val REF_CACHE = "reference_v1.bin"
    private const val LYRICS_CACHE = "lyrics_v1.bin"

    fun cacheRoot(context: Context): File = File(context.cacheDir, "vocaltrace_cache")

    fun getCacheSizeBytes(context: Context): Long {
        val root = cacheRoot(context)
        if (!root.exists()) return 0L
        return root.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }

    fun formatBytes(bytes: Long): String = when {
        bytes < 1024L * 1024L -> String.format("%.1f KB", bytes / 1024.0)
        bytes < 1024L * 1024L * 1024L -> String.format("%.1f MB", bytes / (1024.0 * 1024.0))
        else -> String.format("%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0))
    }

    fun clearCache(context: Context, keepFolder: File? = null): Int {
        val root = cacheRoot(context)
        if (!root.exists()) return 0
        var removed = 0
        val keepPath = keepFolder?.canonicalPath
        root.listFiles()?.forEach { dir ->
            if (dir.isDirectory && dir.canonicalPath != keepPath) {
                if (dir.deleteRecursively()) removed++
            }
        }
        return removed
    }

    fun isCached(context: Context, uri: Uri, separate: Boolean): Boolean {
        return try {
            val effSep = separate && (MdxSeparator.isAvailable(context) || SpleeterSeparator.isAvailable(context))
            val key = computeCacheKey(context, uri, effSep)
            val folder = File(cacheRoot(context), key)
            File(folder, "ready.flag").exists() &&
                File(folder, "mix.wav").exists() &&
                File(folder, PITCH_CACHE).exists() &&
                File(folder, CHORD_CACHE).exists() &&
                File(folder, RHYTHM_CACHE).exists() &&
                (!effSep || (File(folder, "voice.wav").exists() && File(folder, "acc.wav").exists()))
        } catch (_: Exception) {
            false
        }
    }

    fun resolveDisplayName(context: Context, uri: Uri): String {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val raw = c.getString(0)
                if (!raw.isNullOrBlank()) {
                    val dot = raw.lastIndexOf('.')
                    return if (dot > 0) raw.substring(0, dot) else raw
                }
            }
        }
        val seg = uri.lastPathSegment ?: "未命名歌曲"
        val slash = seg.lastIndexOf('/')
        val clean = if (slash >= 0) seg.substring(slash + 1) else seg
        val dot = clean.lastIndexOf('.')
        return if (dot > 0) clean.substring(0, dot) else clean
    }

    private fun computeCacheKey(context: Context, uri: Uri, separate: Boolean): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(65536)
        context.contentResolver.openInputStream(uri)?.use { inp ->
            while (true) {
                val n = inp.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        val hash = md.digest()
        val sb = StringBuilder(48)
        sb.append(CACHE_VERSION).append(if (separate) "_sep_" else "_dry_")
        for (i in 0 until 16) sb.append(String.format("%02x", hash[i]))
        return sb.toString()
    }

    private fun safeSave(file: File, write: (File) -> Unit) {
        val tmp = File(file.parentFile, "${file.name}.tmp")
        try {
            write(tmp)
            if (file.exists()) file.delete()
            if (!tmp.renameTo(file)) {
                tmp.copyTo(file, overwrite = true)
                tmp.delete()
            }
        } catch (_: Exception) {
            try { if (tmp.exists()) tmp.delete() } catch (_: Exception) {}
        }
    }

    /**
     * Runs PitchTracker concurrently with ChordTracker -> RhythmTracker to cut post-separation
     * latency on multi-core big-core SoCs (e.g. Dimensity 9500).
     */
    private fun computeMapsParallel(
        context: Context,
        voiceFile: File,
        mixFile: File?,
        accFile: File?,
        chordSource: File,
        existingPitch: PitchMap?,
        existingChords: ChordMap?,
        existingRhythm: RhythmMap?,
        pitchFile: File,
        chordFile: File,
        rhythmFile: File,
        startPct: Int,
        background: Boolean,
        isCancelled: () -> Boolean,
        onProgress: (Int, String) -> Unit
    ): Triple<PitchMap, ChordMap, RhythmMap> {
        val needPitch = existingPitch == null || (!existingPitch.neural && NeuralPitch.hasAnyModel(context))
        val needChords = existingChords == null
        val needRhythm = existingRhythm == null || needChords ||
            (existingPitch != null && abs(existingRhythm.duration - existingPitch.duration) > 0.01)

        var outMap = existingPitch
        var outChords = existingChords
        var outRhythm = existingRhythm
        val engineLabel = NeuralPitch.engineName(context)

        if (needPitch && (needChords || needRhythm)) {
            val progLock = Any()
            var pitchFrac = 0.0
            var accFrac = 0.0
            val lastPct = AtomicInteger(startPct)
            val linkedCancel = AtomicBoolean(false)
            val checkCancel = { linkedCancel.get() || isCancelled() }

            fun report(msg: String) {
                synchronized(progLock) {
                    val merged = (0.72 * pitchFrac + 0.28 * accFrac).coerceIn(0.0, 1.0)
                    var pct = startPct + ((99 - startPct) * merged).toInt()
                    val prev = lastPct.get()
                    if (pct < prev) pct = prev else lastPct.set(pct)
                    onProgress(pct, msg)
                }
            }

            val pool = Executors.newSingleThreadExecutor()
            val accErr = AtomicReference<Throwable?>(null)
            val accFuture = pool.submit(Callable {
                try {
                    var freshChords = outChords
                    if (needChords) {
                        freshChords = ChordTracker.read(chordSource, checkCancel) { f ->
                            synchronized(progLock) { accFrac = 0.5 * f }
                            report("正在并行识别人声音高与吉他和弦")
                        }
                        if (checkCancel()) throw InterruptedException("Cancelled")
                        outChords = freshChords
                        safeSave(chordFile) { freshChords.save(it) }
                    }
                    if (needRhythm && freshChords != null) {
                        val freshRhythm = RhythmTracker.read(chordSource, freshChords, checkCancel) { f ->
                            synchronized(progLock) { accFrac = if (needChords) (0.5 + 0.5 * f) else f }
                            report("正在并行分析音高与拍点扫弦")
                        }
                        if (checkCancel()) throw InterruptedException("Cancelled")
                        outRhythm = freshRhythm
                        safeSave(rhythmFile) { freshRhythm.save(it) }
                    }
                } catch (e: Throwable) {
                    accErr.set(e)
                    linkedCancel.set(true)
                    throw e
                }
            })

            var pitchErr: Throwable? = null
            try {
                val freshMap = PitchTracker.read(
                    voiceFile = voiceFile,
                    mixFile = mixFile,
                    accFile = accFile,
                    isCancelled = checkCancel,
                    onProgress = { f ->
                        synchronized(progLock) { pitchFrac = f }
                        report(if (f < 0.68) "正在用 $engineLabel 分析人声音高" else "正在跟踪音高并划分音符")
                    },
                    context = context,
                    background = background
                )
                if (checkCancel()) throw InterruptedException("Cancelled")
                outMap = freshMap
                safeSave(pitchFile) { freshMap.save(it) }
            } catch (e: Throwable) {
                pitchErr = e
                linkedCancel.set(true)
            }

            try {
                accFuture.get()
            } catch (e: Throwable) {
                if (pitchErr == null) {
                    val cause = accErr.get() ?: e.cause ?: e
                    if (cause is InterruptedException) throw cause
                    throw cause
                }
            } finally {
                pool.shutdownNow()
            }
            if (pitchErr != null) throw pitchErr
        } else {
            val chordStart = startPct + (99 - startPct) * 72 / 100
            val rhythmStart = startPct + (99 - startPct) * 86 / 100
            if (needPitch) {
                outMap = PitchTracker.read(
                    voiceFile = voiceFile,
                    mixFile = mixFile,
                    accFile = accFile,
                    isCancelled = isCancelled,
                    onProgress = { frac ->
                        val p = startPct + ((chordStart - startPct) * frac).toInt()
                        onProgress(p, if (frac < 0.68) "正在用 $engineLabel 分析人声音高" else "正在跟踪音高并划分音符")
                    },
                    context = context,
                    background = background
                )
                if (isCancelled()) throw InterruptedException("Cancelled")
                safeSave(pitchFile) { outMap!!.save(it) }
            }
            if (needChords) {
                outChords = ChordTracker.read(chordSource, isCancelled) { frac ->
                    val p = chordStart + ((rhythmStart - chordStart) * frac).toInt()
                    onProgress(p, "正在识别吉他伴奏和弦与调性")
                }
                if (isCancelled()) throw InterruptedException("Cancelled")
                safeSave(chordFile) { outChords!!.save(it) }
            }
        }

        val finalMap = outMap!!
        val finalChords = outChords!!
        if (outRhythm == null || abs(outRhythm!!.duration - finalMap.duration) > 0.01) {
            val rhythmStart = startPct + (99 - startPct) * 86 / 100
            outRhythm = RhythmTracker.read(chordSource, finalChords, isCancelled) { frac ->
                val p = rhythmStart + ((99 - rhythmStart) * frac).toInt()
                onProgress(p, "正在检测拍点和吉他扫弦")
            }
            if (isCancelled()) throw InterruptedException("Cancelled")
            safeSave(rhythmFile) { outRhythm!!.save(it) }
        }
        return Triple(finalMap, finalChords, outRhythm!!)
    }

    fun run(
        context: Context,
        uri: Uri,
        separate: Boolean,
        isCancelled: () -> Boolean,
        onProgress: (Int, String) -> Unit,
        background: Boolean = false
    ): Song {
        val name = resolveDisplayName(context, uri)
        val root = cacheRoot(context)
        if (!root.exists()) root.mkdirs()

        val canSeparate = MdxSeparator.isAvailable(context) || SpleeterSeparator.isAvailable(context)
        val effectiveSeparate = separate && canSeparate

        onProgress(0, "正在检查本地缓存")
        val key = computeCacheKey(context, uri, effectiveSeparate)
        val folder = File(root, key)
        val readyFlag = File(folder, "ready.flag")
        val mixFile = File(folder, "mix.wav")
        val voiceFile = if (effectiveSeparate) File(folder, "voice.wav") else mixFile
        val accFile = if (effectiveSeparate) File(folder, "acc.wav") else null
        val pitchFile = File(folder, PITCH_CACHE)
        val chordFile = File(folder, CHORD_CACHE)
        val legacyChordFile = File(folder, "chords.bin")
        val rhythmFile = File(folder, RHYTHM_CACHE)
        val refFile = File(folder, REF_CACHE)
        val lyricsFile = File(folder, LYRICS_CACHE)

        // Instant cache hit & partial repair without re-running separation
        if (readyFlag.exists() && mixFile.exists() &&
            (!effectiveSeparate || (voiceFile.exists() && accFile != null && accFile.exists()))
        ) {
            try {
                if (isCancelled()) throw InterruptedException("Cancelled")
                val cachedPitch = if (pitchFile.exists()) try { PitchMap.load(pitchFile) } catch (_: Exception) { null } else null
                val chordSrc = if (effectiveSeparate && accFile != null) accFile else mixFile
                val cachedChords = when {
                    chordFile.exists() -> try { ChordMap.load(chordFile) } catch (_: Exception) { null }
                    legacyChordFile.exists() -> try {
                        ChordMap.load(legacyChordFile).also { safeSave(chordFile) { tmp -> it.save(tmp) } }
                    } catch (_: Exception) { null }
                    else -> null
                }
                val cachedRhythm = if (cachedChords != null && rhythmFile.exists()) {
                    try { RhythmMap.load(rhythmFile) } catch (_: Exception) { null }
                } else null
                val ref = if (refFile.exists()) try { ReferenceScore.load(refFile) } catch (_: Exception) { null } else null
                val lrc = if (lyricsFile.exists()) try { LyricTrack.loadCache(lyricsFile) } catch (_: Exception) { null } else null

                val (map, chords, rhythm) = computeMapsParallel(
                    context = context,
                    voiceFile = voiceFile,
                    mixFile = if (effectiveSeparate) mixFile else null,
                    accFile = accFile,
                    chordSource = chordSrc,
                    existingPitch = cachedPitch,
                    existingChords = cachedChords,
                    existingRhythm = cachedRhythm,
                    pitchFile = pitchFile,
                    chordFile = chordFile,
                    rhythmFile = rhythmFile,
                    startPct = 0,
                    background = background,
                    isCancelled = isCancelled,
                    onProgress = onProgress
                )
                onProgress(100, "已从本地缓存秒开")
                return Song(name, uri, folder, mixFile, voiceFile, accFile, effectiveSeparate, true, map, chords, rhythm, ref, lrc)
            } catch (e: InterruptedException) {
                throw e
            } catch (_: Exception) {
                // Rebuild corrupted cache
            }
        }

        if (!folder.exists()) folder.mkdirs()
        if (readyFlag.exists()) readyFlag.delete()

        onProgress(1, "正在解码音频")
        AudioDecoder.decodeToWav(context, uri, mixFile, isCancelled) { pct ->
            onProgress(pct, "正在解码音频")
        }
        if (isCancelled()) throw InterruptedException("Cancelled")

        if (effectiveSeparate && accFile != null) {
            if (MdxSeparator.isAvailable(context)) {
                MdxSeparator.separate(
                    context = context,
                    mixWav = mixFile,
                    voiceWav = voiceFile,
                    accWav = accFile,
                    isCancelled = isCancelled,
                    onProgress = onProgress,
                    background = background
                )
            } else {
                SpleeterSeparator.separate(context, mixFile, voiceFile, accFile, isCancelled, onProgress)
            }
        }
        if (isCancelled()) throw InterruptedException("Cancelled")

        val chordSource = if (effectiveSeparate && accFile != null && accFile.exists()) accFile else mixFile
        val (map, chords, rhythm) = computeMapsParallel(
            context = context,
            voiceFile = voiceFile,
            mixFile = if (effectiveSeparate) mixFile else null,
            accFile = accFile,
            chordSource = chordSource,
            existingPitch = null,
            existingChords = null,
            existingRhythm = null,
            pitchFile = pitchFile,
            chordFile = chordFile,
            rhythmFile = rhythmFile,
            startPct = if (effectiveSeparate) 80 else 12,
            background = background,
            isCancelled = isCancelled,
            onProgress = onProgress
        )

        readyFlag.writeText(CACHE_VERSION)
        onProgress(100, "分析完成")
        return Song(name, uri, folder, mixFile, voiceFile, accFile, effectiveSeparate, true, map, chords, rhythm, null, null)
    }

    fun savePitchEdit(song: Song) {
        if (!song.cached) return
        safeSave(File(song.folder, PITCH_CACHE)) { song.map.save(it) }
    }

    fun saveChordEdit(song: Song) {
        if (!song.cached) return
        safeSave(File(song.folder, CHORD_CACHE)) { song.chords.save(it) }
    }

    fun saveReferenceEdit(song: Song) {
        if (!song.cached) return
        val f = File(song.folder, REF_CACHE)
        try {
            if (song.reference != null) safeSave(f) { song.reference.save(it) } else if (f.exists()) f.delete()
        } catch (_: Exception) {}
    }

    fun saveLyricsEdit(song: Song) {
        if (!song.cached) return
        val f = File(song.folder, LYRICS_CACHE)
        try {
            if (song.lyrics != null) safeSave(f) { song.lyrics.saveCache(it) } else if (f.exists()) f.delete()
        } catch (_: Exception) {}
    }

    fun recomputePitch(context: Context, song: Song, isCancelled: () -> Boolean): PitchMap {
        val fresh = PitchTracker.read(
            song.voiceFile,
            if (song.isolated) song.mixFile else null,
            song.accompanimentFile,
            isCancelled,
            {},
            context
        )
        if (song.cached) safeSave(File(song.folder, PITCH_CACHE)) { fresh.save(it) }
        return fresh
    }

    fun recomputeChords(song: Song, isCancelled: () -> Boolean): ChordMap {
        val src = if (song.isolated && song.accompanimentFile != null && song.accompanimentFile.exists()) song.accompanimentFile else song.mixFile
        val fresh = ChordTracker.read(src, isCancelled) {}
        if (song.cached) safeSave(File(song.folder, CHORD_CACHE)) { fresh.save(it) }
        return fresh
    }
}
