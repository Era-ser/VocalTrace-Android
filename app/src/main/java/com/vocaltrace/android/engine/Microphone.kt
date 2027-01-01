package com.vocaltrace.android.engine

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

data class PitchEvaluation(
    val nearestMidi: Int,
    val cents: Double,
    val inScale: Boolean
)

enum class ScaleGuide(
    val displayName: String,
    val shortSuffix: String,
    val intervals: IntArray,
    val degreeLabels: Array<String>
) {
    Off("关闭", "", intArrayOf(), emptyArray()),
    Major("自然大调", "大调", intArrayOf(0, 2, 4, 5, 7, 9, 11), arrayOf("1", "2", "3", "4", "5", "6", "7")),
    Minor("自然小调", "小调", intArrayOf(0, 2, 3, 5, 7, 8, 10), arrayOf("1", "2", "♭3", "4", "5", "♭6", "♭7")),
    PentatonicMajor("大调五声", "五声", intArrayOf(0, 2, 4, 7, 9), arrayOf("1", "2", "3", "5", "6")),
    PentatonicMinor("小调五声", "小五声", intArrayOf(0, 3, 5, 7, 10), arrayOf("1", "♭3", "4", "5", "♭7")),
    Chromatic("十二半音", "十二音", intArrayOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11),
        arrayOf("1", "♯1", "2", "♯2", "3", "4", "♯4", "5", "♯5", "6", "♯6", "7"));

    private val mask: Int = intervals.fold(0) { acc, i -> acc or (1 shl i) }
    private val degreeByRel: Array<String> = Array(12) { "" }.also { arr ->
        for (i in intervals.indices) arr[intervals[i]] = degreeLabels[i]
    }

    fun contains(root: Int, midi: Int): Boolean {
        if (this == Off) return false
        if (this == Chromatic) return true
        val rel = ((midi - root) % 12 + 12) % 12
        return (mask and (1 shl rel)) != 0
    }

    fun isTonic(root: Int, midi: Int): Boolean {
        if (this == Off) return false
        return ((midi - root) % 12 + 12) % 12 == 0
    }

    fun degreeLabel(root: Int, midi: Int): String {
        if (this == Off) return ""
        val rel = ((midi - root) % 12 + 12) % 12
        return degreeByRel[rel]
    }

    fun shortTag(root: Int): String = when (this) {
        Off -> ""
        Chromatic -> "十二音"
        else -> ROOT_NAMES[normRoot(root)] + shortSuffix
    }

    fun fullLabel(root: Int): String = when (this) {
        Off -> "关闭音阶参考线"
        Chromatic -> "十二平均律"
        else -> "${ROOT_NAMES[normRoot(root)]} $displayName"
    }

    fun evaluatePitch(midi: Float, root: Int): PitchEvaluation {
        val nearest = midi.roundToInt()
        val cents = (midi - nearest) * 100.0
        val inScale = (this == Off) || contains(root, nearest)
        return PitchEvaluation(nearest, cents, inScale)
    }

    companion object {
        val ROOT_NAMES = arrayOf("C", "C♯", "D", "D♯", "E", "F", "F♯", "G", "G♯", "A", "A♯", "B")
        private fun normRoot(root: Int): Int = ((root % 12) + 12) % 12
    }
}

data class LivePitchFrame(
    val midi: Float,
    val timeSec: Double
)

class LivePitchTrack {
    var pitches = FloatArray(INITIAL_CAPACITY) { Float.NaN }
        private set
    private var lastIndex = -1
    private var lastRecordedMidi = Float.NaN
    var count: Int = 0
        private set

    var originSeconds: Double = 0.0
        private set
    var duration: Double = 0.0
        private set
    var low: Int = 48
        private set
    var high: Int = 72
        private set
    var lastMidi: Float = Float.NaN
        private set
    var voicedFrames: Int = 0
        private set

    fun reset() {
        if (pitches.size != INITIAL_CAPACITY) {
            pitches = FloatArray(INITIAL_CAPACITY) { Float.NaN }
        } else {
            pitches.fill(Float.NaN)
        }
        originSeconds = 0.0
        duration = 0.0
        count = 0
        low = 48
        high = 72
        lastMidi = Float.NaN
        voicedFrames = 0
        breakPhrase()
    }

    fun breakPhrase() {
        lastIndex = -1
        lastRecordedMidi = Float.NaN
        lastMidi = Float.NaN
    }

