package com.vocaltrace.android.engine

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
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

data class StrumEvent(
    val time: Double,
    val spread: Double,
    val up: Boolean,
    val velocity: Int
)

class RhythmMap(
    val duration: Double,
    val bpm: Double,
    val beats: DoubleArray,
    val strums: Array<StrumEvent>
) {
    fun save(file: File) {
        DataOutputStream(BufferedOutputStream(FileOutputStream(file))).use { out ->
            out.writeInt(MAGIC)
            out.writeInt(VERSION)
            out.writeDouble(duration)
            out.writeDouble(bpm)
            out.writeInt(beats.size)
            for (b in beats) out.writeDouble(b)
            out.writeInt(strums.size)
            for (s in strums) {
                out.writeDouble(s.time)
                out.writeDouble(s.spread)
                out.writeBoolean(s.up)
                out.writeInt(s.velocity)
            }
        }
    }

    companion object {
        private const val MAGIC = 0x4D525456 // "VTRM"
        private const val VERSION = 2

        fun load(file: File): RhythmMap {
            DataInputStream(BufferedInputStream(FileInputStream(file))).use { inp ->
                if (inp.readInt() != MAGIC) throw IOException("Invalid rhythm cache header")
                if (inp.readInt() != VERSION) throw IOException("Unsupported rhythm cache version")
                val dur = inp.readDouble()
                val bpm = inp.readDouble()
                val bCount = inp.readInt()
                if (bCount < 0 || bCount > 200000) throw IOException("Invalid beat count")
                val beats = DoubleArray(bCount) { inp.readDouble() }
                val sCount = inp.readInt()
                if (sCount < 0 || sCount > 200000) throw IOException("Invalid strum count")
                val strums = Array(sCount) {
                    StrumEvent(inp.readDouble(), inp.readDouble(), inp.readBoolean(), inp.readInt())
                }
                return RhythmMap(dur, bpm, beats, strums)
            }
        }
    }
}

/**
 * Beat tracker and guitar strum-direction detector ported from Windows VocalTrace Rhythm.cs.
 */
object RhythmTracker {
    private const val RATE = 12000
    private const val HOP = 60
    private const val FRAMES = RATE / HOP // 200 Hz
    private const val PAD = RATE / 4
    private val LN2 = ln(2.0)

    private val attackWindow = hann(512)
    private val sustainWindow = hann(1200)
    private val bassWindow = hann(720)

    private fun hann(length: Int): FloatArray =
        FloatArray(length) { i -> (0.5 - 0.5 * cos(i * 2.0 * PI / length)).toFloat() }

    private class Attack(var frame: Int, val weight: Double, var bass: Double = 0.0)
    private class Tone(
        val note: Int,
        val offset: Double,
        val level: Double,
        val omega: Double,
        val phase: Double,
        val amplitude: Double
    )

    fun read(
        wavFile: File,
        chords: ChordMap?,
        isCancelled: () -> Boolean,
        onProgress: (Double) -> Unit
    ): RhythmMap {
        if (isCancelled()) throw InterruptedException("Cancelled")
        val duration: Double
        val samples: FloatArray
        val count: Int

        WavReader(wavFile).use { r ->
            duration = r.durationSeconds
            val srcRate = r.sampleRate
            val ch = r.channels
            val totalSrc = r.totalFrames.toInt()
            val monoSrc = FloatArray(totalSrc)
            val chunk = ShortArray(8192 * ch)
            var pos = 0
            while (pos < totalSrc) {
                if (isCancelled()) throw InterruptedException("Cancelled")
                val n = r.readFrames(chunk, min(8192, totalSrc - pos))
                if (n <= 0) break
                if (ch == 1) {
                    for (i in 0 until n) monoSrc[pos + i] = chunk[i] / 32768f
                } else {
                    for (i in 0 until n) monoSrc[pos + i] = (chunk[i * ch].toInt() + chunk[i * ch + 1].toInt()) / 65536f
                }
                pos += n
            }

            count = ceil(duration * FRAMES).toInt().coerceAtLeast(1)
            samples = FloatArray(count * HOP + 2 * PAD)
            val ratio = srcRate.toDouble() / RATE.toDouble()
            val dstLen = count * HOP
            for (i in 0 until dstLen) {
                val sp = i * ratio
                val idx = sp.toInt()
                if (idx >= totalSrc) break
                val frac = (sp - idx).toFloat()
                val a = monoSrc[idx]
                val b = if (idx + 1 < totalSrc) monoSrc[idx + 1] else a
                samples[PAD + i] = a + (b - a) * frac
            }
        }

        val attacks = findAttacks(samples, count, isCancelled, onProgress)
        val strums = findStrums(samples, attacks, chords, duration, isCancelled, onProgress)
        val (beats, bpm) = trackBeats(attacks, count, isCancelled)
        onProgress(1.0)
        return RhythmMap(duration, bpm, beats, strums)
    }

