package com.vocaltrace.android.engine

import java.io.ByteArrayOutputStream
import java.io.OutputStream
import kotlin.math.max
import kotlin.math.roundToLong

object MidiExporter {
    private const val TICKS_PER_QUARTER = 480
    private const val TICKS_PER_SECOND = 960.0 // 120 BPM

    fun write(map: PitchMap, out: OutputStream, lyrics: LyricTrack? = null) {
        val trackBytes = buildVocalTrack(map, 0, lyrics)
        out.write("MThd".toByteArray(Charsets.US_ASCII))
        writeIntBE(out, 6)
        writeShortBE(out, 0) // format 0
        writeShortBE(out, 1) // 1 track
        writeShortBE(out, TICKS_PER_QUARTER)
        out.write("MTrk".toByteArray(Charsets.US_ASCII))
        writeIntBE(out, trackBytes.size)
        out.write(trackBytes)
        out.flush()
    }

    fun writeWithChords(map: PitchMap, chords: ChordMap?, transpose: Int, out: OutputStream, lyrics: LyricTrack? = null) {
        if (chords == null || chords.segments.isEmpty()) {
            write(map, out, lyrics)
            return
        }
        val vocalBytes = buildVocalTrack(map, transpose, lyrics)
        val guitarBytes = buildGuitarTrack(chords, transpose)

        out.write("MThd".toByteArray(Charsets.US_ASCII))
        writeIntBE(out, 6)
        writeShortBE(out, 1) // format 1 (multi-track)
        writeShortBE(out, 2) // 2 tracks
        writeShortBE(out, TICKS_PER_QUARTER)

        out.write("MTrk".toByteArray(Charsets.US_ASCII))
        writeIntBE(out, vocalBytes.size)
        out.write(vocalBytes)

        out.write("MTrk".toByteArray(Charsets.US_ASCII))
        writeIntBE(out, guitarBytes.size)
        out.write(guitarBytes)
        out.flush()
    }

    private fun buildVocalTrack(map: PitchMap, transpose: Int, lyrics: LyricTrack? = null): ByteArray {
        val track = ByteArrayOutputStream()
        writeVarLen(track, 0)
        track.write(byteArrayOf(0xFF.toByte(), 0x51, 0x03, 0x07, 0xA1.toByte(), 0x20))

        data class Ev(val tick: Long, val kind: Int, val midi: Int, val text: String? = null) // 0=off, 1=lyric, 2=on
        val events = ArrayList<Ev>(map.notes.size * 2 + (lyrics?.syllables?.size ?: 0))
        for (n in map.notes) {
            val s = max(0L, (n.start * TICKS_PER_SECOND).roundToLong())
            val e = max(s + 1, (n.end * TICKS_PER_SECOND).roundToLong())
            val m = (n.midi + transpose).coerceIn(0, 127)
            events.add(Ev(s, 2, m))
            events.add(Ev(e, 0, m))
        }
        if (lyrics != null) {
            if (lyrics.hasSyllables) {
                for (sy in lyrics.syllables) {
                    if (sy.text.isNotEmpty()) {
                        events.add(Ev(max(0L, (sy.start * TICKS_PER_SECOND).roundToLong()), 1, 0, sy.text))
                    }
                }
            } else if (lyrics.hasTimedLines) {
                for (ln in lyrics.lines) {
                    val clean = LyricTokenizer.stripRubyAndChords(ln.text)
                    if (ln.hasTimestamp && clean.isNotEmpty()) {
                        events.add(Ev(max(0L, (ln.time * TICKS_PER_SECOND).roundToLong()), 1, 0, clean))
                    }
                }
            }
        }
        events.sortWith(compareBy<Ev> { it.tick }.thenBy { it.kind })

        var lastTick = 0L
        for (ev in events) {
            writeVarLen(track, (ev.tick - lastTick).coerceAtLeast(0L))
            lastTick = ev.tick
            when (ev.kind) {
                2 -> { track.write(0x90); track.write(ev.midi); track.write(96) }
                0 -> { track.write(0x80); track.write(ev.midi); track.write(0) }
                1 -> {
                    val bytes = (ev.text ?: "").toByteArray(Charsets.UTF_8)
                    track.write(0xFF); track.write(0x05)
                    writeVarLen(track, bytes.size.toLong())
                    track.write(bytes)
                }
            }
        }
        writeVarLen(track, 0)
        track.write(byteArrayOf(0xFF.toByte(), 0x2F, 0x00))
        return track.toByteArray()
    }

    private fun buildGuitarTrack(chords: ChordMap, transpose: Int): ByteArray {
        val track = ByteArrayOutputStream()
        // GM Program 25: Acoustic Steel Guitar on Channel 1
        track.write(0); track.write(0xC1); track.write(25)
        var gLast = 0L
        for (seg in chords.segments) {
            if (seg.isRest) continue
            val soundingRoot = (((seg.root + transpose) % 12) + 12) % 12
            val voicing = GuitarChordLibrary.getVoicing(soundingRoot, seg.quality)
            val labelBytes = ChordMap.formatChord(seg.root, seg.quality, transpose, 0).toByteArray(Charsets.UTF_8)

            val on = max(gLast, (seg.start * TICKS_PER_SECOND).roundToLong())
            val off = max(on + 12, (seg.end * TICKS_PER_SECOND).roundToLong())

            writeVarLen(track, (on - gLast).coerceAtLeast(0L))
            track.write(0xFF); track.write(0x06)
            writeVarLen(track, labelBytes.size.toLong())
            track.write(labelBytes)

            val played = ArrayList<Int>(6)
            var curTick = on
            for (s in 0 until 6) {
                if (voicing.frets[s] < 0) continue
                val pitch = (GuitarChordLibrary.OPEN_STRING_MIDI[s] + voicing.frets[s]).coerceIn(0, 127)
                val noteTick = minOf(off - 2, on + played.size * 6L)
                writeVarLen(track, (noteTick - curTick).coerceAtLeast(0L))
                track.write(0x91); track.write(pitch); track.write(68)
                curTick = noteTick
                played.add(pitch)
            }
            for (k in played.indices) {
                writeVarLen(track, if (k == 0) (off - curTick).coerceAtLeast(0L) else 0L)
                track.write(0x81); track.write(played[k]); track.write(0)
                curTick = off
            }
            gLast = curTick
        }
        writeVarLen(track, 0)
        track.write(byteArrayOf(0xFF.toByte(), 0x2F, 0x00))
        return track.toByteArray()
    }

    private fun writeVarLen(out: OutputStream, value: Long) {
        var v = value
        var buf = v and 0x7F
        while ((v ushr 7) > 0) {
            v = v ushr 7
            buf = (buf shl 8) or ((v and 0x7F) or 0x80)
        }
        while (true) {
            out.write((buf and 0xFF).toInt())
            if ((buf and 0x80L) != 0L) buf = buf ushr 8 else break
        }
    }

    private fun writeIntBE(out: OutputStream, v: Int) {
        out.write((v ushr 24) and 0xFF)
        out.write((v ushr 16) and 0xFF)
        out.write((v ushr 8) and 0xFF)
        out.write(v and 0xFF)
    }

    private fun writeShortBE(out: OutputStream, v: Int) {
        out.write((v ushr 8) and 0xFF)
        out.write(v and 0xFF)
    }
}
