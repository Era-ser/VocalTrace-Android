package com.vocaltrace.android.engine

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import java.io.File
import java.nio.FloatBuffer
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * On-device RMVPE singing-pitch estimator (rmvpe_int8_static.onnx: DeepU-Net + BiGRU -> 360 bins).
 * Exact Kotlin port of Windows RmvpeSession.cs with parallel log-mel extraction and cached CPU/KleidiAI session.
 */
object RmvpeSession {
    const val SAMPLE_RATE = 16000
    const val N_FFT = 1024
    const val HOP = 160
    const val HALF_BINS = N_FFT / 2 + 1 // 513
    const val MEL_BINS = 128
    const val PITCH_BINS = 360
    private const val FMIN = 30.0
    private const val FMAX = 8000.0
    const val MODEL_ASSET = "rmvpe_int8_static.onnx"

    private val hann = FloatArray(N_FFT) { i ->
        (0.5 * (1.0 - cos(2.0 * PI * i / N_FFT))).toFloat()
    }
    private val melFilter: Array<FloatArray> = buildMelFilter()
    private val bitRev = IntArray(N_FFT) { i ->
        var r = 0
        var x = i
        for (b in 0 until 10) {
            r = (r shl 1) or (x and 1)
            x = x ushr 1
        }
        r
    }
    private val cosTbl = DoubleArray(N_FFT / 2) { i -> cos(-2.0 * PI * i / N_FFT) }
    private val sinTbl = DoubleArray(N_FFT / 2) { i -> sin(-2.0 * PI * i / N_FFT) }

    private fun hzToMelHtk(hz: Double): Double = 2595.0 * log10(1.0 + hz / 700.0)
    private fun melToHzHtk(mel: Double): Double = 700.0 * (10.0.pow(mel / 2595.0) - 1.0)

    // Exact librosa.filters.mel(sr=16000, n_fft=1024, n_mels=128, fmin=30, fmax=8000, htk=True, norm='slaney')
    private fun buildMelFilter(): Array<FloatArray> {
        val mMin = hzToMelHtk(FMIN)
        val mMax = hzToMelHtk(FMAX)
        val fpts = DoubleArray(MEL_BINS + 2) { i ->
            melToHzHtk(mMin + (mMax - mMin) * i / (MEL_BINS + 1))
        }
        return Array(MEL_BINS) { m ->
            val row = FloatArray(HALF_BINS)
            val f0 = fpts[m]; val f1 = fpts[m + 1]; val f2 = fpts[m + 2]
            val dLo = f1 - f0
            val dHi = f2 - f1
            val norm = 2.0 / (f2 - f0)
            for (k in 0 until HALF_BINS) {
                val freq = k * SAMPLE_RATE.toDouble() / N_FFT
                val lo = (freq - f0) / dLo
                val hi = (f2 - freq) / dHi
                row[k] = (max(0.0, min(lo, hi)) * norm).toFloat()
            }
            row
        }
    }

    fun selfTestMelFilter(): Boolean {
        if (melFilter.size != MEL_BINS) return false
        var prevPeak = -1
        for (m in 0 until MEL_BINS) {
            val row = melFilter[m]
            if (row.size != HALF_BINS) return false
            var sum = 0.0
            var peak = 0
            for (k in 0 until HALF_BINS) {
                val v = row[k]
                if (!v.isFinite() || v < 0f) return false
                sum += v
                if (v > row[peak]) peak = k
            }
            if (sum <= 0.0 || peak < prevPeak) return false
            prevPeak = peak
        }
        return true
    }

    private fun fft1024(re: DoubleArray, im: DoubleArray) {
        for (i in 0 until N_FFT) {
            val j = bitRev[i]
            if (i < j) {
                val tr = re[i]; re[i] = re[j]; re[j] = tr
                val ti = im[i]; im[i] = im[j]; im[j] = ti
            }
        }
        var len = 2
        while (len <= N_FFT) {
            val half = len ushr 1
            val step = N_FFT / len
            var i = 0
            while (i < N_FFT) {
                var tw = 0
                for (j in 0 until half) {
                    val wr = cosTbl[tw]; val wi = sinTbl[tw]
                    val u = i + j; val v = u + half
                    val tr = wr * re[v] - wi * im[v]
                    val ti = wr * im[v] + wi * re[v]
                    re[v] = re[u] - tr; im[v] = im[u] - ti
                    re[u] += tr; im[u] += ti
                    tw += step
                }
                i += len
            }
            len = len shl 1
        }
    }

