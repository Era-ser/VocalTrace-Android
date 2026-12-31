package com.vocaltrace.android.engine

import android.content.Context
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

data class MelodyNote(
    val start: Double,
    val end: Double,
    val midi: Int
)

class PitchMap {
    val duration: Double
    val pitches: FloatArray // Fractional MIDI, Float.NaN for unvoiced frames
    val notes: MutableList<MelodyNote> = mutableListOf()
    val low: Int
    val high: Int
    var neural: Boolean = false
        internal set

    constructor(rawPitches: FloatArray, duration: Double) {
        this.pitches = rawPitches
        this.duration = duration

        // Bridge brief 1..3 frame dips inside a continuous vocal phrase
        var iBridge = 1
        while (iBridge < pitches.size - 1) {
            if (!pitches[iBridge].isNaN() || pitches[iBridge - 1].isNaN()) {
                iBridge++
                continue
            }
            var gapEnd = iBridge
            while (gapEnd < pitches.size && gapEnd - iBridge < 3 && pitches[gapEnd].isNaN()) gapEnd++
            if (gapEnd < pitches.size && !pitches[gapEnd].isNaN() && abs(pitches[gapEnd] - pitches[iBridge - 1]) <= 2.0f) {
                val a = pitches[iBridge - 1]
                val b = pitches[gapEnd]
                val span = gapEnd - (iBridge - 1)
                for (k in iBridge until gapEnd) {
                    pitches[k] = a + (b - a) * (k - (iBridge - 1)).toFloat() / span.toFloat()
                }
            }
            iBridge = gapEnd + 1
        }

        // Reject very short consonant / harmonic islands far from neighbours
        var s = 0
        while (s < pitches.size) {
            if (pitches[s].isNaN()) {
                s++
                continue
            }
            var e = s + 1
            while (e < pitches.size && !pitches[e].isNaN() && abs(pitches[e] - pitches[e - 1]) <= 3.5f) {
                e++
            }
            var reject = (e - s) < 4
            if (!reject && (e - s) < 9) {
                var before = s - 1
                var after = e
                while (before >= 0 && s - before <= 10 && pitches[before].isNaN()) before--
                while (after < pitches.size && after - e < 10 && pitches[after].isNaN()) after++
                if (before >= 0 && after < pitches.size && s - before <= 10 && after - e < 10 &&
                    abs(pitches[before] - pitches[after]) < 3f &&
                    abs(pitches[s] - (pitches[before] + pitches[after]) * 0.5f) > 7f
                ) {
                    reject = true
                }
            }
            if (reject) {
                for (j in s until e) pitches[j] = Float.NaN
            }
            s = e
        }

        var first = 0
        var lo = 128.0
        var hi = 0.0
        while (first < pitches.size) {
            if (pitches[first].isNaN()) {
                first++
                continue
            }
            var end = first + 1
            while (end < pitches.size && !pitches[end].isNaN()) end++
            if (end - first >= 5) {
                segment(first, end)
                for (i in first until end) {
                    lo = min(lo, pitches[i].toDouble())
                    hi = max(hi, pitches[i].toDouble())
                }
            } else {
                for (i in first until end) pitches[i] = Float.NaN
            }
            first = end
        }
        if (hi < lo) {
            lo = 53.0
            hi = 69.0
        }
        val middle = (lo + hi) * 0.5
        low = max(0, floor(min(lo - 1.0, middle - 7.0)).toInt())
        high = ceil(max(hi + 1.0, middle + 7.0)).toInt()
    }

    private constructor(
        pitches: FloatArray,
        duration: Double,
        loadedNotes: List<MelodyNote>,
        low: Int,
        high: Int
    ) {
        this.pitches = pitches
        this.duration = duration
        this.notes.addAll(loadedNotes)
        this.low = low
        this.high = high
    }

    private fun segment(first: Int, end: Int) {
        val initial = min(5, end - first)
        val opening = pitches.copyOfRange(first, first + initial)
        opening.sort()
        var midi = opening[initial / 2].roundToInt()
        var segStart = first
        var pending = -1
        var from = first
        for (i in first until end) {
            val nearest = pitches[i].roundToInt()
            if (abs(pitches[i] - midi) < 0.72f || nearest == midi) {
                pending = -1
                continue
            }
            if (nearest != pending) {
                pending = nearest
                from = i
            }
            if (i - from + 1 < 6) continue
            addNote(segStart, from, midi)
            segStart = from
            midi = pending
            pending = -1
        }
        addNote(segStart, end, midi)
    }

    private fun addNote(start: Int, end: Int, midi: Int) {
        if (end - start < 5) return
        val on = max(0.0, (start - 0.5) * STEP)
        val off = min(duration, (end - 0.5) * STEP)
        if (notes.isNotEmpty()) {
            val prev = notes.last()
            if (prev.midi == midi && on - prev.end <= 0.030001) {
                notes[notes.lastIndex] = MelodyNote(prev.start, off, midi)
                return
            }
        }
        notes.add(MelodyNote(on, off, midi))
    }

