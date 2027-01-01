package com.vocaltrace.android

import com.vocaltrace.android.engine.ChordMap
import com.vocaltrace.android.engine.ChordQuality
import com.vocaltrace.android.engine.ChordSegment
import com.vocaltrace.android.engine.ChordTracker
import com.vocaltrace.android.engine.GuitarChordLibrary
import com.vocaltrace.android.engine.LiveInputSource
import com.vocaltrace.android.engine.LivePitchFrame
import com.vocaltrace.android.engine.LivePitchProcessor
import com.vocaltrace.android.engine.LivePitchTrack
import com.vocaltrace.android.engine.LoopbackResampler
import com.vocaltrace.android.engine.LyricAligner
import com.vocaltrace.android.engine.LyricTokenizer
import com.vocaltrace.android.engine.LyricTrack
import com.vocaltrace.android.engine.MdxSeparator
import com.vocaltrace.android.engine.MidiExporter
import com.vocaltrace.android.engine.PitchMap
import com.vocaltrace.android.engine.PitchSession
import com.vocaltrace.android.engine.PitchTracker
import com.vocaltrace.android.engine.PlaybackClock
import com.vocaltrace.android.engine.ReferenceScore
import com.vocaltrace.android.engine.RhythmMap
import com.vocaltrace.android.engine.RhythmTracker
import com.vocaltrace.android.engine.RmvpeSession
import com.vocaltrace.android.engine.ScaleGuide
import com.vocaltrace.android.engine.SongMetadata
import com.vocaltrace.android.engine.SpleeterSeparator
import com.vocaltrace.android.engine.TimePitchProcessor
import com.vocaltrace.android.engine.WavWriter
import com.vocaltrace.android.ui.VocalTraceViewModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.tanh

class VocalTraceEngineTest {

    @Test
    fun pitchTrackerAndBinaryCacheRoundTrip() {
        val wav = File.createTempFile("vt-test-", ".wav")
        val bin = File.createTempFile("vt-pitch-", ".bin")
        try {
            val rate = 44100
            val total = rate * 3
            val samples = ShortArray(total * 2)
            var phase = 0.0
            for (s in 0 until total) {
                val t = s.toDouble() / rate
                val hz = if (t < 1.4) 110.0 else 440.0 * 2.0.pow(0.4 * sin(t * 2 * PI * 5.2) / 12.0)
                phase += 2 * PI * hz / rate
                val level = if ((t in 0.25..1.25) || (t in 1.6..2.7)) {
                    0.24 * sin(phase) + 0.11 * sin(2 * phase) + 0.07 * sin(3 * phase)
                } else 0.0
                val v = (level * 32767.0).toInt().coerceIn(-32768, 32767).toShort()
                samples[s * 2] = v
                samples[s * 2 + 1] = v
            }
            WavWriter(wav, rate, 2).use { it.writeShorts(samples, samples.size) }

            val map = PitchTracker.read(wav, null, { false }, {})
            assertTrue("Duration ~3s", abs(map.duration - 3.0) < 0.05)
            assertTrue("A2 ~ MIDI 45", abs(map.at(0.78) - 45f) < 0.15f)
            assertTrue("Silence is NaN", map.at(0.1).isNaN() && map.at(1.43).isNaN())
            assertEquals("Two notes detected", 2, map.notes.size)
            assertEquals("Second note is A4 (69)", 69, map.notes[1].midi)

            assertEquals("1", PitchMap.jianpu(60, 0))
            assertEquals("1'", PitchMap.jianpu(72, 0))
            assertEquals("6,", PitchMap.jianpu(57, 0))

            map.save(bin)
            val loaded = PitchMap.load(bin)
            assertEquals(map.pitches.size, loaded.pitches.size)
            assertEquals(map.notes.size, loaded.notes.size)
            assertEquals(map.notes[1].midi, loaded.notes[1].midi)

            val midiOut = ByteArrayOutputStream()
            MidiExporter.write(map, midiOut)
            val bytes = midiOut.toByteArray()
            assertEquals("MThd", String(bytes, 0, 4, Charsets.US_ASCII))
            assertTrue("MIDI payload non-empty", bytes.size > 30)
        } finally {
            wav.delete()
            bin.delete()
        }
    }

    @Test
    fun antiGuitarBleedAndBreathyVocalSurvival() {
        val vFile = File.createTempFile("vt-v-", ".wav")
        val aFile = File.createTempFile("vt-a-", ".wav")
        val mFile = File.createTempFile("vt-m-", ".wav")
        try {
            val rate = 44100
            val total = (3.6 * rate).toInt()
            val rng = Random(101)
            val vBuf = ShortArray(total * 2)
            val aBuf = ShortArray(total * 2)
            val mBuf = ShortArray(total * 2)
            var phaseG = 0.0
            var phaseV = 0.0
            var phaseBass = 0.0

            for (s in 0 until total) {
                val t = s.toDouble() / rate
                var gSig = 0.0
                if (t in 0.1..1.4) {
                    phaseG += 2 * PI * 329.63 / rate
                    gSig = tanh(2.2 * (0.6 * sin(phaseG) + 0.3 * sin(2 * phaseG) + 0.15 * sin(3 * phaseG))) * 0.35
                }
                phaseBass += 2 * PI * 55.0 / rate
                val bass = 0.25 * sin(phaseBass)

                var vSig = 0.0
                if (t in 1.8..3.2) {
                    val hz = 440.0 * 2.0.pow(0.35 * sin(t * 2 * PI * 5.5) / 12.0)
                    phaseV += 2 * PI * hz / rate
                    val breath = (rng.nextDouble() * 2.0 - 1.0) * 0.055
                    vSig = 0.22 * sin(phaseV) + 0.10 * sin(2 * phaseV) + 0.05 * sin(3 * phaseV) + breath
                }

                val aL = (gSig * 0.90 + bass).coerceIn(-0.98, 0.98)
                val aR = (gSig * 0.30 + bass).coerceIn(-0.98, 0.98)
                val vL = (vSig + gSig * 0.14 * 0.90 + bass * 0.25).coerceIn(-0.98, 0.98)
                val vR = (vSig + gSig * 0.14 * 0.30 + bass * 0.25).coerceIn(-0.98, 0.98)
                val mL = (aL + vL).coerceIn(-0.98, 0.98)
                val mR = (aR + vR).coerceIn(-0.98, 0.98)

                aBuf[s * 2] = (aL * 32767).toInt().toShort()
                aBuf[s * 2 + 1] = (aR * 32767).toInt().toShort()
                vBuf[s * 2] = (vL * 32767).toInt().toShort()
                vBuf[s * 2 + 1] = (vR * 32767).toInt().toShort()
                mBuf[s * 2] = (mL * 32767).toInt().toShort()
                mBuf[s * 2 + 1] = (mR * 32767).toInt().toShort()
            }
            WavWriter(aFile, rate, 2).use { it.writeShorts(aBuf, aBuf.size) }
            WavWriter(vFile, rate, 2).use { it.writeShorts(vBuf, vBuf.size) }
            WavWriter(mFile, rate, 2).use { it.writeShorts(mBuf, mBuf.size) }

            val map = PitchTracker.read(vFile, mFile, aFile, { false }, {})

            var falseGuitar = 0
            var t = 0.20
            while (t <= 1.30) {
                if (!map.at(t).isNaN()) falseGuitar++
                t += 0.01
            }
            assertEquals("Electric guitar solo bleed must yield 0 false frames", 0, falseGuitar)

            var vTot = 0
            var vHit = 0
            t = 1.90
            while (t <= 3.10) {
                vTot++
                val p = map.at(t)
                if (!p.isNaN() && abs(p - 69f) < 0.8f) vHit++
                t += 0.01
            }
            val cov = vHit.toDouble() / vTot
            assertTrue("Breathy vocal + bass rumble coverage > 92%, got $cov", cov > 0.92)
        } finally {
            vFile.delete()
            aFile.delete()
            mFile.delete()
        }
    }

