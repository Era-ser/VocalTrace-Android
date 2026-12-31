package com.vocaltrace.android.engine

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.providers.NNAPIFlags
import android.content.Context
import android.os.Build
import java.io.File
import java.nio.FloatBuffer
import java.util.EnumSet
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

enum class MdxBackend(val label: String) {
    AUTO("AUTO"),
    NNAPI_FP16("NPU/GPU"),
    XNNPACK("XNNPACK"),
    CPU("CPU")
}

/**
 * On-device UVR-MDX-NET vocal/accompaniment separator (Kim_Vocal_2.onnx)
 * ported from Windows MdxSeparator.cs with Dimensity 9500 optimizations:
 * - Mixed-radix N=7680 = 15*512 dual-real (L + i*R) parallel STFT/ISTFT
 * - Phase-coherent stem subtraction (acc = mix - vocal, half the ISTFT work)
 * - Cached OrtSession across songs with NNAPI_FP16 / XNNPACK / CPU fallback chain
 * - Double-buffered STFT/ISTFT + accelerator pipeline overlap
 */
object MdxSeparator {
    const val RATE = 44100
    const val N_FFT = 7680           // 512 * 3 * 5
    const val HOP = 1024
    const val HALF_BINS = N_FFT / 2 + 1 // 3841
    const val DIM_F = 3072
    const val DIM_T = 256
    const val CHUNK_SAMPLES = HOP * (DIM_T - 1) // 261,120 (~5.921 s)
    const val TRIM = N_FFT / 2                  // 3,840
    const val FADE = 4096
    const val STEP_SAMPLES = CHUNK_SAMPLES - 2 * TRIM - FADE // 249,344 (~5.654 s)
    private const val PLANE = DIM_F * DIM_T
    private const val CHUNK_SPEC_LEN = 4 * PLANE
    private const val MODEL_ASSET = "Kim_Vocal_2.onnx"
    private const val PREF_NAME = "vt_accel_v1"

    @Volatile var lastBackendLabel: String = "XNNPACK"
        private set

    // Precomputed periodic Hann window and mixed-radix 7680 = 15 * 512 FFT tables
    private val hann = FloatArray(N_FFT) { i ->
        (0.5 * (1.0 - cos(2.0 * PI * i / N_FFT))).toFloat()
    }
    private val bitRev512 = IntArray(512) { i ->
        var r = 0
        var x = i
        for (b in 0 until 9) {
            r = (r shl 1) or (x and 1)
            x = x ushr 1
        }
        r
    }
    private val cos512 = DoubleArray(256) { i -> cos(-2.0 * PI * i / 512.0) }
    private val sin512 = DoubleArray(256) { i -> sin(-2.0 * PI * i / 512.0) }
    private val twCosFwd = DoubleArray(512 * 15).apply {
        for (r in 0 until 15) {
            for (k in 0 until 512) {
                this[r * 512 + k] = cos(-2.0 * PI * r * k / N_FFT)
            }
        }
    }
    private val twSinFwd = DoubleArray(512 * 15).apply {
        for (r in 0 until 15) {
            for (k in 0 until 512) {
                this[r * 512 + k] = sin(-2.0 * PI * r * k / N_FFT)
            }
        }
    }
    private val dft15Cos = DoubleArray(15 * 15).apply {
        for (q in 0 until 15) {
            for (r in 0 until 15) {
                this[q * 15 + r] = cos(-2.0 * PI * q * r / 15.0)
            }
        }
    }
    private val dft15Sin = DoubleArray(15 * 15).apply {
        for (q in 0 until 15) {
            for (r in 0 until 15) {
                this[q * 15 + r] = sin(-2.0 * PI * q * r / 15.0)
            }
        }
    }

    private class StftScratch {
        val inRe = DoubleArray(N_FFT)
        val inIm = DoubleArray(N_FFT)
        val outRe = DoubleArray(N_FFT)
        val outIm = DoubleArray(N_FFT)
        val subRe = DoubleArray(N_FFT)
        val subIm = DoubleArray(N_FFT)
    }

    private data class SessionKey(
        val modelPath: String,
        val backend: MdxBackend,
        val threads: Int,
        val background: Boolean
    )

    private val sessionLock = Any()
    private var cachedKey: SessionKey? = null
    private var cachedSession: OrtSession? = null
    private var cachedInName: String? = null

