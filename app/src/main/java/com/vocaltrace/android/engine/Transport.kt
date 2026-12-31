package com.vocaltrace.android.engine

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTimestamp
import android.media.AudioTrack
import java.io.File
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Pure Kotlin stereo WSOLA time-stretcher + linear resampler for real-time
 * independent speed (0.5x..1.5x) and semitone pitch shift (-6..+6).
 */
class TimePitchProcessor(
    private val readSource: (FloatArray, Int, Int) -> Int,
    speed: Double,
    semitones: Int,
    private val channels: Int = 2
) {
    private val frameSize = 1024
    private val hopOut = 512
    private val searchRadius = 256
    private val pitchRatio = 2.0.pow(semitones.coerceIn(-12, 12) / 12.0)
    private val hopInExact = hopOut / (pitchRatio / speed.coerceIn(0.5, 1.5))

    private val hann = FloatArray(frameSize) { i ->
        (0.5 * (1.0 - cos(2.0 * PI * i / (frameSize - 1)))).toFloat()
    }
    private val inputRing = FloatArray((frameSize + searchRadius * 2 + 4096) * channels)
    private var inputCount = 0
    private var sourceEnded = false

    private val overlapBuf = FloatArray(frameSize * channels)
    private val prevTail = FloatArray(hopOut * channels)
    private val stretchBuf = FloatArray((frameSize * 4) * channels)
    private var stretchRead = 0
    private var stretchWrite = 0
    private var inputCursor = 0.0
    private var resamplePos = 0.0
    private var hasPrevFrame = false

    private fun ensureInput(neededFrames: Int) {
        if (sourceEnded || inputCount >= neededFrames) return
        val maxFrames = inputRing.size / channels
        val target = min(maxFrames, max(neededFrames, inputCount + 2048))
        val toRead = (target - inputCount) * channels
        val read = readSource(inputRing, inputCount * channels, toRead)
        if (read <= 0) sourceEnded = true else inputCount += read / channels
    }

    private fun consumeInput(frames: Int) {
        if (frames <= 0) return
        if (frames >= inputCount) {
            inputCount = 0
            return
        }
        val rem = inputCount - frames
        System.arraycopy(inputRing, frames * channels, inputRing, 0, rem * channels)
        inputCount = rem
    }

    private fun correlate(candidatePos: Int): Double {
        var dot = 0.0
        var norm = 1e-9
        var i = 0
        while (i < hopOut) {
            val a = (candidatePos + i) * channels
            val b = i * channels
            val s1 = if (channels == 2) inputRing[a] + inputRing[a + 1] else inputRing[a]
            val s2 = if (channels == 2) prevTail[b] + prevTail[b + 1] else prevTail[b]
            dot += s1 * s2
            norm += s1 * s1
            i += 2
        }
        return dot / sqrt(norm)
    }

    private fun produceStretchHop(): Boolean {
        val idealStart = inputCursor.roundToInt()
        ensureInput(idealStart + searchRadius + frameSize + 2)
        if (inputCount < frameSize) {
            if (!sourceEnded || inputCount == 0) return false
        }

        var bestOffset: Int
        if (hasPrevFrame && inputCount >= idealStart + frameSize) {
            val lo = max(0, idealStart - searchRadius)
            val hi = min(inputCount - frameSize, idealStart + searchRadius)
            var bestScore = Double.NEGATIVE_INFINITY
            bestOffset = idealStart.coerceIn(0, max(0, inputCount - frameSize))
            var pos = lo
            while (pos <= hi) {
                val c = correlate(pos)
                if (c > bestScore) {
                    bestScore = c
                    bestOffset = pos
                }
                pos += 4
            }
            for (p in max(lo, bestOffset - 3)..min(hi, bestOffset + 3)) {
                val c = correlate(p)
                if (c > bestScore) {
                    bestScore = c
                    bestOffset = p
                }
            }
        } else {
            bestOffset = idealStart.coerceIn(0, max(0, inputCount - frameSize))
        }

        val avail = min(frameSize, inputCount - bestOffset)
        if (avail <= 0) return false

        for (i in 0 until avail) {
            val w = hann[i]
            val srcIdx = (bestOffset + i) * channels
            val dstIdx = i * channels
            for (c in 0 until channels) {
                overlapBuf[dstIdx + c] += inputRing[srcIdx + c] * w
            }
        }

        val tailStart = bestOffset + hopOut
        val tailLen = min(hopOut, max(0, inputCount - tailStart))
        prevTail.fill(0f)
        if (tailLen > 0) {
            System.arraycopy(inputRing, tailStart * channels, prevTail, 0, tailLen * channels)
        }
        hasPrevFrame = tailLen >= hopOut / 2

        if (stretchRead > 0) {
            val rem = stretchWrite - stretchRead
            if (rem > 0) System.arraycopy(stretchBuf, stretchRead * channels, stretchBuf, 0, rem * channels)
            stretchWrite = rem
            stretchRead = 0
        }

        val emit = min(hopOut, (stretchBuf.size / channels) - stretchWrite)
        System.arraycopy(overlapBuf, 0, stretchBuf, stretchWrite * channels, emit * channels)
        stretchWrite += emit

        val remainOverlap = frameSize - hopOut
        System.arraycopy(overlapBuf, hopOut * channels, overlapBuf, 0, remainOverlap * channels)
        overlapBuf.fill(0f, remainOverlap * channels, frameSize * channels)

        inputCursor += hopInExact
        val discard = floor(inputCursor).toInt() - searchRadius
        if (discard > 0) {
            consumeInput(discard)
            inputCursor -= discard
        }
        return true
    }

    fun read(buffer: FloatArray, offset: Int, count: Int): Int {
        val framesWanted = count / channels
        var framesOut = 0
        while (framesOut < framesWanted) {
            var idx0 = stretchRead + floor(resamplePos).toInt()
            while (idx0 + 1 >= stretchWrite) {
                if (!produceStretchHop()) return framesOut * channels
                idx0 = stretchRead + floor(resamplePos).toInt()
            }
            val frac = (resamplePos - floor(resamplePos)).toFloat()
            val base0 = idx0 * channels
            val base1 = (idx0 + 1) * channels
            val outBase = offset + framesOut * channels
            for (c in 0 until channels) {
                val v = stretchBuf[base0 + c] + (stretchBuf[base1 + c] - stretchBuf[base0 + c]) * frac
                buffer[outBase + c] = v.coerceIn(-1f, 1f)
            }
            framesOut++
            resamplePos += pitchRatio
            val step = floor(resamplePos).toInt()
            if (step > 0) {
                stretchRead += step
                resamplePos -= step
            }
        }
        return framesOut * channels
    }
}

