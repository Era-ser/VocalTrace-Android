package com.vocaltrace.android.engine

import android.content.Context
import android.net.Uri
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong

enum class LyricAlignmentKind(val id: Int) {
    None(0),
    ExactFormat(1),
    AcousticDP(2),
    NeuralCTC(3),
    NeuralTranscribed(4);

    companion object {
        fun fromId(id: Int): LyricAlignmentKind = entries.firstOrNull { it.id == id } ?: None
    }
}

data class LyricSyllable(
    val start: Double,
    val end: Double,
    val text: String,
    val reading: String = "",
    val pitchMidi: Float = Float.NaN,
    val melisma: Boolean = false,
    val confidence: Float = 1.0f,
    val lineIndex: Int = -1
)

data class LyricLine(
    val time: Double,
    val text: String,
    val endTime: Double = 0.0,
    val syllables: List<LyricSyllable> = emptyList()
) {
    val hasTimestamp: Boolean get() = time >= 0.0
}

data class LyricToken(
    val text: String,
    val reading: String,
    val moraWeight: Int,
    val spaceBefore: Boolean
)

object LyricTokenizer {
    private val RUBY_RX = Regex("""([^\s()（）\[\]]+)\s*[(（]([\u3040-\u30FFー・\s]+)[)）]""")
    private val CHORD_BRACKET_RX = Regex("""\[[A-G][#♯b♭]?(?:maj7|min7|m7|maj|min|m|dim|aug|sus4|sus2|sus|add9|7b9|7#9|7|6|9|11|13|5|M7|M)?(?:/[A-G][#♯b♭]?)?]""")

    fun stripRubyAndChords(text: String): String {
        if (text.isEmpty()) return ""
        var s = CHORD_BRACKET_RX.replace(text, "")
        s = RUBY_RX.replace(s, "$1")
        return s.trim()
    }

    fun tokenize(line: String): List<LyricToken> {
        val tokens = mutableListOf<LyricToken>()
        val s = CHORD_BRACKET_RX.replace(line, " ").trim()
        if (s.isEmpty()) return tokens

        var pos = 0
        var needSpace = false
        while (pos < s.length) {
            val ch = s[pos]
            if (ch.isWhitespace()) {
                needSpace = true
                pos++
                continue
            }
            if (isCjk(ch)) {
                var kEnd = pos
                while (kEnd < s.length && isCjk(s[kEnd])) kEnd++
                if (kEnd < s.length && (s[kEnd] == '(' || s[kEnd] == '（')) {
                    val close = if (s[kEnd] == '(') ')' else '）'
                    val rEnd = s.indexOf(close, kEnd + 1)
                    if (rEnd > kEnd + 1) {
                        val ruby = s.substring(kEnd + 1, rEnd).trim()
                        if (isMostlyKana(ruby)) {
                            emitRubyTokens(s.substring(pos, kEnd), ruby, needSpace, tokens)
                            needSpace = false
                            pos = rEnd + 1
                            continue
                        }
                    }
                }
                for (k in pos until kEnd) {
                    tokens.add(LyricToken(s[k].toString(), "", 1, needSpace && k == pos))
                }
                needSpace = false
                pos = kEnd
                continue
            }
            if (isKana(ch)) {
                var kEnd = pos
                while (kEnd < s.length && (isKana(s[kEnd]) || s[kEnd] == 'ー')) kEnd++
                val morae = splitKanaMorae(s.substring(pos, kEnd))
                for (m in morae.indices) {
                    tokens.add(LyricToken(morae[m], morae[m], 1, needSpace && m == 0))
                }
                needSpace = false
                pos = kEnd
                continue
            }
            if (isHangul(ch)) {
                tokens.add(LyricToken(ch.toString(), "", 1, needSpace))
                needSpace = false
                pos++
                continue
            }
            if (isLatinLetter(ch)) {
                var wEnd = pos
                while (wEnd < s.length && (isLatinLetter(s[wEnd]) || s[wEnd] == '\'' || s[wEnd] == '’')) wEnd++
                val word = s.substring(pos, wEnd)
                val sylls = splitEnglishSyllables(word)
                for (j in sylls.indices) {
                    tokens.add(LyricToken(sylls[j], sylls[j], 1, needSpace && j == 0))
                }
                needSpace = false
                pos = wEnd
                continue
            }
            if (ch.isDigit()) {
                var dEnd = pos
                while (dEnd < s.length && s[dEnd].isDigit()) dEnd++
                tokens.add(LyricToken(s.substring(pos, dEnd), "", 1, needSpace))
                needSpace = false
                pos = dEnd
                continue
            }
            pos++
        }
        return tokens
    }