    fun resolveThreads(background: Boolean, override: Int = 0): Int {
        if (override > 0) return override.coerceIn(1, 8)
        val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(2)
        return if (background) min(3, maxOf(1, cores / 3)) else min(6, maxOf(2, cores - 2))
    }

    fun isAvailable(context: Context): Boolean = ModelFiles.hasAssetModel(context, MODEL_ASSET)

    private fun prefKey(): String {
        val soc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.SOC_MODEL else Build.HARDWARE
        return "${soc}_${Build.VERSION.SDK_INT}_ort132"
    }

    fun savePreferredBackend(context: Context, backend: MdxBackend) {
        if (backend == MdxBackend.AUTO) return
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(prefKey(), backend.name)
            .apply()
    }

    private fun loadPreferredBackend(context: Context): MdxBackend {
        val raw = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(prefKey(), null)
        return try {
            if (raw != null) MdxBackend.valueOf(raw) else MdxBackend.XNNPACK
        } catch (_: Exception) {
            MdxBackend.XNNPACK
        }
    }

    fun clearCache() {
        synchronized(sessionLock) {
            try { cachedSession?.close() } catch (_: Exception) {}
            cachedSession = null
            cachedKey = null
            cachedInName = null
        }
    }

    private fun getOrCreateSession(
        modelFile: File,
        backend: MdxBackend,
        threads: Int,
        background: Boolean
    ): Pair<OrtSession, String> {
        val key = SessionKey(modelFile.absolutePath, backend, threads, background)
        synchronized(sessionLock) {
            val cur = cachedSession
            val curName = cachedInName
            if (cur != null && curName != null && cachedKey == key) {
                return cur to curName
            }
            try { cur?.close() } catch (_: Exception) {}
            cachedSession = null
            cachedKey = null
            cachedInName = null

            val env = OrtEnvironment.getEnvironment()
            val opts = OrtSession.SessionOptions().apply {
                setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                try { setSymbolicDimensionValue("batch_size", 1L) } catch (_: Exception) {}
                when (backend) {
                    MdxBackend.NNAPI_FP16 -> {
                        setExecutionMode(OrtSession.SessionOptions.ExecutionMode.SEQUENTIAL)
                        setMemoryPatternOptimization(false)
                        addNnapi(EnumSet.of(NNAPIFlags.USE_FP16, NNAPIFlags.USE_NCHW, NNAPIFlags.CPU_DISABLED))
                    }
                    MdxBackend.XNNPACK -> {
                        // Prevent ORT CPU thread pool from contending with XNNPACK internal pool.
                        setIntraOpNumThreads(1)
                        addXnnpack(mapOf("intra_op_num_threads" to threads.toString()))
                        addConfigEntry("session.intra_op.allow_spinning", if (background) "0" else "1")
                    }
                    else -> {
                        setIntraOpNumThreads(threads)
                        addConfigEntry("session.intra_op.allow_spinning", if (background) "0" else "1")
                    }
                }
            }
            val session = opts.use { env.createSession(modelFile.absolutePath, it) }
            val inName = session.inputNames.first()
            cachedSession = session
            cachedKey = key
            cachedInName = inName
            return session to inName
        }
    }