/**
 * Smooth phase-locked playback clock interpolating between quantized audio-buffer
 * hardware callbacks using monotonic wall time (no freezes, sawtooth, or backward jumps).
 */
class PlaybackClock(private val start: Double, private val speed: Double) {
    private var smoothPos = start
    private var lastWall = 0.0
    private var lastHwFrames = -1L
    private var hwStarted = false

    fun sample(hwFrames: Long, outputFramesPerSecond: Double, wallSeconds: Double): Double {
        val hwPos = start + (hwFrames / outputFramesPerSecond) * speed
        if (!hwStarted) {
            if (hwFrames <= 0L) {
                lastWall = wallSeconds
                return start
            }
            hwStarted = true
            lastHwFrames = hwFrames
            lastWall = wallSeconds
            smoothPos = hwPos
            return smoothPos
        }

        val dt = (wallSeconds - lastWall).coerceIn(0.0, 0.1)
        lastWall = wallSeconds
        val step = dt * speed
        var pred = smoothPos + step
        val scale = max(1.0, speed)

        if (hwFrames != lastHwFrames) {
            lastHwFrames = hwFrames
            val err = hwPos - pred
            if (abs(err) > 0.120 * scale) {
                pred = hwPos // Large jump / device reset: re-lock cleanly
            } else if (abs(err) > 0.012 * scale) {
                pred += (err * 0.10).coerceIn(-step * 0.12, step * 0.12)
            }
        } else {
            val maxAhead = hwPos + 0.095 * scale
            if (pred > maxAhead) pred = max(smoothPos, maxAhead)
        }

        if (pred < smoothPos && smoothPos - pred < 0.120) pred = smoothPos
        smoothPos = pred
        return smoothPos
    }
}