    fun indexOf(seconds: Double): Int = ((seconds - originSeconds) / STEP).roundToInt()

    fun at(seconds: Double): Float {
        val i = indexOf(seconds)
        return if (i in 0 until count) pitches[i] else Float.NaN
    }

    fun atNearest(seconds: Double, tolerance: Double): Float {
        val exact = at(seconds)
        if (!exact.isNaN() || tolerance <= 0.0) return exact
        val center = indexOf(seconds)
        val maxStep = ceil(tolerance / STEP).toInt()
        for (d in 1..maxStep) {
            if (d * STEP > tolerance + 1e-9) break
            val lo = center - d
            if (lo in 0 until count && !pitches[lo].isNaN()) return pitches[lo]
            val hi = center + d
            if (hi in 0 until count && !pitches[hi].isNaN()) return pitches[hi]
        }
        return Float.NaN
    }

    fun copyFrom(other: LivePitchTrack) {
        if (this === other) return
        if (pitches.size != other.pitches.size) {
            pitches = other.pitches.copyOf()
        } else {
            System.arraycopy(other.pitches, 0, pitches, 0, other.pitches.size)
        }
        originSeconds = other.originSeconds
        duration = other.duration
        count = other.count
        low = other.low
        high = other.high
        lastMidi = other.lastMidi
        voicedFrames = other.voicedFrames
        lastIndex = other.lastIndex
        lastRecordedMidi = other.lastRecordedMidi
    }

    private fun ensureIndex(idx: Int) {
        if (idx < pitches.size) return
        if (idx >= MAX_FRAMES) {
            val half = MAX_FRAMES / 2
            var targetIdx = idx
            while (targetIdx >= MAX_FRAMES) {
                if (pitches.size < MAX_FRAMES) {
                    val grown = FloatArray(MAX_FRAMES) { Float.NaN }
                    System.arraycopy(pitches, 0, grown, 0, pitches.size)
                    pitches = grown
                }
                System.arraycopy(pitches, half, pitches, 0, MAX_FRAMES - half)
                pitches.fill(Float.NaN, MAX_FRAMES - half, MAX_FRAMES)
                originSeconds += half * STEP
                lastIndex = if (lastIndex >= half) lastIndex - half else -1
                if (lastIndex < 0) lastRecordedMidi = Float.NaN
                count = max(0, count - half)
                targetIdx -= half
            }
            return
        }
        var nextSize = pitches.size
        while (nextSize <= idx && nextSize < MAX_FRAMES) {
            nextSize = min(MAX_FRAMES, nextSize * 2)
        }
        val resized = FloatArray(nextSize) { Float.NaN }
        System.arraycopy(pitches, 0, resized, 0, pitches.size)
        pitches = resized
    }

    fun record(seconds: Double, midi: Float) {
        if (seconds < originSeconds) return
        var idx = indexOf(seconds)
        if (idx < 0) return
        ensureIndex(idx)
        idx = indexOf(seconds)
        if (idx !in pitches.indices) return

        if (seconds > duration) duration = seconds
        if (idx + 1 > count) count = idx + 1

        if (midi.isNaN()) {
            pitches[idx] = Float.NaN
            lastMidi = Float.NaN
            lastIndex = -1
            lastRecordedMidi = Float.NaN
            return
        }

        if (lastIndex >= 0 && idx > lastIndex && idx - lastIndex <= 6 &&
            !lastRecordedMidi.isNaN() && abs(midi - lastRecordedMidi) < 2.5f
        ) {
            val span = idx - lastIndex
            for (k in (lastIndex + 1) until idx) {
                val t = (k - lastIndex).toFloat() / span
                pitches[k] = lastRecordedMidi + (midi - lastRecordedMidi) * t
            }
        }

        pitches[idx] = midi
        lastIndex = idx
        lastRecordedMidi = midi
        lastMidi = midi
        voicedFrames++

        if (midi < low + 2) low = max(34, floor(midi).toInt() - 2)
        if (midi > high - 2) high = min(96, ceil(midi).toInt() + 2)
    }

    companion object {
        const val STEP = PitchMap.STEP
        const val MAX_FRAMES = 180_000
        private const val INITIAL_CAPACITY = 6000
    }
}

enum class LiveInputSource {
    Microphone,
    SystemLoopback,
    Dual
}