    private fun fftInPlace(re: DoubleArray, im: DoubleArray) {
        val n = re.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while ((j and bit) != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j xor bit
            if (i < j) {
                val tr = re[i]; re[i] = re[j]; re[j] = tr
                val ti = im[i]; im[i] = im[j]; im[j] = ti
            }
        }
        var len = 2
        while (len <= n) {
            val ang = -2.0 * PI / len
            val wLenR = cos(ang)
            val wLenI = sin(ang)
            val half = len shr 1
            var i = 0
            while (i < n) {
                var wr = 1.0
                var wi = 0.0
                for (k in 0 until half) {
                    val u = i + k
                    val v = u + half
                    val vr = re[v] * wr - im[v] * wi
                    val vi = re[v] * wi + im[v] * wr
                    re[v] = re[u] - vr
                    im[v] = im[u] - vi
                    re[u] += vr
                    im[u] += vi
                    val nwr = wr * wLenR - wi * wLenI
                    wi = wr * wLenI + wi * wLenR
                    wr = nwr
                }
                i += len
            }
            len = len shl 1
        }
    }

    private fun findAttacks(
        samples: FloatArray,
        count: Int,
        isCancelled: () -> Boolean,
        onProgress: (Double) -> Unit
    ): MutableList<Attack> {
        val all = DoubleArray(count)
        val mid = DoubleArray(count)
        val bassFlux = DoubleArray(count)
        val re = DoubleArray(512)
        val im = DoubleArray(512)
        val previous = DoubleArray(240)
        for (f in 0 until count) {
            if ((f and 255) == 0) {
                if (isCancelled()) throw InterruptedException("Cancelled")
                onProgress(0.05 + 0.55 * f / count)
            }
            val left = PAD + f * HOP - 256
            for (i in 0 until 512) {
                re[i] = samples[left + i].toDouble() * attackWindow[i]
                im[i] = 0.0
            }
            fftInPlace(re, im)
            var bass = 0.0
            var guitar = 0.0
            var high = 0.0
            for (b in 2 until previous.size) {
                val mag = sqrt(re[b] * re[b] + im[b] * im[b])
                val rise = max(0.0, mag - previous[b])
                previous[b] = mag
                if (b in 3..6) bassFlux[f] += rise
                when {
                    b < 5 -> bass += rise
                    b < 42 -> guitar += rise
                    else -> high += rise
                }
            }
            mid[f] = guitar
            all[f] = 1.4 * bass + guitar + 0.45 * high
        }
        val attacks = mutableListOf<Attack>()
        pickPeaks(all, attacks)
        pickPeaks(mid, attacks)
        attacks.sortBy { it.frame }
        val merged = mutableListOf<Attack>()
        for (a in attacks) {
            val last = merged.lastIndex
            if (last < 0 || a.frame - merged[last].frame >= 15) merged.add(a)
            else if (a.weight > merged[last].weight) merged[last] = a
        }
        for (a in merged) {
            for (k in max(0, a.frame - 5)..min(count - 1, a.frame + 5)) {
                a.bass += bassFlux[k]
            }
        }
        return merged
    }

    private fun pickPeaks(flux: DoubleArray, attacks: MutableList<Attack>) {
        val n = flux.size
        if (n == 0) return
        val smooth = DoubleArray(n)
        var maximum = 0.0
        for (f in 0 until n) {
            var s = 0.0
            for (k in max(0, f - 5)..min(n - 1, f + 5)) {
                s += (6 - abs(f - k)) * flux[k]
            }
            smooth[f] = s
            if (s > maximum) maximum = s
        }
        if (maximum < 0.0002) return
        for (f in 0 until n) {
            val value = smooth[f]
            if (value < maximum * 0.012 || (f > 0 && value <= smooth[f - 1]) || (f + 1 < n && value < smooth[f + 1])) continue
            val lo = max(0, f - 40)
            val hi = min(n - 1, f + 40)
            var mean = 0.0
            for (i in lo..hi) mean += smooth[i]
            mean /= (hi - lo + 1)
            if (value <= mean * 1.5) continue
            attacks.add(Attack(f, sqrt((value - mean) / maximum)))
        }
    }

