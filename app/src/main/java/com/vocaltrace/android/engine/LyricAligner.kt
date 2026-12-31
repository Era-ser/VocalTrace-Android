package com.vocaltrace.android.engine

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.FloatBuffer
import java.nio.IntBuffer
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Lyric-to-pitch & pronunciation aligner for Android:
 * - Scheme A: Zero-model fast Acoustic Onset + PitchMap Note DP aligner (< 50 ms)
 * - Scheme B: Local SenseVoiceSmall (int8 ONNX via onnxruntime-android) multilingual CTC
 *   Forced Alignment & Auto-Transcription (zh/ja/en/yue/ko) + 10ms PitchMap refinement.
 */
object LyricAligner {
    private const val SV_RATE = 16000
    private const val FRAME_LEN = 400
    private const val FRAME_SHIFT = 160
    private const val FFT_SIZE = 512
    private const val NUM_MELS = 80
    private const val PREFIX_FRAMES = 4
    private const val BLANK_ID = 0

    private val hammingWindow = FloatArray(FRAME_LEN) { n ->
        (0.54 - 0.46 * cos(2.0 * PI * n / (FRAME_LEN - 1))).toFloat()
    }
    private val melFilters: Array<FloatArray> by lazy { buildKaldiMelFilters() }

    private fun hzToMel(hz: Double): Double = 1127.0 * ln(1.0 + hz / 700.0)

    private fun buildKaldiMelFilters(): Array<FloatArray> {
        val melLow = hzToMel(20.0)
        val melHigh = hzToMel(SV_RATE * 0.5)
        val melDelta = (melHigh - melLow) / (NUM_MELS + 1)
        val binWidth = SV_RATE.toDouble() / FFT_SIZE
        val half = FFT_SIZE / 2
        return Array(NUM_MELS) { m ->
            val left = melLow + m * melDelta
            val center = melLow + (m + 1) * melDelta
            val right = melLow + (m + 2) * melDelta
            FloatArray(half + 1) { k ->
                val mel = hzToMel(k * binWidth)
                when {
                    mel > left && mel <= center -> ((mel - left) / (center - left)).toFloat()
                    mel > center && mel < right -> ((right - mel) / (right - center)).toFloat()
                    else -> 0f
                }
            }
        }
    }