class AudioTransport : AutoCloseable {
    private val lock = Any()
    private var file: File? = null
    private var duration = 0.0
    private var parked = 0.0
    private var speedVal = 1.0
    private var transposeVal = 0

    @Volatile var loopStart: Double? = null
    @Volatile var loopEnd: Double? = null
    val loopActive: Boolean
        get() {
            val a = loopStart ?: return false
            val b = loopEnd ?: return false
            return (b - a) >= 0.25
        }

    private var worker: Worker? = null

    val playing: Boolean get() = synchronized(lock) { worker != null && !worker!!.ended }

    var speed: Double
        get() = synchronized(lock) { speedVal }
        set(value) {
            val clamped = value.coerceIn(0.5, 1.5)
            synchronized(lock) {
                if (abs(clamped - speedVal) < 0.001) return
                val wasPlaying = playing
                pauseLocked()
                speedVal = clamped
                if (wasPlaying && parked < duration) playLocked()
            }
        }

    var transpose: Int
        get() = synchronized(lock) { transposeVal }
        set(value) {
            val clamped = value.coerceIn(-6, 6)
            synchronized(lock) {
                if (clamped == transposeVal) return
                val wasPlaying = playing
                pauseLocked()
                transposeVal = clamped
                if (wasPlaying && parked < duration) playLocked()
            }
        }

    val position: Double
        get() = synchronized(lock) {
            val w = worker ?: return parked
            if (!w.ended) return w.currentPosition().coerceIn(0.0, duration)
            parked = if (w.reachedEof) duration else w.currentPosition().coerceIn(0.0, duration)
            releaseLocked()
            parked
        }

    fun load(audioFile: File, durationSeconds: Double) = synchronized(lock) {
        releaseLocked()
        file = audioFile
        duration = durationSeconds
        parked = 0.0
        clearLoop()
    }

    fun switchSource(audioFile: File) = synchronized(lock) {
        val wasPlaying = playing
        pauseLocked()
        file = audioFile
        if (wasPlaying && parked < duration) playLocked()
    }

    fun seek(seconds: Double) = synchronized(lock) {
        val wasPlaying = playing
        releaseLocked()
        parked = seconds.coerceIn(0.0, duration)
        if (wasPlaying && parked < duration) playLocked()
    }

    fun play() = synchronized(lock) { playLocked() }

    private fun playLocked() {
        val f = file ?: return
        if (worker != null && !worker!!.ended) return
        releaseLocked()
        if (loopActive) {
            val a = loopStart!!
            val b = loopEnd!!
            if (parked < a - 0.05 || parked >= b) parked = a
        } else if (parked >= duration - 0.02) {
            parked = 0.0
        }
        worker = Worker(f, parked, speedVal, transposeVal)
    }

    fun pause() = synchronized(lock) { pauseLocked() }

    private fun pauseLocked() {
        val w = worker ?: return
        parked = w.hardwarePosition().coerceIn(0.0, duration)
        releaseLocked()
    }

    fun clearLoop() {
        loopStart = null
        loopEnd = null
    }

    fun checkLoop(): Boolean {
        if (!playing || !loopActive) return false
        val a = loopStart ?: return false
        val b = loopEnd ?: return false
        if (position >= b) {
            seek(a)
            return true
        }
        return false
    }

    private fun releaseLocked() {
        worker?.stopAndJoin()
        worker = null
    }

    override fun close() = synchronized(lock) {
        releaseLocked()
        file = null
    }

    private class Worker(
        private val file: File,
        private val startSeconds: Double,
        private val speed: Double,
        private val semitones: Int
    ) {
        @Volatile var stopped = false
        @Volatile var ended = false
        @Volatile var reachedEof = false
        @Volatile private var playedFrames = 0L
        @Volatile private var track: AudioTrack? = null
        private val sampleRate = 44100
        private val clock = PlaybackClock(startSeconds, speed)
        private val clockLock = Any()
        private val audioTs = AudioTimestamp()
        private val startNano = System.nanoTime()

        private val thread = Thread({ runLoop() }, "VocalTrace-Audio").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }

