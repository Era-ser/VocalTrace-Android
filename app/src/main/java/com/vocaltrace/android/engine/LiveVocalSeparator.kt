package com.vocaltrace.android.engine

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.round
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Analysis-only fast vocal separation for real-time loopback pitch tracking.
 * Uses Hann-windowed Mid/Side spectral suppression + compressed harmonic salience
 * scoring, then reconstructs the current YIN window with a flat-top Tukey(0.40)
 * window so low-pitch edge lags are not distorted by window ringing.
 */
internal class LiveVocalSeparator {
    private val side = FloatArray(WINDOW)
    private val voice = FloatArray(WINDOW)
    private val binGain = FloatArray(TOP + 1)
    private val midRe = DoubleArray(SIZE)
    private val midIm = DoubleArray(SIZE)
    private val sideRe = DoubleArray(SIZE)
    private val sideIm = DoubleArray(SIZE)
    private val power = DoubleArray(TOP + 2)
    private val salience = DoubleArray(TOP + 2)
    private var highPass = PitchTracker.Biquad.highPass(PitchTracker.RATE.toDouble(), 85.0)
    private var lowPass = PitchTracker.Biquad.lowPass(PitchTracker.RATE.toDouble(), 3000.0)
    private var lastHz = 0.0
    private var unvoicedStreak = 0

    init {
        reset()
    }

    fun reset() {
        side.fill(0f)
        highPass = PitchTracker.Biquad.highPass(PitchTracker.RATE.toDouble(), 85.0)
        lowPass = PitchTracker.Biquad.lowPass(PitchTracker.RATE.toDouble(), 3000.0)
        breakPhrase(true)
    }

    fun breakPhrase(immediate: Boolean = true) {
        if (immediate || ++unvoicedStreak >= 3) {
            lastHz = 0.0
            unvoicedStreak = 0
        }
    }

    fun appendSide(samples: FloatArray, count: Int) {
        val shift = min(count, WINDOW)
        if (shift < WINDOW) {
            System.arraycopy(side, shift, side, 0, WINDOW - shift)
        }
        for (i in 0 until count) {
            val v = lowPass.process(highPass.process(samples[i]))
            if (i >= count - shift) side[WINDOW - count + i] = v
        }
    }

    private fun transform(samples: FloatArray, win: FloatArray, re: DoubleArray, im: DoubleArray) {
        re.fill(0.0)
        im.fill(0.0)
        for (i in 0 until WINDOW) {
            re[i] = (samples[i] * win[i]).toDouble()
        }
        fft(re, im, inverse = false)
    }

    private fun powerAt(re: DoubleArray, im: DoubleArray, k: Int): Double =
        re[k] * re[k] + im[k] * im[k]

    fun separate(mid: FloatArray, stereo: Boolean): FloatArray? {
        transform(mid, HANN, midRe, midIm)
        if (stereo) transform(side, HANN, sideRe, sideIm)

        var original = 0.0
        var sum = 0.0
        var peak = 0.0
        for (k in 1..TOP) {
            val m = powerAt(midRe, midIm, k)
            val s = if (stereo) powerAt(sideRe, sideIm, k) else 0.0
            original += m
            val gain = (max(0.0, m - s) / (m + 1.5 * s + 1e-18)).toFloat()
            binGain[k] = gain
            val p = m * gain * gain
            power[k] = p
            if (p > peak) peak = p
            sum += p
        }
        if (!(peak >= 1e-9 && peak >= 0.032 * sum)) return null

        val candidate = findLead(peak)
        if (candidate == 0.0) return null

        var kept = 0.0
        var leadPeak = 0.0
        var rival = 0.0
        var secondRival = 0.0
        for (k in 1..TOP) {
            val hz = k * BIN_HZ
            val harmonic = max(1.0, round(hz / candidate))
            val distance = abs(hz - harmonic * candidate)
            val width = min(0.44 * candidate, 31.0 + 0.012 * hz)
            val mask = max(0.0, min(1.0, 2.0 - 2.0 * distance / width)).toFloat()
            val p = power[k]
            kept += p * mask * mask
            if (mask > 0.5f) {
                if (p > leadPeak) leadPeak = p
            } else if (hz > 110.0 && p > power[k - 1] && p >= power[k + 1]) {
                secondRival = max(secondRival, min(rival, p))
                rival = max(rival, p)
            }
            binGain[k] *= mask
        }

        if (kept > 0.93 * original) {
            lastHz = candidate
            unvoicedStreak = 0
            return mid
        }

        if (kept < 0.23 * sum || secondRival > 0.37 * leadPeak ||
            (candidate < 120.0 && kept < 0.76 * sum) ||
            (kept < 0.62 * sum && rival > 0.8 * leadPeak && peak < 0.08 * sum)
        ) {
            return null
        }

        lastHz = candidate
        unvoicedStreak = 0

        // Reconstruct with Tukey(0.40) reusing sideRe/sideIm (dead after analysis).
        transform(mid, TUKEY, sideRe, sideIm)
        sideRe[0] = 0.0
        sideIm[0] = 0.0
        for (k in (TOP + 1) until (SIZE - TOP)) {
            sideRe[k] = 0.0
            sideIm[k] = 0.0
        }
        for (k in 1..TOP) {
            val gain = binGain[k].toDouble()
            val xr = sideRe[k] * gain
            val xi = sideIm[k] * gain
            sideRe[k] = xr
            sideIm[k] = xi
            sideRe[SIZE - k] = xr
            sideIm[SIZE - k] = -xi
        }
        fft(sideRe, sideIm, inverse = true)
        for (i in 0 until WINDOW) {
            voice[i] = (sideRe[i] / max(0.5f, TUKEY[i])).toFloat()
        }
        return voice
    }