    fun at(seconds: Double): Float {
        val i = (seconds / STEP).roundToInt()
        return if (seconds < 0 || seconds >= duration || i < 0 || i >= pitches.size) Float.NaN else pitches[i]
    }

    fun firstVisibleNote(seconds: Double): Int {
        var lo = 0
        var hi = notes.size
        while (lo < hi) {
            val m = lo + (hi - lo) / 2
            if (notes[m].end < seconds) lo = m + 1 else hi = m
        }
        return lo
    }

    fun findNoteAt(seconds: Double, tolerance: Double = 0.14): MelodyNote? {
        if (notes.isEmpty()) return null
        val idx = firstVisibleNote(max(0.0, seconds - tolerance))
        var best: MelodyNote? = null
        var bestDist = Double.MAX_VALUE
        for (i in idx until notes.size) {
            val n = notes[i]
            if (n.start > seconds + tolerance) break
            if (seconds in n.start..n.end) return n
            val d = if (seconds < n.start) n.start - seconds else seconds - n.end
            if (d < bestDist) {
                bestDist = d
                best = n
            }
        }
        return if (bestDist <= tolerance) best else null
    }

    fun withShiftedRange(start: Double, end: Double, semitones: Int): PitchMap {
        if (semitones == 0 || end <= start) return this
        val copy = pitches.copyOf()
        val i0 = max(0, floor(start / STEP).toInt())
        val i1 = min(copy.size - 1, ceil(end / STEP).toInt())
        for (i in i0..i1) {
            if (!copy[i].isNaN()) {
                val shifted = copy[i] + semitones
                if (shifted in 24f..108f) copy[i] = shifted
            }
        }
        return rebuildFromEdited(copy, duration, neural)
    }

    fun withClearedRange(start: Double, end: Double): PitchMap {
        if (end <= start) return this
        val copy = pitches.copyOf()
        val i0 = max(0, floor(start / STEP).toInt())
        val i1 = min(copy.size - 1, ceil(end / STEP).toInt())
        for (i in i0..i1) copy[i] = Float.NaN
        return rebuildFromEdited(copy, duration, neural)
    }

    private fun rebuildFromEdited(edited: FloatArray, dur: Double, isNeural: Boolean): PitchMap {
        var lo = 128.0
        var hi = 0.0
        for (p in edited) {
            if (p.isNaN()) continue
            if (p < lo) lo = p.toDouble()
            if (p > hi) hi = p.toDouble()
        }
        if (hi < lo) { lo = 53.0; hi = 69.0 }
        val mid = (lo + hi) * 0.5
        val newLow = max(0, floor(min(lo - 1.0, mid - 7.0)).toInt())
        val newHigh = ceil(max(hi + 1.0, mid + 7.0)).toInt()
        val rebuilt = PitchMap(edited, dur, emptyList(), newLow, newHigh).apply { neural = isNeural }
        var first = 0
        while (first < edited.size) {
            if (edited[first].isNaN()) { first++; continue }
            var end = first + 1
            while (end < edited.size && !edited[end].isNaN() && abs(edited[end] - edited[end - 1]) <= 6.0f) end++
            if (end - first >= 5) rebuilt.segment(first, end)
            first = end
        }
        return rebuilt
    }

    fun save(file: File) {
        DataOutputStream(BufferedOutputStream(FileOutputStream(file))).use { out ->
            out.writeInt(MAGIC)
            out.writeInt(2)
            out.writeBoolean(neural)
            out.writeDouble(duration)
            out.writeInt(low)
            out.writeInt(high)
            out.writeInt(pitches.size)
            for (p in pitches) out.writeFloat(p)
            out.writeInt(notes.size)
            for (n in notes) {
                out.writeDouble(n.start)
                out.writeDouble(n.end)
                out.writeInt(n.midi)
            }
        }
    }

    companion object {
        const val STEP = 0.010
        private const val MAGIC = 0x4D505456 // "VTPM"
        private val NAMES = arrayOf("C", "C♯", "D", "D♯", "E", "F", "F♯", "G", "G♯", "A", "A♯", "B")
        private val JIANPU = arrayOf("1", "♯1", "2", "♯2", "3", "4", "♯4", "5", "♯5", "6", "♯6", "7")

        fun name(midi: Int): String {
            val n = ((midi % 12) + 12) % 12
            val oct = floor(midi / 12.0).toInt() - 1
            return NAMES[n] + oct
        }

        fun jianpu(midi: Int, keyRoot: Int): String {
            val rel = midi - (60 + ((keyRoot % 12) + 12) % 12)
            val deg = ((rel % 12) + 12) % 12
            val oct = floor(rel / 12.0).toInt()
            val base = JIANPU[deg]
            return when {
                oct > 0 -> base + "'".repeat(oct)
                oct < 0 -> base + ",".repeat(-oct)
                else -> base
            }
        }

        fun hz(midi: Double): Double = 440.0 * 2.0.pow((midi - 69.0) / 12.0)

        fun load(file: File): PitchMap {
            DataInputStream(BufferedInputStream(FileInputStream(file))).use { inp ->
                if (inp.readInt() != MAGIC) throw IOException("Invalid pitch cache header")
                val ver = inp.readInt()
                if (ver != 1 && ver != 2) throw IOException("Unsupported pitch cache version")
                val isNeural = ver >= 2 && inp.readBoolean()
                val duration = inp.readDouble()
                val low = inp.readInt()
                val high = inp.readInt()
                val pCount = inp.readInt()
                if (pCount <= 0 || pCount > 10_000_000) throw IOException("Invalid pitch count")
                val pitches = FloatArray(pCount) { inp.readFloat() }
                val nCount = inp.readInt()
                if (nCount < 0 || nCount > 1_000_000) throw IOException("Invalid note count")
                val notes = ArrayList<MelodyNote>(nCount)
                for (i in 0 until nCount) {
                    notes.add(MelodyNote(inp.readDouble(), inp.readDouble(), inp.readInt()))
                }
                return PitchMap(pitches, duration, notes, low, high).apply { neural = isNeural }
            }
        }
    }
}