        private fun readHardwareFrames(t: AudioTrack): Long {
            return try {
                if (t.getTimestamp(audioTs) && audioTs.framePosition > 0L) {
                    val deltaSec = ((System.nanoTime() - audioTs.nanoTime) / 1e9).coerceIn(0.0, 0.08)
                    audioTs.framePosition + (deltaSec * sampleRate).toLong()
                } else {
                    t.playbackHeadPosition.toLong() and 0xFFFFFFFFL
                }
            } catch (_: Exception) {
                t.playbackHeadPosition.toLong() and 0xFFFFFFFFL
            }
        }

        fun hardwarePosition(): Double {
            val t = track
            val head = if (t != null && t.playState == AudioTrack.PLAYSTATE_PLAYING) {
                readHardwareFrames(t)
            } else {
                playedFrames
            }
            return startSeconds + (head.toDouble() / sampleRate) * speed
        }

        fun currentPosition(): Double {
            val t = track
            if (t == null || t.playState != AudioTrack.PLAYSTATE_PLAYING) {
                return startSeconds + (playedFrames.toDouble() / sampleRate) * speed
            }
            val hwFrames = readHardwareFrames(t)
            val wallSec = (System.nanoTime() - startNano) / 1e9
            return synchronized(clockLock) {
                clock.sample(hwFrames, sampleRate.toDouble(), wallSec)
            }
        }

        private fun runLoop() {
            val minBuf = AudioTrack.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_OUT_STEREO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(8192)
            val audioTrack = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                        .build()
                )
                .setBufferSizeInBytes(minBuf * 2)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            track = audioTrack
            try {
                WavReader(file).use { reader ->
                    val startFrame = (startSeconds * reader.sampleRate).toLong().coerceIn(0L, reader.totalFrames)
                    reader.seekFrame(startFrame)
                    audioTrack.play()

                    val bypass = abs(speed - 1.0) < 0.001 && semitones == 0
                    val shortBuf = ShortArray(2048 * 2)
                    if (bypass) {
                        while (!stopped) {
                            val frames = reader.readFrames(shortBuf, 2048)
                            if (frames <= 0) {
                                reachedEof = true
                                break
                            }
                            val written = audioTrack.write(shortBuf, 0, frames * 2)
                            if (written > 0) playedFrames += written / 2
                        }
                    } else {
                        val srcShort = ShortArray(4096 * 2)
                        val processor = TimePitchProcessor(
                            readSource = { dst, off, count ->
                                val wantFrames = min(count / 2, 4096)
                                val got = reader.readFrames(srcShort, wantFrames)
                                if (got <= 0) 0 else {
                                    for (i in 0 until got * 2) dst[off + i] = srcShort[i] / 32768f
                                    got * 2
                                }
                            },
                            speed = speed,
                            semitones = semitones,
                            channels = 2
                        )
                        val floatBuf = FloatArray(2048 * 2)
                        while (!stopped) {
                            val samples = processor.read(floatBuf, 0, floatBuf.size)
                            if (samples <= 0) {
                                reachedEof = true
                                break
                            }
                            for (i in 0 until samples) {
                                shortBuf[i] = (floatBuf[i] * 32767f).toInt().coerceIn(-32768, 32767).toShort()
                            }
                            val written = audioTrack.write(shortBuf, 0, samples)
                            if (written > 0) playedFrames += written / 2
                        }
                    }
                }
            } catch (_: Exception) {
            } finally {
                try { audioTrack.pause(); audioTrack.flush(); audioTrack.stop() } catch (_: Exception) {}
                try { audioTrack.release() } catch (_: Exception) {}
                track = null
                ended = true
            }
        }

        fun stopAndJoin() {
            stopped = true
            try { track?.pause(); track?.flush() } catch (_: Exception) {}
            try { thread.join(600) } catch (_: InterruptedException) {}
        }
    }
}
