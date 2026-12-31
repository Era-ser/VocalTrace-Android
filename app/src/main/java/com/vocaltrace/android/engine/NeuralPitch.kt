package com.vocaltrace.android.engine

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import java.io.File
import java.nio.FloatBuffer
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Neural singing-pitch front-end producing 100 Hz MIDI + voicing confidence tracks.
 * Priority matches Windows NeuralPitch.cs:
 *   RMVPE (int8 static DeepU-Net+BiGRU) + SwiftF0 (135 KB ensemble) -> SwiftF0 -> CREPE-Tiny fallback.
 * Preprocessing never modifies playback audio.
 */
class NeuralPitch private constructor(
    count: Int,
    val isSequenceModel: Boolean
) {
    val midi = FloatArray(count)
    val confidence = FloatArray(count)
    val midi2 = FloatArray(count)
    val confidence2 = FloatArray(count)

    fun fuse(frame: Int, pitches: FloatArray, costs: FloatArray, offset: Int, countIn: Int, capacity: Int): Int {
        var count = countIn
        if (isSequenceModel) {
            val m1 = midi[frame]
            val c1 = confidence[frame]
            if (c1 >= 0.15f && m1 > 0f) {
                val nCost = max(0.01f, 0.46f * (1f - c1))
                var match = -1
                var worst = offset
                var distance = 0.85f
                for (k in offset until offset + count) {
                    if (costs[k] > costs[worst]) worst = k
                    val delta = abs(pitches[k] - m1)
                    if (delta < distance) {
                        match = k
                        distance = delta
                    }
                }
                if (match >= 0) {
                    val uncertainty = ((costs[match] - 0.06f) / 0.24f).coerceIn(0f, 1f)
                    pitches[match] += (m1 - pitches[match]) * (0.35f + 0.55f * uncertainty) * min(1f, c1 * 1.15f)
                    costs[match] = min(costs[match], nCost) * (1f - 0.35f * c1)
                } else if (c1 >= 0.22f) {
                    if (count < capacity) {
                        pitches[offset + count] = m1
                        costs[offset + count] = nCost
                        count++
                    } else if (nCost < costs[worst]) {
                        pitches[worst] = m1
                        costs[worst] = nCost
                    }
                }
            }

            val m2 = midi2[frame]
            val c2 = confidence2[frame]
            if (c2 >= 0.20f && m2 > 0f) {
                val nCost2 = max(0.04f, 0.52f * (1f - c2))
                var match2 = -1
                var worst2 = offset
                var distance2 = 0.85f
                for (k in offset until offset + count) {
                    if (costs[k] > costs[worst2]) worst2 = k
                    val delta = abs(pitches[k] - m2)
                    if (delta < distance2) {
                        match2 = k
                        distance2 = delta
                    }
                }
                if (match2 >= 0) {
                    if (nCost2 < costs[match2]) costs[match2] = nCost2
                } else if (count < capacity) {
                    pitches[offset + count] = m2
                    costs[offset + count] = nCost2
                    count++
                } else if (nCost2 < costs[worst2]) {
                    pitches[worst2] = m2
                    costs[worst2] = nCost2
                }
            }
            return count
        }

        // Legacy CREPE-Tiny fallback fusion
        val c = confidence[frame]
        val pitch = midi[frame]
        if (c < 0.32f) return count
        var agree = 0
        for (k in max(0, frame - 2)..min(midi.size - 1, frame + 2)) {
            if (confidence[k] >= 0.32f && abs(midi[k] - pitch) < 0.85f) agree++
        }
        if (agree < 3) return count

        var match = -1
        var worst = offset
        var best = 1f
        var distance = 0.8f
        for (k in offset until offset + count) {
            best = min(best, costs[k])
            if (costs[k] > costs[worst]) worst = k
            val delta = abs(pitches[k] - pitch)
            if (delta < distance) {
                match = k
                distance = delta
            }
        }
        if (match >= 0) {
            val uncertainty = ((costs[match] - 0.065f) / 0.27f).coerceIn(0f, 1f)
            pitches[match] += (pitch - pitches[match]) * (0.85f * c * uncertainty)
            if (best > 0.14f || costs[match] == best) {
                costs[match] *= 1f - 0.65f * c
            }
        } else if (c >= 0.55f && (best > 0.35f || (c > 0.85f && best > 0.22f))) {
            val k = if (count < capacity) offset + count++ else worst
            pitches[k] = pitch
            costs[k] = 0.12f + 0.38f * (1f - c)
        }
        return count
    }

    private fun decodeCrepe(values: FloatArray, offset: Int, frame: Int) {
        var peak = 0
        for (k in 0 until BINS) {
            val v = values[offset + k]
            if (!(v >= 0f && v <= 1f)) return
            if (v > values[offset + peak]) peak = k
        }
        if (values[offset + peak] < 0.2f) return
        var sum = 0.0
        var weighted = 0.0
        for (k in max(0, peak - 4)..min(BINS - 1, peak + 4)) {
            val v = values[offset + k].toDouble()
            sum += v
            weighted += k * v
        }
        val m = (23.46061466 + 0.2 * weighted / sum).toFloat()
        if (m < 35.07f || m > 87.49f) return
        midi[frame] = m
        confidence[frame] = values[offset + peak]
    }

    companion object {
        private const val RATE = 16000
        private const val WINDOW = 1024
        private const val HOP = 160
        private const val BINS = 360
        private const val BATCH = 64
        private const val CREPE_ASSET = "crepe-tiny.onnx"
        private val LN2 = ln(2.0)

        fun engineName(context: Context?): String {
            if (context == null) return "YIN"
            val hasRmvpe = RmvpeSession.isAvailable(context)
            val hasSwift = SwiftF0Session.isAvailable(context)
            return when {
                hasRmvpe && hasSwift -> "RMVPE + SwiftF0"
                hasRmvpe -> "RMVPE"
                hasSwift -> "SwiftF0"
                ModelFiles.hasAssetModel(context, CREPE_ASSET) -> "CREPE"
                else -> "YIN"
            }
        }

        fun hasAnyModel(context: Context?): Boolean {
            if (context == null) return false
            return RmvpeSession.isAvailable(context) ||
                SwiftF0Session.isAvailable(context) ||
                ModelFiles.hasAssetModel(context, CREPE_ASSET)
        }

        fun tryRead(
            context: Context?,
            wavFile: File,
            count: Int,
            isCancelled: () -> Boolean,
            onProgress: (Double) -> Unit,
            accFile: File? = null,
            background: Boolean = false
        ): NeuralPitch? {
            if (context == null || count <= 0) return null
            if (isCancelled()) throw InterruptedException("Cancelled")

            // 1. Primary: RMVPE INT8 + optional SwiftF0 135 KB ensemble
            if (RmvpeSession.isAvailable(context)) {
                try {
                    val audio = readPreprocessed16k(wavFile, accFile, isCancelled)
                    val track = NeuralPitch(count, isSequenceModel = true)
                    RmvpeSession.runAudio(
                        context = context,
                        audio16k = audio,
                        targetFrames = count,
                        background = background,
                        isCancelled = isCancelled,
                        onProgress = { f -> onProgress(0.92 * f) },
                        midi1 = track.midi,
                        conf1 = track.confidence,
                        midi2 = track.midi2,
                        conf2 = track.confidence2
                    )
                    if (SwiftF0Session.isAvailable(context)) {
                        if (isCancelled()) throw InterruptedException("Cancelled")
                        try {
                            val (pHz, pConf) = SwiftF0Session.run(context, audio, background = background)
                            val sMidi = FloatArray(count)
                            val sConf = FloatArray(count)
                            resampleSwiftTo10ms(pHz, pConf, audio, count, sMidi, sConf)
                            for (i in 0 until count) {
                                val rc = track.confidence[i]
                                val sc = sConf[i]
                                if (rc < 0.02f && sc >= 0.70f && sMidi[i] > 0f) {
                                    track.midi[i] = sMidi[i]
                                    track.confidence[i] = 0.65f * sc
                                } else {
                                    track.confidence[i] = 0.70f * rc + 0.30f * sc
                                    if (sc >= 0.65f && sMidi[i] > 0f && track.midi[i] > 0f &&
                                        abs(sMidi[i] - track.midi[i]) >= 3.0f && track.confidence2[i] < 0.25f
                                    ) {
                                        track.midi2[i] = sMidi[i]
                                        track.confidence2[i] = sc
                                    }
                                }
                            }
                        } catch (e: InterruptedException) {
                            throw e
                        } catch (_: Throwable) {
                            // SwiftF0 ensemble optional; keep RMVPE output cleanly
                        }
                    }
                    onProgress(1.0)
                    return track
                } catch (e: InterruptedException) {
                    throw e
                } catch (_: Throwable) {
                    // Fall through to SwiftF0 / CREPE / YIN
                }
            }

            // 2. Fallback: SwiftF0 only
            if (SwiftF0Session.isAvailable(context)) {
                try {
                    val audio = readPreprocessed16k(wavFile, accFile, isCancelled)
                    val (pHz, pConf) = SwiftF0Session.run(context, audio, background = background)
                    val track = NeuralPitch(count, isSequenceModel = true)
                    resampleSwiftTo10ms(pHz, pConf, audio, count, track.midi, track.confidence)
                    onProgress(1.0)
                    return track
                } catch (e: InterruptedException) {
                    throw e
                } catch (_: Throwable) {
                }
            }

            // 3. Legacy fallback: CREPE-Tiny
            val crepeFile = ModelFiles.ensureAssetModel(context, CREPE_ASSET) ?: return null
            return try {
                val pcm16k = loadMono16kFloat(wavFile, isCancelled)
                val env = OrtEnvironment.getEnvironment()
                val opts = OrtSession.SessionOptions().apply {
                    setIntraOpNumThreads(MdxSeparator.resolveThreads(background))
                    setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                }
                val track = NeuralPitch(count, isSequenceModel = false)
                opts.use {
                    env.createSession(crepeFile.absolutePath, opts).use { session ->
                        val inputName = session.inputNames.first()
                        val framesBuf = FloatArray(BATCH * WINDOW)
                        val indices = IntArray(BATCH)
                        val halfWin = WINDOW / 2

                        var start = 0
                        while (start < count) {
                            if (isCancelled()) throw InterruptedException("Cancelled")
                            val size = min(BATCH, count - start)
                            var active = 0
                            for (i in 0 until size) {
                                val fIdx = start + i
                                val center = fIdx * HOP
                                var sum = 0.0
                                var energy = 0.0
                                val base = active * WINDOW
                                for (j in 0 until WINDOW) {
                                    val sIdx = center - halfWin + j
                                    val v = if (sIdx in pcm16k.indices) pcm16k[sIdx].toDouble() else 0.0
                                    sum += v
                                    energy += v * v
                                    framesBuf[base + j] = v.toFloat()
                                }
                                val mean = sum / WINDOW
                                val variance = energy / WINDOW - mean * mean
                                if (variance < 1e-8) continue
                                val invStd = (1.0 / sqrt(variance)).toFloat()
                                val meanF = mean.toFloat()
                                for (j in 0 until WINDOW) {
                                    framesBuf[base + j] = (framesBuf[base + j] - meanF) * invStd
                                }
                                indices[active++] = fIdx
                            }
                            if (active > 0) {
                                val shape = longArrayOf(active.toLong(), WINDOW.toLong())
                                OnnxTensor.createTensor(env, FloatBuffer.wrap(framesBuf, 0, active * WINDOW), shape).use { tensor ->
                                    session.run(mapOf(inputName to tensor)).use { results ->
                                        val outTensor = results[0] as OnnxTensor
                                        val fb = outTensor.floatBuffer
                                        val outArr = FloatArray(active * BINS)
                                        fb.get(outArr)
                                        for (i in 0 until active) {
                                            track.decodeCrepe(outArr, i * BINS, indices[i])
                                        }
                                    }
                                }
                            }
                            start += size
                            onProgress(start.toDouble() / count)
                        }
                    }
                }
                track
            } catch (e: InterruptedException) {
                throw e
            } catch (_: Throwable) {
                null
            }
        }

        private fun readPreprocessed16k(wavFile: File, accFile: File?, isCancelled: () -> Boolean): FloatArray {
            val audio = loadMono16kFloat(wavFile, isCancelled)
            applyHpf(audio, 55.0)
            if (accFile != null && accFile.exists()) {
                val acc = loadMono16kFloat(accFile, isCancelled)
                applyHpf(acc, 55.0)
                subtractBleed(audio, acc)
            }
            return audio
        }

        private fun applyHpf(x: FloatArray, fc: Double) {
            val hp = PitchTracker.Biquad.highPass(RATE.toDouble(), fc)
            for (i in x.indices) x[i] = hp.process(x[i])
        }

        private fun subtractBleed(v: FloatArray, a: FloatArray) {
            val len = min(v.size, a.size)
            if (len < 160) return
            val win = 640
            val hop = 160
            val res = FloatArray(len)
            val wsum = FloatArray(len)
            var s = 0
            while (s < len) {
                val e = min(len, s + win)
                val wlen = e - s
                if (wlen < 8) break
                var dot = 0.0
                var eng = 0.0
                for (i in s until e) {
                    dot += v[i] * a[i]
                    eng += a[i] * a[i]
                }
                val g = if (dot > 0.0 && eng > 1e-8) min(0.25, dot / eng).toFloat() else 0f
                for (i in s until e) {
                    val w = 0.5f * (1f - cos(2.0 * PI * (i - s) / wlen).toFloat())
                    res[i] += (v[i] - g * a[i]) * w
                    wsum[i] += w
                }
                s += hop
            }
            for (i in 0 until len) {
                if (wsum[i] > 1e-5f) v[i] = res[i] / wsum[i]
            }
        }

        private fun resampleSwiftTo10ms(
            pitchHz: DoubleArray,
            conf: FloatArray,
            audio16k: FloatArray,
            count: Int,
            outM: FloatArray,
            outC: FloatArray
        ) {
            val n = conf.size
            if (n == 0 || pitchHz.isEmpty()) return
            for (i in 0 until n) {
                var pk = 0f
                val s0 = i * SwiftF0Session.HOP
                val s1 = min(audio16k.size, s0 + SwiftF0Session.HOP)
                for (s in s0 until s1) {
                    val av = abs(audio16k[s])
                    if (av > pk) pk = av
                }
                if (pk < 5e-4f) conf[i] = 0f
            }
            for (f in 0 until count) {
                val t = f * PitchMap.STEP
                val pos = t / SwiftF0Session.FRAME_PERIOD
                val i0 = floor(pos).toInt().coerceIn(0, n - 1)
                val i1 = min(n - 1, i0 + 1)
                val alpha = (pos - i0).coerceIn(0.0, 1.0)
                outC[f] = (conf[i0] + (conf[i1] - conf[i0]) * alpha).toFloat()
                val h0 = pitchHz[i0]
                val h1 = pitchHz[i1]
                if (h0 > 20.0 && h1 > 20.0 && abs(ln(h1 / h0) / LN2) < 0.15) {
                    val m0 = 69.0 + 12.0 * (ln(h0 / 440.0) / LN2)
                    val m1 = 69.0 + 12.0 * (ln(h1 / 440.0) / LN2)
                    outM[f] = (m0 + (m1 - m0) * alpha).toFloat()
                } else {
                    val hz = if (alpha < 0.5) h0 else h1
                    outM[f] = if (hz > 20.0) (69.0 + 12.0 * (ln(hz / 440.0) / LN2)).toFloat() else 0f
                }
            }
        }

        internal fun loadMono16kFloat(wavFile: File, isCancelled: () -> Boolean): FloatArray {
            WavReader(wavFile).use { r ->
                val srcRate = r.sampleRate
                val ch = r.channels.coerceAtLeast(1)
                val totalSrc = r.totalFrames.toInt().coerceAtLeast(0)
                if (totalSrc == 0) return FloatArray(0)

                val outLen = ((totalSrc.toDouble() * RATE) / srcRate).toInt().coerceAtLeast(1)
                val out = FloatArray(outLen)
                val ratio = srcRate.toDouble() / RATE.toDouble()
                val blockFrames = 8192
                val chunk = ShortArray(blockFrames * ch)

                var blockStart = 0
                var blockLen = 0
                var prevLastSample = 0f
                var outIdx = 0

                while (blockStart < totalSrc && outIdx < outLen) {
                    if (isCancelled()) throw InterruptedException("Cancelled")
                    val toRead = min(blockFrames, totalSrc - blockStart)
                    val got = r.readFrames(chunk, toRead)
                    if (got <= 0) break
                    blockLen = got

                    fun sampleAt(local: Int): Float {
                        if (local < 0) return prevLastSample
                        val i = local.coerceAtMost(blockLen - 1)
                        return if (ch == 1) chunk[i] / 32768f
                        else (chunk[i * ch].toInt() + chunk[i * ch + 1].toInt()) / 65536f
                    }

                    val blockEnd = blockStart + blockLen
                    while (outIdx < outLen) {
                        val srcPos = outIdx * ratio
                        val idx = srcPos.toInt()
                        if (idx + 1 >= blockEnd && blockEnd < totalSrc) break
                        val local = idx - blockStart
                        val frac = (srcPos - idx).toFloat()
                        val a = sampleAt(local)
                        val b = if (idx + 1 < blockEnd) sampleAt(local + 1) else a
                        out[outIdx++] = a + (b - a) * frac
                    }

                    prevLastSample = sampleAt(blockLen - 1)
                    blockStart += blockLen
                }
                return out
            }
        }
    }
}