    fun isSenseVoiceAvailable(context: Context): Boolean {
        return try {
            context.assets.open("models/sense-voice/tokens.txt").close()
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun ensureSenseVoiceFiles(context: Context): Pair<File, File> {
        val dir = File(context.filesDir, "models/sense-voice")
        if (!dir.exists()) dir.mkdirs()
        val modelFile = File(dir, "model.int8.onnx")
        val tokensFile = File(dir, "tokens.txt")
        if (!tokensFile.exists() || tokensFile.length() < 100_000L) {
            val tmp = File(dir, "tokens.txt.tmp")
            context.assets.open("models/sense-voice/tokens.txt").use { inp ->
                FileOutputStream(tmp).use { out -> inp.copyTo(out) }
            }
            if (tokensFile.exists()) tokensFile.delete()
            if (!tmp.renameTo(tokensFile)) throw IOException("无法写入 SenseVoice 词表文件")
        }
        if (!modelFile.exists() || modelFile.length() < 200_000_000L) {
            val tmp = File(dir, "model.int8.onnx.tmp")
            try {
                context.assets.open("models/sense-voice/model.int8.onnx").use { inp ->
                    FileOutputStream(tmp).use { out -> inp.copyTo(out, 262144) }
                }
                if (modelFile.exists()) modelFile.delete()
                if (!tmp.renameTo(modelFile)) throw IOException("无法写入 SenseVoice 模型文件")
            } catch (t: Throwable) {
                tmp.delete()
                throw t
            }
        }
        return modelFile to tokensFile
    }

    // ==================== SCHEME A: ACOUSTIC + PITCH-NOTE DP ALIGNER ====================

    fun alignAcousticDP(
        input: LyricTrack,
        voiceWav: File?,
        pitchMap: PitchMap?,
        isCancelled: () -> Boolean,
        onProgress: (Double) -> Unit = {}
    ): LyricTrack {
        if (input.lines.isEmpty()) return input
        val pcm = if (voiceWav != null && voiceWav.exists()) {
            try { loadAudio16kInt16Scale(voiceWav, isCancelled) } catch (_: Exception) { null }
        } else null
        val duration = (pitchMap?.duration ?: 0.0).let { d ->
            if (d > 0.0) d else if (pcm != null) pcm.size.toDouble() / SV_RATE else 60.0
        }
        val onsetEnv = computeVocalOnsetEnvelope(pcm, duration)
        val lineCount = input.lines.size
        val hasTimed = input.hasTimedLines
        val lineTokens = Array(lineCount) { i -> LyricTokenizer.tokenize(input.lines[i].text) }
        val totalMora = lineTokens.sumOf { toks -> toks.sumOf { it.moraWeight } }.coerceAtLeast(1)

        val winStarts = DoubleArray(lineCount)
        val winEnds = DoubleArray(lineCount)
        if (hasTimed) {
            for (i in 0 until lineCount) {
                val s = if (input.lines[i].hasTimestamp) input.lines[i].time else if (i > 0) winEnds[i - 1] else 0.0
                var nextT = duration
                for (j in i + 1 until lineCount) {
                    if (input.lines[j].hasTimestamp && input.lines[j].time > s + 0.1) { nextT = input.lines[j].time; break }
                }
                val e = if (input.lines[i].endTime > s + 0.1) min(nextT, input.lines[i].endTime) else min(nextT, s + 14.0)
                val safeDur = max(0.3, duration)
                val ws = s.coerceIn(0.0, max(0.0, safeDur - 0.12))
                val we = max(ws + 0.10, min(safeDur, e))
                winStarts[i] = ws
                winEnds[i] = we
            }
        } else {
            var songStart = 0.0; var songEnd = duration
            if (pitchMap != null && pitchMap.notes.isNotEmpty()) {
                songStart = pitchMap.notes.first().start
                songEnd = pitchMap.notes.last().end
            }
            var cur = songStart
            for (i in 0 until lineCount) {
                val lm = lineTokens[i].sumOf { it.moraWeight }.coerceAtLeast(1)
                val share = (songEnd - songStart) * lm / totalMora
                winStarts[i] = cur
                winEnds[i] = min(duration, cur + share)
                cur = winEnds[i]
            }
        }

        val outLines = ArrayList<LyricLine>(lineCount)
        val allSylls = mutableListOf<LyricSyllable>()
        for (i in 0 until lineCount) {
            if (isCancelled()) throw InterruptedException("Cancelled")
            val sylls = alignSingleLineAcoustic(lineTokens[i], winStarts[i], winEnds[i], pitchMap, onsetEnv, i)
            val lStart = sylls.firstOrNull()?.start ?: winStarts[i]
            val lEnd = sylls.lastOrNull()?.end ?: winEnds[i]
            val lineT = if (hasTimed && input.lines[i].hasTimestamp) input.lines[i].time else lStart
            outLines.add(LyricLine(lineT, input.lines[i].text, lEnd, sylls))
            allSylls.addAll(sylls)
            onProgress((i + 1.0) / lineCount)
        }
        return LyricTrack(outLines, allSylls, LyricAlignmentKind.AcousticDP, input.sourceName)
    }

    private fun alignSingleLineAcoustic(
        tokens: List<LyricToken>,
        winStart: Double,
        winEnd: Double,
        pitchMap: PitchMap?,
        onsetEnv: FloatArray?,
        lineIndex: Int
    ): List<LyricSyllable> {
        val m = tokens.size
        if (m == 0 || winEnd <= winStart) return emptyList()
        var activeStart = winStart
        var activeEnd = winEnd
        if (pitchMap != null && pitchMap.notes.isNotEmpty()) {
            var firstV = Double.MAX_VALUE; var lastV = -1.0
            for (i in pitchMap.firstVisibleNote(winStart) until pitchMap.notes.size) {
                val n = pitchMap.notes[i]
                if (n.start >= winEnd - 0.05) break
                if (n.end <= winStart + 0.05) continue
                firstV = min(firstV, max(winStart, n.start))
                lastV = max(lastV, min(winEnd, n.end))
            }
            if (lastV > firstV + 0.15) { activeStart = firstV; activeEnd = lastV }
        }

        val gCount = min(750, max(m + 1, ceil((activeEnd - activeStart) / 0.02).toInt() + 1))
        val dt = (activeEnd - activeStart) / max(1, gCount - 1)
        val slotBonus = FloatArray(gCount)
        val isVoiced = BooleanArray(gCount)
        for (g in 0 until gCount) {
            val t = activeStart + g * dt
            if (pitchMap != null) {
                isVoiced[g] = !pitchMap.at(t).isNaN()
                val near = pitchMap.findNoteAt(t, 0.035)
                if (near != null && abs(near.start - t) <= 0.035) slotBonus[g] += 1.4f
            } else isVoiced[g] = true
            if (onsetEnv != null) {
                val idx = (t / PitchMap.STEP).roundToInt()
                if (idx in onsetEnv.indices) slotBonus[g] += onsetEnv[idx] * 1.1f
            }
        }

        val cumW = IntArray(m + 1)
        for (k in 0 until m) cumW[k + 1] = cumW[k] + tokens[k].moraWeight
        val totalW = cumW[m].coerceAtLeast(1)
        val negInf = -1e18f
        val dp = Array(m) { FloatArray(gCount) { negInf } }
        val back = Array(m) { IntArray(gCount) { -1 } }

        val maxFirst = min(gCount - m, max(1, (0.40 / dt).toInt()))
        for (g in 0..maxFirst) dp[0][g] = slotBonus[g] - g * 0.04f + if (isVoiced[g]) 0.3f else -0.4f

        val totalSpan = activeEnd - activeStart
        for (k in 1 until m) {
            val expPrev = totalSpan * tokens[k - 1].moraWeight / totalW
            val ideal = totalSpan * cumW[k] / totalW
            val minGap = max(1, floor(min(0.06, expPrev * 0.25) / dt).toInt())
            val maxGap = max(minGap + 2, ceil(max(expPrev * 3.0, 0.85) / dt).toInt())
            for (g in k..(gCount - (m - k))) {
                var best = negInf; var bestP = -1
                val pLo = max(k - 1, g - maxGap)
                val pHi = min(g - minGap, g - 1)
                for (p in pLo..pHi) {
                    if (dp[k - 1][p] <= negInf * 0.5f) continue
                    val dur = (g - p) * dt
                    val ratio = ln(max(0.04, dur) / max(0.04, expPrev))
                    val sc = dp[k - 1][p] - (ratio * ratio * 1.1).toFloat()
                    if (sc > best) { best = sc; bestP = p }
                }
                if (bestP >= 0) {
                    val posErr = abs((g * dt) - ideal) / max(0.5, totalSpan)
                    dp[k][g] = best + slotBonus[g] + (if (isVoiced[g]) 0.25f else -0.35f) - (posErr * 1.4).toFloat()
                    back[k][g] = bestP
                }
            }
        }

        var bestLast = gCount - 1; var bestFinal = negInf
        val expLast = totalSpan * tokens[m - 1].moraWeight / totalW
        for (g in (m - 1) until gCount) {
            if (dp[m - 1][g] <= negInf * 0.5f) continue
            val tail = (gCount - 1 - g) * dt
            val ratio = ln(max(0.05, tail) / max(0.05, expLast))
            val sc = dp[m - 1][g] - (ratio * ratio * 0.9).toFloat()
            if (sc > bestFinal) { bestFinal = sc; bestLast = g }
        }

        val starts = DoubleArray(m)
        if (bestFinal > negInf * 0.5f) {
            var cur = bestLast
            for (k in m - 1 downTo 0) {
                starts[k] = activeStart + cur * dt
                cur = if (k > 0) back[k][cur].coerceAtLeast(0) else 0
            }
        } else {
            for (k in 0 until m) starts[k] = activeStart + totalSpan * cumW[k] / totalW
        }

        return List(m) { k ->
            val s = starts[k]
            val e = max(s + 0.04, if (k + 1 < m) starts[k + 1] else activeEnd)
            val p = LyricTrack.computeMedianPitch(pitchMap, s, e)
            val mel = LyricTrack.countOverlappingNotes(pitchMap, s, e) >= 2
            LyricSyllable(s, e, tokens[k].text, tokens[k].reading, p, mel, 0.70f, lineIndex)
        }
    }

    // ==================== SCHEME B: SENSEVOICE MULTILINGUAL CTC ALIGNER ====================

    private data class BpeUnit(val tokenId: Int, val lineIndex: Int, val syllIndex: Int)

    private class SenseVoiceRunner(modelFile: File, tokensFile: File) : AutoCloseable {
        val lfrM: Int
        val lfrN: Int
        val negMean: FloatArray
        val invStddev: FloatArray
        val langAuto: Int; val langZh: Int; val langEn: Int; val langYue: Int; val langJa: Int; val langKo: Int; val withoutItn: Int
        val vocabSize: Int
        val idToToken: Array<String>
        val tokenToId = HashMap<String, Int>(30000)
        val lowerTokenToId = HashMap<String, Int>(30000)
        val frameSec: Double get() = lfrN * 0.010

        private val env = OrtEnvironment.getEnvironment()
        private val opts = OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(Runtime.getRuntime().availableProcessors().coerceIn(2, 6))
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.BASIC_OPT)
            setMemoryPatternOptimization(false)
        }
        private val session: OrtSession
        private val xName: String
        private val lenName: String
        private val langName: String
        private val normName: String

        init {
            val meta = readOnnxMetadataProps(modelFile)
            lfrM = meta["lfr_window_size"]?.toIntOrNull() ?: 7
            lfrN = meta["lfr_window_shift"]?.toIntOrNull() ?: 6
            langAuto = meta["lang_auto"]?.toIntOrNull() ?: 0
            langZh = meta["lang_zh"]?.toIntOrNull() ?: 3
            langEn = meta["lang_en"]?.toIntOrNull() ?: 4
            langYue = meta["lang_yue"]?.toIntOrNull() ?: 7
            langJa = meta["lang_ja"]?.toIntOrNull() ?: 11
            langKo = meta["lang_ko"]?.toIntOrNull() ?: 12
            withoutItn = meta["without_itn"]?.toIntOrNull() ?: 15
            vocabSize = meta["vocab_size"]?.toIntOrNull() ?: 25055
            negMean = (meta["neg_mean"] ?: throw IOException("Missing neg_mean")).split(',').mapNotNull { it.trim().toFloatOrNull() }.toFloatArray()
            invStddev = (meta["inv_stddev"] ?: throw IOException("Missing inv_stddev")).split(',').mapNotNull { it.trim().toFloatOrNull() }.toFloatArray()

            val lines = tokensFile.readLines(Charsets.UTF_8)
            idToToken = Array(max(vocabSize, lines.size)) { "" }
            for (ln in lines) {
                val sp = ln.lastIndexOf(' ')
                if (sp <= 0) continue
                val tok = ln.substring(0, sp)
                val id = ln.substring(sp + 1).trim().toIntOrNull() ?: continue
                if (id in idToToken.indices) idToToken[id] = tok
                tokenToId.putIfAbsent(tok, id)
                lowerTokenToId.putIfAbsent(tok.lowercase(), id)
            }

            session = env.createSession(modelFile.absolutePath, opts)
            val names = session.inputNames.toList()
            xName = if ("x" in names) "x" else names.getOrElse(0) { "x" }
            lenName = if ("x_length" in names) "x_length" else names.getOrElse(1) { "x_length" }
            langName = if ("language" in names) "language" else names.getOrElse(2) { "language" }
            normName = if ("text_norm" in names) "text_norm" else names.getOrElse(3) { "text_norm" }
        }

        fun languageId(code: String, textSample: String = ""): Int {
            return when (code.lowercase()) {
                "zh" -> langZh; "ja" -> langJa; "en" -> langEn; "yue" -> langYue; "ko" -> langKo
                else -> {
                    var kana = 0; var cjk = 0; var hangul = 0; var latin = 0
                    for (c in textSample) {
                        when {
                            LyricTokenizer.isKana(c) -> kana++
                            LyricTokenizer.isCjk(c) -> cjk++
                            LyricTokenizer.isHangul(c) -> hangul++
                            LyricTokenizer.isLatinLetter(c) -> latin++
                        }
                    }
                    when {
                        kana >= 3 -> langJa
                        hangul >= 3 -> langKo
                        cjk >= 3 -> langZh
                        latin >= 6 -> langEn
                        else -> langAuto
                    }
                }
            }
        }

        fun encodeToken(tok: LyricToken): List<Int> {
            val ids = mutableListOf<Int>()
            val text = tok.text.trim()
            if (text.isEmpty()) return ids
            if (text.length == 1) {
                tokenToId[text]?.let { ids.add(it); return ids }
            }
            if (LyricTokenizer.isLatinLetter(text[0])) {
                val p1 = (if (tok.spaceBefore) "\u2581" else "") + text
                (tokenToId[p1] ?: lowerTokenToId[p1.lowercase()])?.let { ids.add(it); return ids }
                val p2 = "\u2581$text"
                (tokenToId[p2] ?: lowerTokenToId[p2.lowercase()])?.let { ids.add(it); return ids }
                val piece = if (tok.spaceBefore) "\u2581$text" else text
                var pos = 0
                while (pos < piece.length) {
                    var bestLen = 0; var bestId = -1
                    for (len in min(16, piece.length - pos) downTo 1) {
                        val sub = piece.substring(pos, pos + len)
                        val id = tokenToId[sub] ?: lowerTokenToId[sub.lowercase()]
                        if (id != null) { bestLen = len; bestId = id; break }
                    }
                    if (bestId >= 0) { ids.add(bestId); pos += bestLen } else pos++
                }
                return ids
            }
            tokenToId[text]?.let { ids.add(it); return ids }
            for (c in text) tokenToId[c.toString()]?.let { ids.add(it) }
            if (ids.isEmpty() && tok.reading.isNotEmpty()) {
                for (c in tok.reading) tokenToId[c.toString()]?.let { ids.add(it) }
            }
            return ids
        }

        fun forEachChunkFrameLogits(
            pcm: FloatArray,
            langId: Int,
            rowScratch: FloatArray,
            onFrame: (frameIdx: Int, row: FloatArray) -> Unit
        ): Int {
            val (lfr, lfrFrames) = extractLfrCmvn(pcm)
            if (lfrFrames <= 0) return 0
            val featDim = NUM_MELS * lfrM
            val xShape = longArrayOf(1L, lfrFrames.toLong(), featDim.toLong())
            val s1 = longArrayOf(1L)
            OnnxTensor.createTensor(env, FloatBuffer.wrap(lfr), xShape).use { tX ->
                OnnxTensor.createTensor(env, IntBuffer.wrap(intArrayOf(lfrFrames)), s1).use { tLen ->
                    OnnxTensor.createTensor(env, IntBuffer.wrap(intArrayOf(langId)), s1).use { tLang ->
                        OnnxTensor.createTensor(env, IntBuffer.wrap(intArrayOf(withoutItn)), s1).use { tNorm ->
                            val inputs = mapOf(xName to tX, lenName to tLen, langName to tLang, normName to tNorm)
                            session.run(inputs).use { res ->
                                val outTensor = res[0] as OnnxTensor
                                val dims = outTensor.info.shape
                                val totalT = dims[1].toInt()
                                val vSize = dims[2].toInt()
                                if (totalT <= PREFIX_FRAMES || vSize != vocabSize) return 0
                                val usableT = totalT - PREFIX_FRAMES
                                val fb = outTensor.floatBuffer
                                fb.position(PREFIX_FRAMES * vSize)
                                for (lf in 0 until usableT) {
                                    fb.get(rowScratch, 0, vSize)
                                    onFrame(lf, rowScratch)
                                }
                                return usableT
                            }
                        }
                    }
                }
            }
        }

        private fun extractLfrCmvn(pcm: FloatArray): Pair<FloatArray, Int> {
            if (pcm.size < FRAME_LEN) return FloatArray(0) to 0
            val rawFrames = 1 + (pcm.size - FRAME_LEN) / FRAME_SHIFT
            val fbank = FloatArray(rawFrames * NUM_MELS)
            val re = DoubleArray(FFT_SIZE)
            val im = DoubleArray(FFT_SIZE)
            val power = FloatArray(FFT_SIZE / 2 + 1)

            for (t in 0 until rawFrames) {
                val start = t * FRAME_SHIFT
                var mean = 0.0
                for (i in 0 until FRAME_LEN) mean += pcm[start + i]
                mean /= FRAME_LEN
                var prev = pcm[start] - mean
                re[0] = prev * 0.03 * hammingWindow[0]
                im[0] = 0.0
                for (i in 1 until FRAME_LEN) {
                    val cur = pcm[start + i] - mean
                    re[i] = (cur - 0.97 * prev) * hammingWindow[i]
                    im[i] = 0.0
                    prev = cur
                }
                for (i in FRAME_LEN until FFT_SIZE) { re[i] = 0.0; im[i] = 0.0 }
                fft512(re, im)
                val half = FFT_SIZE / 2
                for (k in 0..half) power[k] = (re[k] * re[k] + im[k] * im[k]).toFloat()
                val dst = t * NUM_MELS
                for (m in 0 until NUM_MELS) {
                    val filt = melFilters[m]
                    var sum = 0.0
                    for (k in 0..half) if (filt[k] > 0f) sum += power[k] * filt[k]
                    if (sum < 1.1920929e-7) sum = 1.1920929e-7
                    fbank[dst + m] = ln(sum).toFloat()
                }
            }

            val leftPad = (lfrM - 1) / 2
            val lfrFrames = (rawFrames + lfrN - 1) / lfrN
            val featDim = NUM_MELS * lfrM
            val out = FloatArray(lfrFrames * featDim)
            for (i in 0 until lfrFrames) {
                val dstBase = i * featDim
                for (j in 0 until lfrM) {
                    val sf = (i * lfrN + j - leftPad).coerceIn(0, rawFrames - 1)
                    val srcBase = sf * NUM_MELS
                    val colBase = j * NUM_MELS
                    for (m in 0 until NUM_MELS) {
                        val d = colBase + m
                        out[dstBase + d] = (fbank[srcBase + m] + negMean[d]) * invStddev[d]
                    }
                }
            }
            return out to lfrFrames
        }

        override fun close() {
            try { session.close() } catch (_: Exception) {}
            try { opts.close() } catch (_: Exception) {}
        }
    }

