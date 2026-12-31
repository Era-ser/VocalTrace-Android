package com.vocaltrace.android.engine

import com.vocaltrace.android.ui.formatTime
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

enum class ChordQuality(val id: Int) {
    Major(0),
    Minor(1),
    Dom7(2),
    Min7(3),
    Maj7(4),
    Sus4(5);

    companion object {
        fun fromId(id: Int): ChordQuality = entries.firstOrNull { it.id == id } ?: Major
    }
}

class GuitarVoicing(
    val frets: IntArray,
    val barreFret: Int = 0,
    val barreFromString: Int = 0,
    val barreToString: Int = 5
) {
    val baseFret: Int

    init {
        var minFret = Int.MAX_VALUE
        var maxFret = 0
        for (i in 0 until 6) {
            if (frets[i] > 0) {
                if (frets[i] < minFret) minFret = frets[i]
                if (frets[i] > maxFret) maxFret = frets[i]
            }
        }
        baseFret = if (maxFret <= 4 || minFret == Int.MAX_VALUE) 1 else minFret
    }
}

data class ChordSegment(
    val start: Double,
    val end: Double,
    val root: Int, // 0=C .. 11=B, -1 for N.C.
    val quality: ChordQuality
) {
    val isRest: Boolean get() = root < 0
}