    @Test
    fun all72GuitarVoicingsAndChordRecognition() {
        for (q in ChordQuality.entries) {
            val allowed = ChordMap.intervalsOf(q).toSet()
            for (root in 0 until 12) {
                val v = GuitarChordLibrary.getVoicing(root, q)
                var strings = 0
                var lowestPc = -1
                var minF = 99
                var maxF = 0
                for (s in 0 until 6) {
                    val f = v.frets[s]
                    if (f < 0) continue
                    strings++
                    val pc = (GuitarChordLibrary.OPEN_STRING_MIDI[s] + f) % 12
                    if (lowestPc < 0) lowestPc = pc
                    val rel = ((pc - root) % 12 + 12) % 12
                    assertTrue("Valid chord tone in ${ChordMap.formatChord(root, q)}", rel in allowed)
                    if (f > 0) {
                        minF = minOf(minF, f)
                        maxF = maxOf(maxF, f)
                    }
                }
                assertTrue("At least 4 strings", strings >= 4)
                assertEquals("Bass note matches root", root, lowestPc)
                if (maxF > 0) assertTrue("Playable fret span <= 4", maxF - minF <= 4)
            }
        }

        val wav = File.createTempFile("vt-guitar-", ".wav")
        val bin = File.createTempFile("vt-chords-", ".bin")
        try {
            val rate = 44100
            val roots = intArrayOf(0, 7, 9, 5) // C, G, Am, F
            val quals = arrayOf(ChordQuality.Major, ChordQuality.Major, ChordQuality.Minor, ChordQuality.Major)
            val chordDur = 1.25
            val segSamples = (chordDur * rate).toInt()
            val pcm = ShortArray(roots.size * segSamples * 2)
            var outIdx = 0
            for (idx in roots.indices) {
                val gv = GuitarChordLibrary.getVoicing(roots[idx], quals[idx])
                for (n in 0 until segSamples) {
                    val t = n.toDouble() / rate
                    val localT = if (t >= 0.62) t - 0.62 else t
                    var sum = 0.0
                    for (s in 0 until 6) {
                        val f = gv.frets[s]
                        if (f < 0) continue
                        val delay = s * 0.012
                        if (localT < delay) continue
                        val st = localT - delay
                        val hz = 440.0 * 2.0.pow((GuitarChordLibrary.OPEN_STRING_MIDI[s] + f - 69.0) / 12.0)
                        val env = exp(-st * 2.6)
                        val w = 2.0 * PI * hz * st
                        sum += env * (0.55 * sin(w) + 0.25 * sin(2 * w) + 0.12 * sin(3 * w) + 0.05 * sin(4 * w))
                    }
                    val v = (sum * 0.18 * 32767.0).toInt().coerceIn(-32768, 32767).toShort()
                    pcm[outIdx++] = v
                    pcm[outIdx++] = v
                }
            }
            WavWriter(wav, rate, 2).use { it.writeShorts(pcm, pcm.size) }

            val cm = ChordTracker.read(wav, { false }, {})
            assertEquals(0, cm.at(0.60)?.root)
            assertEquals(ChordQuality.Major, cm.at(0.60)?.quality)
            assertEquals(7, cm.at(1.85)?.root)
            assertEquals(9, cm.at(3.10)?.root)
            assertEquals(ChordQuality.Minor, cm.at(3.10)?.quality)
            assertEquals(5, cm.at(4.35)?.root)

            val recCapo = cm.recommendCapo(3)
            assertTrue("Expected Capo 3 or 1 for Eb progression, got $recCapo", recCapo == 3 || recCapo == 1)

            cm.save(bin)
            val loaded = ChordMap.load(bin)
            assertEquals(cm.segments.size, loaded.segments.size)
            val sheet = loaded.exportSheet("GuitarTest", 0, 0, null)
            assertTrue(sheet.contains("Am") && sheet.contains("G"))

            val dualOut = ByteArrayOutputStream()
            MidiExporter.writeWithChords(PitchMap(FloatArray(500) { Float.NaN }, 5.0), loaded, 0, dualOut)
            val midiBytes = dualOut.toByteArray()
            assertEquals("MThd", String(midiBytes, 0, 4, Charsets.US_ASCII))
            assertEquals(2, midiBytes[11].toInt()) // 2 tracks
        } finally {
            wav.delete()
            bin.delete()
        }
    }

    @Test
    fun fp16ConversionAccuracy() {
        val values = floatArrayOf(0f, 1f, -1f, 0.5f, 3.140625f, 12.75f, 0.001f)
        for (v in values) {
            val h = SpleeterSeparator.floatToHalf(v)
            val back = SpleeterSeparator.halfToFloat(h)
            assertTrue("FP16 round-trip for $v got $back", abs(v - back) <= maxOf(1e-3f, abs(v) * 0.005f))
        }
    }

    @Test
    fun wsolaTimePitchDuration() {
        val rate = 44100
        val totalFrames = rate
        var pos = 0
        val tp = TimePitchProcessor(
            readSource = { buf, off, count ->
                val frames = minOf(count / 2, totalFrames - pos)
                for (i in 0 until frames) {
                    val v = (0.5 * sin(2 * PI * 220.0 * (pos + i) / rate)).toFloat()
                    buf[off + i * 2] = v
                    buf[off + i * 2 + 1] = v
                }
                pos += frames
                frames * 2
            },
            speed = 0.75,
            semitones = 2
        )
        val outBuf = FloatArray(4096)
        var totalSamples = 0L
        while (true) {
            val n = tp.read(outBuf, 0, outBuf.size)
            if (n <= 0) break
            totalSamples += n
        }
        val outSec = (totalSamples / 2.0) / rate
        assertTrue("Expected ~1.33s at 0.75x, got $outSec", outSec in 1.20..1.45)
    }