class LivePitchProcessor {
    private val pending = ArrayDeque<LivePitchFrame>(32)
    private val window = FloatArray(PitchTracker.WINDOW)
    private val diff = DoubleArray(PitchTracker.MAX_LAG + 1)
    private val norm = DoubleArray(PitchTracker.MAX_LAG + 1)
    private var vocals: LiveVocalSeparator? = null
    @Volatile var vocalFocus: Boolean = false
    private var pcmScratch = FloatArray(512)
    private var highPass = PitchTracker.Biquad.highPass(PitchTracker.RATE.toDouble(), 85.0)
    private var lowPass = PitchTracker.Biquad.lowPass(PitchTracker.RATE.toDouble(), 3000.0)
    private var previous = LivePitchFrame(Float.NaN, Double.NaN)
    private var lastReceivedSec = Double.NaN
    private var older = Float.NaN
    private var filled = 0
    private var voicedOpen = false

    @Volatile var lastMidi: Float = Float.NaN
        private set
    @Volatile var inputLevel: Float = 0f
        private set

    fun configureLoopback(vocalFocus: Boolean) {
        vocals = LiveVocalSeparator()
        this.vocalFocus = vocalFocus
    }

    fun drain(out: MutableList<LivePitchFrame>) {
        synchronized(pending) {
            while (pending.isNotEmpty()) {
                out.add(pending.removeFirst())
            }
        }
    }

    fun push(pcm: ShortArray, sampleCount: Int, receivedSec: Double) {
        if (sampleCount <= 0) return
        if (pcmScratch.size < sampleCount) pcmScratch = FloatArray(sampleCount)
        for (i in 0 until sampleCount) pcmScratch[i] = pcm[i] / 32768f
        pushFloats(pcmScratch, sampleCount, receivedSec)
    }

    fun pushFloats(
        pcm: FloatArray,
        sampleCount: Int,
        receivedSec: Double,
        side: FloatArray? = null
    ) {
        if (sampleCount <= 0) return
        if (!lastReceivedSec.isNaN() && receivedSec - lastReceivedSec > 0.25) {
            window.fill(0f)
            filled = 0
            older = Float.NaN
            previous = LivePitchFrame(Float.NaN, Double.NaN)
            voicedOpen = false
            highPass = PitchTracker.Biquad.highPass(PitchTracker.RATE.toDouble(), 85.0)
            lowPass = PitchTracker.Biquad.lowPass(PitchTracker.RATE.toDouble(), 3000.0)
            vocals?.reset()
        }
        lastReceivedSec = receivedSec

        val shift = min(sampleCount, window.size)
        if (shift < window.size) {
            System.arraycopy(window, shift, window, 0, window.size - shift)
        }
        var sum = 0.0
        var sq = 0.0
        for (i in 0 until sampleCount) {
            val v = lowPass.process(highPass.process(pcm[i]))
            if (i >= sampleCount - shift) {
                window[window.size - sampleCount + i] = v
            }
            sum += v
            sq += v * v
        }
        val sep = vocals
        if (sep != null && side != null) sep.appendSide(side, sampleCount)
        val mean = sum / sampleCount
        val rms = sqrt(max(0.0, sq / sampleCount - mean * mean)).toFloat()
        inputLevel = min(1f, rms * 8f)
        filled = min(window.size, filled + sampleCount)
        if (filled < window.size) return

        val focus = sep != null && vocalFocus
        val gateThreshold = if (sep != null) 0.003f else if (voicedOpen) HOLD_RMS else ONSET_RMS
        var est = Float.NaN
        if (rms >= gateThreshold) {
            val signal = if (focus) sep!!.separate(window, side != null) else window
            if (signal != null) est = PitchTracker.estimate(signal, diff, norm)
        }
        if (sep != null && !focus) sep.breakPhrase(true)
        else if (sep != null && est.isNaN()) sep.breakPhrase(false)
        voicedOpen = !est.isNaN()

        if (!previous.timeSec.isNaN()) {
            var mid = previous.midi
            if (!older.isNaN() && !mid.isNaN() && !est.isNaN()) {
                mid = max(min(older, mid), min(max(older, mid), est))
            } else if (focus && !(abs(older - mid) < 2.5f || abs(est - mid) < 2.5f)) {
                mid = Float.NaN
            }
            lastMidi = mid
            val emitted = LivePitchFrame(mid, previous.timeSec)
            synchronized(pending) {
                if (pending.size == 32) pending.removeFirst()
                pending.addLast(emitted)
            }
        }
        older = previous.midi
        previous = LivePitchFrame(est, receivedSec - window.size / (2.0 * PitchTracker.RATE))
    }

