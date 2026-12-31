package com.vocaltrace.android.engine

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.floor
import kotlin.math.min

class WavWriter(
    private val file: File,
    val sampleRate: Int = 44100,
    val channels: Int = 2
) : AutoCloseable {
    private val out = BufferedOutputStream(FileOutputStream(file), 65536)
    private val byteBuf = ByteArray(16384)
    var dataBytes: Long = 0
        private set

    init {
        out.write(ByteArray(44))
    }

    fun writeShorts(samples: ShortArray, count: Int) {
        var offset = 0
        while (offset < count) {
            val batch = min(count - offset, byteBuf.size / 2)
            var bi = 0
            for (i in 0 until batch) {
                val s = samples[offset + i].toInt()
                byteBuf[bi++] = (s and 0xFF).toByte()
                byteBuf[bi++] = ((s ushr 8) and 0xFF).toByte()
            }
            out.write(byteBuf, 0, batch * 2)
            dataBytes += batch * 2L
            offset += batch
        }
    }

    override fun close() {
        out.flush()
        out.close()
        RandomAccessFile(file, "rw").use { raf ->
            val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
            header.put("RIFF".toByteArray(Charsets.US_ASCII))
            header.putInt((36L + dataBytes).coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
            header.put("WAVE".toByteArray(Charsets.US_ASCII))
            header.put("fmt ".toByteArray(Charsets.US_ASCII))
            header.putInt(16)
            header.putShort(1)
            header.putShort(channels.toShort())
            header.putInt(sampleRate)
            header.putInt(sampleRate * channels * 2)
            header.putShort((channels * 2).toShort())
            header.putShort(16)
            header.put("data".toByteArray(Charsets.US_ASCII))
            header.putInt(dataBytes.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
            raf.seek(0)
            raf.write(header.array())
        }
    }
}

class WavReader(private val file: File) : AutoCloseable {
    private val raf = RandomAccessFile(file, "r")
    val sampleRate: Int
    val channels: Int
    val bitsPerSample: Int
    val dataOffset: Long
    val dataBytes: Long
    val blockAlign: Int
    val totalFrames: Long
    val durationSeconds: Double
    private val rawBuf = ByteArray(16384)

    init {
        val header = ByteArray(12)
        raf.readFully(header)
        if (String(header, 0, 4, Charsets.US_ASCII) != "RIFF" ||
            String(header, 8, 4, Charsets.US_ASCII) != "WAVE"
        ) {
            raf.close()
            throw IOException("不是有效的 WAV 文件")
        }
        var sr = 44100
        var ch = 2
        var bps = 16
        var dOff = 44L
        var dLen = 0L
        val chunkHead = ByteArray(8)
        while (raf.filePointer + 8 <= raf.length()) {
            raf.readFully(chunkHead)
            val id = String(chunkHead, 0, 4, Charsets.US_ASCII)
            val size = ByteBuffer.wrap(chunkHead, 4, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL
            if (id == "fmt ") {
                val fmt = ByteArray(size.toInt().coerceAtMost(64))
                raf.readFully(fmt)
                val bb = ByteBuffer.wrap(fmt).order(ByteOrder.LITTLE_ENDIAN)
                bb.short
                ch = bb.short.toInt() and 0xFFFF
                sr = bb.int
                bb.int
                bb.short
                bps = bb.short.toInt() and 0xFFFF
                if (size > fmt.size) raf.seek(raf.filePointer + (size - fmt.size))
            } else if (id == "data") {
                dOff = raf.filePointer
                dLen = min(size, raf.length() - dOff)
                break
            } else {
                raf.seek(raf.filePointer + size + (size and 1L))
            }
        }
        sampleRate = sr
        channels = ch
        bitsPerSample = bps
        dataOffset = dOff
        dataBytes = dLen
        blockAlign = channels * (bitsPerSample / 8)
        totalFrames = if (blockAlign > 0) dataBytes / blockAlign else 0L
        durationSeconds = if (sampleRate > 0) totalFrames.toDouble() / sampleRate else 0.0
        raf.seek(dataOffset)
    }

    fun seekFrame(frame: Long) {
        val clamped = frame.coerceIn(0L, totalFrames)
        raf.seek(dataOffset + clamped * blockAlign)
    }

    fun readFrames(dest: ShortArray, maxFrames: Int): Int {
        val remainBytes = (dataOffset + dataBytes) - raf.filePointer
        if (remainBytes <= 0) return 0
        val bytesWanted = min(remainBytes, (maxFrames * blockAlign).toLong()).toInt()
        var totalRead = 0
        var shortIdx = 0
        while (totalRead < bytesWanted) {
            val step = min(bytesWanted - totalRead, rawBuf.size - (rawBuf.size % blockAlign))
            val n = raf.read(rawBuf, 0, step)
            if (n <= 0) break
            val aligned = n - (n % 2)
            var i = 0
            while (i < aligned) {
                dest[shortIdx++] = ((rawBuf[i].toInt() and 0xFF) or (rawBuf[i + 1].toInt() shl 8)).toShort()
                i += 2
            }
            totalRead += n
        }
        return shortIdx / channels
    }

    override fun close() = raf.close()
}

object AudioDecoder {
    const val TARGET_RATE = 44100

    /**
     * Checks file magic header/footer for known encrypted streaming DRM formats
     * so users get an actionable Chinese diagnostic instead of a cryptic MediaExtractor error.
     */
    fun checkNotEncryptedDrm(context: Context, uri: Uri) {
        val head = ByteArray(64)
        var headLen = 0
        val tail = ByteArray(64)
        var tailLen = 0
        try {
            context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
                val len = afd.length
                afd.createInputStream().use { inp ->
                    headLen = inp.read(head, 0, head.size)
                }
                if (len >= 64) {
                    context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                        java.io.FileInputStream(pfd.fileDescriptor).channel.use { ch ->
                            ch.position(len - 64)
                            val bb = ByteBuffer.wrap(tail)
                            while (bb.hasRemaining()) {
                                val r = ch.read(bb)
                                if (r <= 0) break
                            }
                            tailLen = bb.position()
                        }
                    }
                }
            }
        } catch (_: Exception) {
            return
        }

        if (headLen >= 8 && String(head, 0, 8, Charsets.US_ASCII) == "CTENFDAM") {
            throw IOException("该文件是网易云音乐加密格式（.ncm），请先转换为未加密的标准音频。")
        }
        if (tailLen >= 4 && String(tail, tailLen - 4, 4, Charsets.US_ASCII) == "STag") {
            throw IOException("该文件是 QQ 音乐加密格式（如 .mflac0 / .qmc），仅改后缀名无法还原为标准 FLAC，请导入未加密音频。")
        }
        if (tailLen >= 8 && String(tail, tailLen - 8, 7, Charsets.US_ASCII) == "musicex") {
            throw IOException("该文件是 QQ 音乐加密格式（mflac/mgg），请先转换为未加密的标准音频。")
        }
        if (headLen >= 4) {
            val b0 = head[0].toInt() and 0xFF
            val b1 = head[1].toInt() and 0xFF
            val b2 = head[2].toInt() and 0xFF
            val b3 = head[3].toInt() and 0xFF
            if ((b0 == 0x7C && b1 == 0xD5 && b2 == 0x32 && b3 == 0xEB) ||
                (b0 == 0x05 && b1 == 0x28 && b2 == 0xBC && b3 == 0x96)
            ) {
                throw IOException("该文件是酷狗音乐加密格式（.kgm / .vpr），请先转换为未加密的标准音频。")
            }
        }
        if (headLen >= 12 && String(head, 0, 12, Charsets.US_ASCII) == "YEELION-KUWO") {
            throw IOException("该文件是酷我音乐加密格式（.kwm），请先转换为未加密的标准音频。")
        }
    }

    /**
     * Decodes any Android-supported audio URI (MP3, WAV, 16/24/32-bit Hi-Res FLAC, M4A, OGG)
     * into a canonical 44.1 kHz 16-bit stereo PCM WAV file.
     */
    fun decodeToWav(
        context: Context,
        uri: Uri,
        destWav: File,
        isCancelled: () -> Boolean,
        onProgress: (Int) -> Unit
    ) {
        checkNotEncryptedDrm(context, uri)
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(context, uri, null)
            var trackIndex = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: ""
                if (mime.startsWith("audio/")) {
                    trackIndex = i
                    format = f
                    break
                }
            }
            if (trackIndex < 0 || format == null) {
                throw IOException("文件中不包含可解码的音频轨道。")
            }
            extractor.selectTrack(trackIndex)
            val mime = format.getString(MediaFormat.KEY_MIME)!!
            val durationUs = if (format.containsKey(MediaFormat.KEY_DURATION)) {
                format.getLong(MediaFormat.KEY_DURATION)
            } else 0L

            val codec = MediaCodec.createDecoderByType(mime)
            try {
                codec.configure(format, null, null, 0)
                codec.start()

                var srcRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                var srcChannels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                var pcmEncoding = readPcmEncoding(format)
                val info = MediaCodec.BufferInfo()
                var inputDone = false
                var outputDone = false
                var lastPct = -1

                var resamplePhase = 0.0
                var prevL = 0f
                var prevR = 0f
                var hasPrev = false
                var outShorts = ShortArray(8192)
                var tmpFloats = FloatArray(8192)

                WavWriter(destWav, TARGET_RATE, 2).use { writer ->
                    while (!outputDone) {
                        if (isCancelled()) throw InterruptedException("Cancelled")
                        if (!inputDone) {
                            val inIdx = codec.dequeueInputBuffer(10_000)
                            if (inIdx >= 0) {
                                val inBuf = codec.getInputBuffer(inIdx)!!
                                val sampleSize = extractor.readSampleData(inBuf, 0)
                                if (sampleSize < 0) {
                                    codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                    inputDone = true
                                } else {
                                    val pts = extractor.sampleTime
                                    codec.queueInputBuffer(inIdx, 0, sampleSize, pts, 0)
                                    extractor.advance()
                                    if (durationUs > 0) {
                                        val pct = ((pts * 10L) / durationUs).toInt().coerceIn(0, 10)
                                        if (pct != lastPct) {
                                            lastPct = pct
                                            onProgress(pct)
                                        }
                                    }
                                }
                            }
                        }

                        val outIdx = codec.dequeueOutputBuffer(info, 10_000)
                        when {
                            outIdx >= 0 -> {
                                val outBuf = codec.getOutputBuffer(outIdx)!!
                                if (info.size > 0) {
                                    outBuf.position(info.offset)
                                    outBuf.limit(info.offset + info.size)
                                    outBuf.order(ByteOrder.LITTLE_ENDIAN)

                                    if (pcmEncoding == AudioFormat.ENCODING_PCM_16BIT && srcRate == TARGET_RATE && srcChannels == 2) {
                                        val sBuf = outBuf.asShortBuffer()
                                        val sampleCount = sBuf.remaining()
                                        if (outShorts.size < sampleCount) outShorts = ShortArray(sampleCount)
                                        sBuf.get(outShorts, 0, sampleCount)
                                        writer.writeShorts(outShorts, sampleCount)
                                    } else {
                                        val sampleCount = decodeBufferToFloats(outBuf, info.size, pcmEncoding) { needed ->
                                            if (tmpFloats.size < needed) tmpFloats = FloatArray(needed)
                                            tmpFloats
                                        }
                                        val frameCount = sampleCount / srcChannels
                                        if (frameCount > 0) {
                                            val step = srcRate.toDouble() / TARGET_RATE.toDouble()
                                            val estOut = ((frameCount / step) + 8).toInt() * 2
                                            if (outShorts.size < estOut) outShorts = ShortArray(estOut)
                                            var oi = 0
                                            while (resamplePhase < frameCount) {
                                                val idx = floor(resamplePhase).toInt()
                                                val frac = (resamplePhase - idx).toFloat()
                                                val curL = if (srcChannels == 1) tmpFloats[idx] else tmpFloats[idx * srcChannels]
                                                val curR = if (srcChannels == 1) curL else tmpFloats[idx * srcChannels + 1]
                                                val nextL: Float
                                                val nextR: Float
                                                if (idx + 1 < frameCount) {
                                                    nextL = if (srcChannels == 1) tmpFloats[idx + 1] else tmpFloats[(idx + 1) * srcChannels]
                                                    nextR = if (srcChannels == 1) nextL else tmpFloats[(idx + 1) * srcChannels + 1]
                                                } else {
                                                    nextL = curL; nextR = curR
                                                }
                                                val l = if (idx < 0 && hasPrev) prevL + (curL - prevL) * (frac + 1f) else curL + (nextL - curL) * frac
                                                val r = if (idx < 0 && hasPrev) prevR + (curR - prevR) * (frac + 1f) else curR + (nextR - curR) * frac
                                                if (oi + 2 > outShorts.size) outShorts = outShorts.copyOf(outShorts.size * 2)
                                                outShorts[oi++] = (l * 32767f).toInt().coerceIn(-32768, 32767).toShort()
                                                outShorts[oi++] = (r * 32767f).toInt().coerceIn(-32768, 32767).toShort()
                                                resamplePhase += step
                                            }
                                            prevL = if (srcChannels == 1) tmpFloats[frameCount - 1] else tmpFloats[(frameCount - 1) * srcChannels]
                                            prevR = if (srcChannels == 1) prevL else tmpFloats[(frameCount - 1) * srcChannels + 1]
                                            hasPrev = true
                                            resamplePhase -= frameCount
                                            if (oi > 0) writer.writeShorts(outShorts, oi)
                                        }
                                    }
                                }
                                codec.releaseOutputBuffer(outIdx, false)
                                if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                    outputDone = true
                                }
                            }
                            outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                                val newFmt = codec.outputFormat
                                if (newFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                                    srcRate = newFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                                }
                                if (newFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                                    srcChannels = newFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                                }
                                pcmEncoding = readPcmEncoding(newFmt)
                            }
                        }
                    }
                    if (writer.dataBytes == 0L) throw IOException("解码后音频为空。")
                }
            } finally {
                try { codec.stop() } catch (_: Exception) {}
                codec.release()
            }
        } finally {
            extractor.release()
        }
    }

    private fun readPcmEncoding(format: MediaFormat): Int {
        return if (format.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
            format.getInteger(MediaFormat.KEY_PCM_ENCODING)
        } else {
            AudioFormat.ENCODING_PCM_16BIT
        }
    }

    private fun decodeBufferToFloats(
        buf: ByteBuffer,
        byteSize: Int,
        pcmEncoding: Int,
        ensureArray: (Int) -> FloatArray
    ): Int {
        if (pcmEncoding == AudioFormat.ENCODING_PCM_FLOAT) {
            val count = byteSize / 4
            val dst = ensureArray(count)
            val fb = buf.asFloatBuffer()
            for (i in 0 until count) dst[i] = fb.get(i).coerceIn(-1f, 1f)
            return count
        }
        if (Build.VERSION.SDK_INT >= 31 && pcmEncoding == AudioFormat.ENCODING_PCM_24BIT_PACKED) {
            val count = byteSize / 3
            val dst = ensureArray(count)
            val pos = buf.position()
            for (i in 0 until count) {
                val p = pos + i * 3
                val v = ((buf.get(p).toInt() and 0xFF) shl 8) or
                    ((buf.get(p + 1).toInt() and 0xFF) shl 16) or
                    ((buf.get(p + 2).toInt() and 0xFF) shl 24)
                dst[i] = ((v shr 8) / 8388608f).coerceIn(-1f, 1f)
            }
            return count
        }
        if (Build.VERSION.SDK_INT >= 31 && pcmEncoding == AudioFormat.ENCODING_PCM_32BIT) {
            val count = byteSize / 4
            val dst = ensureArray(count)
            val ib = buf.asIntBuffer()
            for (i in 0 until count) dst[i] = (ib.get(i) / 2147483648f).coerceIn(-1f, 1f)
            return count
        }
        val count = byteSize / 2
        val dst = ensureArray(count)
        val sb = buf.asShortBuffer()
        for (i in 0 until count) dst[i] = sb.get(i) / 32768f
        return count
    }
}