object PitchTracker {
    const val RATE = 12000
    const val HOP = 120
    const val WINDOW = 684
    const val COMPARE = 480
    const val MIN_LAG = 9
    const val MAX_LAG = 202
    private const val MAX_CANDIDATES = 6
    private val LN2 = ln(2.0)

    internal class Biquad(
        private val b0: Double,
        private val b1: Double,
        private val b2: Double,
        private val a1: Double,
        private val a2: Double
    ) {
        private var z1 = 0.0
        private var z2 = 0.0

        fun process(x: Float): Float {
            val y = b0 * x + z1
            z1 = b1 * x - a1 * y + z2
            z2 = b2 * x - a2 * y
            return y.toFloat()
        }

        companion object {
            fun highPass(sampleRate: Double, cutoffHz: Double): Biquad {
                val w0 = 2.0 * PI * cutoffHz / sampleRate
                val c = cos(w0)
                val s = sin(w0)
                val alpha = s / sqrt(2.0)
                val a0 = 1.0 + alpha
                return Biquad((1.0 + c) / (2.0 * a0), -(1.0 + c) / a0, (1.0 + c) / (2.0 * a0), (-2.0 * c) / a0, (1.0 - alpha) / a0)
            }

            fun lowPass(sampleRate: Double, cutoffHz: Double): Biquad {
                val w0 = 2.0 * PI * cutoffHz / sampleRate
                val c = cos(w0)
                val s = sin(w0)
                val alpha = s / sqrt(2.0)
                val a0 = 1.0 + alpha
                return Biquad((1.0 - c) / (2.0 * a0), (1.0 - c) / a0, (1.0 - c) / (2.0 * a0), (-2.0 * c) / a0, (1.0 - alpha) / a0)
            }
        }
    }

    private class StereoVocalSampler(file: File) : AutoCloseable {
        private val wav = WavReader(file)
        private val ratio = wav.sampleRate.toDouble() / RATE.toDouble()
        private val chunk = ShortArray(4096 * 2)
        private val midSrc = FloatArray(8192)
        private val sideSrc = FloatArray(8192)
        private var bufCount = 0
        private var srcPos = 0.0
        private var eof = false

        private val hpMid = Biquad.highPass(RATE.toDouble(), 85.0)
        private val lpMid = Biquad.lowPass(RATE.toDouble(), 3000.0)
        private val hpSide = Biquad.highPass(RATE.toDouble(), 120.0)
        private val lpSide = Biquad.lowPass(RATE.toDouble(), 3000.0)

        val frame = FloatArray(WINDOW)
        val sideFrame = FloatArray(WINDOW)
        val isStereo: Boolean get() = wav.channels == 2
        val durationSeconds: Double get() = wav.durationSeconds

        init {
            fill(WINDOW / 2, WINDOW - WINDOW / 2)
        }

        private fun ensureSource(needed: Int) {
            while (bufCount < needed && !eof) {
                val readFrames = wav.readFrames(chunk, 4096)
                if (readFrames <= 0) {
                    eof = true
                    break
                }
                if (bufCount + readFrames > midSrc.size) {
                    val shift = floor(srcPos).toInt().coerceAtMost(bufCount)
                    if (shift > 0) {
                        System.arraycopy(midSrc, shift, midSrc, 0, bufCount - shift)
                        System.arraycopy(sideSrc, shift, sideSrc, 0, bufCount - shift)
                        bufCount -= shift
                        srcPos -= shift
                    }
                }
                val take = min(readFrames, midSrc.size - bufCount)
                if (wav.channels == 2) {
                    for (i in 0 until take) {
                        val l = chunk[i * 2] / 32768f
                        val r = chunk[i * 2 + 1] / 32768f
                        midSrc[bufCount + i] = 0.5f * (l + r)
                        sideSrc[bufCount + i] = 0.5f * (l - r)
                    }
                } else {
                    for (i in 0 until take) {
                        midSrc[bufCount + i] = chunk[i] / 32768f
                        sideSrc[bufCount + i] = 0f
                    }
                }
                bufCount += take
            }
        }