    private fun fft512(re: DoubleArray, im: DoubleArray, offset: Int, inverse: Boolean) {
        for (i in 0 until 512) {
            val j = bitRev512[i]
            if (i < j) {
                val tr = re[offset + i]; re[offset + i] = re[offset + j]; re[offset + j] = tr
                val ti = im[offset + i]; im[offset + i] = im[offset + j]; im[offset + j] = ti
            }
        }
        var len = 2
        while (len <= 512) {
            val half = len ushr 1
            val step = 512 / len
            var i = 0
            while (i < 512) {
                var tw = 0
                for (j in 0 until half) {
                    val wr = cos512[tw]
                    val wi = if (inverse) -sin512[tw] else sin512[tw]
                    val u = offset + i + j
                    val v = u + half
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

    private fun fft7680(
        inRe: DoubleArray,
        inIm: DoubleArray,
        outRe: DoubleArray,
        outIm: DoubleArray,
        subRe: DoubleArray,
        subIm: DoubleArray,
        inverse: Boolean
    ) {
        for (r in 0 until 15) {
            val bOff = r * 512
            for (m in 0 until 512) {
                val src = m * 15 + r
                subRe[bOff + m] = inRe[src]
                subIm[bOff + m] = inIm[src]
            }
            fft512(subRe, subIm, bOff, inverse)
            if (r > 0) {
                for (k in 1 until 512) {
                    val wr = twCosFwd[bOff + k]
                    val wi = if (inverse) -twSinFwd[bOff + k] else twSinFwd[bOff + k]
                    val vr = subRe[bOff + k]
                    val vi = subIm[bOff + k]
                    subRe[bOff + k] = vr * wr - vi * wi
                    subIm[bOff + k] = vr * wi + vi * wr
                }
            }
        }
        val invN = if (inverse) (1.0 / N_FFT) else 1.0
        for (k in 0 until 512) {
            for (q in 0 until 15) {
                var sr = 0.0
                var si = 0.0
                val qOff = q * 15
                for (r in 0 until 15) {
                    val wr = dft15Cos[qOff + r]
                    val wi = if (inverse) -dft15Sin[qOff + r] else dft15Sin[qOff + r]
                    val vr = subRe[r * 512 + k]
                    val vi = subIm[r * 512 + k]
                    sr += vr * wr - vi * wi
                    si += vr * wi + vi * wr
                }
                val dst = q * 512 + k
                outRe[dst] = sr * invN
                outIm[dst] = si * invN
            }
        }
    }

    private fun runParallelFrames(
        pool: ExecutorService?,
        threads: Int,
        scratches: Array<StftScratch>,
        work: (t: Int, sc: StftScratch) -> Unit
    ) {
        if (pool == null || threads <= 1) {
            val sc = scratches[0]
            for (t in 0 until DIM_T) work(t, sc)
            return
        }
        val workers = min(threads, scratches.size)
        val tasks = ArrayList<Callable<Unit>>(workers)
        val chunk = (DIM_T + workers - 1) / workers
        for (w in 0 until workers) {
            val t0 = w * chunk
            val t1 = min(DIM_T, t0 + chunk)
            if (t0 >= t1) break
            val sc = scratches[w]
            tasks.add(Callable {
                for (t in t0 until t1) work(t, sc)
            })
        }
        val futures = pool.invokeAll(tasks)
        for (f in futures) f.get()
    }

    private fun computeChunkStft(
        padL: FloatArray,
        padR: FloatArray,
        modelInput: FloatArray,
        pool: ExecutorService?,
        threads: Int,
        scratches: Array<StftScratch>
    ) {
        runParallelFrames(pool, threads, scratches) { t, sc ->
            val start = t * HOP
            for (n in 0 until N_FFT) {
                val w = hann[n]
                sc.inRe[n] = padL[start + n] * w.toDouble()
                sc.inIm[n] = padR[start + n] * w.toDouble()
            }
            fft7680(sc.inRe, sc.inIm, sc.outRe, sc.outIm, sc.subRe, sc.subIm, false)
            for (k in 0 until DIM_F) {
                val nk = if (k == 0) 0 else (N_FFT - k)
                val zr = sc.outRe[k]; val zi = sc.outIm[k]
                val znr = sc.outRe[nk]; val zni = sc.outIm[nk]
                val idx = k * DIM_T + t
                modelInput[idx] = (0.5 * (zr + znr)).toFloat()
                modelInput[PLANE + idx] = (0.5 * (zi - zni)).toFloat()
                modelInput[2 * PLANE + idx] = (0.5 * (zi + zni)).toFloat()
                modelInput[3 * PLANE + idx] = (0.5 * (znr - zr)).toFloat()
            }
        }
    }

    private fun computeChunkIstft(
        modelOutput: FloatArray,
        outL: FloatArray,
        outR: FloatArray,
        normOut: FloatArray,
        frameL: Array<FloatArray>,
        frameR: Array<FloatArray>,
        pool: ExecutorService?,
        threads: Int,
        scratches: Array<StftScratch>
    ) {
        runParallelFrames(pool, threads, scratches) { t, sc ->
            sc.inRe.fill(0.0)
            sc.inIm.fill(0.0)
            for (k in 0 until DIM_F) {
                val idx = k * DIM_T + t
                val lr = modelOutput[idx].toDouble()
                val li = modelOutput[PLANE + idx].toDouble()
                val rr = modelOutput[2 * PLANE + idx].toDouble()
                val ri = modelOutput[3 * PLANE + idx].toDouble()
                sc.inRe[k] = lr - ri
                sc.inIm[k] = li + rr
                if (k > 0) {
                    val nk = N_FFT - k
                    sc.inRe[nk] = lr + ri
                    sc.inIm[nk] = -li + rr
                }
            }
            fft7680(sc.inRe, sc.inIm, sc.outRe, sc.outIm, sc.subRe, sc.subIm, true)
            val dstL = frameL[t]
            val dstR = frameR[t]
            for (n in 0 until N_FFT) {
                val w = hann[n]
                dstL[n] = (sc.outRe[n] * w).toFloat()
                dstR[n] = (sc.outIm[n] * w).toFloat()
            }
        }
        outL.fill(0f)
        outR.fill(0f)
        normOut.fill(0f)
        for (t in 0 until DIM_T) {
            val start = t * HOP
            val srcL = frameL[t]
            val srcR = frameR[t]
            for (n in 0 until N_FFT) {
                val w = hann[n]
                outL[start + n] += srcL[n]
                outR[start + n] += srcR[n]
                normOut[start + n] += w * w
            }
        }
        for (i in outL.indices) {
            val d = normOut[i]
            if (d > 1e-6f) {
                val inv = 1f / d
                outL[i] *= inv
                outR[i] *= inv
            } else {
                outL[i] = 0f
                outR[i] = 0f
            }
        }
    }

    private fun fillMirroredPad(
        mixL: FloatArray,
        mixR: FloatArray,
        totalFrames: Int,
        chunkIdx: Int,
        padL: FloatArray,
        padR: FloatArray
    ) {
        val coreStart = chunkIdx * STEP_SAMPLES
        val chunkOrigin = coreStart - TRIM
        val padLen = CHUNK_SAMPLES + N_FFT
        for (i in 0 until padLen) {
            var src = chunkOrigin - TRIM + i
            if (totalFrames > 1) {
                while (src < 0 || src >= totalFrames) {
                    if (src < 0) src = -src
                    if (src >= totalFrames) src = 2 * (totalFrames - 1) - src
                }
            } else {
                src = 0
            }
            padL[i] = mixL[src]
            padR[i] = mixR[src]
        }
    }

    private fun accumulateChunk(
        outL: FloatArray,
        outR: FloatArray,
        vocalL: FloatArray,
        vocalR: FloatArray,
        vocalW: FloatArray,
        totalFrames: Int,
        coreValid: Int,
        numChunks: Int,
        chunkIdx: Int
    ) {
        val coreStart = chunkIdx * STEP_SAMPLES
        val copyLen = min(coreValid, totalFrames - coreStart)
        if (copyLen <= 0) return
        for (i in 0 until copyLen) {
            val dst = coreStart + i
            val w = when {
                chunkIdx > 0 && i < FADE -> 0.5f * (1f - cos(PI * (i + 0.5) / FADE).toFloat())
                chunkIdx + 1 < numChunks && i >= coreValid - FADE -> {
                    val tail = coreValid - 1 - i
                    0.5f * (1f - cos(PI * (tail + 0.5) / FADE).toFloat())
                }
                else -> 1f
            }
            vocalL[dst] += outL[TRIM + TRIM + i] * w
            vocalR[dst] += outR[TRIM + TRIM + i] * w
            vocalW[dst] += w
        }
    }

    fun selfTestStftRoundTrip(): Double {
        val padL = FloatArray(CHUNK_SAMPLES + N_FFT)
        val padR = FloatArray(CHUNK_SAMPLES + N_FFT)
        for (i in 0 until CHUNK_SAMPLES) {
            val t = i.toDouble() / RATE
            padL[TRIM + i] = (0.35 * sin(2 * PI * 440 * t) + 0.20 * sin(2 * PI * 1320 * t) + 0.10 * sin(2 * PI * 9500 * t)).toFloat()
            padR[TRIM + i] = (0.35 * sin(2 * PI * 330 * t) + 0.15 * sin(2 * PI * 2200 * t) + 0.10 * sin(2 * PI * 14000 * t)).toFloat()
        }
        val buf = FloatArray(CHUNK_SPEC_LEN)
        val scratches = Array(1) { StftScratch() }
        computeChunkStft(padL, padR, buf, null, 1, scratches)
        val outL = FloatArray(CHUNK_SAMPLES + N_FFT)
        val outR = FloatArray(CHUNK_SAMPLES + N_FFT)
        val norm = FloatArray(CHUNK_SAMPLES + N_FFT)
        val frameL = Array(DIM_T) { FloatArray(N_FFT) }
        val frameR = Array(DIM_T) { FloatArray(N_FFT) }
        computeChunkIstft(buf, outL, outR, norm, frameL, frameR, null, 1, scratches)
        var err = 0.0
        for (i in TRIM until CHUNK_SAMPLES - TRIM) {
            val dL = abs(outL[TRIM + i] - padL[TRIM + i]).toDouble()
            val dR = abs(outR[TRIM + i] - padR[TRIM + i]).toDouble()
            if (dL > err) err = dL
            if (dR > err) err = dR
        }
        return err
    }

    private fun runInference(
        session: OrtSession,
        inName: String,
        specIn: FloatArray,
        specOut: FloatArray
    ) {
        val env = OrtEnvironment.getEnvironment()
        val shape = longArrayOf(1L, 4L, DIM_F.toLong(), DIM_T.toLong())
        OnnxTensor.createTensor(env, FloatBuffer.wrap(specIn), shape).use { input ->
            session.run(mapOf(inName to input)).use { result ->
                val outTensor = result[0] as OnnxTensor
                val fb = outTensor.floatBuffer
                val need = min(CHUNK_SPEC_LEN, fb.remaining())
                if (need < CHUNK_SPEC_LEN) {
                    throw IllegalStateException("MDX-Net output size mismatch: $need < $CHUNK_SPEC_LEN")
                }
                fb.get(specOut, 0, CHUNK_SPEC_LEN)
            }
        }
    }

    private fun buildCandidateBackends(context: Context, requested: MdxBackend): List<MdxBackend> {
        val primary = if (requested == MdxBackend.AUTO) loadPreferredBackend(context) else requested
        val list = mutableListOf(primary)
        if (MdxBackend.XNNPACK !in list) list.add(MdxBackend.XNNPACK)
        if (MdxBackend.CPU !in list) list.add(MdxBackend.CPU)
        return list
    }

    fun separate(
        context: Context,
        mixWav: File,
        voiceWav: File,
        accWav: File,
        isCancelled: () -> Boolean,
        onProgress: (Int, String) -> Unit,
        compensate: Float = 1.0f,
        backend: MdxBackend = MdxBackend.AUTO,
        threadOverride: Int = 0,
        background: Boolean = false
    ) {
        onProgress(9, "正在加载 UVR-MDX-NET 高精度人声分离模型")
        val modelFile = ModelFiles.ensureAssetModel(context, MODEL_ASSET)
            ?: throw IllegalStateException("缺少 Kim_Vocal_2.onnx 模型文件")
        val threads = resolveThreads(background, threadOverride)
        val candidates = buildCandidateBackends(context, backend)

        var activeBackend: MdxBackend? = null
        var session: OrtSession? = null
        var inName: String? = null
        var lastErr: Throwable? = null
        for (cand in candidates) {
            try {
                val pair = getOrCreateSession(modelFile, cand, threads, background)
                session = pair.first
                inName = pair.second
                activeBackend = cand
                break
            } catch (e: Throwable) {
                lastErr = e
            }
        }
        if (session == null || inName == null || activeBackend == null) {
            throw lastErr ?: IllegalStateException("无法初始化 MDX-Net 推理引擎")
        }
        lastBackendLabel = activeBackend.label

        val (mixL, mixR, totalFrames) = readStereoWav(mixWav, isCancelled)
        val coreValid = CHUNK_SAMPLES - 2 * TRIM
        val numChunks = if (totalFrames <= coreValid) 1 else 1 + (totalFrames - coreValid + STEP_SAMPLES - 1) / STEP_SAMPLES

        val vocalL = FloatArray(totalFrames)
        val vocalR = FloatArray(totalFrames)
        val vocalW = FloatArray(totalFrames)

        val padL = FloatArray(CHUNK_SAMPLES + N_FFT)
        val padR = FloatArray(CHUNK_SAMPLES + N_FFT)
        val outL = FloatArray(CHUNK_SAMPLES + N_FFT)
        val outR = FloatArray(CHUNK_SAMPLES + N_FFT)
        val normBuf = FloatArray(CHUNK_SAMPLES + N_FFT)
        val frameL = Array(DIM_T) { FloatArray(N_FFT) }
        val frameR = Array(DIM_T) { FloatArray(N_FFT) }

        val stftThreads = if (activeBackend == MdxBackend.NNAPI_FP16) threads else min(2, threads)
        val usePipeline = numChunks >= 2 && activeBackend == MdxBackend.NNAPI_FP16
        val activeStftThreads = if (usePipeline) stftThreads else threads
        val scratches = Array(activeStftThreads) { StftScratch() }
        val stftPool: ExecutorService? = if (activeStftThreads > 1) Executors.newFixedThreadPool(activeStftThreads) else null
        val pipeExec: ExecutorService? = if (usePipeline) Executors.newSingleThreadExecutor() else null

        fun runChunkWithFallback(specIn: FloatArray, specOut: FloatArray) {
            try {
                runInference(session!!, inName!!, specIn, specOut)
            } catch (e: InterruptedException) {
                throw e
            } catch (firstErr: Throwable) {
                val curIdx = candidates.indexOf(activeBackend)
                var recovered = false
                for (i in (curIdx + 1) until candidates.size) {
                    val fb = candidates[i]
                    try {
                        val pair = getOrCreateSession(modelFile, fb, threads, background)
                        session = pair.first
                        inName = pair.second
                        activeBackend = fb
                        lastBackendLabel = fb.label
                        runInference(session!!, inName!!, specIn, specOut)
                        recovered = true
                        break
                    } catch (_: Throwable) {
                    }
                }
                if (!recovered) throw firstErr
            }
        }

        try {
            if (usePipeline && pipeExec != null) {
                var curIn = FloatArray(CHUNK_SPEC_LEN)
                var nextIn = FloatArray(CHUNK_SPEC_LEN)
                var curOut = FloatArray(CHUNK_SPEC_LEN)
                var prevOut = FloatArray(CHUNK_SPEC_LEN)

                fillMirroredPad(mixL, mixR, totalFrames, 0, padL, padR)
                computeChunkStft(padL, padR, curIn, stftPool, activeStftThreads, scratches)

                var prevIdx = -1
                for (c in 0 until numChunks) {
                    if (isCancelled()) throw InterruptedException("Cancelled")
                    onProgress(
                        10 + (68 * c / numChunks),
                        "正在用 MDX-Net ($lastBackendLabel) 精分人声与伴奏 · 第 ${c + 1} / $numChunks 段"
                    )
                    val capPrev = prevIdx
                    val capPrevOut = prevOut
                    val capNextIn = nextIn
                    val hasNext = c + 1 < numChunks

                    val cpuFuture = if (capPrev >= 0 || hasNext) {
                        pipeExec.submit(Callable {
                            if (capPrev >= 0) {
                                if (isCancelled()) throw InterruptedException("Cancelled")
                                computeChunkIstft(capPrevOut, outL, outR, normBuf, frameL, frameR, stftPool, activeStftThreads, scratches)
                                accumulateChunk(outL, outR, vocalL, vocalR, vocalW, totalFrames, coreValid, numChunks, capPrev)
                            }
                            if (hasNext) {
                                if (isCancelled()) throw InterruptedException("Cancelled")
                                fillMirroredPad(mixL, mixR, totalFrames, c + 1, padL, padR)
                                computeChunkStft(padL, padR, capNextIn, stftPool, activeStftThreads, scratches)
                            }
                        })
                    } else null

                    var inferErr: Throwable? = null
                    try {
                        runChunkWithFallback(curIn, curOut)
                    } catch (e: Throwable) {
                        inferErr = e
                    }
                    if (cpuFuture != null) {
                        try {
                            cpuFuture.get()
                        } catch (e: Throwable) {
                            if (inferErr == null) {
                                val cause = e.cause
                                if (cause is InterruptedException) throw cause
                                throw e
                            }
                        }
                    }
                    if (inferErr != null) throw inferErr

                    prevIdx = c
                    val ti = curIn; curIn = nextIn; nextIn = ti
                    val to = curOut; curOut = prevOut; prevOut = to
                }
                if (prevIdx >= 0) {
                    computeChunkIstft(prevOut, outL, outR, normBuf, frameL, frameR, stftPool, activeStftThreads, scratches)
                    accumulateChunk(outL, outR, vocalL, vocalR, vocalW, totalFrames, coreValid, numChunks, prevIdx)
                }
            } else {
                val specIn = FloatArray(CHUNK_SPEC_LEN)
                val specOut = FloatArray(CHUNK_SPEC_LEN)
                for (c in 0 until numChunks) {
                    if (isCancelled()) throw InterruptedException("Cancelled")
                    onProgress(
                        10 + (68 * c / numChunks),
                        "正在用 MDX-Net ($lastBackendLabel) 精分人声与伴奏 · 第 ${c + 1} / $numChunks 段"
                    )
                    fillMirroredPad(mixL, mixR, totalFrames, c, padL, padR)
                    computeChunkStft(padL, padR, specIn, stftPool, activeStftThreads, scratches)
                    if (isCancelled()) throw InterruptedException("Cancelled")
                    runChunkWithFallback(specIn, specOut)
                    if (isCancelled()) throw InterruptedException("Cancelled")
                    computeChunkIstft(specOut, outL, outR, normBuf, frameL, frameR, stftPool, activeStftThreads, scratches)
                    accumulateChunk(outL, outR, vocalL, vocalR, vocalW, totalFrames, coreValid, numChunks, c)
                }
            }
        } finally {
            stftPool?.shutdownNow()
            pipeExec?.shutdownNow()
        }

        // Write phase-coherent 16-bit stereo WAVs matching mix.wav frame-for-frame
        val vShorts = ShortArray(16384 * 2)
        val aShorts = ShortArray(16384 * 2)
        WavWriter(voiceWav, RATE, 2).use { vw ->
            WavWriter(accWav, RATE, 2).use { aw ->
                var idx = 0
                while (idx < totalFrames) {
                    val batch = min(16384, totalFrames - idx)
                    for (i in 0 until batch) {
                        val k = idx + i
                        val invW = if (vocalW[k] > 1e-6f) 1f / vocalW[k] else 0f
                        val vl = vocalL[k] * invW * compensate
                        val vr = vocalR[k] * invW * compensate
                        val al = mixL[k] - vl
                        val ar = mixR[k] - vr
                        vShorts[i * 2] = toInt16(vl)
                        vShorts[i * 2 + 1] = toInt16(vr)
                        aShorts[i * 2] = toInt16(al)
                        aShorts[i * 2 + 1] = toInt16(ar)
                    }
                    vw.writeShorts(vShorts, batch * 2)
                    aw.writeShorts(aShorts, batch * 2)
                    idx += batch
                }
            }
        }
        onProgress(79, "人声与伴奏分离完成（$lastBackendLabel）")
    }

    private fun toInt16(v: Float): Short {
        val clamped = if (v > 0.99996f) 0.99996f else if (v < -1f) -1f else v
        return (clamped * 32767f).roundToInt().toShort()
    }

    private data class StereoMix(val left: FloatArray, val right: FloatArray, val totalFrames: Int)

    private fun readStereoWav(mixWav: File, isCancelled: () -> Boolean): StereoMix {
        WavReader(mixWav).use { reader ->
            if (reader.sampleRate != RATE || reader.channels != 2 || reader.bitsPerSample != 16) {
                throw IllegalArgumentException("MDX-Net 输入需为 44.1kHz 16-bit 立体声 WAV。")
            }
            val totalFrames = reader.totalFrames.toInt()
            val mixL = FloatArray(totalFrames)
            val mixR = FloatArray(totalFrames)
            val raw = ShortArray(16384 * 2)
            var pos = 0
            while (pos < totalFrames) {
                if (isCancelled()) throw InterruptedException("Cancelled")
                val got = reader.readFrames(raw, min(16384, totalFrames - pos))
                if (got <= 0) break
                for (i in 0 until got) {
                    mixL[pos] = raw[i * 2] / 32768f
                    mixR[pos] = raw[i * 2 + 1] / 32768f
                    pos++
                }
            }
            return StereoMix(mixL, mixR, pos)
        }
    }
}
