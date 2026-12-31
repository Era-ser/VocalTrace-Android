package com.vocaltrace.android

import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.vocaltrace.android.engine.AudioDecoder
import com.vocaltrace.android.engine.MdxBackend
import com.vocaltrace.android.engine.MdxSeparator
import com.vocaltrace.android.engine.NeuralPitch
import com.vocaltrace.android.engine.SongAnalysis
import com.vocaltrace.android.engine.WavReader
import com.vocaltrace.android.engine.WavWriter
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.min

@RunWith(AndroidJUnit4::class)
class Dimensity9500BenchmarkTest {
    private val tag = "VT_BENCH"

    private fun readMono(file: File): FloatArray {
        WavReader(file).use { r ->
            val frames = r.totalFrames.toInt()
            val ch = r.channels
            val out = FloatArray(frames)
            val buf = ShortArray(8192 * ch)
            var pos = 0
            while (pos < frames) {
                val got = r.readFrames(buf, min(8192, frames - pos))
                if (got <= 0) break
                for (i in 0 until got) {
                    var sum = 0.0
                    for (c in 0 until ch) sum += buf[i * ch + c] / 32768.0
                    out[pos++] = (sum / ch).toFloat()
                }
            }
            return out
        }
    }

    private fun parity(est: FloatArray, ref: FloatArray): Pair<Double, Double> {
        val n = min(est.size, ref.size)
        var rPow = 0.0
        var ePow = 0.0
        var maxDiff = 0.0
        for (i in 0 until n) {
            val r = ref[i].toDouble()
            val d = est[i].toDouble() - r
            rPow += r * r
            ePow += d * d
            val ad = abs(d)
            if (ad > maxDiff) maxDiff = ad
        }
        val sdr = 10.0 * log10((rPow + 1e-12) / (ePow + 1e-12))
        return sdr to maxDiff
    }

    private fun repeatWav(src: File, dst: File, times: Int) {
        WavReader(src).use { r ->
            WavWriter(dst, r.sampleRate, r.channels).use { w ->
                val buf = ShortArray(8192 * r.channels)
                for (k in 0 until times) {
                    r.seekFrame(0)
                    while (true) {
                        val got = r.readFrames(buf, 8192)
                        if (got <= 0) break
                        w.writeShorts(buf, got * r.channels)
                    }
                }
            }
        }
    }