    fun alignNeuralCTC(
        context: Context,
        input: LyricTrack,
        voiceWav: File,
        pitchMap: PitchMap?,
        languageCode: String = "auto",
        isCancelled: () -> Boolean,
        onProgress: (Double) -> Unit = {}
    ): LyricTrack {
        if (input.lines.isEmpty()) return input
        if (!isSenseVoiceAvailable(context) || !voiceWav.exists()) {
            return alignAcousticDP(input, voiceWav, pitchMap, isCancelled, onProgress)
        }
        val (modelFile, tokensFile) = ensureSenseVoiceFiles(context)
        val pcm = loadAudio16kInt16Scale(voiceWav, isCancelled)
        val duration = pitchMap?.duration ?: (pcm.size.toDouble() / SV_RATE)
        val onsetEnv = computeVocalOnsetEnvelope(pcm, duration)

        SenseVoiceRunner(modelFile, tokensFile).use { sv ->
            val sampleText = input.lines.take(15).joinToString(" ") { it.text }
            val langId = sv.languageId(languageCode, sampleText)
            val lineCount = input.lines.size
            val lineTokens = Array(lineCount) { i -> LyricTokenizer.tokenize(input.lines[i].text) }
            val allUnits = mutableListOf<BpeUnit>()
            val uniqueIds = mutableListOf(BLANK_ID)
            val idToCol = HashMap<Int, Int>().apply { put(BLANK_ID, 0) }

            for (i in 0 until lineCount) {
                for (k in lineTokens[i].indices) {
                    val ids = sv.encodeToken(lineTokens[i][k])
                    if (ids.isEmpty()) {
                        allUnits.add(BpeUnit(-1, i, k))
                    } else {
                        for (tid in ids) {
                            allUnits.add(BpeUnit(tid, i, k))
                            if (tid > 0 && !idToCol.containsKey(tid)) {
                                idToCol[tid] = uniqueIds.size
                                uniqueIds.add(tid)
                            }
                        }
                    }
                }
            }
            if (allUnits.isEmpty()) return alignAcousticDP(input, voiceWav, pitchMap, isCancelled, onProgress)

            val frameSec = sv.frameSec
            val totalFrames = max(1, ceil((pcm.size.toDouble() / SV_RATE) / frameSec).toInt())
            val cols = uniqueIds.size
            val logProbs = Array(totalFrames) { FloatArray(cols) { c -> if (c == 0) -0.05f else -14f } }

            val coreSamples = (12.0 * SV_RATE).toInt()
            val padSamples = (1.5 * SV_RATE).toInt()
            val numChunks = max(1, ceil(pcm.size.toDouble() / coreSamples).toInt())
            val rowScratch = FloatArray(sv.vocabSize)
            for (ch in 0 until numChunks) {
                if (isCancelled()) throw InterruptedException("Cancelled")
                val coreStart = ch * coreSamples
                val coreEnd = min(pcm.size, coreStart + coreSamples)
                val winStart = max(0, coreStart - padSamples)
                val winEnd = min(pcm.size, coreEnd + padSamples)
                if (winEnd - winStart < FRAME_LEN) continue
                val chunkPcm = pcm.copyOfRange(winStart, winEnd)
                val winStartSec = winStart.toDouble() / SV_RATE
                val coreStartSec = coreStart.toDouble() / SV_RATE
                val coreEndSec = coreEnd.toDouble() / SV_RATE
                sv.forEachChunkFrameLogits(chunkPcm, langId, rowScratch) { lf, row ->
                    val tSec = winStartSec + lf * frameSec
                    if (ch > 0 && tSec < coreStartSec - 0.001) return@forEachChunkFrameLogits
                    if (ch + 1 < numChunks && tSec >= coreEndSec - 0.001) return@forEachChunkFrameLogits
                    val gf = (tSec / frameSec).roundToInt()
                    if (gf !in 0 until totalFrames) return@forEachChunkFrameLogits
                    var maxL = Float.NEGATIVE_INFINITY
                    for (v in 0 until sv.vocabSize) if (row[v] > maxL) maxL = row[v]
                    var sumExp = 0.0
                    for (v in 0 until sv.vocabSize) sumExp += exp((row[v] - maxL).toDouble())
                    val logZ = maxL + ln(sumExp).toFloat()
                    val dst = logProbs[gf]
                    for (c in 0 until cols) dst[c] = row[uniqueIds[c]] - logZ
                }
                onProgress((ch + 1.0) / numChunks * 0.85)
            }

            val frameVoiced = BooleanArray(totalFrames) { t ->
                if (pitchMap == null) true
                else {
                    val ts = t * frameSec
                    !pitchMap.at(ts - 0.02).isNaN() || !pitchMap.at(ts).isNaN() || !pitchMap.at(ts + 0.02).isNaN()
                }
            }

            val outLines = ArrayList<LyricLine>(lineCount)
            val allSylls = mutableListOf<LyricSyllable>()

            if (input.hasTimedLines) {
                var prevEnd = 0.0
                for (i in 0 until lineCount) {
                    if (isCancelled()) throw InterruptedException("Cancelled")
                    val toks = lineTokens[i]
                    if (toks.isEmpty()) {
                        outLines.add(input.lines[i].copy(syllables = emptyList()))
                        continue
                    }
                    val lineUnits = allUnits.filter { it.lineIndex == i }
                    val lrcS = if (input.lines[i].hasTimestamp) input.lines[i].time else prevEnd
                    var nextLrc = duration
                    for (j in i + 1 until lineCount) {
                        if (input.lines[j].hasTimestamp && input.lines[j].time > lrcS + 0.1) { nextLrc = input.lines[j].time; break }
                    }
                    val s0 = max(max(0.0, prevEnd - 0.15), lrcS - 2.0)
                    val s1 = min(duration, min(nextLrc + 1.8, lrcS + 16.0))
                    val f0 = max(0, floor(s0 / frameSec).toInt())
                    val f1 = min(totalFrames, ceil(s1 / frameSec).toInt())

                    val viterbi = runCtcViterbi(logProbs, frameVoiced, idToCol, lineUnits, f0, f1)
                    val aligned = if (viterbi != null) {
                        val (uS, uE, uC) = viterbi
                        val raw = groupBpeToSyllables(lineUnits, toks, uS, uE, uC, frameSec, i, duration)
                        refineBoundaries(raw, pitchMap, onsetEnv, duration)
                    } else {
                        alignSingleLineAcoustic(toks, lrcS, min(nextLrc, lrcS + 12.0), pitchMap, onsetEnv, i)
                    }
                    if (aligned.isNotEmpty()) prevEnd = aligned.last().end
                    val lineTime = if (input.lines[i].hasTimestamp) input.lines[i].time else (aligned.firstOrNull()?.start ?: lrcS)
                    outLines.add(LyricLine(lineTime, input.lines[i].text, aligned.lastOrNull()?.end ?: 0.0, aligned))
                    allSylls.addAll(aligned)
                    onProgress(0.85 + 0.15 * (i + 1.0) / lineCount)
                }
            } else {
                val viterbi = runCtcViterbi(logProbs, frameVoiced, idToCol, allUnits, 0, totalFrames)
                    ?: return alignAcousticDP(input, voiceWav, pitchMap, isCancelled, onProgress)
                val (uS, uE, uC) = viterbi
                val buckets = Array(lineCount) { mutableListOf<LyricSyllable>() }
                var u = 0
                while (u < allUnits.size) {
                    val lIdx = allUnits[u].lineIndex; val sIdx = allUnits[u].syllIndex
                    var fMin = uS[u]; var fMax = uE[u]; var cSum = uC[u]; var cCnt = 1
                    u++
                    while (u < allUnits.size && allUnits[u].lineIndex == lIdx && allUnits[u].syllIndex == sIdx) {
                        fMin = min(fMin, uS[u]); fMax = max(fMax, uE[u]); cSum += uC[u]; cCnt++; u++
                    }
                    val tok = lineTokens[lIdx][sIdx]
                    val sSec = max(0.0, fMin * frameSec)
                    val eSec = min(duration, max(sSec + frameSec, (fMax + 1) * frameSec))
                    buckets[lIdx].add(LyricSyllable(sSec, eSec, tok.text, tok.reading, Float.NaN, false, cSum / cCnt, lIdx))
                }
                for (i in 0 until lineCount) {
                    val refined = refineBoundaries(buckets[i], pitchMap, onsetEnv, duration)
                    val lStart = refined.firstOrNull()?.start ?: (outLines.lastOrNull()?.endTime ?: 0.0)
                    val lEnd = refined.lastOrNull()?.end ?: lStart
                    outLines.add(LyricLine(lStart, input.lines[i].text, lEnd, refined))
                    allSylls.addAll(refined)
                }
                onProgress(1.0)
            }
            return LyricTrack(outLines, allSylls, LyricAlignmentKind.NeuralCTC, input.sourceName)
        }
    }