    private fun extractLogMel(
        audio: FloatArray,
        length: Int,
        pool: ExecutorService?,
        threads: Int
    ): Pair<FloatArray, IntArray> {
        val trueFrames = 1 + length / HOP
        val paddedFrames = ((trueFrames + 31) / 32) * 32
        val mel = FloatArray(MEL_BINS * paddedFrames)
        val half = N_FFT / 2

        fun computeRange(t0: Int, t1: Int) {
            val re = DoubleArray(N_FFT)
            val im = DoubleArray(N_FFT)
            val mag = FloatArray(HALF_BINS)
            for (t in t0 until t1) {
                val origin = t * HOP - half
                for (n in 0 until N_FFT) {
                    var s = origin + n
                    if (length > 1) {
                        while (s < 0 || s >= length) {
                            if (s < 0) s = -s
                            if (s >= length) s = 2 * (length - 1) - s
                        }
                    } else {
                        s = 0
                    }
                    re[n] = audio[s] * hann[n].toDouble()
                    im[n] = 0.0
                }
                fft1024(re, im)
                for (k in 0 until HALF_BINS) {
                    mag[k] = sqrt(re[k] * re[k] + im[k] * im[k]).toFloat()
                }
                for (m in 0 until MEL_BINS) {
                    val w = melFilter[m]
                    var sum = 0.0
                    for (k in 0 until HALF_BINS) {
                        if (w[k] > 0f) sum += w[k] * mag[k]
                    }
                    mel[m * paddedFrames + t] = ln(if (sum < 1e-5) 1e-5 else sum).toFloat()
                }
            }
        }

        if (pool == null || threads <= 1 || trueFrames < 64) {
            computeRange(0, trueFrames)
        } else {
            val chunk = (trueFrames + threads - 1) / threads
            val tasks = ArrayList<Callable<Unit>>(threads)
            for (w in 0 until threads) {
                val t0 = w * chunk
                val t1 = min(trueFrames, t0 + chunk)
                if (t0 >= t1) break
                tasks.add(Callable { computeRange(t0, t1) })
            }
            for (f in pool.invokeAll(tasks)) f.get()
        }

        if (paddedFrames > trueFrames) {
            for (m in 0 until MEL_BINS) {
                val row = m * paddedFrames
                for (t in trueFrames until paddedFrames) {
                    val src = (2 * (trueFrames - 1) - t).coerceAtLeast(0)
                    mel[row + t] = mel[row + src]
                }
            }
        }
        return mel to intArrayOf(trueFrames, paddedFrames)
    }

    private data class SessionKey(val modelPath: String, val threads: Int, val background: Boolean)

    private val sessionLock = Any()
    private var cachedKey: SessionKey? = null
    private var cachedSession: OrtSession? = null
    private var cachedInName: String? = null

    fun isAvailable(context: Context): Boolean = ModelFiles.hasAssetModel(context, MODEL_ASSET)

    fun clearCache() {
        synchronized(sessionLock) {
            try { cachedSession?.close() } catch (_: Exception) {}
            cachedSession = null
            cachedKey = null
            cachedInName = null
        }
    }

    private fun getOrCreateSession(modelFile: File, threads: Int, background: Boolean): Pair<OrtSession, String> {
        val key = SessionKey(modelFile.absolutePath, threads, background)
        synchronized(sessionLock) {
            val cur = cachedSession
            val name = cachedInName
            if (cur != null && name != null && cachedKey == key) return cur to name
            try { cur?.close() } catch (_: Exception) {}
            cachedSession = null
            cachedKey = null
            cachedInName = null

            val env = OrtEnvironment.getEnvironment()
            val opts = OrtSession.SessionOptions().apply {
                setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                // INT8 static QLinearConv + GRU runs fastest on ORT MLAS CPU (Arm KleidiAI SME2)
                setIntraOpNumThreads(threads)
                addConfigEntry("session.intra_op.allow_spinning", if (background) "0" else "1")
            }
            val session = opts.use { env.createSession(modelFile.absolutePath, it) }
            val inName = session.inputNames.first()
            cachedSession = session
            cachedKey = key
            cachedInName = inName
            return session to inName
        }
    }