    @Test
    fun benchmarkMdxAndEndToEndOnDevice() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val appCtx = inst.targetContext
        val testCtx = inst.context
        val work = File(appCtx.cacheDir, "d9500_bench").apply { mkdirs() }
        try {
            val soc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.SOC_MODEL else Build.HARDWARE
            val features = try {
                File("/proc/cpuinfo").readLines().firstOrNull { it.startsWith("Features") } ?: ""
            } catch (_: Exception) { "" }
            Log.i(tag, "DEVICE model=${Build.MODEL} soc=$soc sdk=${Build.VERSION.SDK_INT} cores=${Runtime.getRuntime().availableProcessors()} features=$features")

            val mp3 = File(work, "audio_example.mp3")
            testCtx.assets.open("audio_example.mp3").use { inp ->
                FileOutputStream(mp3).use { out -> inp.copyTo(out) }
            }
            val mix10 = File(work, "mix10.wav")
            val tDec0 = System.nanoTime()
            AudioDecoder.decodeToWav(appCtx, Uri.fromFile(mp3), mix10, { false }) {}
            val decMs = (System.nanoTime() - tDec0) / 1e6
            Log.i(tag, String.format("DECODE 10.9s mp3: %.0f ms", decMs))

            val mix43 = File(work, "mix43.wav")
            repeatWav(mix10, mix43, 4)

            val refV = File(work, "ref_cpu_v.wav")
            val refA = File(work, "ref_cpu_a.wav")
            val configs = listOf(
                Triple(MdxBackend.CPU, 6, "CPU-6t"),
                Triple(MdxBackend.CPU, 8, "CPU-8t"),
                Triple(MdxBackend.XNNPACK, 4, "XNNPACK-4t"),
                Triple(MdxBackend.XNNPACK, 6, "XNNPACK-6t"),
                Triple(MdxBackend.XNNPACK, 8, "XNNPACK-8t"),
                Triple(MdxBackend.NNAPI_FP16, 6, "NNAPI_FP16")
            )

            var refMono: FloatArray? = null
            for ((backend, threads, label) in configs) {
                try {
                    val vOut = if (label == "CPU-6t") refV else File(work, "${label}_v.wav")
                    val aOut = if (label == "CPU-6t") refA else File(work, "${label}_a.wav")
                    MdxSeparator.clearCache()
                    // Warm up session load + 1st run
                    val t0 = System.nanoTime()
                    MdxSeparator.separate(appCtx, mix10, vOut, aOut, { false }, { _, _ -> }, 1.0f, backend, threads)
                    val cold10 = (System.nanoTime() - t0) / 1e9
                    val actual = MdxSeparator.lastBackendLabel

                    val t1 = System.nanoTime()
                    MdxSeparator.separate(appCtx, mix10, vOut, aOut, { false }, { _, _ -> }, 1.0f, backend, threads)
                    val warm10 = (System.nanoTime() - t1) / 1e9

                    val curMono = readMono(vOut)
                    if (refMono == null && label == "CPU-6t") refMono = curMono
                    val parStr = if (refMono != null && label != "CPU-6t") {
                        val (sdr, md) = parity(curMono, refMono!!)
                        String.format("vsCPU_SDR=%.2fdB maxDiff=%.2e", sdr, md)
                    } else "REF"

                    var warm43 = -1.0
                    if (actual != "CPU" || label == "CPU-6t" || label == "CPU-8t") {
                        val t2 = System.nanoTime()
                        MdxSeparator.separate(appCtx, mix43, vOut, aOut, { false }, { _, _ -> }, 1.0f, backend, threads)
                        warm43 = (System.nanoTime() - t2) / 1e9
                    }
                    Log.i(tag, String.format(
                        "MDX %-12s actual=%-8s 10.9s_cold=%.2fs 10.9s_warm=%.2fs 43.7s=%.2fs (%.3fx RTF) %s",
                        label, actual, cold10, warm10, warm43, if (warm43 > 0) warm43 / 43.73 else -1.0, parStr
                    ))
                } catch (e: Throwable) {
                    Log.w(tag, "MDX $label FAILED: ${e.message}")
                }
            }

            // Full End-to-End SongAnalysis.run with AUTO backend (warm cache cleared for target file)
            SongAnalysis.clearCache(appCtx)
            val tE2e0 = System.nanoTime()
            var tSepDone = 0.0
            val song = SongAnalysis.run(
                context = appCtx,
                uri = Uri.fromFile(mp3),
                separate = true,
                isCancelled = { false },
                onProgress = { pct, stage ->
                    if (pct >= 79 && tSepDone == 0.0) tSepDone = (System.nanoTime() - tE2e0) / 1e9
                    if (pct == 9 || pct == 79 || pct == 100) Log.i(tag, "E2E $pct% $stage")
                }
            )
            val tE2e = (System.nanoTime() - tE2e0) / 1e9
            Log.i(tag, String.format(
                "E2E 10.9s: total=%.2fs (sep=%.2fs post=%.2fs) engine=%s sepBackend=%s notes=%d chords=%d bpm=%.1f",
                tE2e, tSepDone, tE2e - tSepDone,
                NeuralPitch.engineName(appCtx), MdxSeparator.lastBackendLabel,
                song.map.notes.size, song.chords.segments.count { !it.isRest }, song.rhythm.bpm
            ))
            assertTrue("Expected neural pitch active", song.map.neural)
            assertTrue("Expected melody notes > 0", song.map.notes.isNotEmpty())
            assertTrue("Expected chords > 0", song.chords.segments.any { !it.isRest })
        } finally {
            MdxSeparator.clearCache()
            work.deleteRecursively()
        }
    }
}