    @Test
    fun lyricsAndPitchSessionScoring() {
        val track = LyricTrack.parse("[offset:0]\n[00:01.50]第一句歌词\n[00:04.00][00:08.50]副歌重复句\n")
        assertEquals(3, track.lines.size)
        assertEquals("" to "第一句歌词", track.getAt(0.5))
        assertEquals("第一句歌词" to "副歌重复句", track.getAt(2.0))
        assertEquals("副歌重复句" to "", track.getAt(9.0))

        val session = PitchSession(100)
        for (i in 0 until 10) session.record(i * 0.01, 69.1f, 69.0f)
        assertTrue(session.hasScore)
        assertEquals(100, session.score)
        assertEquals(0.0, PitchSession.frameAccuracy(71.5f, 69.0f), 1e-6)
    }

    @Test
    fun rhythmTrackerAndCacheRoundTrip() {
        val wav = File.createTempFile("vt-rhythm-", ".wav")
        val bin = File.createTempFile("vt-rhythm-", ".bin")
        try {
            val rate = 44100
            val durSec = 6.0
            val total = (durSec * rate).toInt()
            val pcm = ShortArray(total * 2)
            val gv = GuitarChordLibrary.getVoicing(9, ChordQuality.Minor) // Am
            val beatStep = 0.5 // 120 BPM
            for (b in 0 until 12) {
                val up = (b % 2 == 1)
                val t0 = b * beatStep + 0.05
                val s0 = (t0 * rate).toInt()
                val len = (0.42 * rate).toInt()
                for (n in 0 until len) {
                    val idx = s0 + n
                    if (idx >= total) break
                    val localT = n.toDouble() / rate
                    var sum = 0.0
                    for (s in 0 until 6) {
                        val f = gv.frets[s]
                        if (f < 0) continue
                        val delay = (if (up) (5 - s) else s) * 0.008
                        if (localT < delay) continue
                        val st = localT - delay
                        val hz = 440.0 * 2.0.pow((GuitarChordLibrary.OPEN_STRING_MIDI[s] + f - 69.0) / 12.0)
                        sum += exp(-st * 6.0) * (0.6 * sin(2 * PI * hz * st) + 0.3 * sin(4 * PI * hz * st))
                    }
                    val v = (sum * 0.20 * 32767.0).toInt().coerceIn(-32768, 32767).toShort()
                    pcm[idx * 2] = v
                    pcm[idx * 2 + 1] = v
                }
            }
            WavWriter(wav, rate, 2).use { it.writeShorts(pcm, pcm.size) }
            val cm = ChordMap(durSec, 9, true, listOf(ChordSegment(0.0, durSec, 9, ChordQuality.Minor)))
            val rm = RhythmTracker.read(wav, cm, { false }, {})
            assertTrue("Expected BPM near 120, got ${rm.bpm}", rm.bpm in 110.0..130.0)
            assertTrue("Expected beats >= 8, got ${rm.beats.size}", rm.beats.size >= 8)
            assertTrue("Expected strums >= 4, got ${rm.strums.size}", rm.strums.size >= 4)

            rm.save(bin)
            val loaded = RhythmMap.load(bin)
            assertEquals(rm.bpm, loaded.bpm, 1e-6)
            assertEquals(rm.beats.size, loaded.beats.size)
            assertEquals(rm.strums.size, loaded.strums.size)
        } finally {
            wav.delete()
            bin.delete()
        }
    }

    @Test
    fun referenceScoreMidiMusicXmlChordProAndCache() {
        val bin = File.createTempFile("vt-ref-", ".bin")
        try {
            // 1. Metadata cleanup & 6 search sites
            val (artist, title) = SongMetadata.parseFilename("01. 竹内まりや (たけうち まりや) - Plastic Love [FLAC].mflac0.flac")
            assertEquals("竹内まりや (たけうち まりや)", artist)
            assertEquals("Plastic Love", title)
            val sites = SongMetadata.buildSearchSites(SongMetadata(artist, title, false))
            assertEquals(6, sites.size)

            // 2. MIDI export -> inspect -> import + auto-align with +0.5s shift
            val pitches = FloatArray(400) { Float.NaN }
            for (i in 100 until 200) pitches[i] = 69f // A4 at 1.0..2.0s
            for (i in 220 until 320) pitches[i] = 72f // C5 at 2.2..3.2s
            val aiMap = PitchMap(pitches, 4.0)
            val aiChords = ChordMap(
                4.0, 9, true,
                listOf(
                    ChordSegment(0.0, 2.0, 9, ChordQuality.Minor),
                    ChordSegment(2.0, 4.0, 2, ChordQuality.Major)
                )
            )
            // Shift entire reference MIDI (melody + chords) by -0.5s so auto-align should find ~+0.5s
            val refSrcPitches = FloatArray(400) { Float.NaN }
            for (i in 50 until 150) refSrcPitches[i] = 69f
            for (i in 170 until 270) refSrcPitches[i] = 72f
            val refSrcChords = ChordMap(
                4.0, 9, true,
                listOf(
                    ChordSegment(0.0, 1.5, 9, ChordQuality.Minor),
                    ChordSegment(1.5, 3.5, 2, ChordQuality.Major)
                )
            )
            val midiOut = ByteArrayOutputStream()
            MidiExporter.writeWithChords(PitchMap(refSrcPitches, 4.0), refSrcChords, 0, midiOut)
            val midiBytes = midiOut.toByteArray()

            val (tracks, sugMel, sugCh) = ReferenceScore.inspectMidiTracks(midiBytes)
            assertEquals(2, tracks.size)
            assertTrue(sugMel >= 0)
            assertTrue(sugCh >= 0 && sugCh != sugMel)

            val midiRef = ReferenceScore.loadMidiBytes(midiBytes, "test.mid", sugMel, sugCh, aiMap, aiChords, autoAlign = true)
            assertTrue("Expected auto-align offset near +0.5s, got ${midiRef.timeOffset}", abs(midiRef.timeOffset - 0.5) < 0.12)
            val metrics = midiRef.evaluate(aiMap, aiChords)
            assertTrue("Expected high melody hit rate, got ${metrics.melodyHitRate50c}", metrics.melodyHitRate50c > 0.90)

            // 3. MusicXML with <harmony> + <note><lyric>
            val xml = """
                <?xml version="1.0" encoding="UTF-8"?>
                <score-partwise version="3.1">
                  <part-list><score-part id="P1"><part-name>Lead Vocal</part-name></score-part></part-list>
                  <part id="P1">
                    <measure number="1">
                      <attributes><divisions>2</divisions></attributes>
                      <direction><sound tempo="120"/></direction>
                      <harmony><root><root-step>A</root-step></root><kind>minor</kind></harmony>
                      <note><pitch><step>A</step><octave>4</octave></pitch><duration>2</duration><lyric><text>La</text></lyric></note>
                      <note><pitch><step>C</step><octave>5</octave></pitch><duration>2</duration><lyric><text>la</text></lyric></note>
                    </measure>
                  </part>
                </score-partwise>
            """.trimIndent()
            val xmlRef = ReferenceScore.loadMusicXmlBytes(xml.toByteArray(Charsets.UTF_8), "score.musicxml", autoAlign = false)
            assertEquals(2, xmlRef.notes.size)
            assertEquals(1, xmlRef.chordCount)
            assertTrue(xmlRef.hasLyrics)
            assertEquals("La", xmlRef.lyrics[0].text)

            // Binary cache v2 round-trip (preserves lyrics!)
            xmlRef.save(bin)
            val loadedRef = ReferenceScore.load(bin)
            assertEquals(xmlRef.notes.size, loadedRef.notes.size)
            assertEquals(xmlRef.lyrics.size, loadedRef.lyrics.size)
            assertEquals("La", loadedRef.lyrics[0].text)

            // 4. ChordPro + LRC alignment & .lab
            val lrc = LyricTrack.parse("[00:02.00]突然のキスや\n[00:06.00]恋のプログラム\n")
            val chordPro = "[Am]突然の[D]キスや\n[Bm]恋のプロ[Em]グラム"
            val cpRef = ReferenceScore.parseChordText(chordPro, 20.0, lrc, "cp.txt")
            assertTrue(cpRef.usedLyricAlignment)
            assertEquals(4, cpRef.chordCount)
            assertEquals(9, cpRef.chordAt(2.1)?.root) // Am
        } finally {
            bin.delete()
        }
    }