    fun autoTranscribe(
        context: Context,
        voiceWav: File,
        pitchMap: PitchMap?,
        languageCode: String = "auto",
        isCancelled: () -> Boolean,
        onProgress: (Double) -> Unit = {}
    ): LyricTrack {
        val (modelFile, tokensFile) = ensureSenseVoiceFiles(context)
        val pcm = loadAudio16kInt16Scale(voiceWav, isCancelled)
        val duration = pitchMap?.duration ?: (pcm.size.toDouble() / SV_RATE)
        val onsetEnv = computeVocalOnsetEnvelope(pcm, duration)
        val rawSylls = mutableListOf<LyricSyllable>()

        SenseVoiceRunner(modelFile, tokensFile).use { sv ->
            val langId = sv.languageId(languageCode)
            val coreSamples = (12.0 * SV_RATE).toInt()
            val padSamples = (1.5 * SV_RATE).toInt()
            val numChunks = max(1, ceil(pcm.size.toDouble() / coreSamples).toInt())
            val rowScratch = FloatArray(sv.vocabSize)
            for (ch in 0 until numChunks) {
                if (isCancelled()) throw InterruptedException("Cancelled")
                val coreStart = ch * coreSamples
                val coreEnd = min(pcm.size, coreStart + coreSamples)
                val winStart = max(0, coreStart - padSamples)
                val winEnd = min(pcm.size, coreEnd + padSamples)
                if (winEnd - winStart < FRAME_LEN) continue
                val chunkPcm = pcm.copyOfRange(winStart, winEnd)
                val winStartSec = winStart.toDouble() / SV_RATE
                val coreStartSec = coreStart.toDouble() / SV_RATE
                val coreEndSec = coreEnd.toDouble() / SV_RATE
                var prevId = BLANK_ID
                sv.forEachChunkFrameLogits(chunkPcm, langId, rowScratch) { t, row ->
                    var bestId = 0; var bestVal = row[0]
                    for (v in 1 until sv.vocabSize) {
                        if (row[v] > bestVal) { bestVal = row[v]; bestId = v }
                    }
                    if (bestId != BLANK_ID && bestId != prevId) {
                        val tok = sv.idToToken.getOrElse(bestId) { "" }
                        if (tok.isNotEmpty() && !(tok.startsWith("<|") && tok.endsWith("|>")) && tok != "<s>" && tok != "</s>" && tok != "<unk>") {
                            val spaceBefore = tok.startsWith("\u2581")
                            val clean = tok.replace("\u2581", "").trim()
                            if (clean.isNotEmpty()) {
                                val st = winStartSec + t * sv.frameSec
                                val en = st + sv.frameSec
                                val mid = (st + en) * 0.5
                                if ((ch == 0 || mid >= coreStartSec) && (ch + 1 == numChunks || mid < coreEndSec)) {
                                    if (!spaceBefore && rawSylls.isNotEmpty() && LyricTokenizer.isLatinLetter(clean[0]) &&
                                        rawSylls.last().text.isNotEmpty() && LyricTokenizer.isLatinLetter(rawSylls.last().text[0]) &&
                                        st - rawSylls.last().end <= sv.frameSec * 2.5
                                    ) {
                                        val prev = rawSylls.last()
                                        rawSylls[rawSylls.lastIndex] = prev.copy(end = en, text = prev.text + clean)
                                    } else {
                                        rawSylls.add(LyricSyllable(st, en, clean, "", Float.NaN, false, 0.85f, -1))
                                    }
                                }
                            }
                        }
                    }
                    prevId = bestId
                }
                onProgress((ch + 1.0) / numChunks)
            }
        }

        val refined = refineBoundaries(rawSylls, pitchMap, onsetEnv, duration)
        val lines = mutableListOf<LyricLine>()
        val allFinal = mutableListOf<LyricSyllable>()
        var idx = 0
        while (idx < refined.size) {
            var end = idx + 1
            while (end < refined.size && end - idx < 15 && refined[end].start - refined[end - 1].end < 1.1) end++
            val lIdx = lines.size
            val ls = mutableListOf<LyricSyllable>()
            val sb = StringBuilder()
            for (k in idx until end) {
                val r = refined[k].copy(lineIndex = lIdx)
                ls.add(r); allFinal.add(r)
                if (sb.isNotEmpty() && r.text.isNotEmpty() && LyricTokenizer.isLatinLetter(r.text[0]) && LyricTokenizer.isLatinLetter(sb.last())) sb.append(' ')
                sb.append(r.text)
            }
            lines.add(LyricLine(ls.first().start, sb.toString(), ls.last().end, ls))
            idx = end
        }
        return LyricTrack(lines, allFinal, LyricAlignmentKind.NeuralTranscribed, "AI 听写 (SenseVoice)")
    }

