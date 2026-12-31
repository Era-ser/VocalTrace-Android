package com.vocaltrace.android.engine

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.ShortBuffer
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * On-device Spleeter 2-stems (vocals + accompaniment) separator running
 * vocals.fp16.onnx & accompaniment.fp16.onnx via ONNX Runtime Android (arm64-v8a).
 */
object SpleeterSeparator {
    private const val N_FFT = 4096
    private const val HOP = 1024
    private const val HALF_BINS = N_FFT / 2 + 1 // 2049
    private const val MODEL_BINS = 1024
    private const val BLOCK_FRAMES = 512

    private val hannWindow = FloatArray(N_FFT) { i ->
        (0.5 * (1.0 - cos(2.0 * PI * i / N_FFT))).toFloat()
    }

    // Precomputed bit-reversal & twiddle tables for 4096-point Radix-2 FFT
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
    private val cosTable = FloatArray(N_FFT / 2) { i -> cos(-2.0 * PI * i / N_FFT).toFloat() }
    private val sinTable = FloatArray(N_FFT / 2) { i -> sin(-2.0 * PI * i / N_FFT).toFloat() }

    private fun fft(re: FloatArray, im: FloatArray, inverse: Boolean) {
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
                    val wr = cosTable[k]
                    val wi = if (inverse) -sinTable[k] else sinTable[k]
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
        if (inverse) {
            val inv = 1f / N_FFT
            for (i in 0 until N_FFT) {
                re[i] *= inv
                im[i] *= inv
            }
        }
    }

    fun isAvailable(context: Context): Boolean =
        ModelFiles.hasAssetModel(context, "vocals.fp16.onnx") &&
            ModelFiles.hasAssetModel(context, "accompaniment.fp16.onnx")

    private fun ensureModelFile(context: Context, assetName: String): File {
        val dir = File(context.filesDir, "models")
        if (!dir.exists()) dir.mkdirs()
        val dest = File(dir, assetName)
        if (!dest.exists() || dest.length() < 1024) {
            context.assets.open("models/$assetName").use { inp ->
                FileOutputStream(dest).use { out -> inp.copyTo(out) }
            }
        }
        return dest
    }