class ChordMap(
    val duration: Double,
    keyRootRaw: Int,
    val keyMinor: Boolean,
    loadedSegments: List<ChordSegment>
) {
    val keyRoot: Int = ((keyRootRaw % 12) + 12) % 12
    val segments: List<ChordSegment> = loadedSegments.toList()
    val chordCount: Int = segments.count { !it.isRest }

    fun keySummary(transpose: Int = 0): String {
        val k = (((keyRoot + transpose) % 12) + 12) % 12
        val flats = k == 1 || k == 3 || k == 5 || k == 8 || k == 10
        return rootName(k, flats) + if (keyMinor) "m" else ""
    }

    fun recommendCapo(transpose: Int = 0): Int {
        if (segments.isEmpty()) return 0
        var bestCapo = 0
        var bestScore = Double.NEGATIVE_INFINITY
        for (capo in 0..7) {
            var easySec = 0.0
            var totalSec = 0.0
            for (seg in segments) {
                if (seg.isRest) continue
                val dur = max(0.05, seg.end - seg.start)
                totalSec += dur
                val played = (((seg.root + transpose - capo) % 12) + 12) % 12
                when {
                    isEasyOpenShape(played, seg.quality) -> easySec += dur
                    played == 5 && seg.quality == ChordQuality.Major -> easySec += dur * 0.45
                    played == 11 && seg.quality == ChordQuality.Minor -> easySec += dur * 0.45
                }
            }
            val ratio = if (totalSec > 0) easySec / totalSec else 0.0
            val score = ratio - capo * 0.018
            if (score > bestScore) {
                bestScore = score
                bestCapo = capo
            }
        }
        return bestCapo
    }

    fun indexAt(seconds: Double): Int {
        if (segments.isEmpty() || seconds < 0 || seconds > duration) return -1
        var lo = 0
        var hi = segments.lastIndex
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val s = segments[mid]
            when {
                seconds < s.start -> hi = mid - 1
                seconds >= s.end -> lo = mid + 1
                else -> return mid
            }
        }
        return -1
    }

    fun at(seconds: Double): ChordSegment? {
        val idx = indexAt(seconds)
        return if (idx >= 0) segments[idx] else null
    }

    fun withReplacedSegment(index: Int, root: Int, quality: ChordQuality): ChordMap {
        if (index !in segments.indices) return this
        val list = segments.toMutableList()
        val old = list[index]
        val normRoot = if (root < 0) -1 else (((root % 12) + 12) % 12)
        list[index] = ChordSegment(old.start, old.end, normRoot, if (normRoot < 0) ChordQuality.Major else quality)
        return ChordMap(duration, keyRoot, keyMinor, mergeAdjacent(list))
    }

    fun withSplitAt(index: Int, splitTime: Double): ChordMap {
        if (index !in segments.indices) return this
        val seg = segments[index]
        if (splitTime <= seg.start + 0.12 || splitTime >= seg.end - 0.12) return this
        val list = ArrayList<ChordSegment>(segments.size + 1)
        for (i in segments.indices) {
            if (i == index) {
                list.add(ChordSegment(seg.start, splitTime, seg.root, seg.quality))
                list.add(ChordSegment(splitTime, seg.end, seg.root, seg.quality))
            } else list.add(segments[i])
        }
        return ChordMap(duration, keyRoot, keyMinor, list)
    }

    fun withMergedNext(index: Int): ChordMap {
        if (index < 0 || index + 1 >= segments.size) return this
        val list = ArrayList<ChordSegment>(segments.size - 1)
        var i = 0
        while (i < segments.size) {
            if (i == index) {
                val a = segments[i]
                val b = segments[i + 1]
                list.add(ChordSegment(a.start, b.end, a.root, a.quality))
                i += 2
            } else {
                list.add(segments[i])
                i++
            }
        }
        return ChordMap(duration, keyRoot, keyMinor, mergeAdjacent(list))
    }

    private fun mergeAdjacent(raw: List<ChordSegment>): List<ChordSegment> {
        val merged = ArrayList<ChordSegment>(raw.size)
        for (c in raw) {
            if (merged.isNotEmpty()) {
                val p = merged.last()
                if (p.root == c.root && (p.isRest || p.quality == c.quality) && abs(c.start - p.end) < 0.02) {
                    merged[merged.lastIndex] = ChordSegment(p.start, c.end, p.root, p.quality)
                    continue
                }
            }
            merged.add(c)
        }
        return merged
    }

    fun nextAfter(seconds: Double): ChordSegment? {
        for (s in segments) {
            if (!s.isRest && s.start >= seconds - 1e-4) return s
        }
        return null
    }

    fun firstVisible(seconds: Double): Int {
        var lo = 0
        var hi = segments.size
        while (lo < hi) {
            val m = lo + (hi - lo) / 2
            if (segments[m].end < seconds) lo = m + 1 else hi = m
        }
        return lo
    }

    fun save(file: File) {
        DataOutputStream(BufferedOutputStream(FileOutputStream(file))).use { out ->
            out.writeInt(MAGIC)
            out.writeInt(1)
            out.writeDouble(duration)
            out.writeInt(keyRoot)
            out.writeBoolean(keyMinor)
            out.writeInt(segments.size)
            for (s in segments) {
                out.writeDouble(s.start)
                out.writeDouble(s.end)
                out.writeInt(s.root)
                out.writeInt(s.quality.id)
            }
        }
    }

    fun exportSheet(songName: String, transpose: Int, capo: Int, lyrics: LyricTrack?): String {
        val sb = StringBuilder()
        sb.appendLine("====================================================")
        sb.appendLine("  声迹 VocalTrace · 吉他和弦伴奏谱")
        sb.appendLine("====================================================")
        sb.appendLine("歌曲：$songName")
        val trInfo = if (transpose != 0) "（已变调 ${if (transpose > 0) "+$transpose" else "$transpose"} 半音）" else ""
        sb.appendLine("识别调性：${keySummary(transpose)}$trInfo")
        if (capo > 0) {
            val shapedKey = (((keyRoot + transpose - capo) % 12) + 12) % 12
            sb.appendLine("变调夹：Capo $capo 品（采用 ${rootName(shapedKey)}${if (keyMinor) "m" else ""} 调开放指法弹奏）")
        } else {
            val rec = recommendCapo(transpose)
            val hint = if (rec > 0) "（建议夹 Capo $rec 品换算为更轻松的开放和弦指法）" else ""
            sb.appendLine("变调夹：免夹 (Capo 0)$hint")
        }
        sb.appendLine("----------------------------------------------------")
        sb.appendLine()

        val used = LinkedHashMap<String, GuitarVoicing>()
        for (seg in segments) {
            if (seg.isRest) continue
            val played = (((seg.root + transpose - capo) % 12) + 12) % 12
            val sym = formatChord(seg.root, seg.quality, transpose, capo)
            if (!used.containsKey(sym)) {
                used[sym] = GuitarChordLibrary.getVoicing(played, seg.quality)
            }
            var lrcSuffix = ""
            if (lyrics != null && lyrics.lines.isNotEmpty()) {
                val (cur, _) = lyrics.getAt(seg.start + 0.08)
                if (cur.isNotEmpty()) lrcSuffix = "   $cur"
            }
            sb.appendLine(String.format("[%s - %s]  %-8s%s", formatTime(seg.start), formatTime(seg.end), sym, lrcSuffix))
        }

        if (used.isNotEmpty()) {
            sb.appendLine()
            sb.appendLine("----------------------------------------------------")
            sb.appendLine("常用和弦按法（从 6 弦低音 E 到 1 弦高音 e，x=闷音，0=空弦）：")
            for ((sym, voicing) in used) {
                val fStr = voicing.frets.joinToString(" ") { if (it < 0) "x" else it.toString() }
                sb.appendLine(String.format("  %-8s : %s", sym, fStr))
            }
        }
        return sb.toString()
    }

    companion object {
        const val STEP = 0.10
        private const val MAGIC = 0x4D435456 // "VTCM"
        private val SHARP_NAMES = arrayOf("C", "C♯", "D", "D♯", "E", "F", "F♯", "G", "G♯", "A", "A♯", "B")
        private val FLAT_NAMES = arrayOf("C", "D♭", "D", "E♭", "E", "F", "G♭", "G", "A♭", "A", "B♭", "B")
        private val SCALE_DEGREES = arrayOf("1", "♯1", "2", "♯2", "3", "4", "♯4", "5", "♯5", "6", "♯6", "7")

        fun rootName(root: Int, preferFlats: Boolean = false): String {
            val r = ((root % 12) + 12) % 12
            return if (preferFlats) FLAT_NAMES[r] else SHARP_NAMES[r]
        }

        fun qualitySuffix(q: ChordQuality): String = when (q) {
            ChordQuality.Major -> ""
            ChordQuality.Minor -> "m"
            ChordQuality.Dom7 -> "7"
            ChordQuality.Min7 -> "m7"
            ChordQuality.Maj7 -> "maj7"
            ChordQuality.Sus4 -> "sus4"
        }

        fun intervalsOf(q: ChordQuality): IntArray = when (q) {
            ChordQuality.Major -> intArrayOf(0, 4, 7)
            ChordQuality.Minor -> intArrayOf(0, 3, 7)
            ChordQuality.Dom7 -> intArrayOf(0, 4, 7, 10)
            ChordQuality.Min7 -> intArrayOf(0, 3, 7, 10)
            ChordQuality.Maj7 -> intArrayOf(0, 4, 7, 11)
            ChordQuality.Sus4 -> intArrayOf(0, 5, 7)
        }

        fun formatChord(
            root: Int,
            q: ChordQuality,
            transpose: Int = 0,
            capo: Int = 0,
            showDegree: Boolean = false,
            keyRoot: Int = 0
        ): String {
            if (root < 0) return "N.C."
            val sounding = (((root + transpose) % 12) + 12) % 12
            val played = (((sounding - capo) % 12) + 12) % 12
            val flats = played == 1 || played == 3 || played == 8 || played == 10
            val sym = rootName(played, flats) + qualitySuffix(q)
            if (showDegree) {
                val effKey = (((keyRoot - capo) % 12) + 12) % 12
                val deg = (((played - effKey) % 12) + 12) % 12
                return "$sym (${SCALE_DEGREES[deg]}${qualitySuffix(q)})"
            }
            return sym
        }

        private fun isEasyOpenShape(root: Int, q: ChordQuality): Boolean {
            return if (q == ChordQuality.Minor || q == ChordQuality.Min7) {
                root == 4 || root == 9 || root == 2
            } else {
                root == 0 || root == 7 || root == 2 || root == 9 || root == 4
            }
        }

        fun load(file: File): ChordMap {
            DataInputStream(BufferedInputStream(FileInputStream(file))).use { inp ->
                if (inp.readInt() != MAGIC) throw IOException("Invalid chord cache header")
                if (inp.readInt() != 1) throw IOException("Unsupported chord cache version")
                val dur = inp.readDouble()
                val keyRoot = inp.readInt()
                val keyMinor = inp.readBoolean()
                val count = inp.readInt()
                if (count < 0 || count > 500_000) throw IOException("Invalid chord count")
                val list = ArrayList<ChordSegment>(count)
                for (i in 0 until count) {
                    list.add(ChordSegment(inp.readDouble(), inp.readDouble(), inp.readInt(), ChordQuality.fromId(inp.readInt())))
                }
                return ChordMap(dur, keyRoot, keyMinor, list)
            }
        }
    }
}