    companion object {
        const val ONSET_RMS = 0.0042f
        const val HOLD_RMS = 0.0026f
    }
}

class LoopbackResampler(
    private val captureRate: Int,
    channels: Int,
    private val target: LivePitchProcessor,
    initialVocalFocus: Boolean = true
) {
    var vocalFocus: Boolean
        get() = target.vocalFocus
        set(value) {
            target.vocalFocus = value
        }

    private val ch = max(1, channels)
    private val ratio = captureRate.toDouble() / PitchTracker.RATE
    private val useAntiAlias = captureRate > PitchTracker.RATE

    private var aaMid1 = PitchTracker.Biquad.lowPass(captureRate.toDouble(), 3600.0)
    private var aaMid2 = PitchTracker.Biquad.lowPass(captureRate.toDouble(), 3600.0)
    private var aaSide1 = PitchTracker.Biquad.lowPass(captureRate.toDouble(), 3600.0)
    private var aaSide2 = PitchTracker.Biquad.lowPass(captureRate.toDouble(), 3600.0)

    private val outMid = FloatArray(BLOCK_SAMPLES)
    private val outSide: FloatArray? = if (ch >= 2) FloatArray(BLOCK_SAMPLES) else null
    private var outCount = 0
    private var phase = 0.0
    private var prevMid = 0f
    private var prevSide = 0f
    private var hasPrev = false
    private var lastPacketSec = Double.NaN

    init {
        target.configureLoopback(initialVocalFocus)
    }

    private fun resetFilters() {
        if (useAntiAlias) {
            aaMid1 = PitchTracker.Biquad.lowPass(captureRate.toDouble(), 3600.0)
            aaMid2 = PitchTracker.Biquad.lowPass(captureRate.toDouble(), 3600.0)
            if (outSide != null) {
                aaSide1 = PitchTracker.Biquad.lowPass(captureRate.toDouble(), 3600.0)
                aaSide2 = PitchTracker.Biquad.lowPass(captureRate.toDouble(), 3600.0)
            }
        }
    }

    fun pushPcm16(pcm: ShortArray, sampleCount: Int, receivedSec: Double) {
        val frames = sampleCount / ch
        if (frames <= 0) return

        if (!lastPacketSec.isNaN() && receivedSec - lastPacketSec > 0.25) {
            outCount = 0
            phase = 0.0
            hasPrev = false
            resetFilters()
        }
        lastPacketSec = receivedSec

        val isStereo = outSide != null
        for (f in 0 until frames) {
            val base = f * ch
            var mid: Float
            var side = 0f
            if (!isStereo) {
                mid = pcm[base] / 32768f
            } else {
                val l = pcm[base] / 32768f
                val r = pcm[base + 1] / 32768f
                mid = 0.5f * (l + r)
                side = 0.5f * (l - r)
            }

            if (useAntiAlias) {
                mid = aaMid2.process(aaMid1.process(mid))
                if (isStereo) side = aaSide2.process(aaSide1.process(side))
            }

            if (!hasPrev) {
                prevMid = mid
                prevSide = side
                hasPrev = true
                phase = 0.0
                continue
            }

            while (phase <= 1.0) {
                val frac = phase.toFloat()
                outMid[outCount] = prevMid + (mid - prevMid) * frac
                if (outSide != null) {
                    outSide[outCount] = prevSide + (side - prevSide) * frac
                }
                outCount++
                if (outCount == BLOCK_SAMPLES) {
                    val blockTime = receivedSec - max(0, frames - 1 - f).toDouble() / captureRate
                    target.pushFloats(outMid, BLOCK_SAMPLES, blockTime, outSide)
                    outCount = 0
                }
                phase += ratio
            }

            phase -= 1.0
            prevMid = mid
            prevSide = side
        }
    }

    companion object {
        const val BLOCK_SAMPLES = 240 // 20 ms @ 12 kHz
    }
}

class PitchSession(frameCount: Int) {
    val userPitches = FloatArray(max(1, frameCount)) { Float.NaN }
    var lastUserMidi: Float = Float.NaN
        private set
    var lastCentsDelta: Float = Float.NaN
        private set
    var scoredFrames: Int = 0
        private set
    private var scoreSum = 0.0
    private var lastIndex = -1
    private var lastRecordedMidi = Float.NaN

    val hasScore: Boolean get() = scoredFrames >= 8
    val score: Int get() = if (scoredFrames == 0) 0 else (100.0 * scoreSum / scoredFrames).roundToInt()