    @Test
    fun lyricsTokenizerEnhancedLrcAssAcousticDpAndMidiLyrics() {
        val bin = File.createTempFile("vt-lrc-", ".bin")
        try {
            // 1. Ruby + Kana + English tokenizer
            val jpTokens = LyricTokenizer.tokenize("突(とつ)然(ぜん)のキス")
            assertEquals(listOf("突", "然", "の", "キ", "ス"), jpTokens.map { it.text })
            assertEquals(2, jpTokens[0].moraWeight)
            assertEquals("とつ", jpTokens[0].reading)

            val enTokens = LyricTokenizer.tokenize("plastic love")
            assertEquals(listOf("plas", "tic", "love"), enTokens.map { it.text })

            // 2. Enhanced LRC + export round-trip
            val enh = LyricTrack.parse("[00:01.00]<00:01.00>突<00:01.40>然<00:01.80>の")
            assertTrue(enh.hasSyllables)
            assertEquals(3, enh.syllables.size)
            val exported = enh.exportEnhancedLrc()
            assertTrue(exported.contains("<00:01.00>突<00:01.40>然"))

            // 3. ASS \k parsing
            val ass = LyricTrack.parse("Dialogue: 0,0:00:01.00,0:00:02.50,Default,,0,0,0,,{\\k50}Hel{\\k50}lo {\\k50}world")
            assertTrue(ass.hasSyllables)
            assertEquals(3, ass.syllables.size)

            // 4. Acoustic DP alignment + binary cache + MIDI Lyric MetaEvents (0xFF 0x05)
            val pitches = FloatArray(400) { Float.NaN }
            for (i in 100 until 150) pitches[i] = 64f
            for (i in 160 until 210) pitches[i] = 67f
            for (i in 220 until 270) pitches[i] = 69f
            val map = PitchMap(pitches, 4.0)
            val timedLrc = LyricTrack.parse("[00:01.00]你好呀\n")
            val aligned = LyricAligner.alignAcousticDP(timedLrc, null, map, { false })
            assertEquals(3, aligned.syllables.size)
            assertTrue("Syllable should attach pitch", !aligned.syllables[0].pitchMidi.isNaN())

            aligned.saveCache(bin)
            val reloaded = LyricTrack.loadCache(bin)
            assertEquals(aligned.syllables.size, reloaded.syllables.size)
            assertEquals("你", reloaded.syllables[0].text)

            val midiOut = ByteArrayOutputStream()
            MidiExporter.write(map, midiOut, reloaded)
            val midiBytes = midiOut.toByteArray()
            var foundLyricMeta = false
            for (i in 0 until midiBytes.size - 2) {
                if ((midiBytes[i].toInt() and 0xFF) == 0xFF && (midiBytes[i + 1].toInt() and 0xFF) == 0x05) {
                    foundLyricMeta = true
                    break
                }
            }
            assertTrue("MIDI should contain 0xFF 0x05 Lyric MetaEvents", foundLyricMeta)
        } finally {
            bin.delete()
        }
    }

    @Test
    fun manualPitchAndChordEdits() {
        val pitches = FloatArray(300) { Float.NaN }
        for (i in 50 until 150) pitches[i] = 60f
        val map = PitchMap(pitches, 3.0)
        val shifted = map.withShiftedRange(0.5, 1.5, 12)
        assertEquals(72f, shifted.at(1.0), 0.01f)
        val cleared = shifted.withClearedRange(0.5, 1.5)
        assertTrue(cleared.at(1.0).isNaN())

        val cm = ChordMap(4.0, 0, false, listOf(ChordSegment(0.0, 4.0, 0, ChordQuality.Major)))
        val split = cm.withSplitAt(0, 2.0)
        assertEquals(2, split.segments.size)
        val replaced = split.withReplacedSegment(1, 9, ChordQuality.Minor)
        assertEquals(9, replaced.at(3.0)?.root)
        assertEquals(ChordQuality.Minor, replaced.at(3.0)?.quality)
        val merged = replaced.withMergedNext(0)
        assertEquals(1, merged.segments.size)
        assertEquals(0, merged.at(3.0)?.root)
    }

    @Test
    fun regressionLyricOverflowAndPlasticLoveScores() {
        // 1. LRC timestamp near/past song duration must NEVER throw IllegalArgumentException
        val pitches = FloatArray(300) { Float.NaN }
        for (i in 20 until 250) pitches[i] = 64f
        val map = PitchMap(pitches, 3.0)
        val overflowLrc = LyricTrack.parse("[00:00.50]第一句\n[00:02.95]尾句贴边\n[00:05.20]超长尾句\n")
        val alignedOverflow = LyricAligner.alignAcousticDP(overflowLrc, null, map, { false })
        assertEquals(3, alignedOverflow.lines.size)
        assertTrue(alignedOverflow.syllables.isNotEmpty())

        // 2. Untimed ruby-annotated lyrics (Plastic Love style) via Acoustic DP
        val untimed = LyricTrack.parse("# Plastic Love\n\n突(とつ)然(ぜん)のキスや 熱(あつ)いまなざしで\n恋(こい)のプログラムを 狂(くる)わせないでね\n")
        assertEquals(2, untimed.lines.size)
        val alignedUntimed = LyricAligner.alignAcousticDP(untimed, null, map, { false })
        assertTrue(alignedUntimed.hasSyllables)

        // 3. Plastic Love .lab and ChordPro guitar score formats
        val lab = "\uFEFF0.000 2.330 N.C.\n2.330 6.990 Cmaj7\n11.650 13.981 Am9\n13.981 16.311 D7b9\n"
        val labRef = ReferenceScore.parseChordText(lab, 293.0, null, "Plastic Love.lab")
        assertEquals(3, labRef.chordCount) // excludes N.C.
        assertEquals(9, labRef.chordAt(12.0)?.root) // Am9 -> A
        assertEquals(ChordQuality.Min7, labRef.chordAt(12.0)?.quality)

        val cp = "# 竹内まりや - Plastic Love\n[Intro]\n[Cmaj7]  [Bm7]  [E]\n[Am9]突然のキス[D7b9]や [Bm7]熱いまなざ[Em7]しで\n[Cmaj7]私のこ[D6]とを決して [D/F#]愛さないで\n"
        val cpRef = ReferenceScore.parseChordText(cp, 293.0, null, "Plastic Love.txt")
        assertTrue("Expected >= 9 chords parsed, got ${cpRef.chordCount}", cpRef.chordCount >= 9)
    }