object GuitarChordLibrary {
    val OPEN_STRING_MIDI = intArrayOf(40, 45, 50, 55, 59, 64)

    fun getVoicing(rootRaw: Int, quality: ChordQuality): GuitarVoicing {
        val root = ((rootRaw % 12) + 12) % 12
        when (root) {
            0 -> when (quality) {
                ChordQuality.Major -> return GuitarVoicing(intArrayOf(-1, 3, 2, 0, 1, 0))
                ChordQuality.Dom7 -> return GuitarVoicing(intArrayOf(-1, 3, 2, 3, 1, 0))
                ChordQuality.Maj7 -> return GuitarVoicing(intArrayOf(-1, 3, 2, 0, 0, 0))
                ChordQuality.Sus4 -> return GuitarVoicing(intArrayOf(-1, 3, 3, 0, 1, 1))
                else -> {}
            }
            2 -> when (quality) {
                ChordQuality.Major -> return GuitarVoicing(intArrayOf(-1, -1, 0, 2, 3, 2))
                ChordQuality.Minor -> return GuitarVoicing(intArrayOf(-1, -1, 0, 2, 3, 1))
                ChordQuality.Dom7 -> return GuitarVoicing(intArrayOf(-1, -1, 0, 2, 1, 2))
                ChordQuality.Min7 -> return GuitarVoicing(intArrayOf(-1, -1, 0, 2, 1, 1))
                ChordQuality.Maj7 -> return GuitarVoicing(intArrayOf(-1, -1, 0, 2, 2, 2))
                ChordQuality.Sus4 -> return GuitarVoicing(intArrayOf(-1, -1, 0, 2, 3, 3))
            }
            4 -> when (quality) {
                ChordQuality.Major -> return GuitarVoicing(intArrayOf(0, 2, 2, 1, 0, 0))
                ChordQuality.Minor -> return GuitarVoicing(intArrayOf(0, 2, 2, 0, 0, 0))
                ChordQuality.Dom7 -> return GuitarVoicing(intArrayOf(0, 2, 0, 1, 0, 0))
                ChordQuality.Min7 -> return GuitarVoicing(intArrayOf(0, 2, 0, 0, 0, 0))
                ChordQuality.Maj7 -> return GuitarVoicing(intArrayOf(0, 2, 1, 1, 0, 0))
                ChordQuality.Sus4 -> return GuitarVoicing(intArrayOf(0, 2, 2, 2, 0, 0))
            }
            5 -> if (quality == ChordQuality.Maj7) return GuitarVoicing(intArrayOf(-1, -1, 3, 2, 1, 0))
            7 -> when (quality) {
                ChordQuality.Major -> return GuitarVoicing(intArrayOf(3, 2, 0, 0, 0, 3))
                ChordQuality.Dom7 -> return GuitarVoicing(intArrayOf(3, 2, 0, 0, 0, 1))
                ChordQuality.Maj7 -> return GuitarVoicing(intArrayOf(3, 2, 0, 0, 0, 2))
                ChordQuality.Sus4 -> return GuitarVoicing(intArrayOf(3, 3, 0, 0, 1, 3))
                else -> {}
            }
            9 -> when (quality) {
                ChordQuality.Major -> return GuitarVoicing(intArrayOf(-1, 0, 2, 2, 2, 0))
                ChordQuality.Minor -> return GuitarVoicing(intArrayOf(-1, 0, 2, 2, 1, 0))
                ChordQuality.Dom7 -> return GuitarVoicing(intArrayOf(-1, 0, 2, 0, 2, 0))
                ChordQuality.Min7 -> return GuitarVoicing(intArrayOf(-1, 0, 2, 0, 1, 0))
                ChordQuality.Maj7 -> return GuitarVoicing(intArrayOf(-1, 0, 2, 1, 2, 0))
                ChordQuality.Sus4 -> return GuitarVoicing(intArrayOf(-1, 0, 2, 2, 3, 0))
            }
            11 -> if (quality == ChordQuality.Dom7) return GuitarVoicing(intArrayOf(-1, 2, 1, 2, 0, 2))
        }

        var eFret = ((root - 4) % 12 + 12) % 12
        if (eFret == 0) eFret = 12
        var aFret = ((root - 9) % 12 + 12) % 12
        if (aFret == 0) aFret = 12

        return if (aFret < eFret && aFret <= 7) buildAShapeBarre(aFret, quality)
        else buildEShapeBarre(eFret, quality)
    }