    private fun findStrums(
        samples: FloatArray,
        attacks: MutableList<Attack>,
        chords: ChordMap?,
        duration: Double,
        isCancelled: () -> Boolean,
        onProgress: (Double) -> Unit
    ): Array<StrumEvent> {
        if (chords == null || chords.chordCount == 0) return emptyArray()
        val result = mutableListOf<StrumEvent>()
        val re = DoubleArray(2048)
        val im = DoubleArray(2048)
        val spectrum = DoubleArray(100)
        val env = DoubleArray(37)
        val quad = DoubleArray(37)
        val tones = mutableListOf<Tone>()

        for (i in attacks.indices) {
            if ((i and 31) == 0) {
                if (isCancelled()) throw InterruptedException("Cancelled")
                onProgress(0.6 + 0.32 * i / max(1, attacks.size))
            }
            val a = attacks[i]
            val t = a.frame.toDouble() / FRAMES
            val chord = chords.at(min(duration - 1e-6, t + 0.045))
            if (chord == null || chord.isRest) continue
            val center = PAD + a.frame * HOP
            if (center + sustainWindow.size >= samples.size || center < 1000) continue
            re.fill(0.0)
            im.fill(0.0)
            for (k in sustainWindow.indices) {
                re[k] = samples[center + k].toDouble() * sustainWindow[k]
            }
            fftInPlace(re, im)
            var sum = 0.0
            var maxMag = 0.0
            for (k in 11 until spectrum.size) {
                val m = sqrt(re[k] * re[k] + im[k] * im[k])
                spectrum[k] = m
                sum += m
                if (m > maxMag) maxMag = m
            }
            if (maxMag < 0.0001) continue
            val floor = max(0.08 * maxMag, 1.3 * sum / (spectrum.size - 11))
            tones.clear()
            val intervals = ChordMap.intervalsOf(chord.quality)
            for (k in 13 until spectrum.size - 1) {
                val m = spectrum[k]
                if (m < floor || m <= spectrum[k - 1] || m < spectrum[k + 1]) continue
                val denom = 2.0 * m - spectrum[k - 1] - spectrum[k + 1]
                val delta = if (abs(denom) > 1e-12) 0.5 * (spectrum[k + 1] - spectrum[k - 1]) / denom else 0.0
                val hz = (k + delta) * RATE / 2048.0
                val midi = 69.0 + 12.0 * ln(hz / 440.0) / LN2
                val note = midi.roundToInt()
                val rel = (((note - chord.root) % 12) + 12) % 12
                if (intervals.none { it == rel }) continue
                val tone = measureTone(samples, center, note, hz, env, quad)
                if (tone != null) tones.add(tone)
            }
            val sweep = detectSweep(tones) ?: continue
            val refinedStart = supportsSweep(samples, center, tones, sweep.first, sweep.second, sweep.third) ?: continue
            val width = sweep.second
            val up = sweep.third
            if (t + refinedStart < chord.start - 0.055) continue
            val time = max(chord.start, t + refinedStart)
            if (time >= chord.end || time + width > duration) continue
            if (result.isNotEmpty() && time - result.last().time < 0.075) continue
            result.add(StrumEvent(time, width, up, (25.0 + 95.0 * a.weight).roundToInt().coerceIn(25, 127)))
            a.frame = min(ceil(duration * FRAMES).toInt() - 1, (time * FRAMES).roundToInt())
        }
        return result.toTypedArray()
    }