    @Test
    fun mdxSeparatorStftRoundTrip() {
        val err = MdxSeparator.selfTestStftRoundTrip()
        assertTrue("MdxSeparator N=7680 STFT/ISTFT round-trip error too large: $err", err < 1e-4)
    }

    @Test
    fun rmvpeMelFilterAccuracy() {
        assertTrue("RMVPE Slaney/HTK 128-band Mel filterbank invalid", RmvpeSession.selfTestMelFilter())
    }

    @Test
    fun playbackClock120HzSmoothness() {
        val rate = 44100.0
        for (hz in intArrayOf(60, 120)) {
            for (speed in doubleArrayOf(0.75, 1.0, 1.25)) {
                val clock = PlaybackClock(start = 1.0, speed = speed)
                val dt = 1.0 / hz
                val hwStepSec = 0.025
                var lastHwFrames = 0L
                var nextHwTime = hwStepSec
                var prev = clock.sample(0L, rate, 0.0)
                val deltas = ArrayList<Double>()
                var t = dt
                while (t <= 4.0) {
                    if (t + 1e-9 >= nextHwTime) {
                        lastHwFrames = (nextHwTime * rate).toLong()
                        nextHwTime += hwStepSec
                    }
                    val cur = clock.sample(lastHwFrames, rate, t)
                    if (t > 0.12) {
                        val d = cur - prev
                        assertTrue("Frozen frame at ${hz}Hz ${speed}x t=$t d=$d", d > 0.0)
                        assertTrue("Backward jump at ${hz}Hz ${speed}x t=$t d=$d", cur >= prev)
                        deltas.add(d)
                    }
                    prev = cur
                    t += dt
                }
                val expected = dt * speed
                val maxErr = deltas.maxOf { abs(it - expected) / expected }
                val finalDrift = abs(prev - (1.0 + 4.0 * speed))
                assertTrue("Jitter too high at ${hz}Hz ${speed}x: $maxErr", maxErr < 0.15)
                assertTrue("Drift too high at ${hz}Hz ${speed}x: $finalDrift", finalDrift < 0.020)
            }
        }
    }

    @Test
    fun scaleGuideLivePitchTrackAndPureYinBandpass() {
        // 1. ScaleGuide membership, tonics, degree labels & evaluatePitch
        assertTrue(!ScaleGuide.Off.contains(0, 60))
        assertTrue(ScaleGuide.Major.contains(0, 60) && ScaleGuide.Major.isTonic(0, 72))
        assertTrue(!ScaleGuide.Major.contains(0, 61) && ScaleGuide.Major.contains(0, 64))
        assertEquals("5", ScaleGuide.Major.degreeLabel(7, 74))
        assertTrue(ScaleGuide.Minor.contains(9, 60) && ScaleGuide.Minor.degreeLabel(9, 60) == "♭3")
        assertTrue(!ScaleGuide.PentatonicMajor.contains(0, 65) && ScaleGuide.PentatonicMajor.contains(0, 67))
        assertTrue(ScaleGuide.PentatonicMinor.contains(9, 67) && !ScaleGuide.PentatonicMinor.contains(9, 65))
        assertTrue(ScaleGuide.Chromatic.contains(3, 61))

        val evIn = ScaleGuide.Major.evaluatePitch(69.12f, 0)
        assertEquals(69, evIn.nearestMidi)
        assertTrue(abs(evIn.cents - 12.0) < 0.05 && evIn.inScale)
        val evOut = ScaleGuide.Major.evaluatePitch(61.0f, 0)
        assertEquals(61, evOut.nearestMidi)
        assertTrue(!evOut.inScale)

        // 2. Pure YIN + 85-3000 Hz Butterworth bandpass rejects 40 Hz rumble and tracks A4 (440 Hz)
        val block = 240 // 20ms at 12 kHz
        val pcm = ShortArray(block)
        val frames = ArrayList<LivePitchFrame>()

        val procVocal = LivePitchProcessor()
        var sampleIdx = 0
        for (b in 0 until 15) {
            for (i in 0 until block) {
                val t = sampleIdx++.toDouble() / PitchTracker.RATE
                val vocal = 0.14 * sin(2.0 * PI * 440.0 * t) + 0.05 * sin(2.0 * PI * 880.0 * t)
                val rumble = 0.12 * sin(2.0 * PI * 40.0 * t)
                pcm[i] = ((vocal + rumble) * 32767.0).toInt().coerceIn(-32768, 32767).toShort()
            }
            procVocal.push(pcm, pcm.size, (b + 1) * 0.020)
        }
        procVocal.drain(frames)
        assertTrue("Expected emitted live frames, got ${frames.size}", frames.size >= 4)
        val lastVocal = frames.last().midi
        assertTrue("Expected A4 (~69) after 40Hz rumble high-pass, got $lastVocal", !lastVocal.isNaN() && abs(lastVocal - 69f) < 0.15f)

        val procRumble = LivePitchProcessor()
        frames.clear()
        sampleIdx = 0
        for (b in 0 until 15) {
            for (i in 0 until block) {
                val t = sampleIdx++.toDouble() / PitchTracker.RATE
                val rumble = 0.08 * sin(2.0 * PI * 40.0 * t)
                pcm[i] = (rumble * 32767.0).toInt().coerceIn(-32768, 32767).toShort()
            }
            procRumble.push(pcm, pcm.size, (b + 1) * 0.020)
        }
        procRumble.drain(frames)
        assertTrue("Pure 40Hz rumble should be rejected as NaN, got ${frames.lastOrNull()?.midi}",
            frames.all { it.midi.isNaN() })

        // 3. LivePitchTrack 10ms buffering, continuity gap fill, breakPhrase, auto-range & reset
        val track = LivePitchTrack()
        assertEquals(48, track.low)
        assertEquals(72, track.high)
        track.record(0.10, 60f)
        track.record(0.14, 60.4f)
        assertTrue(!track.at(0.12).isNaN() && abs(track.at(0.12) - 60.2f) < 0.05f)
        track.breakPhrase()
        track.record(0.18, 62f)
        assertTrue(track.at(0.16).isNaN())
        track.record(0.25, 45f)
        track.record(0.30, 76f)
        assertTrue("Auto-range should cover A2..E5, got ${track.low}..${track.high}", track.low <= 43 && track.high >= 78)
        track.reset()
        assertEquals(0, track.count)
        assertEquals(48, track.low)
        assertEquals(72, track.high)
    }