    private fun buildEShapeBarre(f: Int, q: ChordQuality): GuitarVoicing = when (q) {
        ChordQuality.Minor -> GuitarVoicing(intArrayOf(f, f + 2, f + 2, f, f, f), f, 0, 5)
        ChordQuality.Dom7 -> GuitarVoicing(intArrayOf(f, f + 2, f, f + 1, f, f), f, 0, 5)
        ChordQuality.Min7 -> GuitarVoicing(intArrayOf(f, f + 2, f, f, f, f), f, 0, 5)
        ChordQuality.Maj7 -> GuitarVoicing(intArrayOf(f, -1, f + 1, f + 1, f, -1))
        ChordQuality.Sus4 -> GuitarVoicing(intArrayOf(f, f + 2, f + 2, f + 2, f, f), f, 0, 5)
        else -> GuitarVoicing(intArrayOf(f, f + 2, f + 2, f + 1, f, f), f, 0, 5)
    }

    private fun buildAShapeBarre(f: Int, q: ChordQuality): GuitarVoicing = when (q) {
        ChordQuality.Minor -> GuitarVoicing(intArrayOf(-1, f, f + 2, f + 2, f + 1, f), f, 1, 5)
        ChordQuality.Dom7 -> GuitarVoicing(intArrayOf(-1, f, f + 2, f, f + 2, f), f, 1, 5)
        ChordQuality.Min7 -> GuitarVoicing(intArrayOf(-1, f, f + 2, f, f + 1, f), f, 1, 5)
        ChordQuality.Maj7 -> GuitarVoicing(intArrayOf(-1, f, f + 2, f + 1, f + 2, f), f, 1, 5)
        ChordQuality.Sus4 -> GuitarVoicing(intArrayOf(-1, f, f + 2, f + 2, f + 3, f), f, 1, 5)
        else -> GuitarVoicing(intArrayOf(-1, f, f + 2, f + 2, f + 2, f), f, 1, 5)
    }
}