        private fun fill(start: Int, count: Int) {
            for (k in 0 until count) {
                val i0 = floor(srcPos).toInt()
                ensureSource(i0 + 2)
                if (i0 >= bufCount) {
                    frame[start + k] = lpMid.process(hpMid.process(0f))
                    sideFrame[start + k] = lpSide.process(hpSide.process(0f))
                } else {
                    val f = (srcPos - i0).toFloat()
                    val mA = midSrc[i0]
                    val mB = if (i0 + 1 < bufCount) midSrc[i0 + 1] else mA
                    val sA = sideSrc[i0]
                    val sB = if (i0 + 1 < bufCount) sideSrc[i0 + 1] else sA
                    frame[start + k] = lpMid.process(hpMid.process(mA + (mB - mA) * f))
                    sideFrame[start + k] = lpSide.process(hpSide.process(sA + (sB - sA) * f))
                }
                srcPos += ratio
                if (srcPos > 2048.0 && bufCount > 2048) {
                    val shift = floor(srcPos).toInt() - 2
                    if (shift > 0 && shift < bufCount) {
                        System.arraycopy(midSrc, shift, midSrc, 0, bufCount - shift)
                        System.arraycopy(sideSrc, shift, sideSrc, 0, bufCount - shift)
                        bufCount -= shift
                        srcPos -= shift
                    }
                }
            }
        }

        fun advance() {
            System.arraycopy(frame, HOP, frame, 0, WINDOW - HOP)
            System.arraycopy(sideFrame, HOP, sideFrame, 0, WINDOW - HOP)
            fill(WINDOW - HOP, HOP)
        }

        fun measureEnergy(): FloatArray {
            var sumM = 0.0
            var sqM = 0.0
            var sqS = 0.0
            val count = HOP * 2
            val start = (WINDOW - count) / 2
            var crossings = 0
            var prev = frame[start]
            for (i in start until start + count) {
                val m = frame[i]
                val s = sideFrame[i]
                sumM += m
                sqM += m * m
                sqS += s * s
                if ((prev >= 0f && m < 0f) || (prev < 0f && m >= 0f)) crossings++
                prev = m
            }
            val meanM = sumM / count
            val midRms = sqrt(max(0.0, sqM / count - meanM * meanM)).toFloat()
            val sideRms = sqrt(max(0.0, sqS / count)).toFloat()
            val totalRms = sqrt((midRms * midRms + sideRms * sideRms).toDouble()).toFloat()
            val zcr = crossings.toFloat() / count.toFloat()
            return floatArrayOf(midRms, sideRms, totalRms, zcr)
        }

        override fun close() = wav.close()
    }

    fun read(
        voiceFile: File,
        mixFile: File?,
        isCancelled: () -> Boolean,
        onProgress: (Double) -> Unit
    ): PitchMap = read(voiceFile, mixFile, null, isCancelled, onProgress)