    @Test
    fun androidLoopbackResamplerVocalFocusAndSilenceReset() {
        // 1. 48 kHz Stereo PCM16: 440 Hz vocal + 10 kHz out-of-band sine (anti-aliasing test)
        run {
            val proc = LivePitchProcessor()
            val rs = LoopbackResampler(48000, 2, proc, initialVocalFocus = false)
            val framesPerChunk = 960 // 20 ms @ 48 kHz
            val pcm = ShortArray(framesPerChunk * 2)
            var sIdx = 0
            for (c in 0 until 15) {
                for (i in 0 until framesPerChunk) {
                    val t = sIdx++.toDouble() / 48000.0
                    val s = (0.22 * sin(2.0 * PI * 440.0 * t) + 0.14 * sin(2.0 * PI * 10000.0 * t))
                    val v = (s * 32767.0).toInt().coerceIn(-32768, 32767).toShort()
                    pcm[i * 2] = v
                    pcm[i * 2 + 1] = v
                }
                rs.pushPcm16(pcm, pcm.size, (c + 1) * 0.020)
            }
            val out = ArrayList<LivePitchFrame>()
            proc.drain(out)
            assertTrue("Expected >= 4 frames from 48kHz AA loopback, got ${out.size}", out.size >= 4)
            assertTrue("Expected A4 (~69), got ${out.last().midi}", !out.last().midi.isNaN() && abs(out.last().midi - 69f) < 0.15f)
        }

        // 2. 44.1 kHz Stereo PCM16: 220 Hz (A3 = 57)
        run {
            val proc = LivePitchProcessor()
            val rs = LoopbackResampler(44100, 2, proc, initialVocalFocus = false)
            val framesPerChunk = 882 // 20 ms @ 44.1 kHz
            val pcm = ShortArray(framesPerChunk * 2)
            var sIdx = 0
            for (c in 0 until 15) {
                for (i in 0 until framesPerChunk) {
                    val t = sIdx++.toDouble() / 44100.0
                    val v = (0.25 * 32767.0 * sin(2.0 * PI * 220.0 * t)).toInt().coerceIn(-32768, 32767).toShort()
                    pcm[i * 2] = v
                    pcm[i * 2 + 1] = v
                }
                rs.pushPcm16(pcm, pcm.size, (c + 1) * 0.020)
            }
            val out = ArrayList<LivePitchFrame>()
            proc.drain(out)
            assertTrue("Expected >= 4 frames from 44.1kHz loopback, got ${out.size}", out.size >= 4)
            assertTrue("Expected A3 (~57), got ${out.last().midi}", !out.last().midi.isNaN() && abs(out.last().midi - 57f) < 0.15f)
        }

        // 3. Mid-Side vocal focus + live hot-toggle
        run {
            val proc = LivePitchProcessor()
            val rs = LoopbackResampler(48000, 2, proc, initialVocalFocus = true)
            val framesPerChunk = 960
            val pcm = ShortArray(framesPerChunk * 2)
            var sIdx = 0
            for (c in 0 until 15) {
                for (i in 0 until framesPerChunk) {
                    val t = sIdx++.toDouble() / 48000.0
                    val v = (0.25 * 32767.0 * sin(2.0 * PI * 440.0 * t)).toInt().coerceIn(-32768, 32767).toShort()
                    pcm[i * 2] = v
                    pcm[i * 2 + 1] = (-v).toShort() // hard out-of-phase wide stereo
                }
                rs.pushPcm16(pcm, pcm.size, (c + 1) * 0.020)
            }
            val wideOut = ArrayList<LivePitchFrame>()
            proc.drain(wideOut)
            assertTrue("VocalFocus wide stereo should emit NaN frames", wideOut.size >= 4 && wideOut.all { it.midi.isNaN() })

            // Now feed centered vocal (L = R) with vocalFocus still true
            sIdx = 0
            for (c in 0 until 15) {
                for (i in 0 until framesPerChunk) {
                    val t = sIdx++.toDouble() / 48000.0
                    val v = (0.25 * 32767.0 * sin(2.0 * PI * 440.0 * t)).toInt().coerceIn(-32768, 32767).toShort()
                    pcm[i * 2] = v
                    pcm[i * 2 + 1] = v
                }
                rs.pushPcm16(pcm, pcm.size, 0.30 + (c + 1) * 0.020)
            }
            val centerOut = ArrayList<LivePitchFrame>()
            proc.drain(centerOut)
            assertTrue("VocalFocus centered vocal should track A4 (~69), got ${centerOut.lastOrNull()?.midi}",
                centerOut.isNotEmpty() && !centerOut.last().midi.isNaN() && abs(centerOut.last().midi - 69f) < 0.15f)
            // Hot-toggle off and confirm resampler stays healthy
            rs.vocalFocus = false
            assertTrue(!rs.vocalFocus)
        }

        // 4. Silence gap reset (>0.25s): A4 before gap, C4 (60) after 2s gap with zero stale A4 bleed
        run {
            val proc = LivePitchProcessor()
            val rs = LoopbackResampler(48000, 2, proc, initialVocalFocus = false)
            val framesPerChunk = 960
            val pcm = ShortArray(framesPerChunk * 2)
            var sIdx = 0
            for (c in 0 until 15) {
                for (i in 0 until framesPerChunk) {
                    val t = sIdx++.toDouble() / 48000.0
                    val v = (0.22 * 32767.0 * sin(2.0 * PI * 440.0 * t)).toInt().coerceIn(-32768, 32767).toShort()
                    pcm[i * 2] = v
                    pcm[i * 2 + 1] = v
                }
                rs.pushPcm16(pcm, pcm.size, (c + 1) * 0.020)
            }
            val dump = ArrayList<LivePitchFrame>()
            proc.drain(dump)

            sIdx = 0
            for (c in 0 until 15) {
                for (i in 0 until framesPerChunk) {
                    val t = sIdx++.toDouble() / 48000.0
                    val v = (0.22 * 32767.0 * sin(2.0 * PI * 261.6256 * t)).toInt().coerceIn(-32768, 32767).toShort()
                    pcm[i * 2] = v
                    pcm[i * 2 + 1] = v
                }
                rs.pushPcm16(pcm, pcm.size, 2.30 + (c + 1) * 0.020)
            }
            val postOut = ArrayList<LivePitchFrame>()
            proc.drain(postOut)
            assertTrue("Expected >= 4 post-gap frames, got ${postOut.size}", postOut.size >= 4)
            assertTrue("Stale pitch leaked across 2s gap: ${postOut.map { it.midi }}",
                postOut.all { it.midi.isNaN() || abs(it.midi - 60f) < 0.25f })
            assertTrue("Expected C4 (~60) after gap, got ${postOut.last().midi}",
                !postOut.last().midi.isNaN() && abs(postOut.last().midi - 60f) < 0.15f)
        }
    }