    private fun measureTone(
        samples: FloatArray,
        center: Int,
        note: Int,
        hz: Double,
        env: DoubleArray,
        quad: DoubleArray
    ): Tone? {
        val omega = 2.0 * PI * hz / RATE
        val c = 2.0 * cos(omega)
        val s = sin(omega)
        val win = if (hz < 180.0) bassWindow else attackWindow
        var totalX = 0.0
        var totalY = 0.0
        for (t in env.indices) {
            val pos = center + (t - 16) * HOP - win.size / 2
            if (pos < 0 || pos + win.size >= samples.size) return null
            var a = 0.0
            var b = 0.0
            for (k in win.indices) {
                val next = samples[pos + k] * win[k] + c * a - b
                b = a
                a = next
            }
            val x = a - 0.5 * c * b
            val y = s * b
            val angle = omega * HOP * (t - 16)
            env[t] = (x * cos(angle) + y * sin(angle)) / win.size
            quad[t] = (y * cos(angle) - x * sin(angle)) / win.size
            if (t in 21..32) {
                totalX += env[t]
                totalY += quad[t]
            }
        }
        val norm = sqrt(totalX * totalX + totalY * totalY)
        if (norm < 0.0012) return null
        for (t in env.indices) env[t] = (env[t] * totalX + quad[t] * totalY) / norm
        var baseline = 0.0
        for (t in 0 until 9) baseline += env[t]
        if (norm / 12.0 < 1.35 * baseline / 9.0) return null
        var riseAt = 0
        var rise = 0.0
        for (t in 4..28) {
            val diff = env[t + 2] - env[t - 2]
            if (diff > rise) {
                rise = diff
                riseAt = t
            }
        }
        if (riseAt == 0) return null
        val before = (env[riseAt - 4] + env[riseAt - 3] + env[riseAt - 2]) / 3.0
        val after = (env[riseAt + 3] + env[riseAt + 5] + env[riseAt + 7]) / 3.0
        if (after < 1.25 * before || rise < 0.27 * after || after < 0.0001) return null
        val gain = 1.0 - sin(34.0 * omega) / (17.0 * sin(2.0 * omega))
        return Tone(
            note = note,
            offset = (riseAt - 16).toDouble() / FRAMES,
            level = min(after - before, after),
            omega = omega,
            phase = atan2(totalY, totalX) - omega * (win.size / 2 - 1),
            amplitude = norm / 3.0 * gain
        )
    }

    private fun detectSweep(tones: MutableList<Tone>): Triple<Double, Double, Boolean>? {
        if (tones.size < 3) return null
        for (i in tones.size - 1 downTo 1) {
            for (j in 0 until i) {
                val iv = tones[i].note - tones[j].note
                if ((iv == 12 || iv == 19 || iv == 24 || iv == 28) &&
                    tones[i].level < 0.7 * tones[j].level &&
                    abs(tones[i].offset - tones[j].offset) < 0.011
                ) {
                    tones.removeAt(i)
                    break
                }
            }
        }
        if (tones.size < 3) return null
        var best = 0.0
        var rate = 0.0
        var intercept = 0.0
        val weight = tones.sumOf { it.level }
        for (i in tones.indices) {
            for (j in i + 1 until tones.size) {
                val diff = tones[j].note - tones[i].note
                if (diff < 6) continue
                val m = (tones[j].offset - tones[i].offset) / diff
                val b = tones[i].offset - m * tones[i].note
                var fit = 0.0
                for (tone in tones) {
                    val d = abs(tone.offset - m * tone.note - b)
                    if (d < 0.015) fit += tone.level * (1.0 - d * d / 0.000225)
                }
                if (fit > best) {
                    best = fit; rate = m; intercept = b
                }
            }
        }
        if (best < 0.55 * weight) return null
        var lo = 100
        var hi = 0
        var cnt = 0
        var sw = 0.0; var sx = 0.0; var sy = 0.0; var sxx = 0.0; var sxy = 0.0; var syy = 0.0
        var classes = 0
        var mask = 0
        for (t in tones) {
            if (abs(t.offset - rate * t.note - intercept) > 0.014) continue
            cnt++
            lo = min(lo, t.note)
            hi = max(hi, t.note)
            val bit = 1 shl (((t.note % 12) + 12) % 12)
            if ((mask and bit) == 0) { classes++; mask = mask or bit }
            val w = t.level
            sw += w; sx += w * t.note; sy += w * t.offset
            sxx += w * t.note * t.note; sxy += w * t.note * t.offset; syy += w * t.offset * t.offset
        }
        if (hi - lo < 7 || classes < 2 || (classes < 3 && cnt < 4)) return null
        val cov = sxy - sx * sy / sw
        val xx = sxx - sx * sx / sw
        val yy = syy - sy * sy / sw
        if (xx <= 0 || yy <= 0 || cov * cov < 0.48 * xx * yy) return null
        val slope = cov / xx
        val width = abs(slope) * (hi - lo)
        if (width < 0.008 || width > 0.100) return null
        val up = slope < 0
        val start = sy / sw + slope * ((if (up) hi else lo) - sx / sw)
        return Triple(start, width, up)
    }

