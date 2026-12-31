package com.vocaltrace.android.engine

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.content.Context
import java.io.File
import java.nio.FloatBuffer
import kotlin.math.min

/**
 * On-device SwiftF0 runner (lars76/swift-f0, MIT, 135 KB).
 * Takes raw 16 kHz mono float32 waveform and outputs pitch_hz + confidence at hop=256 (16 ms).
 */
object SwiftF0Session {
    const val SAMPLE_RATE = 16000
    const val HOP = 256
    const val FRAME_PERIOD = HOP.toDouble() / SAMPLE_RATE.toDouble() // 0.016 s
    const val DEFAULT_FMIN = 46.875f
    const val DEFAULT_FMAX = 1280.0f
    const val MODEL_ASSET = "swift-f0.onnx"

    private data class SessionKey(val modelPath: String, val threads: Int, val useXnnpack: Boolean)

    private val sessionLock = Any()
    private var cachedKey: SessionKey? = null
    private var cachedSession: OrtSession? = null
    private var cachedInNames: List<String>? = null

    fun isAvailable(context: Context): Boolean = ModelFiles.hasAssetModel(context, MODEL_ASSET)

    fun clearCache() {
        synchronized(sessionLock) {
            try { cachedSession?.close() } catch (_: Exception) {}
            cachedSession = null
            cachedKey = null
            cachedInNames = null
        }
    }

    private fun getOrCreateSession(modelFile: File, threads: Int): Pair<OrtSession, List<String>> {
        val swiftThreads = min(4, threads).coerceAtLeast(1)
        synchronized(sessionLock) {
            val cur = cachedSession
            val names = cachedInNames
            if (cur != null && names != null && cachedKey?.modelPath == modelFile.absolutePath && cachedKey?.threads == swiftThreads) {
                return cur to names
            }
            try { cur?.close() } catch (_: Exception) {}
            cachedSession = null
            cachedKey = null
            cachedInNames = null

            val env = OrtEnvironment.getEnvironment()
            val pair = try {
                val opts = OrtSession.SessionOptions().apply {
                    setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                    setIntraOpNumThreads(1)
                    addXnnpack(mapOf("intra_op_num_threads" to swiftThreads.toString()))
                }
                val s = opts.use { env.createSession(modelFile.absolutePath, it) }
                cachedKey = SessionKey(modelFile.absolutePath, swiftThreads, true)
                s to s.inputNames.toList()
            } catch (_: Throwable) {
                val opts = OrtSession.SessionOptions().apply {
                    setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                    setIntraOpNumThreads(swiftThreads)
                }
                val s = opts.use { env.createSession(modelFile.absolutePath, it) }
                cachedKey = SessionKey(modelFile.absolutePath, swiftThreads, false)
                s to s.inputNames.toList()
            }
            cachedSession = pair.first
            cachedInNames = pair.second
            return pair
        }
    }

    fun run(
        context: Context,
        audio16k: FloatArray,
        fmin: Float = DEFAULT_FMIN,
        fmax: Float = DEFAULT_FMAX,
        background: Boolean = false
    ): Pair<DoubleArray, FloatArray> {
        val modelFile = ModelFiles.ensureAssetModel(context, MODEL_ASSET)
            ?: throw IllegalStateException("缺少 swift-f0.onnx 模型文件")
        val threads = MdxSeparator.resolveThreads(background)
        val (session, inNames) = getOrCreateSession(modelFile, threads)
        if (inNames.size != 3) throw IllegalStateException("SwiftF0 input count mismatch: ${inNames.size}")

        val env = OrtEnvironment.getEnvironment()
        val aShape = longArrayOf(1L, audio16k.size.toLong())
        val sShape = longArrayOf() // scalar tensor

        return OnnxTensor.createTensor(env, FloatBuffer.wrap(audio16k), aShape).use { tAudio ->
            OnnxTensor.createTensor(env, FloatBuffer.wrap(floatArrayOf(fmin)), sShape).use { tMin ->
                OnnxTensor.createTensor(env, FloatBuffer.wrap(floatArrayOf(fmax)), sShape).use { tMax ->
                    val inputs = mapOf(
                        inNames[0] to tAudio,
                        inNames[1] to tMin,
                        inNames[2] to tMax
                    )
                    session.run(inputs).use { res ->
                        val pTensor = res[0] as OnnxTensor
                        val pInfo = pTensor.info as TensorInfo
                        val frames = pInfo.shape.last().toInt()
                        val pitchHz = DoubleArray(frames)
                        if (pInfo.type == OnnxJavaType.DOUBLE) {
                            val db = pTensor.doubleBuffer
                            db.get(pitchHz, 0, min(frames, db.remaining()))
                        } else {
                            val fb = pTensor.floatBuffer
                            val tmp = FloatArray(frames)
                            fb.get(tmp, 0, min(frames, fb.remaining()))
                            for (i in 0 until frames) pitchHz[i] = tmp[i].toDouble()
                        }

                        val cTensor = res[1] as OnnxTensor
                        val cInfo = cTensor.info as TensorInfo
                        val conf = FloatArray(frames)
                        if (cInfo.type == OnnxJavaType.FLOAT) {
                            val fb = cTensor.floatBuffer
                            fb.get(conf, 0, min(frames, fb.remaining()))
                        } else {
                            val db = cTensor.doubleBuffer
                            val tmp = DoubleArray(frames)
                            db.get(tmp, 0, min(frames, db.remaining()))
                            for (i in 0 until frames) conf[i] = tmp[i].toFloat()
                        }
                        pitchHz to conf
                    }
                }
            }
        }
    }
}