    fun separate(
        context: Context,
        mixWav: File,
        voiceWav: File,
        accWav: File,
        isCancelled: () -> Boolean,
        onProgress: (Int, String) -> Unit
    ) {
        onProgress(10, "正在加载本地人声分离模型")
        val vocalsModel = ensureModelFile(context, "vocals.fp16.onnx")
        val accModel = ensureModelFile(context, "accompaniment.fp16.onnx")

        val env = OrtEnvironment.getEnvironment()
        val opts = OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(Runtime.getRuntime().availableProcessors().coerceIn(2, 4))
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
        }
        opts.use { sessionOpts ->
            env.createSession(vocalsModel.absolutePath, sessionOpts).use { vocalSession ->
                env.createSession(accModel.absolutePath, sessionOpts).use { accSession ->
                    runSpleeter(env, vocalSession, accSession, mixWav, voiceWav, accWav, isCancelled, onProgress)
                }
            }
        }
    }

    private fun runSpleeter(
        env: OrtEnvironment,
        vocalSession: OrtSession,
        accSession: OrtSession,
        mixWav: File,
        voiceWav: File,
        accWav: File,
        isCancelled: () -> Boolean,
        onProgress: (Int, String) -> Unit
    ) {
        val vInName = vocalSession.inputNames.first()
        val aInName = accSession.inputNames.first()
        val inputIsFp16 = (vocalSession.inputInfo[vInName]?.info as? TensorInfo)?.type == OnnxJavaType.FLOAT16

        WavReader(mixWav).use { reader ->
            val totalFrames = reader.totalFrames.toInt()
            val chunkSamples = BLOCK_FRAMES * HOP // 524,288 samples (~11.88 s)
            val totalBlocks = ((totalFrames + chunkSamples - 1) / chunkSamples).coerceAtLeast(1)

            // Read entire chunk with N_FFT/2 padding on both sides for artifact-free STFT
            val pad = N_FFT / 2
            val re = FloatArray(N_FFT)
            val im = FloatArray(N_FFT)

            // Complex STFT for one block (2 channels x BLOCK_FRAMES x HALF_BINS)
            val stftReL = FloatArray(BLOCK_FRAMES * HALF_BINS)
            val stftImL = FloatArray(BLOCK_FRAMES * HALF_BINS)
            val stftReR = FloatArray(BLOCK_FRAMES * HALF_BINS)
            val stftImR = FloatArray(BLOCK_FRAMES * HALF_BINS)

            // Model input shape: [2, 1, 512, 1024]
            val tensorSize = 2 * BLOCK_FRAMES * MODEL_BINS
            val magFloat = FloatArray(tensorSize)
            val fp16Buf = if (inputIsFp16) ByteBuffer.allocateDirect(tensorSize * 2).order(ByteOrder.nativeOrder()) else null
            val shape = longArrayOf(2L, 1L, BLOCK_FRAMES.toLong(), MODEL_BINS.toLong())

            val pcmChunk = ShortArray((chunkSamples + N_FFT) * 2)
            val outVoiceBuf = FloatArray((chunkSamples + N_FFT) * 2)
            val outAccBuf = FloatArray((chunkSamples + N_FFT) * 2)
            val normBuf = FloatArray(chunkSamples + N_FFT)
            val outShortsV = ShortArray(8192)
            val outShortsA = ShortArray(8192)

            WavWriter(voiceWav, 44100, 2).use { vWriter ->
                WavWriter(accWav, 44100, 2).use { aWriter ->
                    for (blk in 0 until totalBlocks) {
                        if (isCancelled()) throw InterruptedException("Cancelled")
                        val pct = 12 + (68 * blk / totalBlocks)
                        onProgress(pct, "正在分离人声与伴奏 · 第 ${blk + 1} / $totalBlocks 段")

                        val blockStart = blk * chunkSamples
                        val blockValid = min(chunkSamples, totalFrames - blockStart)
                        if (blockValid <= 0) break

                        // Read [blockStart - pad, blockStart + chunkSamples + pad)
                        val readFrom = (blockStart - pad).coerceAtLeast(0)
                        val leadZeros = (readFrom - (blockStart - pad))
                        val readTo = (blockStart + chunkSamples + pad).coerceAtMost(totalFrames)
                        val toRead = readTo - readFrom
                        pcmChunk.fill(0)
                        reader.seekFrame(readFrom.toLong())
                        val tempRead = ShortArray(toRead * 2)
                        val got = reader.readFrames(tempRead, toRead)
                        if (got > 0) {
                            System.arraycopy(tempRead, 0, pcmChunk, leadZeros * 2, got * 2)
                        }

                        // Compute STFT for both channels
                        for (f in 0 until BLOCK_FRAMES) {
                            val center = f * HOP
                            // Left channel
                            for (k in 0 until N_FFT) {
                                re[k] = (pcmChunk[(center + k) * 2] / 32768f) * hannWindow[k]
                                im[k] = 0f
                            }
                            fft(re, im, false)
                            val baseFull = f * HALF_BINS
                            val baseModelL = f * MODEL_BINS
                            for (b in 0 until HALF_BINS) {
                                stftReL[baseFull + b] = re[b]
                                stftImL[baseFull + b] = im[b]
                                if (b < MODEL_BINS) {
                                    magFloat[baseModelL + b] = sqrt(re[b] * re[b] + im[b] * im[b])
                                }
                            }
                            // Right channel
                            for (k in 0 until N_FFT) {
                                re[k] = (pcmChunk[(center + k) * 2 + 1] / 32768f) * hannWindow[k]
                                im[k] = 0f
                            }
                            fft(re, im, false)
                            val baseModelR = BLOCK_FRAMES * MODEL_BINS + f * MODEL_BINS
                            for (b in 0 until HALF_BINS) {
                                stftReR[baseFull + b] = re[b]
                                stftImR[baseFull + b] = im[b]
                                if (b < MODEL_BINS) {
                                    magFloat[baseModelR + b] = sqrt(re[b] * re[b] + im[b] * im[b])
                                }
                            }
                        }

                        // Run ONNX inference for vocals and accompaniment
                        val vOut = runModel(env, vocalSession, vInName, magFloat, fp16Buf, shape)
                        val aOut = runModel(env, accSession, aInName, magFloat, fp16Buf, shape)

                        // Wiener soft-masking + ISTFT overlap-add
                        outVoiceBuf.fill(0f)
                        outAccBuf.fill(0f)
                        normBuf.fill(0f)

                        for (f in 0 until BLOCK_FRAMES) {
                            val center = f * HOP
                            val baseFull = f * HALF_BINS
                            val baseModelL = f * MODEL_BINS
                            val baseModelR = BLOCK_FRAMES * MODEL_BINS + f * MODEL_BINS

                            // Synthesize Left & Right for Vocals
                            synthChannel(stftReL, stftImL, vOut, aOut, baseFull, baseModelL, true, re, im)
                            for (k in 0 until N_FFT) {
                                outVoiceBuf[(center + k) * 2] += re[k] * hannWindow[k]
                                normBuf[center + k] += hannWindow[k] * hannWindow[k]
                            }
                            synthChannel(stftReR, stftImR, vOut, aOut, baseFull, baseModelR, true, re, im)
                            for (k in 0 until N_FFT) {
                                outVoiceBuf[(center + k) * 2 + 1] += re[k] * hannWindow[k]
                            }

                            // Synthesize Left & Right for Accompaniment
                            synthChannel(stftReL, stftImL, vOut, aOut, baseFull, baseModelL, false, re, im)
                            for (k in 0 until N_FFT) {
                                outAccBuf[(center + k) * 2] += re[k] * hannWindow[k]
                            }
                            synthChannel(stftReR, stftImR, vOut, aOut, baseFull, baseModelR, false, re, im)
                            for (k in 0 until N_FFT) {
                                outAccBuf[(center + k) * 2 + 1] += re[k] * hannWindow[k]
                            }
                        }

                        // Normalize and write valid region [pad .. pad + blockValid)
                        var written = 0
                        while (written < blockValid) {
                            val batch = min(blockValid - written, outShortsV.size / 2)
                            for (i in 0 until batch) {
                                val idx = pad + written + i
                                val w = if (normBuf[idx] > 1e-6f) 1f / normBuf[idx] else 1f
                                outShortsV[i * 2] = (outVoiceBuf[idx * 2] * w * 32767f).toInt().coerceIn(-32768, 32767).toShort()
                                outShortsV[i * 2 + 1] = (outVoiceBuf[idx * 2 + 1] * w * 32767f).toInt().coerceIn(-32768, 32767).toShort()
                                outShortsA[i * 2] = (outAccBuf[idx * 2] * w * 32767f).toInt().coerceIn(-32768, 32767).toShort()
                                outShortsA[i * 2 + 1] = (outAccBuf[idx * 2 + 1] * w * 32767f).toInt().coerceIn(-32768, 32767).toShort()
                            }
                            vWriter.writeShorts(outShortsV, batch * 2)
                            aWriter.writeShorts(outShortsA, batch * 2)
                            written += batch
                        }
                    }
                }
            }
        }
    }

    private fun synthChannel(
        stftRe: FloatArray,
        stftIm: FloatArray,
        vOut: FloatArray,
        aOut: FloatArray,
        baseFull: Int,
        baseModel: Int,
        isVocal: Boolean,
        re: FloatArray,
        im: FloatArray
    ) {
        re.fill(0f)
        im.fill(0f)
        for (b in 0 until HALF_BINS) {
            val mask = if (b < MODEL_BINS) {
                val vm = vOut[baseModel + b]
                val am = aOut[baseModel + b]
                val v2 = vm * vm
                val a2 = am * am
                val denom = v2 + a2 + 1e-10f
                if (isVocal) (v2 + 0.5e-10f) / denom else (a2 + 0.5e-10f) / denom
            } else {
                if (isVocal) 0f else 1f
            }
            val r = stftRe[baseFull + b] * mask
            val imVal = stftIm[baseFull + b] * mask
            re[b] = r
            im[b] = imVal
            if (b in 1 until N_FFT / 2) {
                re[N_FFT - b] = r
                im[N_FFT - b] = -imVal
            }
        }
        fft(re, im, true)
    }

    private fun runModel(
        env: OrtEnvironment,
        session: OrtSession,
        inName: String,
        magFloat: FloatArray,
        fp16Buf: ByteBuffer?,
        shape: LongArray
    ): FloatArray {
        val tensor = if (fp16Buf != null) {
            fp16Buf.clear()
            val sb = fp16Buf.asShortBuffer()
            for (i in magFloat.indices) sb.put(i, floatToHalf(magFloat[i]))
            fp16Buf.position(0)
            fp16Buf.limit(magFloat.size * 2)
            OnnxTensor.createTensor(env, fp16Buf, shape, OnnxJavaType.FLOAT16)
        } else {
            OnnxTensor.createTensor(env, FloatBuffer.wrap(magFloat), shape)
        }
        tensor.use { input ->
            session.run(mapOf(inName to input)).use { result ->
                val outTensor = result[0] as OnnxTensor
                val info = outTensor.info
                val count = magFloat.size
                val out = FloatArray(count)
                if (info.type == OnnxJavaType.FLOAT16) {
                    val sb = outTensor.shortBuffer
                    for (i in 0 until min(count, sb.remaining())) {
                        out[i] = halfToFloat(sb.get())
                    }
                } else {
                    val fb = outTensor.floatBuffer
                    fb.get(out, 0, min(count, fb.remaining()))
                }
                return out
            }
        }
    }

    // Fast IEEE-754 float32 <-> float16 conversion
    fun floatToHalf(f: Float): Short {
        val bits = java.lang.Float.floatToRawIntBits(f)
        val sign = (bits ushr 16) and 0x8000
        var valBits = (bits and 0x7FFFFFFF) + 0x1000
        if (valBits >= 0x47800000) {
            return if ((bits and 0x7FFFFFFF) >= 0x47800000) {
                if (valBits < 0x7F800000) (sign or 0x7C00).toShort()
                else (sign or 0x7C00 or ((bits and 0x007FFFFF) ushr 13)).toShort()
            } else (sign or 0x7BFF).toShort()
        }
        if (valBits >= 0x38800000) {
            return (sign or ((valBits - 0x38000000) ushr 13)).toShort()
        }
        if (valBits < 0x33000000) return sign.toShort()
        valBits = (bits and 0x7FFFFFFF) ushr 23
        return (sign or (((bits and 0x007FFFFF) or 0x00800000) + (0x800000 ushr (valBits - 102)) ushr (126 - valBits))).toShort()
    }

    fun halfToFloat(h: Short): Float {
        val bits = h.toInt() and 0xFFFF
        val sign = (bits and 0x8000) shl 16
        val exp = (bits ushr 10) and 0x1F
        val mant = bits and 0x03FF
        val out = when (exp) {
            0 -> {
                if (mant == 0) sign
                else {
                    var m = mant
                    var e = -14
                    while ((m and 0x0400) == 0) {
                        m = m shl 1
                        e--
                    }
                    m = m and 0x03FF
                    sign or ((e + 127) shl 23) or (m shl 13)
                }
            }
            31 -> sign or 0x7F800000 or (mant shl 13)
            else -> sign or ((exp - 15 + 127) shl 23) or (mant shl 13)
        }
        return java.lang.Float.intBitsToFloat(out)
    }
}