    private fun findLead(peak: Double): Double {
        salience.fill(0.0)
        for (k in 2 until TOP) {
            val pk = power[k]
            if (pk < 0.0025 * peak || pk < power[k - 1] || pk <= power[k + 1]) continue
            val level = (pk / peak).pow(0.32)
            val lo = max(1, k - 2)
            val hi = min(TOP, k + 2)
            for (j in lo..hi) {
                val spread = level * (1.0 - 0.12 * (k - j) * (k - j))
                if (spread > salience[j]) salience[j] = spread
            }
        }

        var best = 0.0
        var lead = 0.0
        for (k in 2 until TOP) {
            val pk = power[k]
            if (pk < 0.01 * peak || pk < power[k - 1] || pk <= power[k + 1]) continue
            val denom = 2.0 * pk - power[k - 1] - power[k + 1]
            val offset = if (denom == 0.0) 0.0 else 0.5 * (power[k + 1] - power[k - 1]) / denom
            for (divisor in 1..4) {
                val bin = (k + offset) / divisor
                val hz = bin * BIN_HZ
                if (hz < 62.0 || hz > 1280.0) continue
                var s = score(bin)
                if (hz < 165.0) s *= 0.42 + 0.58 * hz / 165.0
                if (lastHz > 0.0 && abs(hz - lastHz) < lastHz * 0.055) s *= 1.15
                if (s > best) {
                    best = s
                    lead = hz
                }
            }
        }

        val lower = lead / (2.0 * BIN_HZ)
        if (lead >= 124.0 && lead < 330.0 && 7.0 * lower <= TOP &&
            salience[(3.0 * lower).roundToInt()] > 0.40 &&
            salience[(5.0 * lower).roundToInt()] > 0.40 &&
            salience[(7.0 * lower).roundToInt()] > 0.40 &&
            score(lower) >= 0.85 * best
        ) {
            return lead * 0.5
        }
        return lead
    }

    private fun score(bin: Double): Double {
        val first = salience[bin.roundToInt()]
        var total = first
        var prev = first
        var even = 0.0
        var odd = 0.0
        var h = 2
        while (h <= 12 && h * bin <= TOP) {
            val level = salience[(h * bin).roundToInt()]
            val support = (0.45 * level + 0.75 * min(prev, level)) / sqrt(h.toDouble())
            total += support
            if ((h and 1) == 0) even += support else odd += support
            prev = level
            h++
        }
        if (odd < 0.15 * even) total -= 0.65 * even
        return total
    }

    companion object {
        private const val WINDOW = PitchTracker.WINDOW
        private const val BITS = 11
        private const val SIZE = 1 shl BITS
        private val BIN_HZ = PitchTracker.RATE.toDouble() / SIZE
        private val TOP = (3400.0 / BIN_HZ).toInt()

        private val HANN = FloatArray(WINDOW) { i ->
            (0.5 - 0.5 * cos(2.0 * PI * i / (WINDOW - 1))).toFloat()
        }

        private val TUKEY = makeTukey(0.40)

        private val BIT_REV = IntArray(SIZE).also { rev ->
            for (i in 0 until SIZE) {
                var x = i
                var r = 0
                for (b in 0 until BITS) {
                    r = (r shl 1) or (x and 1)
                    x = x shr 1
                }
                rev[i] = r
            }
        }

        private val COS_TABLE = DoubleArray(SIZE / 2) { i -> cos(-2.0 * PI * i / SIZE) }
        private val SIN_TABLE = DoubleArray(SIZE / 2) { i -> sin(-2.0 * PI * i / SIZE) }

        private fun makeTukey(alpha: Double): FloatArray {
            val w = FloatArray(WINDOW)
            val edge = (alpha * (WINDOW - 1) * 0.5).roundToInt()
            for (i in 0 until WINDOW) {
                w[i] = when {
                    edge > 0 && i < edge -> (0.5 - 0.5 * cos(PI * i / edge)).toFloat()
                    edge > 0 && i > WINDOW - 1 - edge -> (0.5 - 0.5 * cos(PI * (WINDOW - 1 - i) / edge)).toFloat()
                    else -> 1f
                }
            }
            return w
        }

        // Matches NAudio FastFourierTransform.FFT scaling:
        // forward (inverse=false) scales by 1/N; inverse (inverse=true) does not scale.
        private fun fft(re: DoubleArray, im: DoubleArray, inverse: Boolean) {
            for (i in 0 until SIZE) {
                val j = BIT_REV[i]
                if (i < j) {
                    val tr = re[i]; re[i] = re[j]; re[j] = tr
                    val ti = im[i]; im[i] = im[j]; im[j] = ti
                }
            }
            var len = 2
            while (len <= SIZE) {
                val half = len shr 1
                val step = SIZE / len
                var i = 0
                while (i < SIZE) {
                    var k = 0
                    for (j in 0 until half) {
                        val wr = COS_TABLE[k]
                        val wi = if (inverse) -SIN_TABLE[k] else SIN_TABLE[k]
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
            if (!inverse) {
                val inv = 1.0 / SIZE
                for (i in 0 until SIZE) {
                    re[i] *= inv
                    im[i] *= inv
                }
            }
        }
    }
}