    private fun emitRubyTokens(baseKanji: String, ruby: String, spaceBefore: Boolean, out: MutableList<LyricToken>) {
        val morae = splitKanaMorae(ruby)
        if (morae.isEmpty()) {
            for (i in baseKanji.indices) out.add(LyricToken(baseKanji[i].toString(), "", 1, spaceBefore && i == 0))
            return
        }
        if (baseKanji.length == 1) {
            out.add(LyricToken(baseKanji, ruby, morae.size.coerceAtLeast(1), spaceBefore))
            return
        }
        val n = baseKanji.length
        for (i in 0 until n) {
            val m0 = i * morae.size / n
            var m1 = (i + 1) * morae.size / n
            if (m1 <= m0 && m0 < morae.size) m1 = m0 + 1
            val part = buildString {
                for (m in m0 until min(m1, morae.size)) append(morae[m])
            }
            out.add(LyricToken(baseKanji[i].toString(), part, max(1, m1 - m0), spaceBefore && i == 0))
        }
    }

    fun splitKanaMorae(kana: String): List<String> {
        val list = mutableListOf<String>()
        for (c in kana) {
            if (c.isWhitespace() || c == '・') continue
            if ((isSmallKana(c) || c == 'ー') && list.isNotEmpty()) {
                list[list.lastIndex] = list.last() + c
            } else {
                list.add(c.toString())
            }
        }
        return list
    }

    private fun isSmallKana(c: Char): Boolean = c in "ゃゅょぁぃぅぇぉゎャュョァィゥェォヮ"

    private fun isMostlyKana(s: String): Boolean {
        var k = 0; var tot = 0
        for (c in s) {
            if (c.isWhitespace() || c == '・') continue
            tot++
            if (isKana(c) || c == 'ー') k++
        }
        return tot > 0 && k * 2 >= tot
    }

    fun splitEnglishSyllables(word: String): List<String> {
        if (word.length <= 4) return listOf(word)
        val low = word.lowercase()
        val nuclei = mutableListOf<Pair<Int, Int>>()
        var i = 0
        while (i < low.length) {
            if (isVowel(low[i], i > 0)) {
                val st = i
                while (i < low.length && isVowel(low[i], i > 0)) i++
                nuclei.add(st to i)
            } else i++
        }
        if (nuclei.size > 1) {
            val last = nuclei.last()
            if (last.first == low.lastIndex && low[last.first] == 'e') {
                val syllabicLe = low.length >= 3 && low[low.length - 2] == 'l' && !isVowel(low[low.length - 3], true)
                if (!syllabicLe) nuclei.removeAt(nuclei.lastIndex)
            }
        }
        if (nuclei.size > 1 && low.endsWith("ed") && low.length >= 4) {
            val last = nuclei.last()
            val prev = low[low.length - 3]
            if (last.first == low.length - 2 && last.second == low.length - 1 && prev != 't' && prev != 'd') {
                nuclei.removeAt(nuclei.lastIndex)
            }
        }
        if (nuclei.size <= 1) return listOf(word)
        val res = mutableListOf<String>()
        var cur = 0
        for (n in 0 until nuclei.lastIndex) {
            val cStart = nuclei[n].second
            val cEnd = nuclei[n + 1].first
            val cLen = cEnd - cStart
            val split = if (cLen <= 1) cStart else cStart + (cLen / 2)
            if (split > cur && split < word.length) {
                res.add(word.substring(cur, split))
                cur = split
            }
        }
        if (cur < word.length) res.add(word.substring(cur))
        return res
    }

    private fun isVowel(c: Char, allowY: Boolean): Boolean =
        c == 'a' || c == 'e' || c == 'i' || c == 'o' || c == 'u' || (allowY && c == 'y')

    fun isCjk(c: Char): Boolean = (c in '\u4E00'..'\u9FFF') || (c in '\u3400'..'\u4DBF') || (c in '\uF900'..'\uFAFF')
    fun isKana(c: Char): Boolean = (c in '\u3040'..'\u309F') || (c in '\u30A0'..'\u30FF')
    fun isHangul(c: Char): Boolean = c in '\uAC00'..'\uD7AF'
    fun isLatinLetter(c: Char): Boolean = (c in 'A'..'Z') || (c in 'a'..'z')
}