    fun read(
        voiceFile: File,
        mixFile: File?,
        accFile: File?,
        isCancelled: () -> Boolean,
        onProgress: (Double) -> Unit,
        context: Context? = null,
        background: Boolean = false
    ): PitchMap {
        val hasAccompaniment = accFile != null && accFile.exists()
        val refFile = if (hasAccompaniment) accFile else mixFile
        val (duration, isStereo, vMidAll, vSideAll) = readFiltered12k(voiceFile, isCancelled)
        val count = ceil(duration / PitchMap.STEP).toInt()
        if (count <= 0) throw IOException("音频为空")

        val neuralTrack = NeuralPitch.tryRead(
            context = context,
            wavFile = voiceFile,
            count = count,
            isCancelled = isCancelled,
            onProgress = { f -> onProgress(f * 0.68) },
            accFile = if (hasAccompaniment) accFile else null,
            background = background
        )
        val seqNeural = neuralTrack != null && neuralTrack.isSequenceModel
        val yinBase = if (neuralTrack != null) 0.68 else 0.0
        val yinSpan = if (neuralTrack != null) 0.22 else 0.88

        val refPair = if (refFile != null && refFile.exists()) readFiltered12k(refFile, isCancelled) else null
        val separated = refPair != null
        val rMidAll = refPair?.mid
        val rSideAll = refPair?.side

        val vMidRms = FloatArray(count)
        val vSideRms = FloatArray(count)
        val vTotalRms = FloatArray(count)
        val refRms = if (separated) FloatArray(count) else null
        val zcrs = FloatArray(count)
        val bestYinCost = if (seqNeural) FloatArray(count) else null

        val candMidi = FloatArray(count * MAX_CANDIDATES)
        val candCost = FloatArray(count * MAX_CANDIDATES)
        val candCount = ByteArray(count)

        val threads = MdxSeparator.resolveThreads(background)
        val pool = if (threads > 1 && count >= 120) Executors.newFixedThreadPool(threads) else null

        fun processRange(i0: Int, i1: Int) {
            val frame = FloatArray(WINDOW)
            val refFrame = if (hasAccompaniment) FloatArray(WINDOW) else null
            val residual = if (hasAccompaniment) FloatArray(WINDOW) else null
            val diff = DoubleArray(MAX_LAG + 1)
            val norm = DoubleArray(MAX_LAG + 1)
            val energyCount = HOP * 2
            val energyStart = (WINDOW - energyCount) / 2

            for (i in i0 until i1) {
                if ((i - i0) % 48 == 0) {
                    if (isCancelled()) throw InterruptedException("Cancelled")
                }
                val base = i * HOP
                var sumM = 0.0
                var sqM = 0.0
                var sqS = 0.0
                var crossings = 0
                var prev = if (base + energyStart < vMidAll.size) vMidAll[base + energyStart] else 0f

                for (j in 0 until WINDOW) {
                    val idx = base + j
                    val m = if (idx < vMidAll.size) vMidAll[idx] else 0f
                    frame[j] = m
                    if (j in energyStart until energyStart + energyCount) {
                        val s = if (idx < vSideAll.size) vSideAll[idx] else 0f
                        sumM += m
                        sqM += m * m
                        sqS += s * s
                        if ((prev >= 0f && m < 0f) || (prev < 0f && m >= 0f)) crossings++
                        prev = m
                    }
                }
                val meanM = sumM / energyCount
                val vm = sqrt(max(0.0, sqM / energyCount - meanM * meanM)).toFloat()
                val vs = sqrt(max(0.0, sqS / energyCount)).toFloat()
                val vt = sqrt((vm * vm + vs * vs).toDouble()).toFloat()
                vMidRms[i] = vm
                vSideRms[i] = vs
                vTotalRms[i] = vt
                zcrs[i] = crossings.toFloat() / energyCount.toFloat()

                if (separated && rMidAll != null && rSideAll != null && refRms != null) {
                    var rSumM = 0.0
                    var rSqM = 0.0
                    var rSqS = 0.0
                    for (j in 0 until WINDOW) {
                        val idx = base + j
                        val m = if (idx < rMidAll.size) rMidAll[idx] else 0f
                        if (refFrame != null) refFrame[j] = m
                        if (j in energyStart until energyStart + energyCount) {
                            val s = if (idx < rSideAll.size) rSideAll[idx] else 0f
                            rSumM += m
                            rSqM += m * m
                            rSqS += s * s
                        }
                    }
                    val rMeanM = rSumM / energyCount
                    val rVm = sqrt(max(0.0, rSqM / energyCount - rMeanM * rMeanM))
                    val rVs = sqrt(max(0.0, rSqS / energyCount))
                    refRms[i] = sqrt(rVm * rVm + rVs * rVs).toFloat()
                }

                var yinMin = 1f
                if (vt > 0.00025f) {
                    val yinSrc = if (hasAccompaniment && refFrame != null && residual != null) {
                        reduceBleed(frame, refFrame, residual)
                    } else frame
                    var nFound = extractCandidates(yinSrc, diff, norm, candMidi, candCost, i * MAX_CANDIDATES)
                    if (seqNeural) {
                        for (k in 0 until nFound) {
                            val cc = candCost[i * MAX_CANDIDATES + k]
                            if (cc < yinMin) yinMin = cc
                        }
                    }
                    if (neuralTrack != null) {
                        nFound = neuralTrack.fuse(i, candMidi, candCost, i * MAX_CANDIDATES, nFound, MAX_CANDIDATES)
                    }
                    candCount[i] = nFound.toByte()
                }
                if (bestYinCost != null) bestYinCost[i] = yinMin
            }
        }

        try {
            if (pool == null) {
                processRange(0, count)
            } else {
                val chunk = (count + threads - 1) / threads
                val tasks = ArrayList<Callable<Unit>>(threads)
                for (w in 0 until threads) {
                    val i0 = w * chunk
                    val i1 = min(count, i0 + chunk)
                    if (i0 >= i1) break
                    tasks.add(Callable { processRange(i0, i1) })
                }
                for (f in pool.invokeAll(tasks)) {
                    try {
                        f.get()
                    } catch (e: Throwable) {
                        val cause = e.cause
                        if (cause is InterruptedException) throw cause
                        throw e
                    }
                }
            }
        } finally {
            pool?.shutdownNow()
        }
        onProgress(yinBase + yinSpan)

        val sorted = vMidRms.copyOf()
        sorted.sort()
        val p90 = sorted[((count - 1) * 0.90).toInt()]
        val absFloor = if (seqNeural) {
            max(0.00018f, p90 * if (separated) 0.015f else 0.005f)
        } else {
            max(0.0003f, p90 * if (separated) 0.032f else 0.007f)
        }

        val rawVocalProb = FloatArray(count)
        for (i in 0 until count) {
            val vm = vMidRms[i]
            val vs = vSideRms[i]
            val vt = vTotalRms[i]
            if (vm < absFloor || candCount[i].toInt() == 0) {
                rawVocalProb[i] = 0f
                continue
            }
            val levelScore = clamp01((vm - absFloor) / (absFloor * 3.0f + 1e-6f))
            val zcrScore = if (zcrs[i] > 0.38f) clamp01((0.52f - zcrs[i]) / 0.14f) else 1f

            if (seqNeural && neuralTrack != null && bestYinCost != null) {
                val nc = neuralTrack.confidence[i]
                val neuralProb = clamp01((nc - 0.14f) / 0.34f)
                if (separated && refRms != null) {
                    val ratio = vm / (refRms[i] + 1e-6f)
                    val sepScore = if (hasAccompaniment) {
                        clamp01((ratio - 0.125f) / 0.14f)
                    } else {
                        clamp01((ratio - 0.09f) / 0.14f)
                    }
                    val centerScore = if (isStereo && vt > 1e-5f) {
                        val centerRatio = vm / (vm + vs + 1e-6f)
                        0.55f + 0.45f * clamp01((centerRatio - 0.30f) / 0.25f)
                    } else 1f
                    rawVocalProb[i] = levelScore * sepScore * centerScore * zcrScore * neuralProb
                } else {
                    if (nc < 0.08f && bestYinCost[i] > 0.18f) {
                        rawVocalProb[i] = 0f
                    } else {
                        val voiceCue = max(neuralProb, if (bestYinCost[i] < 0.16f) 0.85f else 0f)
                        rawVocalProb[i] = levelScore * zcrScore * voiceCue
                    }
                }
                continue
            }

            val sepScore = if (separated && refRms != null) {
                val ratio = vm / (refRms[i] + 1e-6f)
                if (hasAccompaniment) clamp01((ratio - 0.16f) / 0.24f) else clamp01((ratio - 0.10f) / 0.18f)
            } else 1f
            val centerScore = if (separated && isStereo && vt > 1e-5f) {
                clamp01((vm / (vm + vs + 1e-6f) - 0.44f) / 0.22f)
            } else 1f
            rawVocalProb[i] = levelScore * sepScore * centerScore * zcrScore
        }

        val vocalProb = FloatArray(count)
        for (i in 0 until count) {
            var sum = 0f
            var n = 0
            for (d in -2..2) {
                val k = i + d
                if (k in 0 until count) {
                    sum += rawVocalProb[k]
                    n++
                }
            }
            vocalProb[i] = max(rawVocalProb[i] * 0.7f, sum / n)
        }

        onProgress(0.93)

        // Sparse Viterbi HMM over 6 candidates + 1 unvoiced state
        val states = MAX_CANDIDATES + 1
        val unvoicedState = MAX_CANDIDATES
        var prevScore = DoubleArray(states) { Double.NEGATIVE_INFINITY }
        var currScore = DoubleArray(states)
        prevScore[unvoicedState] = 0.0
        val prevMidi = FloatArray(MAX_CANDIDATES)
        var prevCandCount = 0
        val backPtr = ByteArray(count * states)
        val relWeight = if (seqNeural) 1.2 else 3.0

        for (i in 0 until count) {
            val cBase = i * MAX_CANDIDATES
            val nCands = candCount[i].toInt()
            val vp = vocalProb[i]
            var bestCost = Float.POSITIVE_INFINITY
            for (st in 0 until nCands) bestCost = min(bestCost, candCost[cBase + st])
            val unvoicedEmit = if (nCands == 0 || vp < 0.08f) 1.60 else (1.0 - vp) * 1.15 - 0.18

            for (st in 0 until states) {
                if (st < MAX_CANDIDATES && st >= nCands) {
                    currScore[st] = Double.NEGATIVE_INFINITY
                    backPtr[i * states + st] = unvoicedState.toByte()
                    continue
                }
                var curM = Float.NaN
                val emit = if (st == unvoicedState) {
                    unvoicedEmit
                } else {
                    curM = candMidi[cBase + st]
                    val cost = candCost[cBase + st]
                    val periodicScore = 1.05 - cost * 1.85
                    var e = vp * 1.05 + periodicScore * 0.72 - 0.49 - relWeight * (cost - bestCost)
                    if (vp < 0.12f) e -= 1.2
                    e
                }

                if (i == 0) {
                    currScore[st] = emit
                    backPtr[st] = unvoicedState.toByte()
                } else {
                    var bestPrev = Double.NEGATIVE_INFINITY
                    var argBest = unvoicedState
                    for (pst in 0 until states) {
                        if (pst < MAX_CANDIDATES && pst >= prevCandCount) continue
                        val ps = prevScore[pst]
                        if (ps == Double.NEGATIVE_INFINITY) continue
                        val trans = when {
                            st == unvoicedState && pst == unvoicedState -> 0.0
                            st == unvoicedState || pst == unvoicedState -> -0.34
                            else -> {
                                val dm = abs(curM - prevMidi[pst])
                                when {
                                    dm <= 1.2f -> 0.04 - 0.05 * dm
                                    dm <= 4.5f -> -0.06 - 0.09 * dm
                                    dm <= 8.5f -> -0.35 - 0.10 * dm
                                    else -> -1.35
                                }
                            }
                        }
                        val cand = ps + trans
                        if (cand > bestPrev) {
                            bestPrev = cand
                            argBest = pst
                        }
                    }
                    currScore[st] = bestPrev + emit
                    backPtr[i * states + st] = argBest.toByte()
                }
            }
            val tmp = prevScore; prevScore = currScore; currScore = tmp
            prevCandCount = nCands
            for (k in 0 until nCands) prevMidi[k] = candMidi[cBase + k]
        }

        val pitch = FloatArray(count)
        var curState = unvoicedState
        var bestEnd = Double.NEGATIVE_INFINITY
        for (st in 0 until states) {
            if (prevScore[st] > bestEnd) {
                bestEnd = prevScore[st]
                curState = st
            }
        }
        for (i in count - 1 downTo 0) {
            pitch[i] = if (curState < candCount[i].toInt()) candMidi[i * MAX_CANDIDATES + curState] else Float.NaN
            curState = backPtr[i * states + curState].toInt()
        }

        val raw = pitch.copyOf()
        for (i in 1 until count - 1) {
            val a = raw[i - 1]
            val b = raw[i]
            val c = raw[i + 1]
            if (!a.isNaN() && !b.isNaN() && !c.isNaN()) {
                pitch[i] = max(min(a, b), min(max(a, b), c))
            }
        }
        onProgress(1.0)
        return PitchMap(pitch, duration).apply { neural = neuralTrack != null }
    }