    private fun groupBpeToSyllables(
        lineUnits: List<BpeUnit>,
        tokens: List<LyricToken>,
        uS: IntArray,
        uE: IntArray,
        uC: FloatArray,
        frameSec: Double,
        lineIndex: Int,
        duration: Double
    ): List<LyricSyllable> {
        val raw = mutableListOf<LyricSyllable>()
        var u = 0
        while (u < lineUnits.size) {
            val sIdx = lineUnits[u].syllIndex
            var fMin = uS[u]; var fMax = uE[u]; var cSum = uC[u]; var cCnt = 1
            u++
            while (u < lineUnits.size && lineUnits[u].syllIndex == sIdx) {
                fMin = min(fMin, uS[u]); fMax = max(fMax, uE[u]); cSum += uC[u]; cCnt++; u++
            }
            val tok = tokens[sIdx]
            val s = max(0.0, fMin * frameSec)
            val e = min(duration, max(s + frameSec, (fMax + 1) * frameSec))
            raw.add(LyricSyllable(s, e, tok.text, tok.reading, Float.NaN, false, cSum / cCnt, lineIndex))
        }
        return raw
    }

    private fun runCtcViterbi(
        logProbs: Array<FloatArray>,
        frameVoiced: BooleanArray,
        idToCol: Map<Int, Int>,
        units: List<BpeUnit>,
        f0: Int,
        f1: Int
    ): Triple<IntArray, IntArray, FloatArray>? {
        val lCount = units.size
        val tCount = f1 - f0
        if (lCount == 0 || tCount < lCount) return null
        val sCount = 2 * lCount + 1
        val stateCol = IntArray(sCount)
        for (i in 0 until lCount) {
            val tid = units[i].tokenId
            stateCol[2 * i + 1] = if (tid > 0) (idToCol[tid] ?: -1) else -1
        }
        fun emit(gf: Int, col: Int, isBlank: Boolean): Float {
            val voiced = frameVoiced[gf]
            if (isBlank) return logProbs[gf][0] + if (voiced) -0.04f else 0.12f
            if (col < 0) return if (voiced) -3.5f else -6.0f
            return max(-12f, logProbs[gf][col]) + if (voiced) 0.10f else -0.35f
        }
        val negInf = -1e20f
        var prev = FloatArray(sCount) { negInf }
        var curr = FloatArray(sCount)
        val back = ByteArray(tCount * sCount)
        prev[0] = emit(f0, 0, true)
        prev[1] = emit(f0, stateCol[1], false)

        for (ti in 1 until tCount) {
            val gf = f0 + ti
            val rowOff = ti * sCount
            for (s in 0 until sCount) {
                var best = prev[s]; var move = 0
                if (s >= 1 && prev[s - 1] > best) { best = prev[s - 1]; move = 1 }
                if ((s and 1) == 1 && s >= 3 && stateCol[s] != stateCol[s - 2] && prev[s - 2] > best) {
                    best = prev[s - 2]; move = 2
                }
                if (best <= negInf * 0.5f) { curr[s] = negInf; back[rowOff + s] = 0 }
                else {
                    curr[s] = best + emit(gf, stateCol[s], (s and 1) == 0)
                    back[rowOff + s] = move.toByte()
                }
            }
            val tmp = prev; prev = curr; curr = tmp
        }
        var curState = if (prev[sCount - 1] >= prev[sCount - 2]) sCount - 1 else sCount - 2
        if (prev[curState] <= negInf * 0.5f) return null

        val uS = IntArray(lCount) { Int.MAX_VALUE }
        val uE = IntArray(lCount) { -1 }
        val bestLp = FloatArray(lCount) { -20f }
        for (ti in tCount - 1 downTo 0) {
            if ((curState and 1) == 1) {
                val u = curState shr 1
                val gf = f0 + ti
                if (gf < uS[u]) uS[u] = gf
                if (gf > uE[u]) uE[u] = gf
                val col = stateCol[curState]
                if (col > 0 && logProbs[gf][col] > bestLp[u]) bestLp[u] = logProbs[gf][col]
            }
            if (ti > 0) curState -= back[ti * sCount + curState].toInt()
        }
        val uC = FloatArray(lCount)
        for (i in 0 until lCount) {
            if (uS[i] == Int.MAX_VALUE) {
                uS[i] = if (i > 0) uE[i - 1] else f0
                uE[i] = uS[i]
                uC[i] = 0.35f
            } else {
                val p = exp(max(-8f, bestLp[i]).toDouble()).toFloat()
                uC[i] = (0.35f + 0.65f * p.toDouble().pow(0.35).toFloat()).coerceIn(0.3f, 1.0f)
            }
        }
        return Triple(uS, uE, uC)
    }