object ChordTracker {
    private const val RATE = 11025
    private const val N_FFT = 4096
    private const val HOP = 1102
    private const val QUALITIES = 6
    private const val CHORD_STATES = 12 * QUALITIES // 72
    private const val NO_CHORD_STATE = CHORD_STATES
    private const val TOTAL_STATES = CHORD_STATES + 1
    private val LN2 = ln(2.0)

    private val hann = FloatArray(N_FFT) { i -> (0.5 * (1.0 - cos(2.0 * PI * i / (N_FFT - 1)))).toFloat() }
    private val bitRev = IntArray(N_FFT).apply {
        var j = 0
        for (i in 0 until N_FFT) {
            this[i] = j
            var bit = N_FFT shr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j xor bit
        }
    }
    private val cosTab = FloatArray(N_FFT / 2) { i -> cos(-2.0 * PI * i / N_FFT).toFloat() }
    private val sinTab = FloatArray(N_FFT / 2) { i -> sin(-2.0 * PI * i / N_FFT).toFloat() }

    private val majorProfile = doubleArrayOf(6.35, 2.23, 3.48, 2.33, 4.38, 4.09, 2.52, 5.19, 2.39, 3.66, 2.29, 2.88)
    private val minorProfile = doubleArrayOf(6.33, 2.68, 3.52, 5.38, 2.60, 3.53, 2.54, 4.75, 3.98, 2.69, 3.34, 3.17)

    private val templates = Array(CHORD_STATES) { st ->
        val root = st / QUALITIES
        val qual = ChordQuality.fromId(st % QUALITIES)
        val t = DoubleArray(12)
        val ivs = ChordMap.intervalsOf(qual)
        for (k in ivs.indices) {
            val pc = (root + ivs[k]) % 12
            t[pc] = when {
                k == 0 -> 1.12
                ivs[k] == 7 -> 0.82
                k == 3 -> 0.78
                else -> 1.00
            }
        }
        var norm = 0.0
        for (x in t) norm += x * x
        norm = sqrt(norm)
        for (i in 0 until 12) t[i] /= norm
        t
    }

    private fun fft(re: FloatArray, im: FloatArray) {
        for (i in 0 until N_FFT) {
            val j = bitRev[i]
            if (i < j) {
                val tr = re[i]; re[i] = re[j]; re[j] = tr
                val ti = im[i]; im[i] = im[j]; im[j] = ti
            }
        }
        var len = 2
        while (len <= N_FFT) {
            val half = len shr 1
            val step = N_FFT / len
            var i = 0
            while (i < N_FFT) {
                var k = 0
                for (j in 0 until half) {
                    val wr = cosTab[k]
                    val wi = sinTab[k]
                    val u = i + j
                    val v = u + half
                    val tr = wr * re[v] - wi * im[v]
                    val ti = wr * im[v] + wi * re[v]
                    re[v] = re[u] - tr
                    im[v] = im[u] - ti
                    re[u] += tr
                    im[u] += ti
                    k += step
                }
                i += len
            }
            len = len shl 1
        }
    }