    private data class FilteredAudio(
        val duration: Double,
        val isStereo: Boolean,
        val mid: FloatArray,
        val side: FloatArray
    )

    private fun readFiltered12k(file: File, isCancelled: () -> Boolean): FilteredAudio {
        WavReader(file).use { wav ->
            val duration = wav.durationSeconds
            val count = ceil(duration / PitchMap.STEP).toInt().coerceAtLeast(1)
            val lead = WINDOW / 2
            val outLen = lead + count * HOP + WINDOW
            val mid = FloatArray(outLen)
            val side = FloatArray(outLen)

            val hpMid = Biquad.highPass(RATE.toDouble(), 85.0)
            val lpMid = Biquad.lowPass(RATE.toDouble(), 3000.0)
            val hpSide = Biquad.highPass(RATE.toDouble(), 120.0)
            val lpSide = Biquad.lowPass(RATE.toDouble(), 3000.0)

            val ratio = wav.sampleRate.toDouble() / RATE.toDouble()
            val ch = wav.channels.coerceAtLeast(1)
            val totalSrc = wav.totalFrames.toInt()
            val blockFrames = 8192
            val raw = ShortArray(blockFrames * ch)

            var blockStart = 0
            var blockLen = 0
            var prevM = 0f
            var prevS = 0f
            var outIdx = lead

            while (blockStart < totalSrc && outIdx < outLen) {
                if (isCancelled()) throw InterruptedException("Cancelled")
                val got = wav.readFrames(raw, min(blockFrames, totalSrc - blockStart))
                if (got <= 0) break
                blockLen = got

                fun mAt(local: Int): Float {
                    if (local < 0) return prevM
                    val i = local.coerceAtMost(blockLen - 1)
                    return if (ch == 2) (raw[i * 2] + raw[i * 2 + 1]) / 65536f else raw[i] / 32768f
                }

                fun sAt(local: Int): Float {
                    if (local < 0) return prevS
                    val i = local.coerceAtMost(blockLen - 1)
                    return if (ch == 2) (raw[i * 2] - raw[i * 2 + 1]) / 65536f else 0f
                }

                val blockEnd = blockStart + blockLen
                while (outIdx < outLen) {
                    val srcPos = (outIdx - lead) * ratio
                    val idx = srcPos.toInt()
                    if (idx + 1 >= blockEnd && blockEnd < totalSrc) break
                    val local = idx - blockStart
                    val frac = (srcPos - idx).toFloat()
                    val mA = mAt(local)
                    val mB = if (idx + 1 < blockEnd) mAt(local + 1) else mA
                    val sA = sAt(local)
                    val sB = if (idx + 1 < blockEnd) sAt(local + 1) else sA
                    mid[outIdx] = lpMid.process(hpMid.process(mA + (mB - mA) * frac))
                    side[outIdx] = lpSide.process(hpSide.process(sA + (sB - sA) * frac))
                    outIdx++
                }
                prevM = mAt(blockLen - 1)
                prevS = sAt(blockLen - 1)
                blockStart += blockLen
            }
            while (outIdx < outLen) {
                mid[outIdx] = lpMid.process(hpMid.process(0f))
                side[outIdx] = lpSide.process(hpSide.process(0f))
                outIdx++
            }
            return FilteredAudio(duration, ch == 2, mid, side)
        }
    }

