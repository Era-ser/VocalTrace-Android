package com.vocaltrace.android.engine

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.URLEncoder
import java.util.zip.ZipInputStream
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element
import org.w3c.dom.Node
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

data class SearchSite(val name: String, val description: String, val url: String)

data class SongMetadata(val artist: String, val title: String, val fromTags: Boolean) {
    val displayLabel: String
        get() = when {
            artist.isNotEmpty() && title.isNotEmpty() -> "$artist - $title"
            title.isNotEmpty() -> title
            else -> artist
        }

    val query: String
        get() {
            val a = cleanForQuery(artist)
            val t = cleanForQuery(title)
            return when {
                a.isNotEmpty() && t.isNotEmpty() -> "$a $t"
                t.isNotEmpty() -> t
                else -> a
            }
        }

    companion object {
        private val BRACKET_NOISE = Regex("""\[[^\]]*]|【[^】]*】|\((?:[^)]*(?:live|remaster|official|ver\.?|version|mix|edit|hq|flac|ape|mp3|ogg|feat\.?|伴奏|纯音乐|现场)[^)]*)\)|（[^）]*(?:现场|伴奏|纯音乐|无损)[^）]*）""", RegexOption.IGNORE_CASE)
        private val KANA_READING = Regex("""\s*[(（][\u3040-\u30FF\s・ー]+[)）]""")
        private val LEADING_TRACK = Regex("""^\s*\d{1,2}\s*[.\-_、]\s*""")
        private val MULTI_SPACE = Regex("""\s+""")

        private fun cleanForQuery(s: String): String =
            MULTI_SPACE.replace(BRACKET_NOISE.replace(KANA_READING.replace(s, ""), " "), " ").trim()

        fun read(context: Context, uri: Uri, displayName: String): SongMetadata {
            var tagArtist = ""
            var tagTitle = ""
            try {
                val mmr = MediaMetadataRetriever()
                try {
                    mmr.setDataSource(context, uri)
                    tagTitle = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)?.trim() ?: ""
                    tagArtist = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)?.trim() ?: ""
                } finally {
                    mmr.release()
                }
            } catch (_: Exception) {
            }
            val (fnArtist, fnTitle) = parseFilename(displayName)
            val hasTags = tagTitle.isNotEmpty() || tagArtist.isNotEmpty()
            return SongMetadata(
                artist = tagArtist.ifEmpty { fnArtist },
                title = tagTitle.ifEmpty { fnTitle },
                fromTags = hasTags
            )
        }

        fun parseFilename(rawName: String): Pair<String, String> {
            var name = rawName
            val extraExts = arrayOf(".mflac0", ".mflac", ".mgg0", ".mgg", ".qmc0", ".ncm", ".flac", ".ape", ".ogg", ".mp3", ".wav", ".m4a")
            var stripped = true
            while (stripped) {
                stripped = false
                for (ext in extraExts) {
                    if (name.endsWith(ext, ignoreCase = true) && name.length > ext.length) {
                        name = name.dropLast(ext.length)
                        stripped = true
                    }
                }
            }
            name = MULTI_SPACE.replace(LEADING_TRACK.replace(BRACKET_NOISE.replace(name, " "), ""), " ").trim()
            for (sep in arrayOf(" - ", " — ", " – ", "－")) {
                val idx = name.indexOf(sep)
                if (idx > 0 && idx + sep.length < name.length) {
                    return name.substring(0, idx).trim() to name.substring(idx + sep.length).trim()
                }
            }
            return "" to name
        }

        fun buildSearchSites(meta: SongMetadata): List<SearchSite> {
            val enc = URLEncoder.encode(meta.query, "UTF-8")
            return listOf(
                SearchSite("Songsterr", "多轨吉他六线谱 / 人声谱", "https://www.songsterr.com/?pattern=$enc"),
                SearchSite("Ultimate Guitar", "欧美/流行吉他和弦谱与 Pro 谱", "https://www.ultimate-guitar.com/search.php?search_type=title&value=$enc"),
                SearchSite("U-FRET", "日语歌曲吉他和弦谱（带歌词）", "https://www.ufret.jp/search.php?key=$enc"),
                SearchSite("MuseScore", "标准五线谱（可下载 .mid/.mxl）", "https://musescore.com/sheetmusic?text=$enc"),
                SearchSite("有谱么 (Yopu)", "中文弹唱吉他谱与和弦谱", "https://www.bing.com/search?q=site%3Ayopu.co+$enc"),
                SearchSite("J-Total Music", "日语吉他弹唱和弦谱", "https://www.bing.com/search?q=site%3Amusic.j-total.net+$enc")
            )
        }
    }
}

data class MidiTrackInfo(
    val trackIndex: Int,
    val name: String,
    val channel: Int,
    val noteCount: Int,
    val minMidi: Int,
    val maxMidi: Int,
    val polyphonyRatio: Double,
    val isDrum: Boolean,
    val suggestedRole: String
) {
    val displayText: String
        get() {
            val range = if (noteCount > 0) "${PitchMap.name(minMidi)}–${PitchMap.name(maxMidi)}" else "无音符"
            val tag = if (suggestedRole.isNotEmpty()) " [$suggestedRole]" else ""
            return "轨 $trackIndex: ${name.ifEmpty { "Ch $channel" }} ($noteCount 音符, $range, 复音 ${(polyphonyRatio * 100).roundToInt()}%)$tag"
        }
}

data class ReferenceMetrics(
    val melodyFrames: Int,
    val melodyHitRate50c: Double,
    val melodyOctaveErrorRate: Double,
    val melodyMissRate: Double,
    val chordComparedSeconds: Double,
    val chordAgreementRate: Double,
    val chordRootAgreementRate: Double
) {
    fun formatSummary(): String {
        val parts = mutableListOf<String>()
        if (melodyFrames > 0) {
            parts.add(String.format("人声 ±50¢ 命中 %.1f%%（八度差 %.1f%% · 漏检 %.1f%%）",
                melodyHitRate50c * 100.0, melodyOctaveErrorRate * 100.0, melodyMissRate * 100.0))
        }
        if (chordComparedSeconds > 0.1) {
            parts.add(String.format("和弦一致 %.1f%%（根音一致 %.1f%%）",
                chordAgreementRate * 100.0, chordRootAgreementRate * 100.0))
        }
        return if (parts.isNotEmpty()) parts.joinToString(" · ") else "暂无可重叠比对的音符或和弦区间。"
    }
}