    private fun refineBoundaries(raw: List<LyricSyllable>, pitchMap: PitchMap?, onsetEnv: FloatArray?, duration: Double): List<LyricSyllable> {
        if (raw.isEmpty()) return raw
        val n = raw.size
        val starts = DoubleArray(n)
        for (i in 0 until n) {
            val s = raw[i].start
            var bestS = s; var bestSc = 0.0
            val minS = if (i > 0) max(0.0, raw[i - 1].start + 0.04) else max(0.0, s - 0.11)
            val maxS = min(duration, s + 0.05)
            val near = pitchMap?.findNoteAt(s, 0.11)
            if (near != null && near.start in minS..maxS) {
                val sc = 1.5 - abs(near.start - s) * 6.0
                if (sc > bestSc) { bestSc = sc; bestS = near.start }
            }
            if (onsetEnv != null && bestSc < 0.8) {
                val f0 = max(0, floor(minS / PitchMap.STEP).toInt())
                val f1 = min(onsetEnv.lastIndex, ceil(maxS / PitchMap.STEP).toInt())
                for (f in f0..f1) {
                    if (onsetEnv[f] < 0.35f) continue
                    val ft = f * PitchMap.STEP
                    val sc = onsetEnv[f] - abs(ft - s) * 4.5
                    if (sc > bestSc) { bestSc = sc; bestS = ft }
                }
            }
            starts[i] = bestS
        }
        for (i in 1 until n) if (starts[i] < starts[i - 1] + 0.04) starts[i] = starts[i - 1] + 0.04

        return List(n) { i ->
            val maxEnd = if (i + 1 < n) starts[i + 1] else min(duration, starts[i] + 2.5)
            var e = min(maxEnd, max(raw[i].end, starts[i] + 0.08))
            if (pitchMap != null) {
                val fStart = max(0, floor(starts[i] / PitchMap.STEP).toInt())
                val fLimit = min(pitchMap.pitches.lastIndex, floor(maxEnd / PitchMap.STEP).toInt())
                var unvoiced = 0; var lastV = -1
                for (f in fStart..fLimit) {
                    if (!pitchMap.pitches[f].isNaN()) { lastV = f; unvoiced = 0 }
                    else { unvoiced++; if (lastV >= 0 && unvoiced >= 8) break }
                }
                if (lastV > fStart) e = max(e, min(maxEnd, (lastV + 1) * PitchMap.STEP))
            }
            val finalEnd = max(starts[i] + 0.05, min(maxEnd, e))
            val p = LyricTrack.computeMedianPitch(pitchMap, starts[i], finalEnd)
            val mel = raw[i].melisma || LyricTrack.countOverlappingNotes(pitchMap, starts[i], finalEnd) >= 2
            raw[i].copy(start = starts[i], end = finalEnd, pitchMidi = p, melisma = mel)
        }
    }