    @Test
    fun testDualLiveModeTracksAndScoring() {
        assertTrue(LiveInputSource.entries.contains(LiveInputSource.Dual))

        val refProc = LivePitchProcessor()
        val refResampler = LoopbackResampler(48000, 2, refProc, initialVocalFocus = false)
        val micProc = LivePitchProcessor()

        val refTrack = LivePitchTrack()
        val micTrack = LivePitchTrack()

        // 1. Feed 48 kHz stereo A4 (440 Hz) into loopback resampler -> refTrack
        val loopFrames = 960 // 20 ms @ 48 kHz
        val loopPcm = ShortArray(loopFrames * 2)
        var ls = 0
        for (c in 0 until 20) {
            for (i in 0 until loopFrames) {
                val t = ls++.toDouble() / 48000.0
                val v = (0.24 * 32767.0 * sin(2.0 * PI * 440.0 * t)).toInt().coerceIn(-32768, 32767).toShort()
                loopPcm[i * 2] = v
                loopPcm[i * 2 + 1] = v
            }
            val now = (c + 1) * 0.020
            refResampler.pushPcm16(loopPcm, loopPcm.size, now)
        }
        val refOut = ArrayList<LivePitchFrame>()
        refProc.drain(refOut)
        assertTrue("Expected >= 5 loopback frames, got ${refOut.size}", refOut.size >= 5)
        for (f in refOut) refTrack.record(f.timeSec, f.midi)

        // 2. Feed 12 kHz mono: first 10 chunks A4 (unison), next 10 chunks A#4 (+100 cents) -> micTrack
        val micFrames = 240 // 20 ms @ 12 kHz
        val micPcm = ShortArray(micFrames)
        var ms = 0
        for (c in 0 until 20) {
            val freq = if (c < 10) 440.0 else 466.1638
            for (i in 0 until micFrames) {
                val t = ms++.toDouble() / 12000.0
                micPcm[i] = (0.24 * 32767.0 * sin(2.0 * PI * freq * t)).toInt().coerceIn(-32768, 32767).toShort()
            }
            micProc.push(micPcm, micFrames, (c + 1) * 0.020)
        }
        val micOut = ArrayList<LivePitchFrame>()
        micProc.drain(micOut)
        assertTrue("Expected >= 5 mic frames, got ${micOut.size}", micOut.size >= 5)
        for (f in micOut) micTrack.record(f.timeSec, f.midi)

        // 3. Verify independent accurate pitch tracking + PitchSession scoring
        assertTrue("Loopback A4 mismatch: ${refTrack.lastMidi}", abs(refTrack.lastMidi - 69f) < 0.15f)
        assertTrue("Mic A#4 mismatch: ${micTrack.lastMidi}", abs(micTrack.lastMidi - 70f) < 0.2f)

        val unisonAcc = PitchSession.frameAccuracy(69.05f, 69.0f)
        val sharpAcc = PitchSession.frameAccuracy(70.0f, 69.0f)
        assertTrue("Unison should score > 0.99, got $unisonAcc", unisonAcc > 0.99)
        assertTrue("1 semitone sharp should score < 0.50, got $sharpAcc", sharpAcc < 0.50)

        // 4. Combined Y range covers both tracks cleanly
        val combinedLow = minOf(refTrack.low, micTrack.low)
        val combinedHigh = maxOf(refTrack.high, micTrack.high)
        assertTrue("Combined range must cover A4..A#4: $combinedLow..$combinedHigh", combinedLow <= 68 && combinedHigh >= 71)

        // 5. Octave-equivalent delta & scoring
        assertTrue(abs(PitchSession.pitchDeltaCents(57.10f, 69.0f, false) + 1190.0) < 0.05)
        assertEquals(0.0, PitchSession.frameAccuracy(57.10f, 69.0f, false), 1e-9)
        assertTrue(abs(PitchSession.pitchDeltaCents(57.10f, 69.0f, true) - 10.0) < 0.05)
        assertEquals(1.0, PitchSession.frameAccuracy(57.10f, 69.0f, true), 1e-9)
        assertTrue(abs(PitchSession.pitchDeltaCents(80.85f, 69.0f, true) + 15.0) < 0.05)
        assertEquals(1.0, PitchSession.frameAccuracy(80.85f, 69.0f, true), 1e-9)
        assertEquals(0.0, PitchSession.frameAccuracy(63.0f, 69.0f, true), 1e-9)

        // 6. AtNearest across unbridged >= 2.5 semitone jump & copyFrom fallback
        val jump = LivePitchTrack()
        jump.record(0.10, 60f)
        jump.record(0.14, 65f)
        assertTrue(abs(jump.atNearest(0.10, 0.030) - 60f) < 0.01f)
        assertTrue(abs(jump.atNearest(0.12, 0.030) - 60f) < 0.01f)
        assertTrue(jump.atNearest(0.20, 0.030).isNaN())
        val copied = LivePitchTrack()
        copied.copyFrom(jump)
        assertEquals(jump.count, copied.count)
        assertTrue(abs(copied.at(0.14) - 65f) < 0.01f)
        assertTrue(abs(copied.lastMidi - 65f) < 0.01f)

        // 7. Dual mic latency alignment helper
        assertTrue(abs(VocalTraceViewModel.alignDualMicTime(5.0, 10.0, 9.95, 100) - 4.85) < 1e-9)
        assertTrue(VocalTraceViewModel.alignDualMicTime(0.05, 10.0, 9.95, 100) < 0.0)
    }