    fun read(audioFile: File, isCancelled: () -> Boolean, onProgress: (Double) -> Unit): ChordMap {
        WavReader(audioFile).use { wav ->
            val duration = wav.durationSeconds
            val frameCount = max(1, ceil(duration / ChordMap.STEP).toInt())
            val totalOut = ceil(duration * RATE).toInt() + N_FFT
            val samples = FloatArray(totalOut)

            // Stream & linear-resample mono audio to 11.025 kHz
            val ratio = wav.sampleRate.toDouble() / RATE.toDouble()
            val chunk = ShortArray(4096 * 2)
            val monoBuf = FloatArray(8192)
            var monoCount = 0
            var srcPos = 0.0
            var eof = false
            var outIdx = N_FFT / 2
            while (outIdx < totalOut) {
                if ((outIdx and 16383) == 0 && isCancelled()) throw InterruptedException("Cancelled")
                val i0 = floor(srcPos).toInt()
                while (monoCount < i0 + 2 && !eof) {
                    val readFrames = wav.readFrames(chunk, 4096)
                    if (readFrames <= 0) {
                        eof = true
                        break
                    }
                    if (monoCount + readFrames > monoBuf.size) {
                        val shift = floor(srcPos).toInt().coerceAtMost(monoCount)
                        if (shift > 0) {
                            System.arraycopy(monoBuf, shift, monoBuf, 0, monoCount - shift)
                            monoCount -= shift
                            srcPos -= shift
                        }
                    }
                    val take = min(readFrames, monoBuf.size - monoCount)
                    if (wav.channels == 2) {
                        for (k in 0 until take) monoBuf[monoCount + k] = (chunk[k * 2] + chunk[k * 2 + 1]) * (0.5f / 32768f)
                    } else {
                        for (k in 0 until take) monoBuf[monoCount + k] = chunk[k] / 32768f
                    }
                    monoCount += take
                }
                val idx = floor(srcPos).toInt()
                if (idx >= monoCount) break
                val frac = (srcPos - idx).toFloat()
                val a = monoBuf[idx]
                val b = if (idx + 1 < monoCount) monoBuf[idx + 1] else a
                samples[outIdx++] = a + (b - a) * frac
                srcPos += ratio
                if (srcPos > 2048.0 && monoCount > 2048) {
                    val shift = floor(srcPos).toInt() - 2
                    if (shift > 0 && shift < monoCount) {
                        System.arraycopy(monoBuf, shift, monoBuf, 0, monoCount - shift)
                        monoCount -= shift
                        srcPos -= shift
                    }
                }
            }

            val rawChroma = Array(frameCount) { FloatArray(12) }
            val bassChroma = Array(frameCount) { FloatArray(12) }
            val energy = FloatArray(frameCount)
            val re = FloatArray(N_FFT)
            val im = FloatArray(N_FFT)
            val maxBin = min(N_FFT / 2 - 2, ceil(900.0 * N_FFT / RATE).toInt())
            val minBin = max(2, floor(62.0 * N_FFT / RATE).toInt())
            val mag = FloatArray(maxBin + 2)

            for (f in 0 until frameCount) {
                if ((f and 31) == 0) {
                    if (isCancelled()) throw InterruptedException("Cancelled")
                    onProgress(f.toDouble() / frameCount * 0.80)
                }
                val start = f * HOP
                var sq = 0.0
                for (i in 0 until N_FFT) {
                    val v = if (start + i < samples.size) samples[start + i] else 0f
                    sq += v * v
                    re[i] = v * hann[i]
                    im[i] = 0f
                }
                energy[f] = sqrt(sq / N_FFT).toFloat()
                if (energy[f] < 0.0005f) continue

                fft(re, im)
                for (b in (minBin - 1)..(maxBin + 1)) {
                    mag[b] = sqrt((re[b] * re[b] + im[b] * im[b]).toDouble()).toFloat()
                }
                for (b in minBin..maxBin) {
                    val m = mag[b]
                    if (m <= mag[b - 1] || m < mag[b + 1]) continue
                    val denom = mag[b - 1] - 2.0 * m + mag[b + 1]
                    val delta = if (abs(denom) > 1e-9) (0.5 * (mag[b - 1] - mag[b + 1]) / denom).coerceIn(-0.5, 0.5) else 0.0
                    val hz = (b + delta) * RATE / N_FFT
                    if (hz < 63.0 || hz > 880.0) continue
                    val midiExact = 69.0 + 12.0 * (ln(hz / 440.0) / LN2)
                    val nearestMidi = midiExact.roundToInt()
                    val centsOff = abs(midiExact - nearestMidi)
                    if (centsOff > 0.42) continue
                    val tuneW = (1.0 - centsOff).toFloat()
                    val pc = ((nearestMidi % 12) + 12) % 12
                    val v = (ln(1.0 + 35.0 * m) * tuneW).toFloat()
                    if (hz in 80.0..830.0) {
                        rawChroma[f][pc] += v * if (hz > 440.0) 0.65f else 1.0f
                    }
                    if (hz in 63.0..210.0) {
                        bassChroma[f][pc] += v
                    }
                }
            }

            val sortedE = energy.copyOf()
            sortedE.sort()
            val eFloor = max(0.0006f, sortedE[((frameCount - 1) * 0.90).toInt()] * 0.025f)

            val chroma = Array(frameCount) { DoubleArray(12) }
            val bass = Array(frameCount) { DoubleArray(12) }
            val globalChroma = DoubleArray(12)
            val win5 = FloatArray(5)

            for (f in 0 until frameCount) {
                if (energy[f] < eFloor) continue
                var normC = 0.0
                var normB = 0.0
                for (pc in 0 until 12) {
                    var n = 0
                    var bSum = 0.0
                    for (d in -2..2) {
                        val idx = f + d
                        if (idx in 0 until frameCount) {
                            win5[n++] = rawChroma[idx][pc]
                            bSum += bassChroma[idx][pc]
                        }
                    }
                    win5.sort(0, n)
                    val med = win5[n / 2].toDouble()
                    chroma[f][pc] = med
                    normC += med * med
                    bass[f][pc] = if (n > 0) bSum / n else 0.0
                    normB += bass[f][pc] * bass[f][pc]
                }
                if (normC > 1e-9) {
                    val inv = 1.0 / sqrt(normC)
                    for (pc in 0 until 12) {
                        chroma[f][pc] *= inv
                        globalChroma[pc] += chroma[f][pc]
                    }
                }
                if (normB > 1e-9) {
                    val invB = 1.0 / sqrt(normB)
                    for (pc in 0 until 12) bass[f][pc] *= invB
                }
            }

            val (keyRoot, keyMinor) = estimateKey(globalChroma)
            val diatonic = buildDiatonicMask(keyRoot, keyMinor)
            onProgress(0.90)

            var prevScore = DoubleArray(TOTAL_STATES)
            var currScore = DoubleArray(TOTAL_STATES)
            val backPtr = ByteArray(frameCount * TOTAL_STATES)

            for (f in 0 until frameCount) {
                var cSum = 0.0
                for (pc in 0 until 12) cSum += chroma[f][pc]
                val silent = energy[f] < eFloor || cSum < 1e-4

                for (st in 0 until TOTAL_STATES) {
                    val emit = if (st == NO_CHORD_STATE) {
                        if (silent) 0.85 else 0.22
                    } else if (silent) {
                        -0.50
                    } else {
                        val root = st / QUALITIES
                        val qual = ChordQuality.fromId(st % QUALITIES)
                        val tmpl = templates[st]
                        var dot = 0.0
                        var outside = 0.0
                        for (pc in 0 until 12) {
                            if (tmpl[pc] > 0) dot += chroma[f][pc] * tmpl[pc]
                            else outside += chroma[f][pc] * chroma[f][pc]
                        }
                        var sc = dot - 0.22 * outside + 0.14 * bass[f][root]
                        when (qual) {
                            ChordQuality.Major, ChordQuality.Minor -> sc += 0.045
                            ChordQuality.Sus4 -> {
                                val fourth = chroma[f][(root + 5) % 12]
                                val thirds = max(chroma[f][(root + 4) % 12], chroma[f][(root + 3) % 12])
                                if (fourth < thirds * 1.10) sc -= 0.08
                            }
                            else -> {
                                val seventh = if (qual == ChordQuality.Maj7) (root + 11) % 12 else (root + 10) % 12
                                if (chroma[f][seventh] < 0.24) sc -= 0.07
                            }
                        }
                        if (diatonic[root]) sc += 0.02
                        sc
                    }

                    if (f == 0) {
                        currScore[st] = emit
                        backPtr[st] = st.toByte()
                    } else {
                        var bestPrev = Double.NEGATIVE_INFINITY
                        var argBest = 0
                        for (pst in 0 until TOTAL_STATES) {
                            var trans = when {
                                pst == st -> 0.0
                                pst == NO_CHORD_STATE || st == NO_CHORD_STATE -> -0.28
                                else -> -0.42
                            }
                            if (pst != st && pst < CHORD_STATES && st < CHORD_STATES && (pst / QUALITIES) == (st / QUALITIES)) {
                                trans = -0.36
                            }
                            val cand = prevScore[pst] + trans
                            if (cand > bestPrev) {
                                bestPrev = cand
                                argBest = pst
                            }
                        }
                        currScore[st] = bestPrev + emit
                        backPtr[f * TOTAL_STATES + st] = argBest.toByte()
                    }
                }
                val tmp = prevScore; prevScore = currScore; currScore = tmp
            }

            val path = IntArray(frameCount)
            var bestFinal = 0
            for (st in 1 until TOTAL_STATES) if (prevScore[st] > prevScore[bestFinal]) bestFinal = st
            path[frameCount - 1] = bestFinal
            for (f in frameCount - 1 downTo 1) path[f - 1] = backPtr[f * TOTAL_STATES + path[f]].toInt()

            repeat(2) {
                var s = 0
                while (s < frameCount) {
                    var e = s + 1
                    while (e < frameCount && path[e] == path[s]) e++
                    if (e - s < 3) {
                        val rep = if (s > 0) path[s - 1] else if (e < frameCount) path[e] else path[s]
                        for (k in s until e) path[k] = rep
                    }
                    s = e
                }
            }

            val segs = mutableListOf<ChordSegment>()
            var s = 0
            while (s < frameCount) {
                var e = s + 1
                while (e < frameCount && path[e] == path[s]) e++
                val st = path[s]
                val t0 = s * ChordMap.STEP
                val t1 = min(duration, e * ChordMap.STEP)
                if (t1 - t0 >= 0.15) {
                    if (st == NO_CHORD_STATE) segs.add(ChordSegment(t0, t1, -1, ChordQuality.Major))
                    else segs.add(ChordSegment(t0, t1, st / QUALITIES, ChordQuality.fromId(st % QUALITIES)))
                }
                s = e
            }
            onProgress(1.0)
            return ChordMap(duration, keyRoot, keyMinor, segs)
        }
    }