    private fun loadAudio16kInt16Scale(wavFile: File, isCancelled: () -> Boolean): FloatArray {
        val f = NeuralPitch.loadMono16kFloat(wavFile, isCancelled)
        for (i in f.indices) f[i] *= 32768f
        return f
    }

    private fun computeVocalOnsetEnvelope(pcm: FloatArray?, duration: Double): FloatArray? {
        if (pcm == null || pcm.size < 320) return null
        val frames = max(1, ceil(duration / PitchMap.STEP).toInt())
        val energy = FloatArray(frames)
        val hiEnergy = FloatArray(frames)
        for (f in 0 until frames) {
            val s0 = f * 160
            if (s0 + 320 >= pcm.size) break
            var eSum = 0.0; var hSum = 0.0; var prev = pcm[s0]
            for (i in 1 until 320) {
                val cur = pcm[s0 + i]
                eSum += cur * cur
                val d = cur - prev
                hSum += d * d
                prev = cur
            }
            energy[f] = ln(1.0 + sqrt(eSum / 320.0)).toFloat()
            hiEnergy[f] = ln(1.0 + sqrt(hSum / 320.0)).toFloat()
        }
        val onset = FloatArray(frames)
        var maxV = 1e-4f
        for (f in 2 until frames) {
            val dE = max(0f, energy[f] - 0.5f * (energy[f - 1] + energy[f - 2]))
            val dH = max(0f, hiEnergy[f] - 0.5f * (hiEnergy[f - 1] + hiEnergy[f - 2]))
            val v = dE * 0.7f + dH * 0.55f
            onset[f] = v
            if (v > maxV) maxV = v
        }
        for (f in 0 until frames) onset[f] /= maxV
        return onset
    }