    @Test
    fun testLiveVocalSeparatorMixesAndGuards() {
        val rate = 48000
        val packet = rate / 50 // 20 ms
        val notes = intArrayOf(45, 53, 58, 64, 69, 72)

        fun synth(mode: String, noteList: IntArray, scale: Float = 1f): Array<ShortArray> {
            val out = Array(noteList.size * 25) { ShortArray(packet * 2) }
            var phase = 0.0
            for (p in out.indices) {
                val hz = PitchMap.hz(noteList[p / 25].toDouble())
                val arr = out[p]
                for (i in 0 until packet) {
                    val t = (p * packet + i) * (2.0 * PI / rate)
                    val mixed = mode == "wide" || mode == "center"
                    phase += hz * (2.0 * PI / rate) * (if (mixed) 1.0 + 0.009 * sin(5.3 * t) else 1.0)
                    var voice = if (mode == "silence") 0.0 else 0.11 * sin(phase)
                    if (mode == "weak") {
                        voice = 0.009 * sin(phase) + 0.10 * sin(2 * phase) +
                            0.013 * sin(3 * phase) + 0.055 * sin(4 * phase) +
                            0.008 * sin(5 * phase) + 0.055 * sin(6 * phase)
                    }
                    var left = 0.0
                    var right = 0.0
                    if (mixed) {
                        voice += 0.065 * sin(2 * phase + 0.4) + 0.048 * sin(3 * phase) +
                            0.036 * sin(4 * phase + 0.9) + 0.023 * sin(5 * phase)
                        if (mode == "wide") {
                            left = 0.23 * sin(147 * t) + 0.12 * sin(294 * t)
                            right = 0.21 * sin(246.94 * t) + 0.11 * sin(369.99 * t)
                        } else {
                            val b = 0.085 * sin(98 * t) + 0.056 * sin(196 * t) +
                                0.048 * sin(246.94 * t) + 0.042 * sin(293.66 * t)
                            left = b
                            right = b
                        }
                    }
                    arr[i * 2] = ((voice + left) * scale * 32767.0).toInt().coerceIn(-32768, 32767).toShort()
                    arr[i * 2 + 1] = ((voice + right) * scale * 32767.0).toInt().coerceIn(-32768, 32767).toShort()
                }
            }
            return out
        }

        fun feed(
            rs: LoopbackResampler,
            proc: LivePitchProcessor,
            packets: Array<ShortArray>,
            noteList: IntArray,
            start: Double,
            checkSilence: Boolean = false
        ): Triple<Double, Double, Int> {
            var correct = 0
            var total = 0
            var elapsedNs = 0L
            val out = ArrayList<LivePitchFrame>()
            for (p in packets.indices) {
                val now = start + (p + 1) * 0.020
                val t0 = System.nanoTime()
                rs.pushPcm16(packets[p], packets[p].size, now)
                elapsedNs += System.nanoTime() - t0
                out.clear()
                proc.drain(out)
                for (f in out) {
                    if (checkSilence) assertTrue("False pitch during silence: ${f.midi}", f.midi.isNaN())
                    val elapsed = f.timeSec - start
                    if (elapsed < 0.0) continue
                    val idx = (elapsed * 2.0).toInt()
                    if (idx !in noteList.indices) continue
                    val offset = elapsed - idx * 0.5
                    if (offset < 0.1 || offset >= 0.4) continue
                    total++
                    if (!f.midi.isNaN() && abs(f.midi - noteList[idx]) < 0.5f) correct++
                }
            }
            val acc = if (total == 0) 0.0 else correct.toDouble() / total
            val rtf = (elapsedNs / 1e9) / (packets.size * 0.020)
            return Triple(acc, rtf, total)
        }

        // 1. Core mixes: Tone, WeakFundamental, Silence, Center, Wide
        val afterGap = synth("tone", intArrayOf(57))
        for (mode in arrayOf("tone", "weak", "silence", "center", "wide")) {
            val packets = synth(mode, notes)
            val scores = DoubleArray(2)
            val rtfs = DoubleArray(2)
            for (k in 0..1) {
                val proc = LivePitchProcessor()
                val rs = LoopbackResampler(rate, 2, proc, initialVocalFocus = k == 1)
                val (acc, rtf, total) = feed(rs, proc, packets, notes, 1.0, checkSilence = mode == "silence")
                assertTrue("Too few scored frames in $mode: $total", total >= notes.size * 10)
                scores[k] = acc
                rtfs[k] = rtf
                if (mode == "tone") {
                    assertTrue("Tone regression (k=$k): $acc", acc >= 0.95)
                    val (resumed, _, _) = feed(rs, proc, afterGap, intArrayOf(57), 3.0 + notes.size * 0.5)
                    assertTrue("Failed to recover after 2s gap: $resumed", resumed >= 0.90)
                }
            }
            if (mode == "weak") assertTrue("WeakFundamental octave error: ${scores[1]}", scores[1] >= 0.95)
            if (mode == "center" || mode == "wide") {
                assertTrue("Slower than real time on $mode: ${rtfs[1]}", rtfs[1] < 1.0)
                assertTrue(
                    "Insufficient pitch recovery on $mode: raw=${scores[0]}, focus=${scores[1]}",
                    scores[1] >= 0.75 && scores[1] > scores[0] + 0.25
                )
            }
        }

        // 2. Octave-below centered accompaniment guard (A4 vocal + centered A3 odd harmonics)
        run {
            val octaveNotes = intArrayOf(69, 69, 69)
            val packets = Array(octaveNotes.size * 25) { ShortArray(packet * 2) }
            var phase = 0.0
            var bassPhase = 0.0
            val vHz = PitchMap.hz(69.0)
            val bHz = PitchMap.hz(57.0)
            for (p in packets.indices) {
                val arr = packets[p]
                for (i in 0 until packet) {
                    val t = (p * packet + i) * (2.0 * PI / rate)
                    phase += vHz * (2.0 * PI / rate) * (1.0 + 0.007 * sin(5.1 * t))
                    bassPhase += bHz * (2.0 * PI / rate)
                    val voice = 0.11 * sin(phase) + 0.065 * sin(2 * phase + 0.3) +
                        0.048 * sin(3 * phase) + 0.036 * sin(4 * phase + 0.7) + 0.023 * sin(5 * phase)
                    val bass = 0.028 * sin(bassPhase) + 0.026 * sin(3 * bassPhase) +
                        0.022 * sin(5 * bassPhase) + 0.020 * sin(7 * bassPhase)
                    val s = ((voice + bass) * 32767.0).toInt().coerceIn(-32768, 32767).toShort()
                    arr[i * 2] = s
                    arr[i * 2 + 1] = s
                }
            }
            val proc = LivePitchProcessor()
            val rs = LoopbackResampler(rate, 2, proc, initialVocalFocus = true)
            val (acc, _, _) = feed(rs, proc, packets, octaveNotes, 1.0)
            assertTrue("Octave-below accompaniment hijacked A4 vocal: $acc", acc >= 0.90)
        }

        // 3. Quiet playback (~ -34 dBFS)
        run {
            val packets = synth("wide", notes, scale = 0.06f)
            val proc = LivePitchProcessor()
            val rs = LoopbackResampler(rate, 2, proc, initialVocalFocus = true)
            val (acc, rtf, _) = feed(rs, proc, packets, notes, 1.0)
            assertTrue("Quiet playback degraded: acc=$acc, rtf=$rtf", rtf < 1.0 && acc >= 0.75)
        }

        // 4. Hot-toggle on -> off -> on without dropping frames
        run {
            val packets = synth("wide", intArrayOf(69, 69, 69))
            val proc = LivePitchProcessor()
            val rs = LoopbackResampler(rate, 2, proc, initialVocalFocus = true)
            val hits = IntArray(3)
            val out = ArrayList<LivePitchFrame>()
            for (i in packets.indices) {
                rs.vocalFocus = i < 25 || i >= 50
                rs.pushPcm16(packets[i], packets[i].size, (i + 1) * 0.020)
                out.clear()
                proc.drain(out)
                for (f in out) {
                    val sec = (f.timeSec * 2.0).toInt()
                    if (sec in 0..2 && f.timeSec - sec * 0.5 > 0.1 && !f.midi.isNaN() && abs(f.midi - 69f) < 0.5f) {
                        hits[sec]++
                    }
                }
            }
            assertTrue("Hot-toggle failed: ${hits.contentToString()}", hits[0] >= 12 && hits[1] <= 3 && hits[2] >= 12)
        }
    }
}