    private fun supportsSweep(
        samples: FloatArray,
        center: Int,
        tones: List<Tone>,
        startIn: Double,
        width: Double,
        up: Boolean
    ): Double? {
        val lo = tones.first().note
        val hi = tones.last().note
        if (hi <= lo) return null
        val partial = DoubleArray(5)
        val fit = DoubleArray(5)
        var block = 0.0
        var bestBlock = 0.0
        var t = ((startIn + width + 0.015) * RATE).toInt()
        val tMin = ((startIn - 0.015) * RATE).toInt()
        while (t >= tMin) {
            if (center + t - 32 < 0 || center + t + 32 >= samples.size) return null
            var y = samples[center + t].toDouble()
            for (k in -8..8) y -= samples[center + t + k * 4] / 17.0
            var all = 0.0
            partial.fill(0.0)
            for (tone in tones) {
                val x = tone.amplitude * cos(tone.omega * t + tone.phase)
                all += x
                val onset = RATE * (startIn + width * (if (up) hi - tone.note else tone.note - lo).toDouble() / (hi - lo))
                for (j in fit.indices) {
                    if (t >= onset + (j - 2) * 48) partial[j] += x
                }
            }
            block += all * (2.0 * y - all)
            if (block > bestBlock) bestBlock = block
            for (j in fit.indices) fit[j] += partial[j] * (2.0 * y - partial[j])
            t -= 4
        }
        var best = 0
        for (j in 1 until fit.size) if (fit[j] > fit[best]) best = j
        return if (fit[best] > 1.01 * bestBlock) startIn + (best - 2) * 0.004 else null
    }

    private fun subdivisionPeriod(attacks: List<Attack>, estimate: Double, isCancelled: () -> Boolean): Double {
        if (attacks.size < 16) return estimate
        val first = attacks.first().frame
        val length = attacks.last().frame - first
        if (length < 5 * FRAMES) return estimate
        var regular = 0
        for (i in 1 until attacks.size) {
            if (abs(attacks[i].frame - attacks[i - 1].frame - estimate) < 0.1 * estimate) regular++
        }
        val evenSpacing = regular >= 0.8 * (attacks.size - 1)
        if (evenSpacing && estimate >= 80) return estimate
        var best = 0.0
        var average = 0.0
        var result = estimate
        var trials = 0
        for (step in 275..1000) {
            if (step % 32 == 0 && isCancelled()) throw InterruptedException("Cancelled")
            val tempo = 0.2 * step
            val omega = 2.0 * PI * tempo / (60.0 * FRAMES)
            var total = 0.0
            var i = 0
            while (i < attacks.size) {
                val st = attacks[i].frame
                var x = 0.0; var y = 0.0; var x2 = 0.0; var y2 = 0.0; var x4 = 0.0; var y4 = 0.0
                while (i < attacks.size && attacks[i].frame - st < 16 * FRAMES) {
                    val a = attacks[i++]
                    val angle = omega * (a.frame - st)
                    val c = cos(angle); val s = sin(angle)
                    val c2 = c * c - s * s; val s2 = 2.0 * c * s
                    x += a.weight * c; y += a.weight * s
                    x2 += a.weight * c2; y2 += a.weight * s2
                    x4 += a.weight * (c2 * c2 - s2 * s2); y4 += a.weight * 2.0 * c2 * s2
                }
                total += sqrt(x * x + y * y) + 0.7 * sqrt(x2 * x2 + y2 * y2) + 0.5 * sqrt(x4 * x4 + y4 * y4)
            }
            val lg = ln(tempo / 112.0)
            val score = total * exp(-1.5 * lg * lg)
            if (score > best) { best = score; result = 60.0 * FRAMES / tempo }
            average += score
            trials++
        }
        var period = if (!evenSpacing && best > 2.0 * average / max(1, trials)) result else estimate
        if (period < 80) {
            var x = 0.0; var y = 0.0; var sum = 0.0; var peak = 0.0
            for (a in attacks) {
                val angle = PI * (a.frame - first) / period
                x += a.bass * cos(angle); y += a.bass * sin(angle)
                sum += a.bass
                if (a.bass > peak) peak = a.bass
            }
            if (sum > 6 * peak && sqrt(x * x + y * y) > 0.65 * sum) period *= 2.0
        }
        return period
    }