    private fun fft512(re: DoubleArray, im: DoubleArray) {
        val n = re.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while ((j and bit) != 0) { j = j xor bit; bit = bit shr 1 }
            j = j xor bit
            if (i < j) {
                val tr = re[i]; re[i] = re[j]; re[j] = tr
                val ti = im[i]; im[i] = im[j]; im[j] = ti
            }
        }
        var len = 2
        while (len <= n) {
            val ang = -2.0 * PI / len
            val wLenR = cos(ang); val wLenI = sin(ang)
            val half = len shr 1
            var i = 0
            while (i < n) {
                var wr = 1.0; var wi = 0.0
                for (k in 0 until half) {
                    val u = i + k; val v = u + half
                    val vr = re[v] * wr - im[v] * wi
                    val vi = re[v] * wi + im[v] * wr
                    re[v] = re[u] - vr; im[v] = im[u] - vi
                    re[u] += vr; im[u] += vi
                    val nwr = wr * wLenR - wi * wLenI
                    wi = wr * wLenI + wi * wLenR
                    wr = nwr
                }
                i += len
            }
            len = len shl 1
        }
    }

    private fun readOnnxMetadataProps(onnxFile: File): Map<String, String> {
        val dict = HashMap<String, String>()
        RandomAccessFile(onnxFile, "r").use { raf ->
            val tailLen = min(raf.length(), 1024L * 1024L).toInt()
            raf.seek(raf.length() - tailLen)
            val buf = ByteArray(tailLen)
            raf.readFully(buf)
            var pos = 0
            fun readVarint(limit: Int, pRef: IntArray): Int {
                var v = 0; var shift = 0
                while (pRef[0] < limit && shift < 32) {
                    val b = buf[pRef[0]++].toInt() and 0xFF
                    v = v or ((b and 0x7F) shl shift)
                    if ((b and 0x80) == 0) return v
                    shift += 7
                }
                return -1
            }
            while (pos < buf.size - 6) {
                if (buf[pos].toInt() != 0x72) { pos++; continue }
                val p = intArrayOf(pos + 1)
                val entryLen = readVarint(buf.size, p)
                if (entryLen <= 2 || p[0] + entryLen > buf.size) { pos++; continue }
                val end = p[0] + entryLen
                if (buf[p[0]].toInt() == 0x0A) {
                    p[0]++
                    val kLen = readVarint(end, p)
                    if (kLen in 1..127 && p[0] + kLen < end) {
                        val key = String(buf, p[0], kLen, Charsets.US_ASCII)
                        p[0] += kLen
                        if (key.all { it.isLetterOrDigit() || it == '_' || it == '-' } && p[0] < end && buf[p[0]].toInt() == 0x12) {
                            p[0]++
                            val vLen = readVarint(end, p)
                            if (vLen >= 0 && p[0] + vLen == end) {
                                dict[key] = String(buf, p[0], vLen, Charsets.UTF_8)
                                pos = end
                                continue
                            }
                        }
                    }
                }
                pos++
            }
        }
        return dict
    }
}