    private fun estimateKey(globalChroma: DoubleArray): Pair<Int, Boolean> {
        var bestRoot = 0
        var isMinor = false
        var bestCorr = Double.NEGATIVE_INFINITY
        for (r in 0 until 12) {
            val cMaj = correlate(globalChroma, majorProfile, r)
            if (cMaj > bestCorr) { bestCorr = cMaj; bestRoot = r; isMinor = false }
            val cMin = correlate(globalChroma, minorProfile, r)
            if (cMin > bestCorr) { bestCorr = cMin; bestRoot = r; isMinor = true }
        }
        return bestRoot to isMinor
    }

    private fun correlate(chroma: DoubleArray, profile: DoubleArray, shift: Int): Double {
        var mx = 0.0; var my = 0.0
        for (i in 0 until 12) { mx += chroma[i]; my += profile[i] }
        mx /= 12.0; my /= 12.0
        var num = 0.0; var dx = 0.0; var dy = 0.0
        for (i in 0 until 12) {
            val x = chroma[(i + shift) % 12] - mx
            val y = profile[i] - my
            num += x * y; dx += x * x; dy += y * y
        }
        return if (dx > 1e-12 && dy > 1e-12) num / sqrt(dx * dy) else 0.0
    }

    private fun buildDiatonicMask(keyRoot: Int, isMinor: Boolean): BooleanArray {
        val scale = if (isMinor) intArrayOf(0, 2, 3, 5, 7, 8, 10) else intArrayOf(0, 2, 4, 5, 7, 9, 11)
        val mask = BooleanArray(12)
        for (iv in scale) mask[(keyRoot + iv) % 12] = true
        return mask
    }
}