    fun reset() {
        userPitches.fill(Float.NaN)
        scoreSum = 0.0
        scoredFrames = 0
        breakPhrase()
    }

    fun breakPhrase() {
        lastUserMidi = Float.NaN
        lastCentsDelta = Float.NaN
        lastIndex = -1
        lastRecordedMidi = Float.NaN
    }

    fun record(songSeconds: Double, userMidi: Float, refMidi: Float) {
        lastUserMidi = userMidi
        if (userMidi.isNaN()) {
            lastCentsDelta = Float.NaN
            lastIndex = -1
            lastRecordedMidi = Float.NaN
            return
        }
        val idx = (songSeconds / PitchMap.STEP).roundToInt()
        if (idx in userPitches.indices) {
            if (lastIndex >= 0 && idx > lastIndex && idx - lastIndex <= 6 &&
                !lastRecordedMidi.isNaN() && abs(userMidi - lastRecordedMidi) < 2.5f
            ) {
                for (k in (lastIndex + 1) until idx) {
                    val t = (k - lastIndex).toFloat() / (idx - lastIndex)
                    userPitches[k] = lastRecordedMidi + (userMidi - lastRecordedMidi) * t
                }
            }
            userPitches[idx] = userMidi
            lastIndex = idx
            lastRecordedMidi = userMidi
        }
        if (!refMidi.isNaN()) {
            lastCentsDelta = (userMidi - refMidi) * 100f
            val acc = frameAccuracy(userMidi, refMidi)
            if (!acc.isNaN()) {
                scoreSum += acc
                scoredFrames++
            }
        } else {
            lastCentsDelta = Float.NaN
        }
    }

    companion object {
        const val IN_TUNE_CENTS = 35.0

        fun pitchDeltaCents(userMidi: Float, refMidi: Float, octaveEquivalent: Boolean = false): Double {
            if (userMidi.isNaN() || refMidi.isNaN()) return Double.NaN
            var delta = (userMidi - refMidi).toDouble()
            if (octaveEquivalent) delta -= 12.0 * kotlin.math.round(delta / 12.0)
            return delta * 100.0
        }

        fun frameAccuracy(userMidi: Float, refMidi: Float, octaveEquivalent: Boolean = false): Double {
            val delta = pitchDeltaCents(userMidi, refMidi, octaveEquivalent)
            if (delta.isNaN()) return Double.NaN
            val cents = abs(delta)
            return when {
                cents <= 35.0 -> 1.0
                cents <= 100.0 -> 1.0 - 0.6 * (cents - 35.0) / 65.0
                cents <= 200.0 -> 0.4 * (1.0 - (cents - 100.0) / 100.0)
                else -> 0.0
            }
        }
    }
}

class MicrophoneMonitor : AutoCloseable {
    @Volatile var active: Boolean = false
        private set
    @Volatile private var processor = LivePitchProcessor()

    val currentMidi: Float get() = processor.lastMidi
    val inputLevel: Float get() = processor.inputLevel

    private var record: AudioRecord? = null
    private var thread: Thread? = null

    fun drainFrames(out: MutableList<LivePitchFrame>) {
        processor.drain(out)
    }

    @SuppressLint("MissingPermission")
    fun start() {
        if (active) return
        val rate = PitchTracker.RATE
        val minBuf = AudioRecord.getMinBufferSize(
            rate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(1024)

        val ar = AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            rate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            minBuf * 2
        )
        if (ar.state != AudioRecord.STATE_INITIALIZED) {
            ar.release()
            throw IllegalStateException("无法初始化手机麦克风，请检查录音权限。")
        }
        val capture = LivePitchProcessor()
        processor = capture
        record = ar
        active = true
        ar.startRecording()

        thread = Thread({
            val readBuf = ShortArray(240) // 20ms at 12 kHz for ultra-low latency
            while (active) {
                val n = ar.read(readBuf, 0, readBuf.size)
                if (n <= 0) continue
                capture.push(readBuf, n, System.nanoTime() / 1_000_000_000.0)
            }
        }, "VocalTrace-Mic").apply { start() }
    }

    fun stop() {
        active = false
        try { record?.stop() } catch (_: Exception) {}
        try { thread?.join(400) } catch (_: InterruptedException) {}
        try { record?.release() } catch (_: Exception) {}
        record = null
        thread = null
        processor = LivePitchProcessor()
    }

    override fun close() = stop()
}