class ReferenceScore(
    sourceNameIn: String,
    notesIn: List<MelodyNote>?,
    chordsIn: List<ChordSegment>?,
    var timeOffset: Double = 0.0,
    val usedLyricAlignment: Boolean = false,
    lyricsIn: List<LyricSyllable>? = null
) {
    val sourceName: String = sourceNameIn.ifBlank { "标准对照谱" }
    val notes: List<MelodyNote> = (notesIn ?: emptyList()).sortedBy { it.start }
    val chords: List<ChordSegment> = (chordsIn ?: emptyList()).sortedBy { it.start }
    val lyrics: List<LyricSyllable> = (lyricsIn ?: emptyList()).sortedBy { it.start }
    val chordCount: Int = chords.count { !it.isRest }

    val hasMelody: Boolean get() = notes.isNotEmpty()
    val hasChords: Boolean get() = chordCount > 0
    val hasLyrics: Boolean get() = lyrics.isNotEmpty()

    fun firstVisibleNote(displayLeft: Double): Int {
        val rawLeft = displayLeft - timeOffset
        var lo = 0; var hi = notes.size
        while (lo < hi) {
            val m = (lo + hi) ushr 1
            if (notes[m].end < rawLeft) lo = m + 1 else hi = m
        }
        return lo
    }

    fun firstVisibleChord(displayLeft: Double): Int {
        val rawLeft = displayLeft - timeOffset
        var lo = 0; var hi = chords.size
        while (lo < hi) {
            val m = (lo + hi) ushr 1
            if (chords[m].end < rawLeft) lo = m + 1 else hi = m
        }
        return lo
    }

    fun chordAt(displaySeconds: Double): ChordSegment? {
        if (chords.isEmpty()) return null
        val raw = displaySeconds - timeOffset
        var lo = 0; var hi = chords.lastIndex
        while (lo <= hi) {
            val m = (lo + hi) ushr 1
            val s = chords[m]
            when {
                raw < s.start -> hi = m - 1
                raw >= s.end -> lo = m + 1
                else -> return s
            }
        }
        return null
    }

    fun toLyricTrack(): LyricTrack? {
        if (lyrics.isEmpty()) return null
        val lines = mutableListOf<LyricLine>()
        val allSylls = mutableListOf<LyricSyllable>()
        var cur = 0
        while (cur < lyrics.size) {
            var end = cur + 1
            while (end < lyrics.size && end - cur < 16 && lyrics[end].start - lyrics[end - 1].end < 1.15) end++
            val lineIdx = lines.size
            val lineSylls = mutableListOf<LyricSyllable>()
            val sb = StringBuilder()
            for (k in cur until end) {
                val r = lyrics[k]
                val s = max(0.0, r.start + timeOffset)
                val e = max(s + 0.05, r.end + timeOffset)
                val sy = LyricSyllable(s, e, r.text, r.reading, r.pitchMidi, r.melisma, 1.0f, lineIdx)
                lineSylls.add(sy); allSylls.add(sy)
                if (sb.isNotEmpty() && r.text.isNotEmpty() && LyricTokenizer.isLatinLetter(r.text.first()) && LyricTokenizer.isLatinLetter(sb.last())) sb.append(' ')
                sb.append(r.text)
            }
            lines.add(LyricLine(lineSylls.first().start, sb.toString(), lineSylls.last().end, lineSylls))
            cur = end
        }
        return LyricTrack(lines, allSylls, LyricAlignmentKind.ExactFormat, sourceName)
    }

    fun evaluate(aiPitch: PitchMap?, aiChords: ChordMap?): ReferenceMetrics {
        var mTotal = 0; var mHit = 0; var mOct = 0; var mMiss = 0
        if (hasMelody && aiPitch != null) {
            for (n in notes) {
                val s = max(0.0, n.start + timeOffset)
                val e = min(aiPitch.duration, n.end + timeOffset)
                if (e - s < 0.02) continue
                var t = s + 0.01
                while (t < e - 0.005) {
                    mTotal++
                    val ai = aiPitch.at(t)
                    if (ai.isNaN()) { mMiss++ }
                    else {
                        val diff = abs(ai - n.midi)
                        if (diff <= 0.50f) mHit++
                        else if (abs(diff - 12f) <= 0.50f || abs(diff - 24f) <= 0.50f) mOct++
                    }
                    t += 0.02
                }
            }
        }
        var cTotal = 0.0; var cExact = 0.0; var cRoot = 0.0
        if (hasChords && aiChords != null && aiChords.chordCount > 0) {
            val step = 0.05
            for (rc in chords) {
                if (rc.isRest) continue
                val s = max(0.0, rc.start + timeOffset)
                val e = min(aiChords.duration, rc.end + timeOffset)
                if (e - s < step) continue
                var t = s + step * 0.5
                while (t < e) {
                    val ac = aiChords.at(t)
                    if (ac != null && !ac.isRest) {
                        cTotal += step
                        if (ac.root == rc.root) {
                            cRoot += step
                            if (ac.quality == rc.quality) cExact += step
                        }
                    }
                    t += step
                }
            }
        }
        return ReferenceMetrics(
            mTotal,
            if (mTotal > 0) mHit.toDouble() / mTotal else 0.0,
            if (mTotal > 0) mOct.toDouble() / mTotal else 0.0,
            if (mTotal > 0) mMiss.toDouble() / mTotal else 0.0,
            cTotal,
            if (cTotal > 0) cExact / cTotal else 0.0,
            if (cTotal > 0) cRoot / cTotal else 0.0
        )
    }

    fun estimateBestOffset(aiPitch: PitchMap?, aiChords: ChordMap?, maxSearchSec: Double = 8.0): Double {
        if ((!hasMelody || aiPitch == null) && (!hasChords || aiChords == null || aiChords.chordCount == 0)) return 0.0
        val zeroScore = scoreOffset(0.0, aiPitch, aiChords)
        val peaks = mutableListOf<Pair<Double, Double>>()
        var off = -maxSearchSec
        while (off <= maxSearchSec + 1e-6) {
            peaks.add(off to scoreOffset(off, aiPitch, aiChords))
            off += 0.20
        }
        peaks.sortByDescending { it.second }
        var bestOff = 0.0
        var bestScore = zeroScore
        for (k in 0 until min(4, peaks.size)) {
            val center = peaks[k].first
            var localBest = Double.NEGATIVE_INFINITY
            var tieSum = 0.0; var tieCnt = 0
            var o = center - 0.24
            while (o <= center + 0.24 + 1e-6) {
                val sc = scoreOffset(o, aiPitch, aiChords)
                if (sc > localBest + 1e-6) { localBest = sc; tieSum = o; tieCnt = 1 }
                else if (abs(sc - localBest) <= 1e-6) { tieSum += o; tieCnt++ }
                o += 0.02
            }
            if (tieCnt > 0 && localBest > bestScore) {
                bestScore = localBest
                bestOff = tieSum / tieCnt
            }
        }
        if (abs(bestOff) < 0.04 || bestScore <= zeroScore + max(1.0, abs(zeroScore) * 0.03)) return 0.0
        return (bestOff * 100.0).roundToInt() / 100.0
    }

    private fun scoreOffset(offset: Double, aiPitch: PitchMap?, aiChords: ChordMap?): Double {
        var score = 0.0
        if (hasMelody && aiPitch != null) {
            val stride = max(1, notes.size / 160)
            val fracs = doubleArrayOf(0.12, 0.38, 0.62, 0.88)
            var i = 0
            while (i < notes.size) {
                val n = notes[i]
                val dur = n.end - n.start
                if (dur >= 0.05) {
                    for (f in fracs) {
                        val t = n.start + dur * f + offset
                        if (t < 0 || t >= aiPitch.duration) continue
                        val ai = aiPitch.at(t)
                        if (ai.isNaN()) { score -= 0.08; continue }
                        val diff = abs(ai - n.midi)
                        score += when {
                            diff <= 0.60f -> 0.45
                            abs(diff - 12f) <= 0.60f -> 0.15
                            else -> -0.12
                        }
                    }
                }
                i += stride
            }
        }
        if (hasChords && aiChords != null && aiChords.chordCount > 0) {
            val stride = max(1, chords.size / 100)
            val fracs = doubleArrayOf(0.2, 0.5, 0.8)
            var i = 0
            while (i < chords.size) {
                val c = chords[i]
                if (!c.isRest && c.end - c.start >= 0.08) {
                    for (f in fracs) {
                        val t = c.start + (c.end - c.start) * f + offset
                        if (t < 0 || t >= aiChords.duration) continue
                        val ac = aiChords.at(t) ?: continue
                        if (ac.isRest) continue
                        score += when {
                            ac.root == c.root && ac.quality == c.quality -> 0.5
                            ac.root == c.root -> 0.2
                            else -> -0.1
                        }
                    }
                }
                i += stride
            }
        }
        return score
    }

    fun save(file: File) {
        DataOutputStream(BufferedOutputStream(FileOutputStream(file))).use { out ->
            out.writeInt(MAGIC)
            out.writeInt(2)
            out.writeUTF(sourceName)
            out.writeDouble(timeOffset)
            out.writeBoolean(usedLyricAlignment)
            out.writeInt(notes.size)
            for (n in notes) { out.writeDouble(n.start); out.writeDouble(n.end); out.writeInt(n.midi) }
            out.writeInt(chords.size)
            for (c in chords) { out.writeDouble(c.start); out.writeDouble(c.end); out.writeInt(c.root); out.writeInt(c.quality.id) }
            out.writeInt(lyrics.size)
            for (l in lyrics) { out.writeDouble(l.start); out.writeDouble(l.end); out.writeUTF(l.text); out.writeFloat(l.pitchMidi); out.writeBoolean(l.melisma) }
        }
    }

    companion object {
        private const val MAGIC = 0x53525456 // "VTRS"
        private val VT_LINE_RX = Regex("""^\s*\[(\d{1,3}):(\d{2}(?:\.\d{1,3})?)\s*[-–—]\s*(\d{1,3}):(\d{2}(?:\.\d{1,3})?)]\s*([^\s(（]+)""")
        private val LAB_LINE_RX = Regex("""^\s*(\d+(?:\.\d+)?)\s+(\d+(?:\.\d+)?)\s+(\S+)""")
        private val INLINE_CHORD_RX = Regex("""\[([^\[\]]+)]""")
        private val SECTION_RX = Regex("""^\s*[\[(【]?(?:intro|verse|chorus|bridge|outro|solo|pre-chorus|interlude|hook|coda|capo|bpm|key|ending|前奏|主歌|副歌|间奏|桥段|尾奏|变调夹)[^\]\)】]*[\])】]?\s*$""", RegexOption.IGNORE_CASE)

        fun load(file: File): ReferenceScore {
            DataInputStream(BufferedInputStream(FileInputStream(file))).use { inp ->
                if (inp.readInt() != MAGIC) throw IOException("Invalid reference score header")
                val ver = inp.readInt()
                if (ver != 1 && ver != 2) throw IOException("Unsupported reference score version")
                val name = inp.readUTF()
                val offset = inp.readDouble()
                val lrcAligned = inp.readBoolean()
                val nCount = inp.readInt()
                val notes = ArrayList<MelodyNote>(nCount)
                for (i in 0 until nCount) notes.add(MelodyNote(inp.readDouble(), inp.readDouble(), inp.readInt()))
                val cCount = inp.readInt()
                val chords = ArrayList<ChordSegment>(cCount)
                for (i in 0 until cCount) chords.add(ChordSegment(inp.readDouble(), inp.readDouble(), inp.readInt(), ChordQuality.fromId(inp.readInt())))
                val lyrics = mutableListOf<LyricSyllable>()
                if (ver >= 2) {
                    val lyCount = inp.readInt()
                    for (i in 0 until lyCount) {
                        lyrics.add(LyricSyllable(inp.readDouble(), inp.readDouble(), inp.readUTF(), "", inp.readFloat(), inp.readBoolean(), 1.0f, -1))
                    }
                }
                return ReferenceScore(name, notes, chords, offset, lrcAligned, lyrics)
            }
        }

        // ==================== PURE KOTLIN SMF MIDI PARSER ====================

        private data class TempoSeg(val tick: Long, val sec: Double, val uspq: Int)
        private data class RawMidiNote(val start: Double, val end: Double, val midi: Int)
        private data class ParsedMidi(val ppq: Int, val tracks: List<ParsedTrack>)
        private data class ParsedTrack(val index: Int, val name: String, val channel: Int, val isDrum: Boolean, val notes: List<RawMidiNote>)

        private fun parseSmf(bytes: ByteArray): ParsedMidi {
            var pos = 0
            fun readU8(): Int = bytes[pos++].toInt() and 0xFF
            fun readU16(): Int = (readU8() shl 8) or readU8()
            fun readU32(): Int = (readU8() shl 24) or (readU8() shl 16) or (readU8() shl 8) or readU8()
            fun readVarLen(): Int {
                var v = 0
                for (k in 0 until 4) {
                    val b = readU8()
                    v = (v shl 7) or (b and 0x7F)
                    if ((b and 0x80) == 0) break
                }
                return v
            }
            if (bytes.size < 14 || String(bytes, 0, 4, Charsets.US_ASCII) != "MThd")
                throw IOException("不是有效的标准 MIDI 文件 (缺少 MThd 头)")
            pos = 4
            val hdrLen = readU32()
            readU16() // format
            val numTracks = readU16()
            val ppq = readU16().coerceAtLeast(1)
            pos = 8 + hdrLen

            data class RawTrackEv(val idx: Int, val name: String, val rawNoteTicks: List<Triple<Long, Long, Int>>, val channel: Int, val isDrum: Boolean)
            val rawTempos = mutableListOf<Pair<Long, Int>>()
            val rawTracks = mutableListOf<RawTrackEv>()

            for (t in 0 until numTracks) {
                if (pos + 8 > bytes.size) break
                val id = String(bytes, pos, 4, Charsets.US_ASCII); pos += 4
                val len = readU32()
                val end = min(bytes.size, pos + len)
                if (id != "MTrk") { pos = end; continue }

                var tick = 0L
                var running = 0
                var trackName = ""
                val open = HashMap<Int, Long>()
                val noteTicks = mutableListOf<Triple<Long, Long, Int>>()
                val chCounts = IntArray(17)
                var drumCnt = 0; var nonDrumCnt = 0

                while (pos < end) {
                    tick += readVarLen()
                    if (pos >= end) break
                    var status = bytes[pos].toInt() and 0xFF
                    if (status >= 0x80) {
                        pos++
                        if (status < 0xF0) running = status
                    } else {
                        status = running
                    }
                    if (status == 0xFF) {
                        if (pos >= end) break
                        val metaType = readU8()
                        val mLen = readVarLen()
                        val mEnd = min(end, pos + mLen)
                        if (metaType == 0x03 && trackName.isEmpty()) {
                            trackName = String(bytes, pos, mEnd - pos, Charsets.UTF_8).trim()
                        } else if (metaType == 0x51 && mEnd - pos >= 3) {
                            val uspq = ((bytes[pos].toInt() and 0xFF) shl 16) or ((bytes[pos + 1].toInt() and 0xFF) shl 8) or (bytes[pos + 2].toInt() and 0xFF)
                            rawTempos.add(tick to uspq)
                        }
                        pos = mEnd
                    } else if (status == 0xF0 || status == 0xF7) {
                        val sLen = readVarLen()
                        pos = min(end, pos + sLen)
                    } else {
                        val cmd = status and 0xF0
                        val ch = (status and 0x0F) + 1
                        when (cmd) {
                            0x80, 0x90 -> {
                                if (pos + 2 > end) { pos = end; break }
                                val note = readU8(); val vel = readU8()
                                val key = ch * 128 + note
                                if (cmd == 0x90 && vel > 0) {
                                    if (ch == 10) drumCnt++ else nonDrumCnt++
                                    if (ch in 1..16) chCounts[ch]++
                                    open[key]?.let { prev -> if (tick > prev) noteTicks.add(Triple(prev, tick, note)) }
                                    open[key] = tick
                                } else {
                                    open.remove(key)?.let { prev -> if (tick > prev) noteTicks.add(Triple(prev, tick, note)) }
                                }
                            }
                            0xA0, 0xB0, 0xE0 -> pos = min(end, pos + 2)
                            0xC0, 0xD0 -> pos = min(end, pos + 1)
                            else -> pos = end
                        }
                    }
                }
                pos = end
                var bestCh = 1; var bestCnt = -1
                for (c in 1..16) if (chCounts[c] > bestCnt) { bestCnt = chCounts[c]; bestCh = c }
                rawTracks.add(RawTrackEv(t, trackName, noteTicks, bestCh, drumCnt > nonDrumCnt))
            }

            rawTempos.sortBy { it.first }
            val tempoMap = mutableListOf(TempoSeg(0L, 0.0, 500000))
            var lastT = 0L; var lastS = 0.0; var curU = 500000
            for ((tk, us) in rawTempos) {
                val safeUs = us.coerceAtLeast(10000)
                if (tk == lastT) { tempoMap[tempoMap.lastIndex] = TempoSeg(tk, lastS, safeUs); curU = safeUs }
                else {
                    lastS += (tk - lastT) * (curU / 1_000_000.0) / ppq
                    lastT = tk; curU = safeUs
                    tempoMap.add(TempoSeg(tk, lastS, curU))
                }
            }
            fun tickToSec(tk: Long): Double {
                var lo = 0; var hi = tempoMap.lastIndex; var idx = 0
                while (lo <= hi) {
                    val m = (lo + hi) ushr 1
                    if (tempoMap[m].tick <= tk) { idx = m; lo = m + 1 } else hi = m - 1
                }
                val seg = tempoMap[idx]
                return seg.sec + (tk - seg.tick) * (seg.uspq / 1_000_000.0) / ppq
            }

            val tracks = rawTracks.map { rt ->
                val notes = rt.rawNoteTicks.mapNotNull { (sT, eT, m) ->
                    val s = tickToSec(sT); val e = tickToSec(eT)
                    if (e - s >= 0.02) RawMidiNote(s, e, m) else null
                }.sortedWith(compareBy<RawMidiNote> { it.start }.thenByDescending { it.midi })
                ParsedTrack(rt.idx, rt.name, rt.channel, rt.isDrum, notes)
            }
            return ParsedMidi(ppq, tracks)
        }

        fun inspectMidiTracks(bytes: ByteArray): Triple<List<MidiTrackInfo>, Int, Int> {
            val parsed = parseSmf(bytes)
            val infos = mutableListOf<MidiTrackInfo>()
            var sugMel = -1; var sugCh = -1
            var bestMel = Double.NEGATIVE_INFINITY; var bestCh = Double.NEGATIVE_INFINITY

            for (tr in parsed.tracks) {
                if (tr.notes.isEmpty()) continue
                var minM = 127; var maxM = 0; var overlap = 0; var activeEnd = -1.0
                for (i in tr.notes.indices) {
                    val n = tr.notes[i]
                    if (n.midi < minM) minM = n.midi
                    if (n.midi > maxM) maxM = n.midi
                    if (i > 0 && n.start < activeEnd - 0.04) overlap++
                    if (n.end > activeEnd) activeEnd = n.end
                }
                val poly = overlap.toDouble() / max(1, tr.notes.size)
                val low = tr.name.lowercase()
                val vocalName = listOf("vocal", "voice", "melody", "lead", "sing", "人声", "主唱", "旋律").any { low.contains(it) }
                val chordName = listOf("guitar", "chord", "rhythm", "accomp", "piano", "strum", "吉他", "和弦", "伴奏").any { low.contains(it) }
                if (!tr.isDrum) {
                    var ms = (1.0 - poly) * 2.5 + min(1.5, tr.notes.size / 60.0)
                    if (vocalName) ms += 4.0
                    if (minM >= 40 && maxM <= 88) ms += 1.0
                    if (maxM < 50) ms -= 2.5
                    if (ms > bestMel) { bestMel = ms; sugMel = tr.index }

                    var cs = poly * 3.0 + min(1.5, tr.notes.size / 80.0)
                    if (chordName) cs += 3.5
                    if (poly >= 0.25 && cs > bestCh) { bestCh = cs; sugCh = tr.index }
                }
                val role = when {
                    tr.isDrum -> "打击乐"
                    vocalName -> "人声候选"
                    chordName -> "吉他/伴奏候选"
                    poly >= 0.35 -> "和弦/复音轨"
                    else -> "单音旋律轨"
                }
                infos.add(MidiTrackInfo(tr.index, tr.name, tr.channel, tr.notes.size, minM, maxM, poly, tr.isDrum, role))
            }
            if (sugCh == sugMel && infos.size > 1) {
                sugCh = infos.filter { !it.isDrum && it.trackIndex != sugMel && it.polyphonyRatio >= 0.20 }
                    .maxByOrNull { it.polyphonyRatio * 3.0 + if (it.suggestedRole.contains("吉他")) 3.0 else 0.0 }?.trackIndex ?: -1
            }
            return Triple(infos, sugMel, sugCh)
        }

        fun loadMidiBytes(
            bytes: ByteArray,
            sourceName: String,
            melodyTrack: Int,
            chordTrack: Int,
            aiPitch: PitchMap? = null,
            aiChords: ChordMap? = null,
            autoAlign: Boolean = true
        ): ReferenceScore {
            val parsed = parseSmf(bytes)
            val melNotes = parsed.tracks.firstOrNull { it.index == melodyTrack }?.let { convertToMonophonic(it.notes) } ?: emptyList()
            val chords = parsed.tracks.firstOrNull { it.index == chordTrack }?.let { extractChordsFromNotes(it.notes) } ?: emptyList()
            val rs = ReferenceScore(sourceName, melNotes, chords, 0.0, false)
            if (autoAlign) rs.timeOffset = rs.estimateBestOffset(aiPitch, aiChords)
            return rs
        }

        private fun convertToMonophonic(raw: List<RawMidiNote>): List<MelodyNote> {
            val result = mutableListOf<MelodyNote>()
            for (cur in raw) {
                if (cur.end - cur.start < 0.025) continue
                if (result.isNotEmpty()) {
                    val prev = result.last()
                    if (abs(cur.start - prev.start) < 0.03) {
                        if (cur.midi > prev.midi) result[result.lastIndex] = MelodyNote(cur.start, cur.end, cur.midi)
                        continue
                    }
                    if (cur.start < prev.end) {
                        if (cur.start - prev.start >= 0.025) result[result.lastIndex] = MelodyNote(prev.start, cur.start, prev.midi)
                        else {
                            if (cur.midi > prev.midi) result[result.lastIndex] = MelodyNote(cur.start, cur.end, cur.midi)
                            continue
                        }
                    }
                }
                result.add(MelodyNote(cur.start, cur.end, cur.midi))
            }
            return result
        }

        private fun extractChordsFromNotes(raw: List<RawMidiNote>): List<ChordSegment> {
            if (raw.isEmpty()) return emptyList()
            val boundaries = mutableListOf<Double>()
            var totalEnd = 0.0
            for (n in raw) {
                if (n.end > totalEnd) totalEnd = n.end
                if (boundaries.isEmpty() || n.start - boundaries.last() >= 0.12) boundaries.add(n.start)
            }
            boundaries.add(totalEnd)
            val segs = mutableListOf<ChordSegment>()
            for (b in 0 until boundaries.lastIndex) {
                val s = boundaries[b]; val e = boundaries[b + 1]
                if (e - s < 0.08) continue
                val probe = s + min(0.12, (e - s) * 0.45)
                val pcs = HashSet<Int>()
                var lowest = Int.MAX_VALUE; var hits = 0
                for (n in raw) {
                    if (n.start > probe + 0.06) break
                    if (n.end <= s + 0.02) continue
                    if (n.start <= probe + 0.06 && n.end >= probe - 0.02) {
                        pcs.add(((n.midi % 12) + 12) % 12)
                        if (n.midi < lowest) lowest = n.midi
                        hits++
                    }
                }
                if (hits < 2 || pcs.size < 2) continue
                val match = matchPcsToChord(pcs, ((lowest % 12) + 12) % 12) ?: continue
                if (segs.isNotEmpty() && !segs.last().isRest && segs.last().root == match.first && segs.last().quality == match.second && s - segs.last().end <= 0.18) {
                    segs[segs.lastIndex] = ChordSegment(segs.last().start, e, match.first, match.second)
                } else {
                    segs.add(ChordSegment(s, e, match.first, match.second))
                }
            }
            return segs
        }

        private fun matchPcsToChord(pcs: Set<Int>, bassPc: Int): Pair<Int, ChordQuality>? {
            var bestRoot = -1; var bestQ = ChordQuality.Major; var bestScore = 0.5
            for (q in ChordQuality.entries) {
                val ivs = ChordMap.intervalsOf(q)
                for (r in 0 until 12) {
                    var inC = 0
                    for (iv in ivs) if (pcs.contains((r + iv) % 12)) inC++
                    val outC = pcs.size - inC
                    val miss = ivs.size - inC
                    var sc = inC * 1.15 - outC * 0.85 - miss * 0.45
                    if (r == bassPc) sc += 0.55
                    if (ivs.size == 3) sc += 0.08
                    if (sc > bestScore) { bestScore = sc; bestRoot = r; bestQ = q }
                }
            }
            return if (bestRoot >= 0) bestRoot to bestQ else null
        }

        // ==================== MUSICXML (.xml / .musicxml / .mxl) ====================

        fun loadMusicXmlBytes(
            bytes: ByteArray,
            sourceName: String,
            aiPitch: PitchMap? = null,
            aiChords: ChordMap? = null,
            autoAlign: Boolean = true
        ): ReferenceScore {
            val xmlBytes = if (sourceName.endsWith(".mxl", true) || (bytes.size >= 2 && bytes[0] == 0x50.toByte() && bytes[1] == 0x4B.toByte())) {
                extractMxlXml(bytes)
            } else bytes

            val factory = DocumentBuilderFactory.newInstance().apply {
                isNamespaceAware = false
                try { setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false) } catch (_: Exception) {}
                try { setFeature("http://xml.org/sax/features/external-general-entities", false) } catch (_: Exception) {}
                try { setFeature("http://xml.org/sax/features/external-parameter-entities", false) } catch (_: Exception) {}
            }
            val doc = factory.newDocumentBuilder().parse(ByteArrayInputStream(xmlBytes))
            val partNames = HashMap<String, String>()
            val spNodes = doc.getElementsByTagName("score-part")
            for (i in 0 until spNodes.length) {
                val el = spNodes.item(i) as? Element ?: continue
                val id = el.getAttribute("id")
                val nm = firstChildText(el, "part-name")
                if (id.isNotEmpty()) partNames[id] = nm
            }

            val parts = doc.getElementsByTagName("part")
            var bestMel: List<MelodyNote>? = null
            var bestLyrics: List<LyricSyllable>? = null
            var bestMelScore = Double.NEGATIVE_INFINITY
            var bestChords: List<ChordSegment>? = null

            for (i in 0 until parts.length) {
                val part = parts.item(i) as? Element ?: continue
                val pid = part.getAttribute("id")
                val pname = partNames[pid] ?: pid
                val (pNotes, pChords, pLyrics) = parseMusicXmlPart(part)
                if (pChords.isNotEmpty() && (bestChords == null || pChords.size > bestChords.size)) bestChords = pChords
                if (pNotes.isNotEmpty()) {
                    val mono = convertToMonophonic(pNotes)
                    val low = pname.lowercase()
                    var sc = min(2.0, mono.size / 50.0)
                    if (pLyrics.isNotEmpty()) sc += 4.5
                    if (listOf("vocal", "voice", "melody", "lead", "sing", "人声", "主唱", "旋律").any { low.contains(it) }) sc += 5.0
                    if (low.contains("drum") || low.contains("perc")) sc -= 10.0
                    if (sc > bestMelScore) { bestMelScore = sc; bestMel = mono; bestLyrics = pLyrics }
                }
            }
            val rs = ReferenceScore(sourceName, bestMel, bestChords, 0.0, false, bestLyrics)
            if (!rs.hasMelody && !rs.hasChords) throw IOException("MusicXML 中未解析到音符或 <harmony> 和弦标记。")
            if (autoAlign) rs.timeOffset = rs.estimateBestOffset(aiPitch, aiChords)
            return rs
        }

        private fun extractMxlXml(zipBytes: ByteArray): ByteArray {
            val entries = HashMap<String, ByteArray>()
            ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
                while (true) {
                    val e = zis.nextEntry ?: break
                    if (!e.isDirectory) entries[e.name] = zis.readBytes()
                }
            }
            val container = entries["META-INF/container.xml"]
            if (container != null) {
                val m = Regex("""full-path\s*=\s*"([^"]+)"""").find(String(container, Charsets.UTF_8))
                val target = m?.groupValues?.get(1)
                if (target != null && entries.containsKey(target)) return entries[target]!!
            }
            val fallback = entries.entries.firstOrNull { !it.key.startsWith("META-INF/", true) && (it.key.endsWith(".xml", true) || it.key.endsWith(".musicxml", true)) }
            return fallback?.value ?: throw IOException("MXL 压缩包中未找到 MusicXML 文件。")
        }

        private fun firstChild(parent: Element, name: String): Element? {
            var n: Node? = parent.firstChild
            while (n != null) {
                if (n.nodeType == Node.ELEMENT_NODE && n.nodeName == name) return n as Element
                n = n.nextSibling
            }
            return null
        }

        private fun firstChildText(parent: Element, name: String): String = firstChild(parent, name)?.textContent?.trim() ?: ""

        private fun parseMusicXmlPart(part: Element): Triple<List<RawMidiNote>, List<ChordSegment>, List<LyricSyllable>> {
            val notes = mutableListOf<RawMidiNote>()
            val chordEvents = mutableListOf<ChordSegment>()
            val lyrics = mutableListOf<LyricSyllable>()
            var divisions = 1; var bpm = 120.0; var curTime = 0.0; var lastNoteStart = 0.0
            val tiedStarts = HashMap<Int, Double>()
            val tiedLyrics = HashMap<Int, String>()

            var mNode: Node? = part.firstChild
            while (mNode != null) {
                if (mNode.nodeType == Node.ELEMENT_NODE && mNode.nodeName == "measure") {
                    val mStart = curTime; var mMax = curTime
                    var child: Node? = mNode.firstChild
                    while (child != null) {
                        if (child.nodeType == Node.ELEMENT_NODE) {
                            val el = child as Element
                            when (el.nodeName) {
                                "attributes" -> firstChildText(el, "divisions").toIntOrNull()?.let { if (it > 0) divisions = it }
                                "sound" -> el.getAttribute("tempo").toDoubleOrNull()?.let { if (it in 20.0..360.0) bpm = it }
                                "direction" -> {
                                    firstChild(el, "sound")?.getAttribute("tempo")?.toDoubleOrNull()?.let { if (it in 20.0..360.0) bpm = it }
                                }
                                "backup" -> {
                                    val d = (firstChildText(el, "duration").toDoubleOrNull() ?: 0.0) / divisions * (60.0 / bpm)
                                    curTime = max(mStart, curTime - d)
                                }
                                "forward" -> {
                                    val d = (firstChildText(el, "duration").toDoubleOrNull() ?: 0.0) / divisions * (60.0 / bpm)
                                    curTime += d; if (curTime > mMax) mMax = curTime
                                }
                                "harmony" -> {
                                    val rootEl = firstChild(el, "root")
                                    val step = if (rootEl != null) letterToPc(firstChildText(rootEl, "root-step")) else -1
                                    if (step >= 0) {
                                        val alt = (firstChildText(rootEl!!, "root-alter").toDoubleOrNull() ?: 0.0).roundToInt()
                                        var root = ((step + alt) % 12 + 12) % 12
                                        val k = firstChildText(el, "kind").lowercase()
                                        val q = when {
                                            k == "none" -> { root = -1; ChordQuality.Major }
                                            k.contains("major-seventh") || k == "maj7" -> ChordQuality.Maj7
                                            k.contains("minor-seventh") || k == "min7" || k.contains("half-diminished") -> ChordQuality.Min7
                                            k.contains("suspended-fourth") || k == "sus4" -> ChordQuality.Sus4
                                            k.contains("dominant") || k == "7" -> ChordQuality.Dom7
                                            k.contains("minor") || k.contains("diminished") -> ChordQuality.Minor
                                            else -> ChordQuality.Major
                                        }
                                        chordEvents.add(ChordSegment(curTime, curTime, root, q))
                                    }
                                }
                                "note" -> {
                                    if (firstChild(el, "grace") == null) {
                                        val isChord = firstChild(el, "chord") != null
                                        val isRest = firstChild(el, "rest") != null
                                        val durSec = (firstChildText(el, "duration").toDoubleOrNull() ?: 0.0) / divisions * (60.0 / bpm)
                                        val nStart = if (isChord) lastNoteStart else curTime
                                        val nEnd = nStart + durSec
                                        if (!isRest) {
                                            val pitchEl = firstChild(el, "pitch")
                                            if (pitchEl != null) {
                                                val pc = letterToPc(firstChildText(pitchEl, "step"))
                                                val oct = firstChildText(pitchEl, "octave").toIntOrNull()
                                                val alt = (firstChildText(pitchEl, "alter").toDoubleOrNull() ?: 0.0).roundToInt()
                                                if (pc >= 0 && oct != null) {
                                                    val midi = (oct + 1) * 12 + pc + alt
                                                    if (midi in 21..108) {
                                                        var tieStart = false; var tieStop = false
                                                        val ties = el.getElementsByTagName("tie")
                                                        for (ti in 0 until ties.length) {
                                                            val tt = (ties.item(ti) as? Element)?.getAttribute("type")
                                                            if (tt == "start") tieStart = true
                                                            if (tt == "stop") tieStop = true
                                                        }
                                                        val lyEl = firstChild(el, "lyric")
                                                        var effLy = if (lyEl != null) firstChildText(lyEl, "text") else ""
                                                        var mel = lyEl != null && firstChild(lyEl, "extend") != null
                                                        var effStart = nStart
                                                        if (tieStop && tiedStarts.containsKey(midi)) {
                                                            effStart = tiedStarts.remove(midi)!!
                                                            if (effLy.isEmpty()) effLy = tiedLyrics.remove(midi) ?: ""
                                                            else tiedLyrics.remove(midi)
                                                            mel = true
                                                        }
                                                        if (tieStart) {
                                                            tiedStarts[midi] = effStart
                                                            if (effLy.isNotEmpty()) tiedLyrics[midi] = effLy
                                                        } else if (nEnd - effStart >= 0.02) {
                                                            notes.add(RawMidiNote(effStart, nEnd, midi))
                                                            if (effLy.isNotEmpty()) {
                                                                lyrics.add(LyricSyllable(effStart, nEnd, effLy, "", midi.toFloat(), mel, 1.0f, -1))
                                                            }
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                        if (!isChord) { lastNoteStart = curTime; curTime = nEnd; if (curTime > mMax) mMax = curTime }
                                    }
                                }
                            }
                        }
                        child = child.nextSibling
                    }
                    curTime = mMax
                }
                mNode = mNode.nextSibling
            }
            val chords = mutableListOf<ChordSegment>()
            if (chordEvents.isNotEmpty()) {
                chordEvents.sortBy { it.start }
                val pieceEnd = max(curTime, chordEvents.last().start + 2.0)
                for (i in chordEvents.indices) {
                    val s = chordEvents[i].start
                    val e = if (i + 1 < chordEvents.size) chordEvents[i + 1].start else pieceEnd
                    if (e - s >= 0.04) chords.add(ChordSegment(s, e, chordEvents[i].root, chordEvents[i].quality))
                }
            }
            return Triple(notes.sortedWith(compareBy<RawMidiNote> { it.start }.thenByDescending { it.midi }), chords, lyrics)
        }

        private fun letterToPc(s: String): Int = when (s.firstOrNull()?.uppercaseChar()) {
            'C' -> 0; 'D' -> 2; 'E' -> 4; 'F' -> 5; 'G' -> 7; 'A' -> 9; 'B' -> 11; else -> -1
        }

        // ==================== CHORD SYMBOL & TEXT / .LAB / CHORDPRO PARSER ====================

        fun tryParseChordSymbol(raw: String): Pair<Int, ChordQuality>? {
            val s = raw.trim().trim('|', '(', ')', ',', ';', '・', '　')
            if (s.isEmpty()) return null
            val up = s.uppercase()
            if (up == "N" || up == "N.C." || up == "NC" || up == "NOCHORD" || up == "X") return -1 to ChordQuality.Major
            val c0 = s[0]
            if (c0 !in 'A'..'G') return null
            var pc = letterToPc(c0.toString())
            var pos = 1
            if (pos < s.length) {
                when (s[pos]) {
                    '#', '♯' -> { pc = (pc + 1) % 12; pos++ }
                    'b', '♭' -> { pc = (pc + 11) % 12; pos++ }
                }
            }
            var rest = s.substring(pos)
            val slash = rest.indexOf('/')
            if (slash >= 0) {
                val bass = rest.substring(slash + 1).trim()
                if (bass.isEmpty() || bass.length > 3) return null
                if (bass[0] in 'A'..'G') {
                    if (bass.length == 2 && bass[1] !in "#♯b♭") return null
                    if (bass.length == 3) return null
                } else if (!bass[0].isDigit()) return null
                rest = rest.substring(0, slash)
            }
            if (rest.startsWith(":")) rest = rest.substring(1)
            val paren = rest.indexOf('(')
            if (paren >= 0 && rest.endsWith(")")) rest = rest.substring(0, paren)

            val rl = rest.lowercase()
            return when {
                rl in setOf("", "maj", "5", "6", "add9", "add2", "sus2", "aug", "+", "69", "6/9") || rest == "M" -> pc to ChordQuality.Major
                rest == "M7" || rest == "M9" || rl in setOf("maj7", "maj9", "maj13", "δ", "δ7", "△7", "major7", "7m") -> pc to ChordQuality.Maj7
                rl in setOf("m7", "min7", "-7", "m9", "min9", "m11", "m7b5", "m7-5", "hdim7", "ø", "ø7") -> pc to ChordQuality.Min7
                rl in setOf("sus4", "sus", "7sus4", "7sus", "9sus4") -> pc to ChordQuality.Sus4
                rl in setOf("m", "min", "-", "m6", "madd9", "dim", "dim7", "°", "°7", "mmaj7") -> pc to ChordQuality.Minor
                rl in setOf("7", "dom7", "9", "11", "13", "7b9", "7#9", "7#5", "7b5") -> pc to ChordQuality.Dom7
                else -> null
            }
        }

        fun parseChordText(
            content: String,
            songDuration: Double,
            lyrics: LyricTrack? = null,
            sourceName: String = "粘贴和弦谱"
        ): ReferenceScore {
            val lines = content.removePrefix("\uFEFF").lines()
            // 1. Timestamped formats (.lab or VocalTrace sheet)
            val timed = mutableListOf<ChordSegment>()
            for (ln in lines) {
                val vm = VT_LINE_RX.find(ln)
                if (vm != null) {
                    val s = vm.groupValues[1].toInt() * 60.0 + vm.groupValues[2].toDouble()
                    val e = vm.groupValues[3].toInt() * 60.0 + vm.groupValues[4].toDouble()
                    val ch = tryParseChordSymbol(vm.groupValues[5])
                    if (e > s && ch != null) timed.add(ChordSegment(s, e, ch.first, ch.second))
                    continue
                }
                val lm = LAB_LINE_RX.find(ln)
                if (lm != null) {
                    val s = lm.groupValues[1].toDouble()
                    val e = lm.groupValues[2].toDouble()
                    val ch = tryParseChordSymbol(lm.groupValues[3])
                    if (e > s && ch != null) timed.add(ChordSegment(s, e, ch.first, ch.second))
                }
            }
            if (timed.isNotEmpty()) return ReferenceScore(sourceName, null, timed, 0.0, false)

            // 2. ChordPro inline or 2-line chords-above-lyrics
            data class PosChord(val frac: Double, val root: Int, val quality: ChordQuality)
            data class SheetLine(val lyric: String, val chords: List<PosChord>)

            fun visualWidth(s: String): Int = s.sumOf { ch -> (if (ch == '\t') 4 else if (ch.code > 127) 2 else 1).toInt() }

            val sheetLines = mutableListOf<SheetLine>()
            val inlineTotal = lines.sumOf { ln -> INLINE_CHORD_RX.findAll(ln).count { tryParseChordSymbol(it.groupValues[1]) != null } }
            if (inlineTotal >= 2) {
                for (ln in lines) {
                    if (ln.isBlank() || ln.trimStart().startsWith("#")) continue
                    val matches = INLINE_CHORD_RX.findAll(ln).toList()
                    if (matches.isEmpty()) continue
                    val lyricSb = StringBuilder()
                    val rawPos = mutableListOf<Pair<Int, Pair<Int, ChordQuality>>>()
                    var cur = 0
                    for (m in matches) {
                        lyricSb.append(ln, cur, m.range.first)
                        tryParseChordSymbol(m.groupValues[1])?.let { rawPos.add(visualWidth(lyricSb.toString()) to it) }
                        cur = m.range.last + 1
                    }
                    lyricSb.append(ln, cur, ln.length)
                    if (rawPos.isEmpty()) continue
                    val lyric = lyricSb.toString().trim()
                    val totalW = max(1, visualWidth(lyric))
                    val cs = rawPos.mapIndexed { idx, (col, ch) ->
                        val frac = if (lyric.isNotEmpty()) (col.toDouble() / totalW).coerceIn(0.0, 0.95) else idx.toDouble() / rawPos.size
                        PosChord(frac, ch.first, ch.second)
                    }
                    sheetLines.add(SheetLine(lyric, cs))
                }
            } else {
                fun parseChordLine(line: String): List<Pair<Int, Pair<Int, ChordQuality>>>? {
                    if (line.isBlank() || SECTION_RX.matches(line)) return null
                    val found = mutableListOf<Pair<Int, Pair<Int, ChordQuality>>>()
                    var total = 0; var chords = 0; var strong = 0; var i = 0; var col = 0
                    while (i < line.length) {
                        while (i < line.length && (line[i].isWhitespace() || line[i] == '|' || line[i] == '｜')) {
                            col += if (line[i] == '\t') 4 else if (line[i].code > 127) 2 else 1; i++
                        }
                        if (i >= line.length) break
                        val sIdx = i; val sCol = col
                        while (i < line.length && !line[i].isWhitespace() && line[i] != '|' && line[i] != '｜') {
                            col += if (line[i].code > 127) 2 else 1; i++
                        }
                        val tok = line.substring(sIdx, i)
                        if (tok in setOf("-", "/", "%", "·", "・")) continue
                        total++
                        val ch = tryParseChordSymbol(tok)
                        if (ch != null) { chords++; if (tok != "A") strong++; found.add(sCol to ch) }
                    }
                    if (chords == 0 || total == 0 || (total == 1 && strong == 0)) return null
                    return if (chords.toDouble() / total >= 0.70) found else null
                }
                var i = 0
                while (i < lines.size) {
                    val ln = lines[i]
                    val found = parseChordLine(ln)
                    if (found == null) { i++; continue }
                    var lyric = ""
                    if (i + 1 < lines.size && lines[i + 1].isNotBlank() && !SECTION_RX.matches(lines[i + 1]) && parseChordLine(lines[i + 1]) == null) {
                        lyric = lines[i + 1].trimEnd(); i++
                    }
                    val refW = max(1, max(visualWidth(lyric), visualWidth(ln.trimEnd())))
                    val cs = found.mapIndexed { k, (col, ch) ->
                        val frac = if (lyric.isNotBlank()) (col.toDouble() / refW).coerceIn(0.0, 0.95) else k.toDouble() / found.size
                        PosChord(frac, ch.first, ch.second)
                    }
                    sheetLines.add(SheetLine(lyric.trim(), cs))
                    i++
                }
            }
            if (sheetLines.isEmpty()) throw IOException("未在文本中识别到有效和弦。")

            val dur = max(10.0, songDuration)
            val m = sheetLines.size
            val starts = DoubleArray(m)
            val ends = DoubleArray(m)
            val matched = BooleanArray(m)
            var matchCount = 0

            if (lyrics != null && lyrics.hasTimedLines) {
                fun norm(s: String) = s.filter { it.isLetterOrDigit() }.lowercase()
                fun sim(a: String, b: String): Double {
                    if (a.isEmpty() || b.isEmpty()) return 0.0
                    if (a == b) return 1.0
                    if (a.contains(b) || b.contains(a)) return 0.85 * min(a.length, b.length) / max(a.length, b.length) + 0.15
                    val sa = a.toSet(); val uni = b.count { it in sa }
                    return (2.0 * uni) / (a.length + b.length)
                }
                val normLrc = lyrics.lines.map { norm(LyricTokenizer.stripRubyAndChords(it.text)) }
                var lrcCur = 0
                for (i in 0 until m) {
                    val q = norm(sheetLines[i].lyric)
                    if (q.length < 2) continue
                    var bestJ = -1; var bestSim = 0.36
                    for (j in lrcCur until min(lyrics.lines.size, lrcCur + 14)) {
                        if (normLrc[j].length < 2) continue
                        val adj = sim(q, normLrc[j]) - (j - lrcCur) * 0.012
                        if (adj > bestSim) { bestSim = adj; bestJ = j }
                    }
                    if (bestJ >= 0) {
                        matched[i] = true; matchCount++
                        starts[i] = lyrics.lines[bestJ].time
                        val nextT = lyrics.lines.drop(bestJ + 1).firstOrNull { it.time > starts[i] + 0.3 }?.time ?: dur
                        ends[i] = min(dur, max(starts[i] + 1.2, min(nextT, starts[i] + 12.0)))
                        lrcCur = bestJ + 1
                    }
                }
            }

            val usedLrc = matchCount >= 1
            if (usedLrc) {
                var prev = -1
                for (i in 0..m) {
                    if (i < m && !matched[i]) continue
                    val gapStart = prev + 1; val gapCnt = i - gapStart
                    if (gapCnt > 0) {
                        val t0 = if (prev >= 0) ends[prev] else 0.0
                        val t1 = if (i < m) starts[i] else dur
                        val endT = if (t1 <= t0 + 0.2) min(dur, t0 + gapCnt * 3.0) else t1
                        val step = (endT - t0) / gapCnt
                        for (k in 0 until gapCnt) {
                            starts[gapStart + k] = t0 + k * step
                            ends[gapStart + k] = t0 + (k + 1) * step
                        }
                    }
                    prev = i
                }
            } else {
                val totalC = sheetLines.sumOf { max(1, it.chords.size) }
                var cur = 0.0
                for (i in 0 until m) {
                    val share = dur * max(1, sheetLines[i].chords.size) / max(1, totalC)
                    starts[i] = cur; ends[i] = min(dur, cur + share); cur = ends[i]
                }
            }

            val events = mutableListOf<ChordSegment>()
            for (i in 0 until m) {
                val s = starts[i]; val e = max(s + 0.4, ends[i])
                for (pc in sheetLines[i].chords) {
                    var t = s + pc.frac * (e - s)
                    if (events.isNotEmpty() && t <= events.last().start + 0.05) t = events.last().start + 0.15
                    events.add(ChordSegment(t, t, pc.root, pc.quality))
                }
            }
            val result = mutableListOf<ChordSegment>()
            for (i in events.indices) {
                val s = events[i].start
                val e = if (i + 1 < events.size) events[i + 1].start else max(s + 1.0, dur)
                if (e > s) result.add(ChordSegment(s, e, events[i].root, events[i].quality))
            }
            return ReferenceScore(sourceName, null, result, 0.0, usedLrc)
        }
    }
}