class LyricTrack(
    val lines: List<LyricLine>,
    syllablesIn: List<LyricSyllable>? = null,
    val alignmentKind: LyricAlignmentKind = LyricAlignmentKind.None,
    val sourceName: String = ""
) {
    val syllables: List<LyricSyllable> = (syllablesIn ?: lines.flatMap { it.syllables }).sortedBy { it.start }
    val hasSyllables: Boolean get() = syllables.isNotEmpty()
    val hasTimedLines: Boolean get() = lines.any { it.hasTimestamp }

    fun firstVisibleSyllable(leftSeconds: Double): Int {
        var lo = 0
        var hi = syllables.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (syllables[mid].end < leftSeconds) lo = mid + 1 else hi = mid
        }
        return lo
    }

    fun findSyllableIndexAt(seconds: Double, tolerance: Double = 0.12): Int {
        if (syllables.isEmpty()) return -1
        val idx = firstVisibleSyllable(max(0.0, seconds - tolerance))
        var best = -1
        var bestDist = Double.MAX_VALUE
        for (i in idx until syllables.size) {
            val sy = syllables[i]
            if (sy.start > seconds + tolerance) break
            if (seconds in sy.start..sy.end) return i
            val d = if (seconds < sy.start) sy.start - seconds else seconds - sy.end
            if (d < bestDist) { bestDist = d; best = i }
        }
        return if (bestDist <= tolerance) best else -1
    }

    fun getAt(seconds: Double): Pair<String, String> {
        val (c, n, _) = getAtWithIndex(seconds)
        return c to n
    }

    fun getAtWithIndex(seconds: Double): Triple<String, String, Int> {
        if (lines.isEmpty() || !hasTimedLines) return Triple("", "", -1)
        var lo = 0
        var hi = lines.lastIndex
        var idx = -1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (lines[mid].time <= seconds + 0.05) { idx = mid; lo = mid + 1 }
            else hi = mid - 1
        }
        var cur = ""
        var next = ""
        if (idx >= 0) {
            cur = LyricTokenizer.stripRubyAndChords(lines[idx].text)
            for (i in (idx + 1) until lines.size) {
                val t = LyricTokenizer.stripRubyAndChords(lines[i].text)
                if (t.isNotEmpty()) { next = t; break }
            }
        } else {
            for (i in lines.indices) {
                val t = LyricTokenizer.stripRubyAndChords(lines[i].text)
                if (t.isNotEmpty()) { next = t; break }
            }
        }
        return Triple(cur, next, idx)
    }

    fun withAttachedPitches(map: PitchMap?): LyricTrack {
        if (map == null || syllables.isEmpty()) return this
        val lineBuckets = Array(lines.size) { mutableListOf<LyricSyllable>() }
        val updated = syllables.map { s ->
            val p = computeMedianPitch(map, s.start, s.end)
            val mel = s.melisma || countOverlappingNotes(map, s.start, s.end) >= 2
            val ns = s.copy(pitchMidi = p, melisma = mel)
            if (ns.lineIndex in lineBuckets.indices) lineBuckets[ns.lineIndex].add(ns)
            ns
        }
        val newLines = lines.mapIndexed { idx, ln -> ln.copy(syllables = lineBuckets[idx]) }
        return LyricTrack(newLines, updated, alignmentKind, sourceName)
    }

    fun withTimeOffset(deltaSeconds: Double, map: PitchMap? = null): LyricTrack {
        if (abs(deltaSeconds) < 1e-6) return this
        val lineBuckets = Array(lines.size) { mutableListOf<LyricSyllable>() }
        val updatedSylls = syllables.map { s ->
            val ns = max(0.0, s.start + deltaSeconds)
            val ne = max(ns + 0.04, s.end + deltaSeconds)
            val p = if (map != null) computeMedianPitch(map, ns, ne) else s.pitchMidi
            val u = s.copy(start = ns, end = ne, pitchMidi = p)
            if (u.lineIndex in lineBuckets.indices) lineBuckets[u.lineIndex].add(u)
            u
        }
        val newLines = lines.mapIndexed { idx, ln ->
            val t0 = if (ln.hasTimestamp) max(0.0, ln.time + deltaSeconds) else ln.time
            val t1 = if (ln.endTime > 0.0) max(t0, ln.endTime + deltaSeconds) else 0.0
            LyricLine(t0, ln.text, t1, lineBuckets[idx])
        }
        return LyricTrack(newLines, updatedSylls, alignmentKind, sourceName)
    }

    fun withEditedSyllable(index: Int, newStart: Double, newEnd: Double, newText: String, map: PitchMap? = null): LyricTrack {
        if (index !in syllables.indices) return this
        val lineBuckets = Array(lines.size) { mutableListOf<LyricSyllable>() }
        val updatedSylls = syllables.mapIndexed { i, s ->
            val u = if (i == index) {
                val ns = max(0.0, newStart)
                val ne = max(ns + 0.05, newEnd)
                val p = if (map != null) computeMedianPitch(map, ns, ne) else s.pitchMidi
                s.copy(start = ns, end = ne, text = newText.ifBlank { s.text }, pitchMidi = p, confidence = 1.0f)
            } else s
            if (u.lineIndex in lineBuckets.indices) lineBuckets[u.lineIndex].add(u)
            u
        }
        val newLines = lines.mapIndexed { idx, ln -> ln.copy(syllables = lineBuckets[idx]) }
        return LyricTrack(newLines, updatedSylls, alignmentKind, sourceName)
    }

    fun exportEnhancedLrc(): String = buildString {
        for (ln in lines) {
            if (ln.syllables.isEmpty()) continue
            append('[').append(formatLrcTime(ln.syllables.first().start)).append(']')
            for (k in ln.syllables.indices) {
                val sy = ln.syllables[k]
                append('<').append(formatLrcTime(sy.start)).append('>').append(sy.text)
                if (k + 1 < ln.syllables.size && sy.text.isNotEmpty() &&
                    LyricTokenizer.isLatinLetter(sy.text.last()) &&
                    ln.syllables[k + 1].text.isNotEmpty() &&
                    LyricTokenizer.isLatinLetter(ln.syllables[k + 1].text.first())
                ) {
                    append(' ')
                }
            }
            append('\n')
        }
    }

    fun saveCache(file: File) {
        DataOutputStream(BufferedOutputStream(FileOutputStream(file))).use { out ->
            out.writeInt(MAGIC)
            out.writeInt(1)
            out.writeUTF(sourceName)
            out.writeInt(alignmentKind.id)
            out.writeInt(lines.size)
            for (ln in lines) {
                out.writeDouble(ln.time)
                out.writeDouble(ln.endTime)
                out.writeUTF(ln.text)
            }
            out.writeInt(syllables.size)
            for (s in syllables) {
                out.writeDouble(s.start)
                out.writeDouble(s.end)
                out.writeUTF(s.text)
                out.writeUTF(s.reading)
                out.writeFloat(s.pitchMidi)
                out.writeBoolean(s.melisma)
                out.writeFloat(s.confidence)
                out.writeInt(s.lineIndex)
            }
        }
    }

    companion object {
        private const val MAGIC = 0x594C5456 // "VTLY"
        private val TIME_TAG = Regex("""\[(\d{1,3}):(\d{2})(?:[.:](\d{1,3}))?]""")
        private val INLINE_WORD_TAG = Regex("""<(\d{1,3}):(\d{2})(?:[.:](\d{1,3}))?>""")
        private val OFFSET_TAG = Regex("""\[offset:\s*([+-]?\d+)\s*]""", RegexOption.IGNORE_CASE)
        private val ASS_DIALOGUE_RX = Regex("""^Dialogue:\s*\d+,(\d+):(\d{2}):(\d{2})\.(\d{2}),(\d+):(\d{2}):(\d{2})\.(\d{2}),[^,]*,[^,]*,\d+,\d+,\d+,[^,]*,(.*)$""")
        private val ASS_K_TAG_RX = Regex("""\{\\[^}]*?[kK][fo]?(\d+)[^}]*}""")
        private val ASS_ANY_TAG_RX = Regex("""\{[^}]*}""")
        private val SECTION_LINE_RX = Regex("""^\s*[\[(【](?:intro|verse|chorus|bridge|outro|solo|ending|interlude|pre-chorus|前奏|主歌|副歌|间奏|尾奏)[^\]\)】]*[\])】]\s*$""", RegexOption.IGNORE_CASE)
        private val CHORD_ONLY_STRIP = Regex("""\[[A-G][#♯b♭]?(?:maj7|min7|m7|maj|min|m|dim|aug|sus4|sus2|sus|add9|7b9|7#9|7|6|9|11|13|5|M7|M)?(?:/[A-G][#♯b♭]?)?]""")

        private fun formatLrcTime(seconds: Double): String {
            val cs = (max(0.0, seconds) * 100.0).roundToLong()
            return String.format("%02d:%02d.%02d", cs / 6000, (cs / 100) % 60, cs % 100)
        }

        internal fun computeMedianPitch(map: PitchMap?, start: Double, end: Double): Float {
            if (map == null || map.pitches.isEmpty()) return Float.NaN
            val i0 = max(0, floor(start / PitchMap.STEP).toInt())
            val i1 = min(map.pitches.lastIndex, ceil(end / PitchMap.STEP).toInt())
            val vals = ArrayList<Float>()
            for (i in i0..i1) {
                if (!map.pitches[i].isNaN()) vals.add(map.pitches[i])
            }
            if (vals.isEmpty()) {
                val near = map.findNoteAt((start + end) * 0.5, 0.08)
                return near?.midi?.toFloat() ?: Float.NaN
            }
            vals.sort()
            return vals[vals.size / 2]
        }

        internal fun countOverlappingNotes(map: PitchMap?, start: Double, end: Double): Int {
            if (map == null || map.notes.isEmpty()) return 0
            var count = 0
            for (i in map.firstVisibleNote(start) until map.notes.size) {
                val n = map.notes[i]
                if (n.start >= end - 0.03) break
                if (min(end, n.end) - max(start, n.start) >= 0.04) count++
            }
            return count
        }

        fun loadCache(file: File): LyricTrack {
            DataInputStream(BufferedInputStream(FileInputStream(file))).use { inp ->
                if (inp.readInt() != MAGIC) throw IOException("Invalid lyrics cache header")
                if (inp.readInt() != 1) throw IOException("Unsupported lyrics cache version")
                val src = inp.readUTF()
                val kind = LyricAlignmentKind.fromId(inp.readInt())
                val lCount = inp.readInt()
                if (lCount < 0 || lCount > 50000) throw IOException("Invalid lyric line count")
                val rawLines = ArrayList<Triple<Double, Double, String>>(lCount)
                for (i in 0 until lCount) {
                    rawLines.add(Triple(inp.readDouble(), inp.readDouble(), inp.readUTF()))
                }
                val sCount = inp.readInt()
                if (sCount < 0 || sCount > 200000) throw IOException("Invalid syllable count")
                val buckets = Array(lCount) { mutableListOf<LyricSyllable>() }
                val sylls = ArrayList<LyricSyllable>(sCount)
                for (i in 0 until sCount) {
                    val sy = LyricSyllable(
                        start = inp.readDouble(),
                        end = inp.readDouble(),
                        text = inp.readUTF(),
                        reading = inp.readUTF(),
                        pitchMidi = inp.readFloat(),
                        melisma = inp.readBoolean(),
                        confidence = inp.readFloat(),
                        lineIndex = inp.readInt()
                    )
                    sylls.add(sy)
                    if (sy.lineIndex in buckets.indices) buckets[sy.lineIndex].add(sy)
                }
                val lines = rawLines.mapIndexed { idx, (t, et, txt) -> LyricLine(t, txt, et, buckets[idx]) }
                return LyricTrack(lines, sylls, kind, src)
            }
        }

        fun loadFromUri(context: Context, uri: Uri, sourceName: String = ""): LyricTrack {
            val raw = context.contentResolver.openInputStream(uri)?.use { inp ->
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(16384)
                var total = 0
                while (true) {
                    val n = inp.read(buf)
                    if (n <= 0) break
                    total += n
                    if (total > 4 * 1024 * 1024) {
                        throw IOException("歌词文件过大（超过 4 MB），请确认选择的是 .lrc / .ass / .txt 文本文件。")
                    }
                    out.write(buf, 0, n)
                }
                out.toByteArray()
            } ?: ByteArray(0)
            return parse(decodeBytes(raw), sourceName)
        }

        internal fun decodeBytes(raw: ByteArray): String {
            if (raw.isEmpty()) return ""
            if (raw.size >= 3 && raw[0] == 0xEF.toByte() && raw[1] == 0xBB.toByte() && raw[2] == 0xBF.toByte()) {
                return String(raw, 3, raw.size - 3, Charsets.UTF_8)
            }
            if (raw.size >= 2 && raw[0] == 0xFF.toByte() && raw[1] == 0xFE.toByte()) {
                return String(raw, 2, raw.size - 2, Charsets.UTF_16LE)
            }
            if (raw.size >= 2 && raw[0] == 0xFE.toByte() && raw[1] == 0xFF.toByte()) {
                return String(raw, 2, raw.size - 2, Charsets.UTF_16BE)
            }
            return try {
                val decoder = Charsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                decoder.decode(ByteBuffer.wrap(raw)).toString()
            } catch (_: CharacterCodingException) {
                try { String(raw, Charset.forName("GB18030")) }
                catch (_: Exception) {
                    try { String(raw, Charset.forName("GBK")) }
                    catch (_: Exception) { String(raw, Charsets.UTF_8) }
                }
            }
        }

        private fun parseTagTime(minS: String, secS: String, fracS: String, offsetSec: Double): Double {
            val min = minS.toInt()
            val sec = secS.toInt()
            val frac = if (fracS.isEmpty()) 0.0 else {
                val v = fracS.toInt()
                when (fracS.length) {
                    1 -> v / 10.0
                    2 -> v / 100.0
                    else -> v / 1000.0
                }
            }
            return (min * 60.0 + sec + frac - offsetSec).coerceAtLeast(0.0)
        }

        fun parse(content: String, sourceName: String = ""): LyricTrack {
            if (content.contains("Dialogue:")) {
                val ass = tryParseAss(content, sourceName)
                if (ass != null && ass.lines.isNotEmpty()) return ass
            }

            val result = mutableListOf<LyricLine>()
            var offsetSec = 0.0
            var hasEnhanced = false

            for (line in content.lineSequence()) {
                OFFSET_TAG.find(line)?.let { m ->
                    offsetSec = (m.groupValues[1].toIntOrNull() ?: 0) / 1000.0
                }
                val matches = TIME_TAG.findAll(line).toList()
                if (matches.isEmpty()) continue
                val rawText = TIME_TAG.replace(line, "").trim()
                val inlineTags = INLINE_WORD_TAG.findAll(rawText).toList()
                for (m in matches) {
                    val t = parseTagTime(m.groupValues[1], m.groupValues[2], m.groupValues[3], offsetSec)
                    if (inlineTags.isNotEmpty() && matches.size == 1) {
                        hasEnhanced = true
                        val lineSylls = parseEnhancedLine(rawText, t, offsetSec, result.size)
                        val cleanText = INLINE_WORD_TAG.replace(rawText, "").trim()
                        result.add(LyricLine(t, cleanText, lineSylls.lastOrNull()?.end ?: 0.0, lineSylls))
                    } else {
                        val cleanText = INLINE_WORD_TAG.replace(rawText, "").trim()
                        result.add(LyricLine(t, cleanText))
                    }
                }
            }

            if (result.isNotEmpty()) {
                result.sortBy { it.time }
                if (hasEnhanced) {
                    val allSylls = mutableListOf<LyricSyllable>()
                    val fixedLines = result.mapIndexed { i, ln ->
                        val nextLineT = if (i + 1 < result.size) result[i + 1].time else Double.MAX_VALUE
                        val fixedSylls = ln.syllables.mapIndexed { k, sy ->
                            val end = if (sy.end <= sy.start + 0.02) {
                                val nextS = if (k + 1 < ln.syllables.size) ln.syllables[k + 1].start else min(nextLineT, sy.start + 0.45)
                                max(sy.start + 0.08, min(nextS, sy.start + 1.5))
                            } else sy.end
                            sy.copy(end = end, lineIndex = i)
                        }
                        allSylls.addAll(fixedSylls)
                        ln.copy(syllables = fixedSylls)
                    }
                    return LyricTrack(fixedLines, allSylls, LyricAlignmentKind.ExactFormat, sourceName)
                }
                return LyricTrack(result, null, LyricAlignmentKind.None, sourceName)
            }

            // Plain text / ChordPro untimed fallback (for AI Forced Alignment!)
            val plainLines = mutableListOf<LyricLine>()
            for (ln in content.lineSequence()) {
                val trimmed = ln.trim()
                if (trimmed.isEmpty() || trimmed.startsWith("#") || SECTION_LINE_RX.matches(trimmed)) continue
                val noChords = CHORD_ONLY_STRIP.replace(trimmed, " ").replace(Regex("\\s+"), " ").trim()
                if (LyricTokenizer.stripRubyAndChords(noChords).isEmpty() || LyricTokenizer.tokenize(noChords).isEmpty()) continue
                plainLines.add(LyricLine(-1.0, noChords))
            }
            return LyricTrack(plainLines, null, LyricAlignmentKind.None, sourceName)
        }

        private fun parseEnhancedLine(rawText: String, lineStart: Double, offsetSec: Double, lineIdx: Int): List<LyricSyllable> {
            val sylls = mutableListOf<LyricSyllable>()
            val matches = INLINE_WORD_TAG.findAll(rawText).toList()
            if (matches.isNotEmpty() && matches[0].range.first > 0) {
                val pre = rawText.substring(0, matches[0].range.first).trim()
                val firstTagT = parseTagTime(matches[0].groupValues[1], matches[0].groupValues[2], matches[0].groupValues[3], offsetSec)
                if (pre.isNotEmpty()) {
                    sylls.add(LyricSyllable(lineStart, max(lineStart + 0.06, firstTagT), pre, "", Float.NaN, false, 1.0f, lineIdx))
                }
            }
            for (i in matches.indices) {
                val cur = matches[i]
                val t0 = parseTagTime(cur.groupValues[1], cur.groupValues[2], cur.groupValues[3], offsetSec)
                val textStart = cur.range.last + 1
                val textEnd = if (i + 1 < matches.size) matches[i + 1].range.first else rawText.length
                val seg = rawText.substring(textStart, textEnd).trim()
                if (seg.isEmpty()) continue
                val t1 = if (i + 1 < matches.size) {
                    val nxt = matches[i + 1]
                    parseTagTime(nxt.groupValues[1], nxt.groupValues[2], nxt.groupValues[3], offsetSec)
                } else 0.0
                sylls.add(LyricSyllable(t0, if (t1 > t0) t1 else t0, seg, "", Float.NaN, false, 1.0f, lineIdx))
            }
            return sylls
        }

        private fun tryParseAss(content: String, sourceName: String): LyricTrack? {
            val lines = mutableListOf<LyricLine>()
            val allSylls = mutableListOf<LyricSyllable>()
            var hasK = false
            for (ln in content.lineSequence()) {
                val m = ASS_DIALOGUE_RX.matchEntire(ln) ?: continue
                val start = m.groupValues[1].toInt() * 3600.0 + m.groupValues[2].toInt() * 60.0 + m.groupValues[3].toInt() + m.groupValues[4].toInt() / 100.0
                val end = m.groupValues[5].toInt() * 3600.0 + m.groupValues[6].toInt() * 60.0 + m.groupValues[7].toInt() + m.groupValues[8].toInt() / 100.0
                val payload = m.groupValues[9].replace("\\N", " ").replace("\\n", " ")
                val cleanLine = ASS_ANY_TAG_RX.replace(payload, "").trim()
                if (cleanLine.isEmpty()) continue
                val kMatches = ASS_K_TAG_RX.findAll(payload).toList()
                val lineSylls = mutableListOf<LyricSyllable>()
                if (kMatches.isNotEmpty()) {
                    hasK = true
                    var cursor = start
                    for (i in kMatches.indices) {
                        val dur = kMatches[i].groupValues[1].toInt() / 100.0
                        val s0 = kMatches[i].range.last + 1
                        val s1 = if (i + 1 < kMatches.size) kMatches[i + 1].range.first else payload.length
                        val piece = ASS_ANY_TAG_RX.replace(payload.substring(s0, s1), "").trim()
                        if (piece.isNotEmpty() && dur > 0.005) {
                            lineSylls.add(LyricSyllable(cursor, cursor + dur, piece, "", Float.NaN, false, 1.0f, lines.size))
                        }
                        cursor += dur
                    }
                }
                lines.add(LyricLine(start, cleanLine, end, lineSylls))
                allSylls.addAll(lineSylls)
            }
            if (lines.isEmpty()) return null
            lines.sortBy { it.time }
            return LyricTrack(lines, if (hasK) allSylls else null, if (hasK) LyricAlignmentKind.ExactFormat else LyricAlignmentKind.None, sourceName)
        }
    }
}