    private fun reduceBleed(voice: FloatArray, acc: FloatArray, residual: FloatArray): FloatArray {
        var dot = 0.0
        var energy = 0.0
        for (j in 0 until WINDOW) {
            dot += voice[j] * acc[j]
            energy += acc[j] * acc[j]
        }
        if (dot <= 0.0 || energy < 1e-8) return voice
        val gain = min(0.30, dot / energy).toFloat()
        for (j in 0 until WINDOW) residual[j] = voice[j] - gain * acc[j]
        return residual
    }

    private fun clamp01(v: Float): Float = when {
        v < 0f -> 0f
        v > 1f -> 1f
        else -> v
    }

    private fun computeYinCmndf(signal: FloatArray, diff: DoubleArray, norm: DoubleArray) {
        var sum = 0.0
        for (lag in 1..MAX_LAG) {
            var d = 0.0
            val start = (WINDOW - COMPARE - lag) / 2
            val end = start + COMPARE
            var j = start
            while (j < end) {
                val delta = signal[j].toDouble() - signal[j + lag].toDouble()
                d += delta * delta
                j += 2
            }
            diff[lag] = d
            sum += d
            norm[lag] = if (sum > 1e-14) d * lag / sum else 1.0
        }
    }

    private fun refinePeriod(signal: FloatArray, diff: DoubleArray, norm: DoubleArray, lag: Int): DoubleArray {
        val a = diff[lag - 1]
        val b = diff[lag]
        val c = diff[lag + 1]
        val curvature = a - 2.0 * b + c
        val offset = if (curvature <= 0.0) 0.0 else max(-0.5, min(0.5, (a - c) / (2.0 * curvature)))
        var dip = if (b > 0.0) max(0.0, norm[lag] * (1.0 + offset * (c - a) / (4.0 * b))) else 0.0
        if (dip < 0.12 && b > 0.0 && abs(offset) > 0.08) {
            val start = (WINDOW - COMPARE - lag) / 2
            val end = start + COMPARE
            val s = if (offset > 0.0) 1 else -1
            val x = abs(offset)
            val w0 = -x * (1.0 - x) * (2.0 - x) / 6.0
            val w1 = (1.0 + x) * (1.0 - x) * (2.0 - x) / 2.0
            val w2 = (1.0 + x) * x * (2.0 - x) / 2.0
            val w3 = -(1.0 + x) * x * (1.0 - x) / 6.0
            var residual = 0.0
            var j = start
            while (j < end) {
                val k = j + lag
                val y = w0 * signal[k - s] + w1 * signal[k] + w2 * signal[k + s] + w3 * signal[k + 2 * s]
                val err = signal[j] - y
                residual += err * err
                j += 2
            }
            dip = norm[lag] * residual / b
        }
        return doubleArrayOf(lag + offset, dip)
    }