    fun runAudio(
        context: Context,
        audio16k: FloatArray,
        targetFrames: Int,
        background: Boolean,
        isCancelled: () -> Boolean,
        onProgress: (Double) -> Unit,
        midi1: FloatArray,
        conf1: FloatArray,
        midi2: FloatArray,
        conf2: FloatArray
    ) {
        val modelFile = ModelFiles.ensureAssetModel(context, MODEL_ASSET)
            ?: throw IllegalStateException("缺少 rmvpe_int8_static.onnx 模型文件")
        val threads = MdxSeparator.resolveThreads(background)
        val (session, inName) = getOrCreateSession(modelFile, threads, background)
        val env = OrtEnvironment.getEnvironment()
        val melPool: ExecutorService? = if (threads > 1) Executors.newFixedThreadPool(threads) else null

        val coreFrames = 800 // 8.0 s
        val padFrames = 160  // 1.6 s context per side
        try {
            var coreStart = 0
            while (coreStart < targetFrames) {
                if (isCancelled()) throw InterruptedException("Cancelled")
                val coreEnd = min(targetFrames, coreStart + coreFrames)
                val chunkStart = max(0, coreStart - padFrames)
                val chunkEnd = min(targetFrames, coreEnd + padFrames)
                val chunkFrames = chunkEnd - chunkStart
                val chunkSamples = max(HOP, (chunkFrames - 1) * HOP)
                val chunkBuf = FloatArray(chunkSamples)
                val srcStart = chunkStart * HOP
                if (srcStart < audio16k.size) {
                    val copyLen = min(chunkSamples, audio16k.size - srcStart)
                    System.arraycopy(audio16k, srcStart, chunkBuf, 0, copyLen)
                }

                val (mel, dimsInfo) = extractLogMel(chunkBuf, chunkSamples, melPool, threads)
                val trueFrames = dimsInfo[0]
                val paddedFrames = dimsInfo[1]
                val needFrames = min(trueFrames, chunkFrames)
                val shape = longArrayOf(1L, MEL_BINS.toLong(), paddedFrames.toLong())

                val sal = OnnxTensor.createTensor(env, FloatBuffer.wrap(mel), shape).use { input ->
                    session.run(mapOf(inName to input)).use { result ->
                        val outTensor = result[0] as OnnxTensor
                        val fb = outTensor.floatBuffer
                        val arr = FloatArray(needFrames * PITCH_BINS)
                        val take = min(arr.size, fb.remaining())
                        if (take < arr.size) throw IllegalStateException("RMVPE output mismatch: $take < ${arr.size}")
                        fb.get(arr, 0, arr.size)
                        arr
                    }
                }

                val offsetInChunk = coreStart - chunkStart
                val count = coreEnd - coreStart
                for (i in 0 until count) {
                    val cf = offsetInChunk + i
                    val dst = coreStart + i
                    if (cf >= needFrames) break
                    decodePeaks(sal, cf * PITCH_BINS, dst, midi1, conf1, midi2, conf2)
                }
                onProgress(coreEnd.toDouble() / targetFrames)
                coreStart += coreFrames
            }
        } finally {
            melPool?.shutdownNow()
        }
    }

    private fun decodePeaks(
        sal: FloatArray,
        offset: Int,
        frame: Int,
        midi1: FloatArray,
        conf1: FloatArray,
        midi2: FloatArray,
        conf2: FloatArray
    ) {
        var peak1 = 0
        var max1 = sal[offset]
        for (k in 0 until PITCH_BINS) {
            val v = sal[offset + k]
            if (v.isNaN() || v < -0.01f || v > 1.01f) {
                throw IllegalStateException("RMVPE returned invalid salience value")
            }
            if (v > max1) {
                max1 = v
                peak1 = k
            }
        }
        max1 = max1.coerceIn(0f, 1f)

        var s1 = 0.0
        var w1 = 0.0
        for (k in max(0, peak1 - 4)..min(PITCH_BINS - 1, peak1 + 4)) {
            val v = max(0f, sal[offset + k]).toDouble()
            s1 += v
            w1 += k * v
        }
        if (s1 > 1e-6 && max1 >= 0.02f) {
            val m1 = (23.46061466 + 0.2 * w1 / s1).toFloat()
            if (m1 in 35.07f..87.49f) {
                midi1[frame] = m1
                conf1[frame] = max1
            }
        }

        var peak2 = -1
        var max2 = 0.03f
        for (k in 0 until PITCH_BINS) {
            if (abs(k - peak1) < 15) continue // >= 3 semitones apart
            val v = sal[offset + k]
            if (v < max2) continue
            val isLocal = (k == 0 || v >= sal[offset + k - 1]) && (k == PITCH_BINS - 1 || v >= sal[offset + k + 1])
            if (isLocal) {
                max2 = v
                peak2 = k
            }
        }
        if (peak2 >= 0) {
            max2 = max2.coerceIn(0f, 1f)
            var s2 = 0.0
            var w2 = 0.0
            for (k in max(0, peak2 - 4)..min(PITCH_BINS - 1, peak2 + 4)) {
                val v = max(0f, sal[offset + k]).toDouble()
                s2 += v
                w2 += k * v
            }
            if (s2 > 1e-6) {
                val m2 = (23.46061466 + 0.2 * w2 / s2).toFloat()
                if (m2 in 35.07f..87.49f) {
                    midi2[frame] = m2
                    conf2[frame] = max2
                }
            }
        }
    }
}