    private fun trackBeats(attacks: MutableList<Attack>, count: Int, isCancelled: () -> Boolean): Pair<DoubleArray, Double> {
        if (attacks.size < 4) return DoubleArray(0) to 0.0
        attacks.sortBy { it.frame }
        val minP = 60; val maxP = 220; val harmonics = 8; val extent = maxP * harmonics + 6 + harmonics
        val histogram = DoubleArray(extent)
        val pulse = DoubleArray(count)
        var mean = 0.0
        var bassSum = 0.0
        for (i in attacks.indices) {
            if ((i and 255) == 0 && isCancelled()) throw InterruptedException("Cancelled")
            val a = attacks[i]
            if (a.frame in 0 until count) pulse[a.frame] = max(pulse[a.frame], a.weight)
            mean += a.weight
            bassSum += a.bass
            for (j in i - 1 downTo 0) {
                val d = a.frame - attacks[j].frame
                if (d >= extent) break
                if (d >= 0) histogram[d] += a.weight * attacks[j].weight
            }
        }
        mean /= attacks.size
        for (a in attacks) {
            if (a.frame in 0 until count) {
                pulse[a.frame] += 0.75 * mean * min(3.0, a.bass * attacks.size / (bassSum + 1e-7))
            }
        }
        var best = 0.0
        var average = 0.0
        var period = 0.0
        var p = minP.toDouble()
        while (p <= maxP + 1e-6) {
            var score = 0.0
            for (beat in 1..harmonics) {
                val radius = 5 + beat
                val center = p * beat
                val k0 = (center.toInt() - radius + 1).coerceAtLeast(0)
                val k1 = (center.toInt() + radius - 1).coerceAtMost(extent - 1)
                for (k in k0..k1) {
                    score += histogram[k] * (1.0 - abs(k - center) / radius) / beat
                }
            }
            val lg = ln(p / 100.0)
            score *= exp(-0.35 * lg * lg)
            if (score > best) { best = score; period = p }
            average += score
            p += 0.25
        }
        if (period == 0.0 || best < 1.65 * average / ((maxP - minP) * 4 + 1)) return DoubleArray(0) to 0.0
        period = subdivisionPeriod(attacks, period, isCancelled)

        val cumulative = DoubleArray(count)
        val previous = IntArray(count) { -1 }
        var end = 0
        for (f in 0 until count) {
            if ((f and 1023) == 0 && isCancelled()) throw InterruptedException("Cancelled")
            var prior = 0.0
            var from = -1
            val pLo = max(0, f - (period * 1.25).toInt())
            val pHi = (f - period * 0.75).toInt()
            for (pp in pLo..pHi) {
                val error = (f - pp - period) / period
                val v = cumulative[pp] - 150.0 * error * error
                if (v > prior) { prior = v; from = pp }
            }
            cumulative[f] = prior + pulse[f]
            previous[f] = from
            if (cumulative[f] > cumulative[end]) end = f
        }
        val path = mutableListOf<Int>()
        var hits = 0
        var idx = end
        while (idx >= 0) {
            path.add(idx)
            if (pulse[idx] >= 0.45 * mean) hits++
            idx = previous[idx]
        }
        if (hits < 4 || hits < 0.43 * path.size) return DoubleArray(0) to 0.0
        path.reverse()
        val times = DoubleArray(path.size)
        var xy = 0.0; var xx = 0.0
        for (i in path.indices) {
            times[i] = path[i].toDouble() / FRAMES
            val x = i - (path.size - 1) * 0.5
            xy += x * times[i]
            xx += x * x
        }
        val bpm = if (xy > 1e-6) ((60.0 * xx / xy) * 10.0).roundToInt() / 10.0 else 0.0
        return times to bpm
    }
}