    private fun extractCandidates(
        signal: FloatArray,
        diff: DoubleArray,
        norm: DoubleArray,
        outMidi: FloatArray,
        outCost: FloatArray,
        outOffset: Int
    ): Int {
        computeYinCmndf(signal, diff, norm)
        var found = 0
        var first = 0.0
        for (lag in MIN_LAG until MAX_LAG) {
            if (norm[lag] > norm[lag - 1] || norm[lag] >= norm[lag + 1]) continue
            val refined = refinePeriod(signal, diff, norm, lag)
            val period = refined[0]
            val dip = refined[1]
            val hz = RATE.toDouble() / period
            if (dip > 0.45 || hz < 62.0 || hz > 1280.0) continue
            if (first == 0.0) first = period
            val error = sqrt(dip)
            val cost = (0.65 * error + (0.045 + 0.12 * error) * log2(period / first)).toFloat()

            var pos = found
            if (found == MAX_CANDIDATES) {
                pos = 0
                for (k in 1 until found) {
                    if (outCost[outOffset + k] > outCost[outOffset + pos]) pos = k
                }
                if (cost >= outCost[outOffset + pos]) continue
            } else {
                found++
            }
            outMidi[outOffset + pos] = (69.0 + 12.0 * (ln(hz / 440.0) / LN2)).toFloat()
            outCost[outOffset + pos] = cost
        }
        return found
    }

    fun estimate(signal: FloatArray, diff: DoubleArray, norm: DoubleArray): Float {
        computeYinCmndf(signal, diff, norm)
        var bestHz = 0.0
        var first = 0.0
        var bestCost = Double.POSITIVE_INFINITY
        for (lag in MIN_LAG until MAX_LAG) {
            if (norm[lag] > norm[lag - 1] || norm[lag] >= norm[lag + 1]) continue
            val refined = refinePeriod(signal, diff, norm, lag)
            val period = refined[0]
            val dip = refined[1]
            val hz = RATE.toDouble() / period
            if (dip > 0.29 || hz < 62.0 || hz > 1280.0) continue
            if (first == 0.0) first = period
            val error = sqrt(dip)
            val cost = 0.65 * error + (0.045 + 0.12 * error) * log2(period / first)
            if (cost < bestCost) {
                bestCost = cost
                bestHz = hz
            }
        }
        return if (bestHz == 0.0) Float.NaN else (69.0 + 12.0 * (ln(bestHz / 440.0) / LN2)).toFloat()
    }
}
