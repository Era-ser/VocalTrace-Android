package com.vocaltrace.android.ui

import android.graphics.Paint
import android.graphics.Typeface
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.sp
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import com.vocaltrace.android.engine.ChordMap
import com.vocaltrace.android.engine.ChordSegment
import com.vocaltrace.android.engine.GuitarChordLibrary
import com.vocaltrace.android.engine.LivePitchTrack
import com.vocaltrace.android.engine.LyricTrack
import com.vocaltrace.android.engine.PitchMap
import com.vocaltrace.android.engine.PitchSession
import com.vocaltrace.android.engine.ReferenceScore
import com.vocaltrace.android.engine.RhythmMap
import com.vocaltrace.android.engine.ScaleGuide
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

private fun isNatural(midi: Int): Boolean {
    val n = ((midi % 12) + 12) % 12
    return n == 0 || n == 2 || n == 4 || n == 5 || n == 7 || n == 9 || n == 11
}

@Composable
fun PitchChartCanvas(
    map: PitchMap?,
    chords: ChordMap?,
    rhythm: RhythmMap? = null,
    reference: ReferenceScore? = null,
    lyrics: LyricTrack? = null,
    session: PitchSession?,
    secondsProvider: () -> Double,
    windowSeconds: Double,
    transpose: Int,
    guitarCapo: Int,
    showChords: Boolean,
    showFretboard: Boolean,
    showRhythm: Boolean = true,
    showReference: Boolean = true,
    showNoteLyrics: Boolean = true,
    showJianpu: Boolean,
    keyRoot: Int,
    showPianoKeys: Boolean,
    compactMode: Boolean = false,
    micActive: Boolean,
    liveMode: Boolean = false,
    liveDualMode: Boolean = false,
    liveDualOctaveEquiv: Boolean = false,
    livePaused: Boolean = false,
    liveTrack: LivePitchTrack? = null,
    liveRefTrack: LivePitchTrack? = null,
    liveSecondsProvider: () -> Double = { 0.0 },
    scaleGuide: ScaleGuide = ScaleGuide.Off,
    scaleRoot: Int = 0,
    liveUserMidiProvider: () -> Float,
    liveRefMidiProvider: () -> Float = { Float.NaN },
    traceVersionProvider: () -> Int = { 0 },
    loopStart: Double?,
    loopEnd: Double?,
    emptyTitle: String,
    emptyDetail: String,
    onSeek: (Double) -> Unit,
    onLiveSeek: (Double) -> Unit = {},
    onChordLongPress: (Int, Double) -> Unit = { _, _ -> },
    onMelodyLongPress: (Double) -> Unit = {},
    modifier: Modifier = Modifier
) {
    val density = LocalDensity.current
    val labelPaint = remember(density) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = VtColors.Muted.toArgb()
            textSize = with(density) { 10.5.dp.toPx() }
            typeface = Typeface.MONOSPACE
        }
    }
    val scaleTonicLabelPaint = remember(density) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = VtColors.Gold.toArgb()
            textSize = with(density) { 10.5.dp.toPx() }
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        }
    }
    val scaleInLabelPaint = remember(density) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = VtColors.Ink.toArgb()
            textSize = with(density) { 10.5.dp.toPx() }
            typeface = Typeface.MONOSPACE
        }
    }
    val scaleDegTonicPaint = remember(density) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = VtColors.Gold.toArgb()
            textSize = with(density) { 9.5.dp.toPx() }
            typeface = Typeface.DEFAULT_BOLD
            textAlign = Paint.Align.RIGHT
        }
    }
    val scaleDegPaint = remember(density) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color(0xCC74DFCA).toArgb()
            textSize = with(density) { 9.5.dp.toPx() }
            typeface = Typeface.DEFAULT_BOLD
            textAlign = Paint.Align.RIGHT
        }
    }
    val chordActivePaint = remember(density) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = VtColors.Gold.toArgb()
            textSize = with(density) { 11.5.dp.toPx() }
            typeface = Typeface.DEFAULT_BOLD
        }
    }
    val chordIdlePaint = remember(density) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = VtColors.Ink.toArgb()
            textSize = with(density) { 11.dp.toPx() }
            typeface = Typeface.DEFAULT_BOLD
        }
    }
    val cardTitlePaint = remember(density) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = VtColors.Gold.toArgb()
            textSize = with(density) { 14.5.dp.toPx() }
            typeface = Typeface.DEFAULT_BOLD
        }
    }
    val cardSubPaint = remember(density) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = VtColors.Mint.toArgb()
            textSize = with(density) { 9.5.dp.toPx() }
            typeface = Typeface.DEFAULT_BOLD
            textAlign = Paint.Align.RIGHT
        }
    }
    val fretNumPaint = remember(density) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = VtColors.Muted.toArgb()
            textSize = with(density) { 9.dp.toPx() }
            typeface = Typeface.DEFAULT_BOLD
        }
    }
    val tagPaint = remember(density) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = VtColors.Page.toArgb()
            textSize = with(density) { 9.5.dp.toPx() }
            typeface = Typeface.DEFAULT_BOLD
            textAlign = Paint.Align.CENTER
        }
    }
    val emptyTitlePaint = remember(density) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = VtColors.Ink.toArgb()
            textSize = with(density) { 18.dp.toPx() }
            typeface = Typeface.DEFAULT_BOLD
            textAlign = Paint.Align.CENTER
        }
    }
    val emptyDetailPaint = remember(density) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = VtColors.Muted.toArgb()
            textSize = with(density) { 12.dp.toPx() }
            textAlign = Paint.Align.CENTER
        }
    }
    val refChordPaint = remember(density) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = VtColors.Lavender.toArgb()
            textSize = with(density) { 10.dp.toPx() }
            typeface = Typeface.DEFAULT_BOLD
        }
    }
    val refMismatchPaint = remember(density) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = VtColors.Coral.toArgb()
            textSize = with(density) { 10.dp.toPx() }
            typeface = Typeface.DEFAULT_BOLD
        }
    }
    val strumDownPaint = remember(density) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = VtColors.Gold.toArgb()
            textSize = with(density) { 11.dp.toPx() }
            typeface = Typeface.DEFAULT_BOLD
            textAlign = Paint.Align.CENTER
        }
    }
    val strumUpPaint = remember(density) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = VtColors.Sky.toArgb()
            textSize = with(density) { 11.dp.toPx() }
            typeface = Typeface.DEFAULT_BOLD
            textAlign = Paint.Align.CENTER
        }
    }
    val noteLyricActivePaint = remember(density) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = VtColors.Mint.toArgb()
            textSize = with(density) { 10.5.dp.toPx() }
            typeface = Typeface.DEFAULT_BOLD
        }
    }
    val noteLyricSungPaint = remember(density) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = VtColors.Gold.toArgb()
            textSize = with(density) { 10.dp.toPx() }
            typeface = Typeface.DEFAULT_BOLD
        }
    }
    val noteLyricIdlePaint = remember(density) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = VtColors.Ink.toArgb()
            textSize = with(density) { 10.dp.toPx() }
            typeface = Typeface.DEFAULT_BOLD
        }
    }

    val bgBrush = remember { Brush.verticalGradient(listOf(VtColors.SurfaceTop, VtColors.SurfaceBottom)) }
    val traceStroke = remember(density) {
        Stroke(width = with(density) { 2.3.dp.toPx() }, cap = StrokeCap.Round, join = StrokeJoin.Round)
    }
    val userStroke = remember(density) {
        Stroke(width = with(density) { 2.6.dp.toPx() }, cap = StrokeCap.Round, join = StrokeJoin.Round)
    }
    val loopbackHaloStroke = remember(density) {
        Stroke(width = with(density) { 7.5.dp.toPx() }, cap = StrokeCap.Round, join = StrokeJoin.Round)
    }
    val loopbackCoreStroke = remember(density) {
        Stroke(width = with(density) { 2.4.dp.toPx() }, cap = StrokeCap.Round, join = StrokeJoin.Round)
    }
    val diamondStroke = remember(density) {
        Stroke(width = with(density) { 1.8.dp.toPx() })
    }
    val micRingStroke = remember(density) {
        Stroke(width = with(density) { 1.5.dp.toPx() })
    }
    val dualLegendLoopPaint = remember(density) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = VtColors.Gold.toArgb()
            textSize = with(density) { 10.dp.toPx() }
            typeface = Typeface.DEFAULT_BOLD
        }
    }
    val dualLegendMicPaint = remember(density) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = VtColors.Mint.toArgb()
            textSize = with(density) { 10.dp.toPx() }
            typeface = Typeface.DEFAULT_BOLD
        }
    }
    val dualLegendOctPaint = remember(density) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = VtColors.Sky.toArgb()
            textSize = with(density) { 10.dp.toPx() }
            typeface = Typeface.DEFAULT_BOLD
        }
    }
    val refDashEffect = remember { PathEffect.dashPathEffect(floatArrayOf(7f, 4f), 0f) }
    val loopDashEffect = remember { PathEffect.dashPathEffect(floatArrayOf(8f, 6f), 0f) }
    val liveGuideDashEffect = remember { PathEffect.dashPathEffect(floatArrayOf(6f, 6f), 0f) }
    val tracePath = remember { Path() }
    val userPath = remember { Path() }
    val refPath = remember { Path() }
    val triPath = remember { Path() }
    val diamondPath = remember { Path() }
    val traceColors = remember { arrayOf(VtColors.TraceLow, VtColors.TraceMid, VtColors.TraceHigh) }
    val userColors = remember { arrayOf(VtColors.Mint, VtColors.Coral, VtColors.Sky) }
    val liveCurveColors = remember { arrayOf(VtColors.Mint, VtColors.Gold, VtColors.Coral) }

    val refChordMismatches = remember(reference, chords, reference?.timeOffset) {
        if (reference == null || !reference.hasChords || chords == null || chords.segments.isEmpty()) {
            BooleanArray(0)
        } else {
            BooleanArray(reference.chords.size) { idx ->
                val seg = reference.chords[idx]
                if (seg.isRest) false else {
                    val ds = seg.start + reference.timeOffset
                    val de = seg.end + reference.timeOffset
                    var matches = 0
                    var compared = 0
                    for (frac in doubleArrayOf(0.25, 0.50, 0.75)) {
                        val ai = chords.at(ds + (de - ds) * frac)
                        if (ai != null && !ai.isRest) {
                            compared++
                            if (ai.root == seg.root && ai.quality == seg.quality) matches++
                        }
                    }
                    compared > 0 && matches == 0
                }
            }
        }
    }

    val syllableIdleWidths = remember(lyrics, noteLyricIdlePaint) {
        if (lyrics == null || !lyrics.hasSyllables) FloatArray(0)
        else FloatArray(lyrics.syllables.size) { i ->
            val txt = lyrics.syllables[i].text
            if (txt.isEmpty()) 0f else noteLyricIdlePaint.measureText(txt)
        }
    }
    val syllableActiveWidths = remember(lyrics, noteLyricActivePaint) {
        if (lyrics == null || !lyrics.hasSyllables) FloatArray(0)
        else FloatArray(lyrics.syllables.size) { i ->
            val txt = lyrics.syllables[i].text
            if (txt.isEmpty()) 0f else noteLyricActivePaint.measureText(txt)
        }
    }

    val span = if (liveMode || map == null) windowSeconds else min(windowSeconds, max(1.0, map.duration))
    val hasChordTrack = !liveMode && showChords && chords != null && chords.segments.isNotEmpty()
    val hasRefChords = !liveMode && showReference && reference != null && reference.hasChords
    val hasRefMelody = !liveMode && showReference && reference != null && reference.hasMelody
    val hasBeats = !liveMode && showRhythm && rhythm != null && rhythm.beats.isNotEmpty()
    val hasStrums = !liveMode && showRhythm && rhythm != null && rhythm.strums.isNotEmpty()

    val currentSecondsProvider by rememberUpdatedState(secondsProvider)
    val currentLiveSecondsProvider by rememberUpdatedState(liveSecondsProvider)
    val currentLiveMode by rememberUpdatedState(liveMode)
    val currentLivePaused by rememberUpdatedState(livePaused)
    val currentLiveDualMode by rememberUpdatedState(liveDualMode)
    val currentLiveTrack by rememberUpdatedState(liveTrack)
    val currentLiveRefTrack by rememberUpdatedState(liveRefTrack)
    val currentSpan by rememberUpdatedState(span)
    val currentMap by rememberUpdatedState(map)
    val currentChords by rememberUpdatedState(chords)

    Canvas(
        modifier = modifier
            .pointerInput(showPianoKeys, hasChordTrack, hasRefChords, hasStrums, compactMode, liveMode, livePaused) {
                detectTapGestures(
                    onTap = { offset ->
                        val s = currentSpan
                        val plotLeft = with(density) { (if (showPianoKeys) (if (compactMode) 56.dp else 64.dp) else (if (compactMode) 36.dp else 42.dp)).toPx() }
                        val plotRight = size.width - with(density) { (if (compactMode) 8.dp else 10.dp).toPx() }
                        val plotW = plotRight - plotLeft
                        if (plotW <= 1f || offset.x !in plotLeft..plotRight) return@detectTapGestures
                        if (currentLiveMode) {
                            val ltTrack = currentLiveTrack
                            val rfTrack = if (currentLiveDualMode) currentLiveRefTrack else null
                            val minO = when {
                                ltTrack != null && rfTrack != null -> min(ltTrack.originSeconds, rfTrack.originSeconds)
                                ltTrack != null -> ltTrack.originSeconds
                                rfTrack != null -> rfTrack.originSeconds
                                else -> 0.0
                            }
                            val maxD = when {
                                ltTrack != null && rfTrack != null -> max(ltTrack.duration, rfTrack.duration)
                                ltTrack != null -> ltTrack.duration
                                rfTrack != null -> rfTrack.duration
                                else -> 0.0
                            }
                            if (currentLivePaused && maxD > 0.1) {
                                val lt = currentLiveSecondsProvider() - s * 0.82
                                val t = (lt + ((offset.x - plotLeft) / plotW) * s).coerceIn(minO, maxD)
                                onLiveSeek(t)
                            }
                            return@detectTapGestures
                        }
                        val m = currentMap ?: return@detectTapGestures
                        val lt = max(0.0, min(m.duration - s, currentSecondsProvider() - s * 0.34))
                        val t = (lt + ((offset.x - plotLeft) / plotW) * s).coerceIn(0.0, m.duration)
                        onSeek(t)
                    },
                    onLongPress = { offset ->
                        if (currentLiveMode) return@detectTapGestures
                        val m = currentMap ?: return@detectTapGestures
                        val s = currentSpan
                        val lt = max(0.0, min(m.duration - s, currentSecondsProvider() - s * 0.34))
                        val ch = currentChords
                        val plotLeft = with(density) { (if (showPianoKeys) (if (compactMode) 56.dp else 64.dp) else (if (compactMode) 36.dp else 42.dp)).toPx() }
                        val plotRight = size.width - with(density) { (if (compactMode) 8.dp else 10.dp).toPx() }
                        val plotW = plotRight - plotLeft
                        if (plotW <= 1f || offset.x !in plotLeft..plotRight) return@detectTapGestures
                        val t = (lt + ((offset.x - plotLeft) / plotW) * s).coerceIn(0.0, m.duration)
                        val ribbonTopPx = with(density) { (if (compactMode) 5.dp else 8.dp).toPx() }
                        val ribbonHPx = with(density) { (if (compactMode) 18.dp else 22.dp).toPx() }
                        val refHPx = with(density) { (if (compactMode) 14.dp else 17.dp).toPx() }
                        val strumHPx = with(density) { (if (compactMode) 13.dp else 16.dp).toPx() }
                        val laneGapPx = with(density) { (if (compactMode) 2.dp else 3.dp).toPx() }
                        var curY = ribbonTopPx
                        val chordBandEnd = if (hasChordTrack) {
                            curY += ribbonHPx + laneGapPx
                            if (hasRefChords) curY += refHPx + laneGapPx
                            curY
                        } else {
                            if (hasRefChords) curY += refHPx + laneGapPx
                            ribbonTopPx
                        }
                        if (hasStrums) curY += strumHPx + with(density) { 2.dp.toPx() }
                        val plotTopPx = max(with(density) { (if (compactMode) 10.dp else 14.dp).toPx() }, curY + with(density) { 2.dp.toPx() })
                        val plotBottomPx = size.height - with(density) { (if (compactMode) 16.dp else 22.dp).toPx() }

                        if (hasChordTrack && ch != null && offset.y in (ribbonTopPx - 4f)..(chordBandEnd + 2f)) {
                            val idx = ch.indexAt(t)
                            if (idx >= 0) onChordLongPress(idx, t)
                        } else if (offset.y in plotTopPx..plotBottomPx) {
                            onMelodyLongPress(t)
                        }
                    }
                )
            }
    ) {
        val w = size.width
        val h = size.height
        if (w < 40f || h < 40f) return@Canvas

        // Read animated states strictly inside DrawScope -> zero Compose recomposition at 120 Hz!
        val seconds = if (liveMode) liveSecondsProvider() else secondsProvider()
        val liveUserMidi = liveUserMidiProvider()
        val liveRefMidi = if (liveMode && liveDualMode) liveRefMidiProvider() else Float.NaN
        @Suppress("UNUSED_VARIABLE")
        val traceVer = traceVersionProvider()
        val leftTime = if (liveMode) (seconds - span * 0.82)
            else if (map == null) 0.0
            else max(0.0, min(map.duration - span, seconds - span * 0.34))

        val radius = (if (compactMode) 9.dp else 12.dp).toPx()
        drawRoundRect(
            brush = bgBrush,
            cornerRadius = CornerRadius(radius, radius)
        )
        drawRoundRect(
            color = VtColors.Border,
            cornerRadius = CornerRadius(radius, radius),
            style = Stroke(width = 1.dp.toPx())
        )

        val plotLeft = (if (showPianoKeys) (if (compactMode) 56.dp else 64.dp) else (if (compactMode) 36.dp else 42.dp)).toPx()
        val ribbonTop = (if (compactMode) 5.dp else 8.dp).toPx()
        val ribbonH = (if (compactMode) 18.dp else 22.dp).toPx()
        val refRibbonH = (if (compactMode) 14.dp else 17.dp).toPx()
        val strumH = (if (compactMode) 13.dp else 16.dp).toPx()
        val laneGap = (if (compactMode) 2.dp else 3.dp).toPx()
        var laneY = ribbonTop
        if (hasChordTrack) laneY += ribbonH + laneGap
        val refRibbonTop = laneY
        if (hasRefChords) laneY += refRibbonH + laneGap
        val strumTop = laneY
        if (hasStrums) laneY += strumH + 2.dp.toPx()
        val plotTop = max((if (compactMode) 10.dp else 14.dp).toPx(), laneY + 2.dp.toPx())
        val plotRight = w - (if (compactMode) 8.dp else 10.dp).toPx()
        val plotBottom = h - (if (compactMode) 16.dp else 22.dp).toPx()
        val plotW = (plotRight - plotLeft).coerceAtLeast(1f)
        val plotH = (plotBottom - plotTop).coerceAtLeast(1f)

        var low = when {
            liveMode && liveDualMode && liveTrack != null && liveRefTrack != null -> min(liveTrack.low, liveRefTrack.low)
            liveMode && liveTrack != null -> liveTrack.low
            liveMode && liveDualMode && liveRefTrack != null -> liveRefTrack.low
            else -> (map?.low ?: 50) + transpose
        }
        var high = when {
            liveMode && liveDualMode && liveTrack != null && liveRefTrack != null -> max(liveTrack.high, liveRefTrack.high)
            liveMode && liveTrack != null -> liveTrack.high
            liveMode && liveDualMode && liveRefTrack != null -> liveRefTrack.high
            else -> (map?.high ?: 72) + transpose
        }
        if (high <= low) { low = 48; high = 72 }
        val spacing = plotH / (high - low)
        val invSpan = (plotW / span).toFloat()

        fun yAt(midi: Double): Float = plotBottom - ((midi - low) * spacing).toFloat()
        fun xAt(t: Double): Float = plotLeft + ((t - leftTime) * invSpan).toFloat()

        val rawRef = if (liveMode) Float.NaN else (map?.at(seconds) ?: Float.NaN)
        val refPitch = if (liveMode && liveDualMode) liveRefMidi else (if (rawRef.isNaN()) Float.NaN else rawRef + transpose)
        val refMidiRound = if (refPitch.isNaN()) -1 else refPitch.roundToInt()
        val liveEval = if (liveMode && !liveUserMidi.isNaN()) scaleGuide.evaluatePitch(liveUserMidi, scaleRoot) else null
        val userMidiRound = if (liveUserMidi.isNaN()) -1 else (liveEval?.nearestMidi ?: liveUserMidi.roundToInt())
        val liveAccColor = if (liveMode && liveDualMode) {
            if (liveUserMidi.isNaN()) VtColors.Mint
            else if (!liveRefMidi.isNaN()) {
                if (abs(PitchSession.pitchDeltaCents(liveUserMidi, liveRefMidi, liveDualOctaveEquiv)) <= PitchSession.IN_TUNE_CENTS) VtColors.Mint else VtColors.Coral
            } else if (liveEval != null) {
                val ac = abs(liveEval.cents)
                when {
                    !liveEval.inScale || ac > 40.0 -> VtColors.Coral
                    ac <= 25.0 -> VtColors.Mint
                    else -> VtColors.Sky
                }
            } else VtColors.Sky
        } else if (liveEval == null) VtColors.Mint else {
            val ac = abs(liveEval.cents)
            when {
                !liveEval.inScale || ac > 40.0 -> VtColors.Coral
                ac > 25.0 -> VtColors.Gold
                else -> VtColors.Mint
            }
        }

        // Horizontal grid, optional scale reference lines, piano keys, and note/jianpu labels
        val hasScale = scaleGuide != ScaleGuide.Off
        var lastLabelY = Float.NEGATIVE_INFINITY
        val minLabelGap = (if (compactMode) 12.dp else 15.dp).toPx()
        val keyX = (if (compactMode) 35.dp else 40.dp).toPx()
        val whiteKeyW = (if (compactMode) 17.dp else 20.dp).toPx()
        val blackKeyW = (if (compactMode) 12.dp else 14.dp).toPx()
        val labelX = (if (compactMode) 6.dp else 8.dp).toPx()
        val accentStripW = 2.6.dp.toPx()

        for (m in high downTo low) {
            val y = yAt(m.toDouble())
            val nat = isNatural(m)
            val topY = max(plotTop, y - spacing * 0.5f)
            val botY = min(plotBottom, y + spacing * 0.5f)

            if (hasScale) {
                val isTonic = scaleGuide.isTonic(scaleRoot, m)
                val inScale = scaleGuide.contains(scaleRoot, m)
                if (botY > topY) {
                    when {
                        isTonic -> drawRect(Color(0x1AFFCA7A), Offset(plotLeft, topY), Size(plotW, botY - topY))
                        inScale && spacing > 6f -> drawRect(Color(0x0B74DFCA), Offset(plotLeft, topY), Size(plotW, botY - topY))
                        !inScale && spacing > 4f -> drawRect(Color(0x22080E15), Offset(plotLeft, topY), Size(plotW, botY - topY))
                    }
                }
                when {
                    isTonic -> drawLine(Color(0x98FFCA7A), Offset(plotLeft, y), Offset(plotRight, y), strokeWidth = 1.4.dp.toPx())
                    inScale -> drawLine(Color(0x5A74DFCA), Offset(plotLeft, y), Offset(plotRight, y), strokeWidth = 1.dp.toPx())
                    spacing > 12f -> drawLine(Color(0x1A527285), Offset(plotLeft, y), Offset(plotRight, y), strokeWidth = 0.8f)
                }
                if (showPianoKeys && m < high && botY > topY) {
                    val kh = botY - topY
                    if (kh > 0.5f) {
                        val kw = if (nat) whiteKeyW else blackKeyW
                        val kc = when {
                            m == userMidiRound && micActive -> if (liveMode) liveAccColor else VtColors.Mint
                            (!liveMode || liveDualMode) && m == refMidiRound -> VtColors.Gold
                            nat -> VtColors.WhiteKey
                            else -> VtColors.BlackKey
                        }
                        drawRect(kc, Offset(keyX, topY), Size(kw, kh))
                        drawRect(VtColors.KeyBorder, Offset(keyX, topY), Size(kw, kh), style = Stroke(width = 0.8f))
                        if (liveDualMode && m == userMidiRound && m == refMidiRound && micActive) {
                            drawRect(VtColors.Gold, Offset(keyX, topY), Size(accentStripW + 1.dp.toPx(), kh))
                        } else if (inScale && m != userMidiRound && ((liveMode && !liveDualMode) || m != refMidiRound)) {
                            drawRect(if (isTonic) VtColors.Gold else VtColors.Mint, Offset(keyX, topY), Size(accentStripW, kh))
                        }
                    }
                }
                if (scaleGuide != ScaleGuide.Chromatic && inScale && spacing >= 10.dp.toPx()) {
                    val deg = scaleGuide.degreeLabel(scaleRoot, m)
                    if (deg.isNotEmpty()) {
                        drawContext.canvas.nativeCanvas.drawText(
                            deg,
                            plotRight - 5.dp.toPx(),
                            y + 3.2.dp.toPx(),
                            if (isTonic) scaleDegTonicPaint else scaleDegPaint
                        )
                    }
                }
                val showLabel = if (scaleGuide == ScaleGuide.Chromatic) {
                    if (showJianpu) isNatural(m - keyRoot) else nat
                } else inScale
                if (showLabel && y - lastLabelY >= minLabelGap) {
                    val mod12 = ((m % 12) + 12) % 12
                    if (scaleGuide != ScaleGuide.Chromatic || spacing >= 6f || mod12 == 0 || mod12 == 5 || mod12 == 9) {
                        val txt = if (showJianpu) PitchMap.jianpu(m, keyRoot) else PitchMap.name(m)
                        val p = when {
                            scaleGuide == ScaleGuide.Chromatic -> labelPaint
                            isTonic -> scaleTonicLabelPaint
                            else -> scaleInLabelPaint
                        }
                        drawContext.canvas.nativeCanvas.drawText(txt, labelX, y + 3.5.dp.toPx(), p)
                        lastLabelY = y
                    }
                }
            } else {
                if (!nat && spacing > 4f && botY > topY) {
                    drawRect(VtColors.BlackRow, Offset(plotLeft, topY), Size(plotW, botY - topY))
                }
                if (nat || spacing > 12f) {
                    val isC = ((m % 12) + 12) % 12 == 0
                    drawLine(
                        color = if (isC) VtColors.GridMajor else VtColors.GridMinor,
                        start = Offset(plotLeft, y),
                        end = Offset(plotRight, y),
                        strokeWidth = 1f
                    )
                }
                if (showPianoKeys && m < high && botY > topY) {
                    val kh = botY - topY
                    if (kh > 0.5f) {
                        val kw = if (nat) whiteKeyW else blackKeyW
                        val kc = when {
                            m == userMidiRound && micActive -> if (liveMode) liveAccColor else VtColors.Mint
                            (!liveMode || liveDualMode) && m == refMidiRound -> VtColors.Gold
                            nat -> VtColors.WhiteKey
                            else -> VtColors.BlackKey
                        }
                        drawRect(kc, Offset(keyX, topY), Size(kw, kh))
                        drawRect(VtColors.KeyBorder, Offset(keyX, topY), Size(kw, kh), style = Stroke(width = 0.8f))
                        if (liveDualMode && m == userMidiRound && m == refMidiRound && micActive) {
                            drawRect(VtColors.Gold, Offset(keyX, topY), Size(accentStripW + 1.dp.toPx(), kh))
                        }
                    }
                }

                val showLabel = if (showJianpu) isNatural(m - keyRoot) else nat
                if (showLabel && y - lastLabelY >= minLabelGap) {
                    val mod12 = ((m % 12) + 12) % 12
                    if (spacing >= 6f || mod12 == 0 || mod12 == 5 || mod12 == 9) {
                        val txt = if (showJianpu) PitchMap.jianpu(m, keyRoot) else PitchMap.name(m)
                        drawContext.canvas.nativeCanvas.drawText(txt, labelX, y + 3.5.dp.toPx(), labelPaint)
                        lastLabelY = y
                    }
                }
            }
        }

        // Vertical scrolling time ticks
        val tick = when {
            span <= 5.0 -> 0.5
            span <= 12.0 -> 1.0
            else -> 2.0
        }
        val tickOrigin = if (liveMode) max(0.0, leftTime) else leftTime
        var tMark = ceil(tickOrigin / tick) * tick
        while (tMark <= leftTime + span + 1e-6) {
            val x = xAt(tMark)
            drawLine(VtColors.GridMinor, Offset(x, plotTop), Offset(x, plotBottom), strokeWidth = 1f)
            val txt = formatTime(tMark, tick < 1.0)
            val tx = min(w - 38.dp.toPx(), max(plotLeft - 8.dp.toPx(), x - 14.dp.toPx()))
            drawContext.canvas.nativeCanvas.drawText(txt, tx, plotBottom + (if (compactMode) 11.5.dp else 14.dp).toPx(), labelPaint)
            tMark += tick
        }

        if (liveMode) {
            fun drawGoldDiamond(cx: Float, cy: Float, r: Float) {
                diamondPath.reset()
                diamondPath.moveTo(cx, cy - r)
                diamondPath.lineTo(cx + r, cy)
                diamondPath.lineTo(cx, cy + r)
                diamondPath.lineTo(cx - r, cy)
                diamondPath.close()
                drawPath(diamondPath, Color(0x5EFFCA7A))
                drawPath(diamondPath, VtColors.Gold, style = diamondStroke)
            }

            clipRect(plotLeft, plotTop, plotRight, plotBottom) {
                if (liveDualMode) {
                    // 1. Bottom layer: Loopback reference pitch (wide translucent amber ribbon + gold core)
                    if (liveRefTrack != null && liveRefTrack.count > 0) {
                        val winStart = max(liveRefTrack.originSeconds, leftTime)
                        val winEnd = min(liveRefTrack.duration, leftTime + span)
                        val first = max(0, liveRefTrack.indexOf(winStart) - 1)
                        val end = min(liveRefTrack.count, liveRefTrack.indexOf(winEnd) + 2)
                        val arr = liveRefTrack.pitches
                        val origin = liveRefTrack.originSeconds
                        refPath.reset()
                        var rPts = 0
                        var rPrev = 0f
                        var rLastX = 0f
                        var rLastY = 0f

                        fun flushRef() {
                            if (rPts == 1) drawGoldDiamond(rLastX, rLastY, 3.8.dp.toPx())
                            else if (rPts >= 2) {
                                drawPath(refPath, Color(0x46FFCA7A), style = loopbackHaloStroke)
                                drawPath(refPath, VtColors.Gold, style = loopbackCoreStroke)
                            }
                            refPath.reset()
                            rPts = 0
                        }

                        for (i in first until end) {
                            val p = arr[i]
                            if (p.isNaN()) {
                                if (rPts > 0) flushRef()
                                continue
                            }
                            val px = xAt(origin + i * LivePitchTrack.STEP)
                            val py = yAt(p.toDouble())
                            if (rPts > 0 && abs(p - rPrev) >= 2.0f) {
                                flushRef()
                            }
                            if (rPts == 0) refPath.moveTo(px, py) else refPath.lineTo(px, py)
                            rPts++
                            rPrev = p
                            rLastX = px
                            rLastY = py
                        }
                        if (rPts > 0) flushRef()
                    }

                    // 2. Top layer: Mic vocal pitch (crisp thin line, Mint/Coral/Sky — never Gold)
                    if (liveTrack != null && liveTrack.count > 0) {
                        val winStart = max(liveTrack.originSeconds, leftTime)
                        val winEnd = min(liveTrack.duration, leftTime + span)
                        val first = max(0, liveTrack.indexOf(winStart) - 1)
                        val end = min(liveTrack.count, liveTrack.indexOf(winEnd) + 2)
                        val arr = liveTrack.pitches
                        val origin = liveTrack.originSeconds
                        userPath.reset()
                        var uPts = 0
                        var uCol = -1
                        var uPrev = 0f
                        var uLastX = 0f
                        var uLastY = 0f

                        fun flushDualMic() {
                            if (uPts == 1) drawCircle(userColors[uCol], radius = 2.1.dp.toPx(), center = Offset(uLastX, uLastY))
                            else if (uPts >= 2) drawPath(userPath, userColors[uCol], style = userStroke)
                            userPath.reset()
                            uPts = 0
                        }

                        for (i in first until end) {
                            val p = arr[i]
                            if (p.isNaN()) {
                                if (uPts > 0) flushDualMic()
                                continue
                            }
                            val t = origin + i * LivePitchTrack.STEP
                            val rp = liveRefTrack?.atNearest(t, 0.030) ?: Float.NaN
                            val col = when {
                                rp.isNaN() -> 2
                                abs(PitchSession.pitchDeltaCents(p, rp, liveDualOctaveEquiv)) <= PitchSession.IN_TUNE_CENTS -> 0
                                else -> 1
                            }
                            val px = xAt(t)
                            val py = yAt(p.toDouble())
                            if (uPts > 0 && (abs(p - uPrev) >= 2.0f || col != uCol)) {
                                if (abs(p - uPrev) < 2.0f) {
                                    userPath.lineTo(px, py)
                                    uPts++
                                }
                                flushDualMic()
                            }
                            if (uPts == 0) userPath.moveTo(px, py) else userPath.lineTo(px, py)
                            uCol = col
                            uPts++
                            uPrev = p
                            uLastX = px
                            uLastY = py
                        }
                        if (uPts > 0) flushDualMic()
                    }
                } else if (liveTrack != null && liveTrack.count > 0) {
                    val winStart = max(liveTrack.originSeconds, leftTime)
                    val winEnd = min(liveTrack.duration, leftTime + span)
                    val first = max(0, liveTrack.indexOf(winStart) - 1)
                    val end = min(liveTrack.count, liveTrack.indexOf(winEnd) + 2)
                    val arr = liveTrack.pitches
                    val origin = liveTrack.originSeconds
                    userPath.reset()
                    var uPts = 0
                    var uCol = -1
                    var uPrev = 0f
                    var uLastX = 0f
                    var uLastY = 0f

                    fun flushLive() {
                        if (uPts == 1) drawCircle(liveCurveColors[uCol], radius = 1.9.dp.toPx(), center = Offset(uLastX, uLastY))
                        else if (uPts >= 2) drawPath(userPath, liveCurveColors[uCol], style = userStroke)
                        userPath.reset()
                        uPts = 0
                    }

                    for (i in first until end) {
                        val p = arr[i]
                        if (p.isNaN()) {
                            if (uPts > 0) flushLive()
                            continue
                        }
                        val ev = scaleGuide.evaluatePitch(p, scaleRoot)
                        val ac = abs(ev.cents)
                        val col = when {
                            !ev.inScale || ac > 40.0 -> 2
                            ac > 25.0 -> 1
                            else -> 0
                        }
                        val px = xAt(origin + i * LivePitchTrack.STEP)
                        val py = yAt(p.toDouble())
                        if (uPts > 0 && (abs(p - uPrev) >= 2.0f || col != uCol)) {
                            if (abs(p - uPrev) < 2.0f) {
                                userPath.lineTo(px, py)
                                uPts++
                            }
                            flushLive()
                        }
                        if (uPts == 0) userPath.moveTo(px, py) else userPath.lineTo(px, py)
                        uCol = col
                        uPts++
                        uPrev = p
                        uLastX = px
                        uLastY = py
                    }
                    if (uPts > 0) flushLive()
                }
            }

            if (liveDualMode) {
                val pillX = plotLeft + 6.dp.toPx()
                val pillY = plotTop + 5.dp.toPx()
                val pillH = 20.dp.toPx()
                val pillW = (if (compactMode) 152.dp else 166.dp).toPx() + (if (liveDualOctaveEquiv) 46.dp.toPx() else 0f)
                drawRoundRect(
                    color = Color(0xC20D1620),
                    topLeft = Offset(pillX, pillY),
                    size = Size(pillW, pillH),
                    cornerRadius = CornerRadius(5.dp.toPx(), 5.dp.toPx())
                )
                drawRoundRect(
                    color = Color(0xFF334C5E),
                    topLeft = Offset(pillX, pillY),
                    size = Size(pillW, pillH),
                    cornerRadius = CornerRadius(5.dp.toPx(), 5.dp.toPx()),
                    style = Stroke(width = 0.8.dp.toPx())
                )
                val cy = pillY + pillH * 0.5f
                val gx1 = pillX + 7.dp.toPx()
                drawLine(Color(0x55FFCA7A), Offset(gx1, cy), Offset(gx1 + 16.dp.toPx(), cy), strokeWidth = 5.5.dp.toPx(), cap = StrokeCap.Round)
                drawLine(VtColors.Gold, Offset(gx1, cy), Offset(gx1 + 16.dp.toPx(), cy), strokeWidth = 1.9.dp.toPx(), cap = StrokeCap.Round)
                drawGoldDiamond(gx1 + 8.dp.toPx(), cy, 3.6.dp.toPx())
                drawContext.canvas.nativeCanvas.drawText("内录(金带)", gx1 + 21.dp.toPx(), cy + 3.5.dp.toPx(), dualLegendLoopPaint)

                val mx1 = pillX + (if (compactMode) 76.dp else 83.dp).toPx()
                drawLine(VtColors.Mint, Offset(mx1, cy), Offset(mx1 + 15.dp.toPx(), cy), strokeWidth = 2.dp.toPx(), cap = StrokeCap.Round)
                drawCircle(VtColors.Mint, radius = 3.5.dp.toPx(), center = Offset(mx1 + 7.5.dp.toPx(), cy))
                drawCircle(Color(0xE0F0F6F8), radius = 3.5.dp.toPx(), center = Offset(mx1 + 7.5.dp.toPx(), cy), style = Stroke(width = 1.dp.toPx()))
                drawContext.canvas.nativeCanvas.drawText("麦克风(细线)", mx1 + 19.dp.toPx(), cy + 3.5.dp.toPx(), dualLegendMicPaint)
                if (liveDualOctaveEquiv) {
                    val ox = pillX + (if (compactMode) 152.dp else 166.dp).toPx() - 2.dp.toPx()
                    drawContext.canvas.nativeCanvas.drawText("八度等效", ox, cy + 3.5.dp.toPx(), dualLegendOctPaint)
                }
            }

            val cursorX = xAt(seconds).coerceIn(plotLeft, plotRight)
            val cursorTop = plotTop - 2.dp.toPx()
            drawLine(VtColors.Mint, Offset(cursorX, cursorTop), Offset(cursorX, plotBottom), strokeWidth = 1.5.dp.toPx())
            triPath.reset()
            triPath.moveTo(cursorX - 4.5.dp.toPx(), cursorTop - 4.dp.toPx())
            triPath.lineTo(cursorX + 4.5.dp.toPx(), cursorTop - 4.dp.toPx())
            triPath.lineTo(cursorX, cursorTop + 3.dp.toPx())
            triPath.close()
            drawPath(triPath, VtColors.Mint)

            if (!livePaused) {
                if (liveDualMode && !liveRefMidi.isNaN()) {
                    val ry = yAt(liveRefMidi.toDouble()).coerceIn(plotTop, plotBottom)
                    drawLine(
                        color = VtColors.Gold.copy(alpha = 0.50f),
                        start = Offset(plotLeft, ry),
                        end = Offset(cursorX, ry),
                        strokeWidth = 1.dp.toPx(),
                        pathEffect = liveGuideDashEffect
                    )
                    drawGoldDiamond(cursorX, ry, 6.dp.toPx())
                }
                if (!liveUserMidi.isNaN()) {
                    val uy = yAt(liveUserMidi.toDouble()).coerceIn(plotTop, plotBottom)
                    drawLine(
                        color = liveAccColor.copy(alpha = 0.45f),
                        start = Offset(plotLeft, uy),
                        end = Offset(cursorX, uy),
                        strokeWidth = 1.dp.toPx(),
                        pathEffect = liveGuideDashEffect
                    )
                    val dotR = (if (liveDualMode) 5.2.dp else 5.dp).toPx()
                    drawCircle(liveAccColor, radius = dotR, center = Offset(cursorX, uy))
                    if (liveDualMode) {
                        drawCircle(Color(0xE0F0F6F8), radius = dotR, center = Offset(cursorX, uy), style = micRingStroke)
                    }
                }
            }
            return@Canvas
        }

        if (map == null) {
            val cx = w / 2f
            val cy = h / 2f
            drawContext.canvas.nativeCanvas.drawText(emptyTitle, cx, cy - 6.dp.toPx(), emptyTitlePaint)
            drawContext.canvas.nativeCanvas.drawText(emptyDetail, cx, cy + 16.dp.toPx(), emptyDetailPaint)
            return@Canvas
        }

        // Top synchronized Guitar Chord Ribbon
        if (hasChordTrack && chords != null) {
            val sideTag = if (guitarCapo > 0) "Capo$guitarCapo" else "和弦"
            drawContext.canvas.nativeCanvas.drawText(
                sideTag,
                labelX,
                ribbonTop + ribbonH * 0.68f,
                if (guitarCapo > 0) chordActivePaint else labelPaint
            )
            drawRect(Color(0x5A0F1924), Offset(plotLeft, ribbonTop), Size(plotW, ribbonH))
            drawRect(Color(0xFF2A3F4E), Offset(plotLeft, ribbonTop), Size(plotW, ribbonH), style = Stroke(width = 1f))

            val effKey = (((chords.keyRoot + transpose) % 12) + 12) % 12
            clipRect(plotLeft, ribbonTop, plotRight, ribbonTop + ribbonH) {
                var ci = chords.firstVisible(leftTime)
                while (ci < chords.segments.size) {
                    val seg = chords.segments[ci++]
                    if (seg.start > leftTime + span) break
                    if (seg.isRest) continue
                    val vx1 = max(plotLeft, xAt(seg.start))
                    val vx2 = min(plotRight, xAt(seg.end))
                    val cellW = vx2 - vx1
                    if (cellW < 2f) continue
                    val active = seconds >= seg.start && seconds < seg.end
                    val padY = 1.5.dp.toPx()
                    drawRect(
                        color = if (active) Color(0x48FFCA7A) else Color(0x362A4458),
                        topLeft = Offset(vx1 + 0.5f, ribbonTop + padY),
                        size = Size(max(1.5f, cellW - 1.5f), ribbonH - 2 * padY)
                    )
                    drawRect(
                        color = if (active) VtColors.Gold else Color(0xFF3E5A6E),
                        topLeft = Offset(vx1 + 0.5f, ribbonTop + padY),
                        size = Size(max(1.5f, cellW - 1.5f), ribbonH - 2 * padY),
                        style = Stroke(width = if (active) 1.3.dp.toPx() else 0.9.dp.toPx())
                    )
                    if (cellW >= 22.dp.toPx()) {
                        val lbl = ChordMap.formatChord(seg.root, seg.quality, transpose, guitarCapo, showJianpu, effKey)
                        drawContext.canvas.nativeCanvas.drawText(
                            lbl,
                            vx1 + 5.dp.toPx(),
                            ribbonTop + ribbonH * 0.68f,
                            if (active) chordActivePaint else chordIdlePaint
                        )
                    }
                }
            }
        }

        // Standard Reference Chord Comparison Strip
        if (hasRefChords && reference != null) {
            drawContext.canvas.nativeCanvas.drawText(
                "对照",
                labelX,
                refRibbonTop + refRibbonH * 0.72f,
                refChordPaint
            )
            drawRect(Color(0x4A18142E), Offset(plotLeft, refRibbonTop), Size(plotW, refRibbonH))
            drawRect(Color(0x55A898FF), Offset(plotLeft, refRibbonTop), Size(plotW, refRibbonH), style = Stroke(width = 0.8f))

            val effKey = if (chords != null) (((chords.keyRoot + transpose) % 12) + 12) % 12 else 0
            clipRect(plotLeft, refRibbonTop, plotRight, refRibbonTop + refRibbonH) {
                var ri = reference.firstVisibleChord(leftTime)
                while (ri < reference.chords.size) {
                    val curRi = ri
                    val seg = reference.chords[ri++]
                    val dispStart = seg.start + reference.timeOffset
                    val dispEnd = seg.end + reference.timeOffset
                    if (dispStart > leftTime + span) break
                    if (seg.isRest) continue
                    val vx1 = max(plotLeft, xAt(dispStart))
                    val vx2 = min(plotRight, xAt(dispEnd))
                    val cellW = vx2 - vx1
                    if (cellW < 2f) continue

                    val mismatch = curRi < refChordMismatches.size && refChordMismatches[curRi]

                    val padY = 1.dp.toPx()
                    drawRect(
                        color = if (mismatch) Color(0x44F18D7E) else Color(0x30A898FF),
                        topLeft = Offset(vx1 + 0.5f, refRibbonTop + padY),
                        size = Size(max(1.5f, cellW - 1.5f), refRibbonH - 2 * padY)
                    )
                    drawRect(
                        color = if (mismatch) VtColors.Coral else Color(0x90A898FF),
                        topLeft = Offset(vx1 + 0.5f, refRibbonTop + padY),
                        size = Size(max(1.5f, cellW - 1.5f), refRibbonH - 2 * padY),
                        style = Stroke(width = 0.8.dp.toPx())
                    )
                    if (mismatch) {
                        drawRect(
                            color = VtColors.Coral,
                            topLeft = Offset(vx1 + 0.5f, refRibbonTop + padY),
                            size = Size(2.5.dp.toPx(), refRibbonH - 2 * padY)
                        )
                    }
                    if (cellW >= 20.dp.toPx()) {
                        val lbl = ChordMap.formatChord(seg.root, seg.quality, transpose, guitarCapo, showJianpu, effKey)
                        drawContext.canvas.nativeCanvas.drawText(
                            lbl,
                            vx1 + 4.5.dp.toPx(),
                            refRibbonTop + refRibbonH * 0.74f,
                            if (mismatch) refMismatchPaint else refChordPaint
                        )
                    }
                }
            }
        }

        // Guitar Strum Direction Lane (Gold ↓ down-strum / Sky ↑ up-strum)
        if (hasStrums && rhythm != null) {
            val bpmLabel = if (rhythm.bpm > 0.0) "${rhythm.bpm.roundToInt()}" else "扫弦"
            drawContext.canvas.nativeCanvas.drawText(bpmLabel, labelX, strumTop + strumH * 0.72f, labelPaint)
            clipRect(plotLeft, strumTop, plotRight, strumTop + strumH) {
                var lo = 0; var hi = rhythm.strums.size
                while (lo < hi) {
                    val mid = (lo + hi) ushr 1
                    if (rhythm.strums[mid].time < leftTime) lo = mid + 1 else hi = mid
                }
                var si = lo
                var lastX = -100f
                val minGap = 11.dp.toPx()
                while (si < rhythm.strums.size) {
                    val ev = rhythm.strums[si++]
                    if (ev.time > leftTime + span) break
                    val sx = xAt(ev.time)
                    if (sx - lastX < minGap) continue
                    lastX = sx
                    val p = if (ev.up) strumUpPaint else strumDownPaint
                    val oldAlpha = p.alpha
                    p.alpha = (130 + (ev.velocity.coerceIn(0, 127) * 125) / 127).coerceIn(130, 255)
                    drawContext.canvas.nativeCanvas.drawText(
                        if (ev.up) "↑" else "↓",
                        sx,
                        strumTop + strumH * 0.76f,
                        p
                    )
                    p.alpha = oldAlpha
                }
            }
        }

        clipRect(plotLeft, plotTop, plotRight, plotBottom) {
            // Beat grid translucent solid vertical lines (zero PathEffect overhead on 120 Hz)
            if (hasBeats && rhythm != null) {
                var lo = 0; var hi = rhythm.beats.size
                while (lo < hi) {
                    val mid = (lo + hi) ushr 1
                    if (rhythm.beats[mid] < leftTime) lo = mid + 1 else hi = mid
                }
                var bi = lo
                while (bi < rhythm.beats.size) {
                    val bt = rhythm.beats[bi]
                    if (bt > leftTime + span) break
                    val bx = xAt(bt)
                    val isDownbeat = (bi % 4 == 0)
                    drawLine(
                        color = if (isDownbeat) Color(0x28FFCA7A) else Color(0x1690A4AE),
                        start = Offset(bx, plotTop),
                        end = Offset(bx, plotBottom),
                        strokeWidth = if (isDownbeat) 1.1f else 0.8f
                    )
                    bi++
                }
            }

            // AB loop shaded region
            if (loopStart != null) {
                val ax = xAt(loopStart)
                if (loopEnd != null && loopEnd > loopStart) {
                    val bx = xAt(loopEnd)
                    val rx1 = max(plotLeft, ax)
                    val rx2 = min(plotRight, bx)
                    if (rx2 > rx1) {
                        drawRect(Color(0x1E74DFCA), Offset(rx1, plotTop), Size(rx2 - rx1, plotH))
                    }
                    drawLoopLine(bx, plotTop, plotBottom, "B", tagPaint, loopDashEffect)
                }
                drawLoopLine(ax, plotTop, plotBottom, "A", tagPaint, loopDashEffect)
            }

            // Standard Reference Vocal Melody Overlay (cached dashed lavender notes)
            if (hasRefMelody && reference != null) {
                val refBarH = min(13.dp.toPx(), max(5.dp.toPx(), spacing * 0.84f))
                var rni = reference.firstVisibleNote(leftTime)
                while (rni < reference.notes.size) {
                    val rn = reference.notes[rni++]
                    val ds = rn.start + reference.timeOffset
                    val de = rn.end + reference.timeOffset
                    if (ds > leftTime + span) break
                    val x1 = xAt(ds)
                    val x2 = xAt(de)
                    val ny = yAt((rn.midi + transpose).toDouble())
                    drawRoundRect(
                        color = Color(0x28A898FF),
                        topLeft = Offset(x1, ny - refBarH / 2f),
                        size = Size(max(2.5f, x2 - x1), refBarH),
                        cornerRadius = CornerRadius(2.dp.toPx(), 2.dp.toPx())
                    )
                    drawRoundRect(
                        color = VtColors.Lavender,
                        topLeft = Offset(x1, ny - refBarH / 2f),
                        size = Size(max(2.5f, x2 - x1), refBarH),
                        cornerRadius = CornerRadius(2.dp.toPx(), 2.dp.toPx()),
                        style = Stroke(width = 1.2.dp.toPx(), pathEffect = refDashEffect)
                    )
                }
            }

            // Reference note bars
            val barH = min(11.dp.toPx(), max(4.dp.toPx(), spacing * 0.72f))
            var ni = map.firstVisibleNote(leftTime)
            while (ni < map.notes.size) {
                val n = map.notes[ni++]
                if (n.start > leftTime + span) break
                val x1 = xAt(n.start)
                val x2 = xAt(n.end)
                val ny = yAt((n.midi + transpose).toDouble())
                drawRoundRect(
                    color = VtColors.NoteBar,
                    topLeft = Offset(x1, ny - barH / 2f),
                    size = Size(max(2f, x2 - x1), barH),
                    cornerRadius = CornerRadius(2.dp.toPx(), 2.dp.toPx())
                )
            }

            // Batched smooth vocal contour paths (reused Path & Stroke objects for zero-GC 120Hz)
            val firstIdx = max(0, floor(leftTime / PitchMap.STEP).toInt() - 1)
            val endIdx = min(map.pitches.size, ceil((leftTime + span) / PitchMap.STEP).toInt() + 1)
            val invRange = 1f / (high - low)

            tracePath.reset()
            var segPts = 0
            var curColorIdx = -1
            var prevPitch = 0f
            var lastX = 0f
            var lastY = 0f

            fun flushTrace() {
                if (segPts == 1) drawCircle(traceColors[curColorIdx], radius = 1.6.dp.toPx(), center = Offset(lastX, lastY))
                else if (segPts >= 2) drawPath(tracePath, traceColors[curColorIdx], style = traceStroke)
                tracePath.reset()
                segPts = 0
            }

            for (i in firstIdx until endIdx) {
                val raw = map.pitches[i]
                if (raw.isNaN()) {
                    if (segPts > 0) flushTrace()
                    continue
                }
                val cur = raw + transpose
                val norm = (cur - low) * invRange
                val colIdx = when {
                    norm > 0.72f -> 2
                    norm > 0.36f -> 1
                    else -> 0
                }
                val px = xAt(i * PitchMap.STEP)
                val py = yAt(cur.toDouble())
                if (segPts > 0 && (abs(cur - prevPitch) >= 1.5f || colIdx != curColorIdx)) {
                    if (abs(cur - prevPitch) < 1.5f) {
                        tracePath.lineTo(px, py)
                        segPts++
                    }
                    flushTrace()
                }
                if (segPts == 0) tracePath.moveTo(px, py) else tracePath.lineTo(px, py)
                curColorIdx = colIdx
                segPts++
                prevPitch = cur
                lastX = px
                lastY = py
            }
            if (segPts > 0) flushTrace()

            // Batched real-time user sung pitch curve
            if (session != null) {
                val uPitches = session.userPitches
                val uEnd = min(uPitches.size, endIdx)
                userPath.reset()
                var uPts = 0
                var uCol = -1
                var uPrev = 0f
                var uLastX = 0f
                var uLastY = 0f

                fun flushUser() {
                    if (uPts == 1) drawCircle(userColors[uCol], radius = 1.8.dp.toPx(), center = Offset(uLastX, uLastY))
                    else if (uPts >= 2) drawPath(userPath, userColors[uCol], style = userStroke)
                    userPath.reset()
                    uPts = 0
                }

                for (i in firstIdx until uEnd) {
                    val u = uPitches[i]
                    if (u.isNaN()) {
                        if (uPts > 0) flushUser()
                        continue
                    }
                    val rp = if (i < map.pitches.size && !map.pitches[i].isNaN()) map.pitches[i] + transpose else Float.NaN
                    val c = when {
                        rp.isNaN() -> 2
                        abs(u - rp) <= 0.5f -> 0
                        else -> 1
                    }
                    val px = xAt(i * PitchMap.STEP)
                    val py = yAt(u.toDouble())
                    if (uPts > 0 && (abs(u - uPrev) >= 2.0f || c != uCol)) {
                        if (abs(u - uPrev) < 2.0f) {
                            userPath.lineTo(px, py)
                            uPts++
                        }
                        flushUser()
                    }
                    if (uPts == 0) userPath.moveTo(px, py) else userPath.lineTo(px, py)
                    uCol = c
                    uPts++
                    uPrev = u
                    uLastX = px
                    uLastY = py
                }
                if (uPts > 0) flushUser()
            }
            // In-chart syllable lyric pills positioned right above vocal pitch notes (cached widths)
            if (showNoteLyrics && lyrics != null && lyrics.hasSyllables) {
                val pillPadX = 3.5.dp.toPx()
                val pillH = 14.5.dp.toPx()
                var prevRight = Float.NEGATIVE_INFINITY
                var prevTop = Float.NEGATIVE_INFINITY
                var si = lyrics.firstVisibleSyllable(leftTime)
                while (si < lyrics.syllables.size) {
                    val curSi = si
                    val sy = lyrics.syllables[si++]
                    if (sy.start > leftTime + span) break
                    if (sy.text.isBlank()) continue
                    val sx = xAt(sy.start)
                    val ex = xAt(sy.end)
                    val rawMidi = if (!sy.pitchMidi.isNaN()) sy.pitchMidi else map.at((sy.start + sy.end) * 0.5)
                    val anchorY = if (!rawMidi.isNaN()) {
                        yAt((rawMidi + transpose).toDouble()) - 14.dp.toPx()
                    } else {
                        plotTop + 18.dp.toPx()
                    }
                    val active = seconds >= sy.start && seconds < sy.end
                    val sung = seconds >= sy.end
                    val txtPaint = when {
                        active -> noteLyricActivePaint
                        sung -> noteLyricSungPaint
                        else -> noteLyricIdlePaint
                    }
                    val tw = when {
                        active && curSi < syllableActiveWidths.size -> syllableActiveWidths[curSi]
                        curSi < syllableIdleWidths.size -> syllableIdleWidths[curSi]
                        else -> txtPaint.measureText(sy.text)
                    }
                    val pw = tw + pillPadX * 2f
                    var py = anchorY.coerceIn(plotTop + 2.dp.toPx(), plotBottom - pillH - 2.dp.toPx())
                    if (sx < prevRight + 2.dp.toPx() && abs(py - prevTop) < pillH + 1.dp.toPx()) {
                        val altUp = py - pillH - 2.dp.toPx()
                        val altDown = py + pillH + 2.dp.toPx()
                        py = if (altUp >= plotTop + 2.dp.toPx()) altUp else min(plotBottom - pillH - 2.dp.toPx(), altDown)
                    }
                    val pillBg = if (active) Color(0xDF102A26) else Color(0xC80D161E)
                    val pillBorder = when {
                        active -> VtColors.Mint
                        sung -> Color(0x88FFCA7A)
                        else -> Color(0x66405A6C)
                    }
                    drawRoundRect(
                        color = pillBg,
                        topLeft = Offset(sx, py),
                        size = Size(pw, pillH),
                        cornerRadius = CornerRadius(3.5.dp.toPx(), 3.5.dp.toPx())
                    )
                    drawRoundRect(
                        color = pillBorder,
                        topLeft = Offset(sx, py),
                        size = Size(pw, pillH),
                        cornerRadius = CornerRadius(3.5.dp.toPx(), 3.5.dp.toPx()),
                        style = Stroke(width = if (active) 1.2.dp.toPx() else 0.7.dp.toPx())
                    )
                    drawContext.canvas.nativeCanvas.drawText(
                        sy.text,
                        sx + pillPadX,
                        py + pillH * 0.75f,
                        txtPaint
                    )
                    if (sy.melisma && ex > sx + pw + 6.dp.toPx()) {
                        val ly = py + pillH * 0.5f
                        drawLine(
                            color = if (active) Color(0xCC74DFCA) else Color(0x80FFCA7A),
                            start = Offset(sx + pw + 2.dp.toPx(), ly),
                            end = Offset(ex - 2.dp.toPx(), ly),
                            strokeWidth = 1.1.dp.toPx()
                        )
                    }
                    prevRight = sx + pw
                    prevTop = py
                }
            }
        }

        // Playhead line + reference dot + live mic dot
        val cursorX = xAt(seconds).coerceIn(plotLeft, plotRight)
        val cursorTop = if (hasChordTrack || hasRefChords || hasStrums) ribbonTop else plotTop - 2.dp.toPx()
        drawLine(VtColors.Mint, Offset(cursorX, cursorTop), Offset(cursorX, plotBottom), strokeWidth = 1.5.dp.toPx())
        triPath.reset()
        triPath.moveTo(cursorX - 4.5.dp.toPx(), cursorTop - 4.dp.toPx())
        triPath.lineTo(cursorX + 4.5.dp.toPx(), cursorTop - 4.dp.toPx())
        triPath.lineTo(cursorX, cursorTop + 3.dp.toPx())
        triPath.close()
        drawPath(triPath, VtColors.Mint)
        if (!refPitch.isNaN()) {
            val ry = yAt(refPitch.toDouble()).coerceIn(plotTop, plotBottom)
            drawCircle(VtColors.Mint, radius = 3.8.dp.toPx(), center = Offset(cursorX, ry))
        }
        if (micActive && !liveUserMidi.isNaN()) {
            val uy = yAt(liveUserMidi.toDouble()).coerceIn(plotTop, plotBottom)
            val accurate = !refPitch.isNaN() && abs(liveUserMidi - refPitch) <= 0.5f
            drawCircle(if (accurate) VtColors.Mint else VtColors.Coral, radius = 4.8.dp.toPx(), center = Offset(cursorX, uy))
        }

        // Live 6-String Guitar Chord Fingering Card (portrait overlay only; landscape uses dedicated side card)
        if (!compactMode && showFretboard && chords != null && chords.segments.isNotEmpty() && plotW >= 180.dp.toPx() && plotH >= 150.dp.toPx()) {
            drawFretboardCard(
                chords = chords,
                seconds = seconds,
                transpose = transpose,
                capo = guitarCapo,
                plotRight = plotRight,
                plotBottom = plotBottom,
                titlePaint = cardTitlePaint,
                subPaint = cardSubPaint,
                fretNumPaint = fretNumPaint
            )
        }
    }
}

@Composable
fun GuitarFretboardSideCard(
    chords: ChordMap,
    rhythm: RhythmMap?,
    secondsProvider: () -> Double,
    transpose: Int,
    capo: Int,
    modifier: Modifier = Modifier
) {
    // Only recomposes when the displayed chord segment index changes, never on every 120 Hz frame.
    val currentSecondsProvider by rememberUpdatedState(secondsProvider)
    val chordKey by remember(chords) {
        derivedStateOf {
            val sec = currentSecondsProvider()
            val cur = chords.at(sec)
            val previewNext = (cur == null || cur.isRest)
            val target = if (previewNext) chords.nextAfter(sec) else cur
            val idx = if (target == null) -1 else chords.segments.indexOf(target)
            Triple(idx, previewNext, target)
        }
    }
    val previewNext = chordKey.second
    val target = chordKey.third
    val nextSeg = if (target == null || previewNext) null else chords.nextAfter(target.end)

    val chordTitle = if (target != null && !target.isRest) {
        ChordMap.formatChord(target.root, target.quality, transpose, capo)
    } else "N.C."
    val nextTitle = if (nextSeg != null && !nextSeg.isRest && target != null &&
        (nextSeg.root != target.root || nextSeg.quality != target.quality)
    ) {
        "→ ${ChordMap.formatChord(nextSeg.root, nextSeg.quality, transpose, capo)}"
    } else ""

    val density = LocalDensity.current
    val fretNumPaint = remember(density) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = VtColors.Muted.toArgb()
            textSize = with(density) { 9.5.dp.toPx() }
            typeface = Typeface.DEFAULT_BOLD
        }
    }

    Surface(
        shape = RoundedCornerShape(9.dp),
        color = VtColors.Surface,
        border = BorderStroke(1.dp, if (previewNext || target == null) VtColors.Border else Color(0x88FFCA7A)),
        modifier = modifier
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 8.dp, vertical = 6.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = if (previewNext && target != null) "准备 $chordTitle" else chordTitle,
                    color = if (previewNext) VtColors.Muted else VtColors.Gold,
                    fontWeight = FontWeight.ExtraBold,
                    fontSize = 15.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (nextTitle.isNotEmpty()) {
                    Text(
                        text = nextTitle,
                        color = VtColors.Mint,
                        fontWeight = FontWeight.Bold,
                        fontSize = 10.sp,
                        maxLines = 1
                    )
                }
            }

            if (target != null && !target.isRest) {
                val playedRoot = (((target.root + transpose - capo) % 12) + 12) % 12
                val voicing = GuitarChordLibrary.getVoicing(playedRoot, target.quality)
                Canvas(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .padding(top = 10.dp, bottom = 4.dp)
                ) {
                    val gx = 16.dp.toPx()
                    val gw = (size.width - gx - 6.dp.toPx()).coerceAtLeast(36f)
                    val gy = 8.dp.toPx()
                    val gh = (size.height - gy - 4.dp.toPx()).coerceAtLeast(36f)
                    val strStep = gw / 5f
                    val fretStep = gh / 4f

                    if (voicing.baseFret > 1) {
                        drawContext.canvas.nativeCanvas.drawText("${voicing.baseFret}fr", 0f, gy + 11.dp.toPx(), fretNumPaint)
                    }
                    drawLine(
                        color = VtColors.Ink,
                        start = Offset(gx, gy),
                        end = Offset(gx + gw, gy),
                        strokeWidth = if (voicing.baseFret == 1) 2.4.dp.toPx() else 1.dp.toPx()
                    )
                    for (fr in 1..4) {
                        val fy = gy + fr * fretStep
                        drawLine(Color(0xFF405A6C), Offset(gx, fy), Offset(gx + gw, fy), strokeWidth = 1f)
                    }
                    for (s in 0 until 6) {
                        val sx = gx + s * strStep
                        drawLine(Color(0x88A7B9C1), Offset(sx, gy), Offset(sx, gy + gh), strokeWidth = (1.5f - s * 0.12f).dp.toPx())
                    }
                    val iy = gy - 6.dp.toPx()
                    val oR = 2.6.dp.toPx()
                    val xR = 2.4.dp.toPx()
                    for (s in 0 until 6) {
                        val sx = gx + s * strStep
                        val f = voicing.frets[s]
                        if (f == 0) {
                            drawCircle(VtColors.Mint, radius = oR, center = Offset(sx, iy), style = Stroke(width = 1.3.dp.toPx()))
                        } else if (f < 0) {
                            drawLine(VtColors.Coral, Offset(sx - xR, iy - xR), Offset(sx + xR, iy + xR), strokeWidth = 1.3.dp.toPx())
                            drawLine(VtColors.Coral, Offset(sx + xR, iy - xR), Offset(sx - xR, iy + xR), strokeWidth = 1.3.dp.toPx())
                        }
                    }
                    val dotCol = if (previewNext) VtColors.Muted else VtColors.Gold
                    if (voicing.barreFret > 0) {
                        val rel = voicing.barreFret - voicing.baseFret + 1
                        if (rel in 1..4) {
                            val by = gy + (rel - 0.5f) * fretStep
                            val bx1 = gx + voicing.barreFromString * strStep - 3.5.dp.toPx()
                            val bx2 = gx + voicing.barreToString * strStep + 3.5.dp.toPx()
                            val bh = 7.dp.toPx()
                            drawRoundRect(dotCol, Offset(bx1, by - bh / 2f), Size(bx2 - bx1, bh), CornerRadius(bh / 2f, bh / 2f))
                        }
                    }
                    val dotR = 4.dp.toPx()
                    for (s in 0 until 6) {
                        val f = voicing.frets[s]
                        if (f <= 0) continue
                        if (voicing.barreFret > 0 && f == voicing.barreFret && s in voicing.barreFromString..voicing.barreToString) continue
                        val rel = f - voicing.baseFret + 1
                        if (rel !in 1..4) continue
                        val sx = gx + s * strStep
                        val sy = gy + (rel - 0.5f) * fretStep
                        drawCircle(dotCol, radius = dotR, center = Offset(sx, sy))
                        drawCircle(VtColors.Page, radius = dotR, center = Offset(sx, sy), style = Stroke(width = 0.8.dp.toPx()))
                    }
                }
            } else {
                Spacer(Modifier.weight(1f))
            }

            val meta = buildString {
                append(chords.keySummary(transpose)).append("调")
                if (capo > 0) append(" · C$capo")
                if (rhythm != null && rhythm.bpm > 0.0) append(" · ${rhythm.bpm.roundToInt()}BPM")
            }
            Text(
                text = meta,
                color = VtColors.Muted,
                fontSize = 9.5.sp,
                fontFamily = FontFamily.Monospace,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

private fun DrawScope.drawFretboardCard(
    chords: ChordMap,
    seconds: Double,
    transpose: Int,
    capo: Int,
    plotRight: Float,
    plotBottom: Float,
    titlePaint: Paint,
    subPaint: Paint,
    fretNumPaint: Paint
) {
    val cur: ChordSegment? = chords.at(seconds)
    val previewNext = (cur == null || cur.isRest)
    val target = if (previewNext) chords.nextAfter(seconds) else cur
    if (target == null || target.isRest) return

    val nextSeg = if (previewNext) null else chords.nextAfter(target.end)
    val playedRoot = (((target.root + transpose - capo) % 12) + 12) % 12
    val chordTitle = ChordMap.formatChord(target.root, target.quality, transpose, capo)
    val voicing = GuitarChordLibrary.getVoicing(playedRoot, target.quality)

    val cw = 104.dp.toPx()
    val ch = 116.dp.toPx()
    val cx = plotRight - cw - 8.dp.toPx()
    val cy = plotBottom - ch - 6.dp.toPx()

    val r = 8.dp.toPx()
    drawRoundRect(Color(0xE00E1822), Offset(cx, cy), Size(cw, ch), CornerRadius(r, r))
    drawRoundRect(
        color = if (previewNext) VtColors.Border else Color(0x90FFCA7A),
        topLeft = Offset(cx, cy),
        size = Size(cw, ch),
        cornerRadius = CornerRadius(r, r),
        style = Stroke(width = 1.dp.toPx())
    )

    drawContext.canvas.nativeCanvas.drawText(
        if (previewNext) "准备 $chordTitle" else chordTitle,
        cx + 8.dp.toPx(),
        cy + 18.dp.toPx(),
        titlePaint
    )

    val subInfo = when {
        nextSeg != null && !nextSeg.isRest && (nextSeg.root != target.root || nextSeg.quality != target.quality) ->
            "→ ${ChordMap.formatChord(nextSeg.root, nextSeg.quality, transpose, capo)}"
        capo > 0 -> "Capo $capo"
        else -> ""
    }
    if (subInfo.isNotEmpty()) {
        drawContext.canvas.nativeCanvas.drawText(subInfo, cx + cw - 7.dp.toPx(), cy + 17.dp.toPx(), subPaint)
    }

    val gx = cx + 19.dp.toPx()
    val gy = cy + 36.dp.toPx()
    val gw = 70.dp.toPx()
    val gh = 66.dp.toPx()
    val strStep = gw / 5f
    val fretStep = gh / 4f

    if (voicing.baseFret > 1) {
        drawContext.canvas.nativeCanvas.drawText("${voicing.baseFret}fr", cx + 3.dp.toPx(), gy + 10.dp.toPx(), fretNumPaint)
    }

    drawLine(
        color = VtColors.Ink,
        start = Offset(gx, gy),
        end = Offset(gx + gw, gy),
        strokeWidth = if (voicing.baseFret == 1) 2.4.dp.toPx() else 1.dp.toPx()
    )
    for (fr in 1..4) {
        val fy = gy + fr * fretStep
        drawLine(Color(0xFF405A6C), Offset(gx, fy), Offset(gx + gw, fy), strokeWidth = 1f)
    }
    for (s in 0 until 6) {
        val sx = gx + s * strStep
        drawLine(Color(0x88A7B9C1), Offset(sx, gy), Offset(sx, gy + gh), strokeWidth = (1.5f - s * 0.12f).dp.toPx())
    }

    // Open (o) & Muted (x) above nut
    val iy = gy - 7.dp.toPx()
    val oR = 2.6.dp.toPx()
    val xR = 2.4.dp.toPx()
    for (s in 0 until 6) {
        val sx = gx + s * strStep
        val f = voicing.frets[s]
        if (f == 0) {
            drawCircle(VtColors.Mint, radius = oR, center = Offset(sx, iy), style = Stroke(width = 1.3.dp.toPx()))
        } else if (f < 0) {
            drawLine(VtColors.Coral, Offset(sx - xR, iy - xR), Offset(sx + xR, iy + xR), strokeWidth = 1.3.dp.toPx())
            drawLine(VtColors.Coral, Offset(sx + xR, iy - xR), Offset(sx - xR, iy + xR), strokeWidth = 1.3.dp.toPx())
        }
    }

    val dotCol = if (previewNext) VtColors.Muted else VtColors.Gold
    if (voicing.barreFret > 0) {
        val rel = voicing.barreFret - voicing.baseFret + 1
        if (rel in 1..4) {
            val by = gy + (rel - 0.5f) * fretStep
            val bx1 = gx + voicing.barreFromString * strStep - 3.5.dp.toPx()
            val bx2 = gx + voicing.barreToString * strStep + 3.5.dp.toPx()
            val bh = 7.dp.toPx()
            drawRoundRect(dotCol, Offset(bx1, by - bh / 2f), Size(bx2 - bx1, bh), CornerRadius(bh / 2f, bh / 2f))
        }
    }

    val dotR = 3.8.dp.toPx()
    for (s in 0 until 6) {
        val f = voicing.frets[s]
        if (f <= 0) continue
        if (voicing.barreFret > 0 && f == voicing.barreFret && s in voicing.barreFromString..voicing.barreToString) continue
        val rel = f - voicing.baseFret + 1
        if (rel !in 1..4) continue
        val sx = gx + s * strStep
        val sy = gy + (rel - 0.5f) * fretStep
        drawCircle(dotCol, radius = dotR, center = Offset(sx, sy))
        drawCircle(VtColors.Page, radius = dotR, center = Offset(sx, sy), style = Stroke(width = 0.8.dp.toPx()))
    }
}

private fun DrawScope.drawLoopLine(
    x: Float,
    plotTop: Float,
    plotBottom: Float,
    label: String,
    tagPaint: Paint,
    dashEffect: PathEffect
) {
    drawLine(
        color = VtColors.Mint,
        start = Offset(x, plotTop),
        end = Offset(x, plotBottom),
        strokeWidth = 1.3.dp.toPx(),
        pathEffect = dashEffect
    )
    val box = 14.dp.toPx()
    drawRect(VtColors.Mint, Offset(x - box / 2f, plotTop + 2.dp.toPx()), Size(box, box))
    drawContext.canvas.nativeCanvas.drawText(label, x, plotTop + 12.5.dp.toPx(), tagPaint)
}

@Composable
fun ActivitySeekBar(
    map: PitchMap?,
    secondsProvider: () -> Double,
    loopStart: Double?,
    loopEnd: Double?,
    onSeek: (Double) -> Unit,
    modifier: Modifier = Modifier
) {
    val buckets = remember(map) {
        val arr = FloatArray(320)
        if (map != null && map.pitches.isNotEmpty()) {
            val span = max(1, map.high - map.low)
            for (i in map.pitches.indices) {
                val p = map.pitches[i]
                if (p.isNaN()) continue
                val b = ((i.toLong() * arr.size) / map.pitches.size).toInt().coerceIn(0, arr.lastIndex)
                val v = (0.20f + 0.80f * (p - map.low) / span).coerceIn(0.15f, 1f)
                if (v > arr[b]) arr[b] = v
            }
        }
        arr
    }

    val duration = map?.duration ?: 0.0

    Canvas(
        modifier = modifier
            .pointerInput(duration) {
                detectTapGestures { offset ->
                    if (duration <= 0.0) return@detectTapGestures
                    val m = 10.dp.toPx()
                    val w = (size.width - 2 * m).coerceAtLeast(1f)
                    val frac = ((offset.x - m) / w).coerceIn(0f, 1f)
                    onSeek(duration * frac)
                }
            }
            .pointerInput(duration) {
                detectHorizontalDragGestures { change, _ ->
                    if (duration <= 0.0) return@detectHorizontalDragGestures
                    change.consume()
                    val m = 10.dp.toPx()
                    val w = (size.width - 2 * m).coerceAtLeast(1f)
                    val frac = ((change.position.x - m) / w).coerceIn(0f, 1f)
                    onSeek(duration * frac)
                }
            }
    ) {
        val seconds = secondsProvider()
        val m = 10.dp.toPx()
        val w = (size.width - 2 * m).coerceAtLeast(1f)
        val cy = size.height * 0.54f
        val playX = m + (if (duration <= 0.0) 0f else (seconds / duration).toFloat().coerceIn(0f, 1f)) * w

        if (duration > 0.0 && loopStart != null) {
            val ax = m + (loopStart / duration).toFloat().coerceIn(0f, 1f) * w
            if (loopEnd != null && loopEnd > loopStart) {
                val bx = m + (loopEnd / duration).toFloat().coerceIn(0f, 1f) * w
                drawRect(Color(0x3274DFCA), Offset(ax, 2.dp.toPx()), Size(bx - ax, size.height - 4.dp.toPx()))
                drawLine(VtColors.Gold, Offset(bx, 2.dp.toPx()), Offset(bx, size.height - 2.dp.toPx()), strokeWidth = 2.dp.toPx())
            }
            drawLine(VtColors.Gold, Offset(ax, 2.dp.toPx()), Offset(ax, size.height - 2.dp.toPx()), strokeWidth = 2.dp.toPx())
        }

        drawLine(VtColors.Border, Offset(m, cy), Offset(m + w, cy), strokeWidth = 2.dp.toPx(), cap = StrokeCap.Round)
        if (duration <= 0.0) return@Canvas
        drawLine(VtColors.Mint, Offset(m, cy), Offset(playX, cy), strokeWidth = 2.dp.toPx(), cap = StrokeCap.Round)

        val stride = max(1, ceil((3.dp.toPx() * buckets.size) / w).toInt())
        var i = 0
        while (i < buckets.size) {
            val bar = buckets[i] * size.height * 0.36f
            if (bar > 0.5f) {
                val x = m + i * w / buckets.size
                drawLine(
                    color = if (x <= playX) VtColors.Mint else VtColors.Border,
                    start = Offset(x, cy - bar),
                    end = Offset(x, cy + bar * 0.55f),
                    strokeWidth = 1.6.dp.toPx()
                )
            }
            i += stride
        }
        drawCircle(VtColors.Mint, radius = 5.5.dp.toPx(), center = Offset(playX, cy))
    }
}

@Composable
fun LiveCentGaugeBar(
    liveUserMidiProvider: () -> Float,
    scaleGuide: ScaleGuide,
    scaleRoot: Int,
    modifier: Modifier = Modifier,
    liveDualMode: Boolean = false,
    liveDualOctaveEquiv: Boolean = false,
    liveRefMidiProvider: () -> Float = { Float.NaN }
) {
    val density = LocalDensity.current
    val diamondPath = remember { Path() }
    val diamondStroke = remember(density) { Stroke(width = with(density) { 1.4.dp.toPx() }) }
    val ringStroke = remember(density) { Stroke(width = with(density) { 1.dp.toPx() }) }
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        if (w < 20f || h < 8f) return@Canvas
        val midi = liveUserMidiProvider()
        val refMidi = if (liveDualMode) liveRefMidiProvider() else Float.NaN
        val r = h * 0.45f
        val midX = w * 0.5f
        val midY = h * 0.5f
        val bothVoiced = liveDualMode && !midi.isNaN() && !refMidi.isNaN()

        drawRoundRect(
            color = Color(0xCC0E1822),
            cornerRadius = CornerRadius(r, r)
        )
        // +-25c (or +-35c dual) Mint in-tune zone
        val okHalf = w * (if (bothVoiced) 0.35f else 0.25f)
        drawRect(
            color = Color(0x2E74DFCA),
            topLeft = Offset(midX - okHalf, 1.dp.toPx()),
            size = Size(okHalf * 2f, (h - 2.dp.toPx()).coerceAtLeast(1f))
        )
        drawRoundRect(
            color = Color(0xFF3E5A6C),
            cornerRadius = CornerRadius(r, r),
            style = Stroke(width = 1.dp.toPx())
        )
        // Center 0c tick
        drawLine(
            color = VtColors.Ink.copy(alpha = 0.65f),
            start = Offset(midX, 0f),
            end = Offset(midX, h),
            strokeWidth = 1.2.dp.toPx()
        )

        fun drawGaugeDiamond(cx: Float) {
            val dr = (h * 0.38f).coerceAtLeast(3.dp.toPx())
            diamondPath.reset()
            diamondPath.moveTo(cx, midY - dr)
            diamondPath.lineTo(cx + dr, midY)
            diamondPath.lineTo(cx, midY + dr)
            diamondPath.lineTo(cx - dr, midY)
            diamondPath.close()
            drawPath(diamondPath, Color(0x66FFCA7A))
            drawPath(diamondPath, VtColors.Gold, style = diamondStroke)
        }

        if (bothVoiced) {
            drawGaugeDiamond(midX)
            val diffCents = PitchSession.pitchDeltaCents(midi, refMidi, liveDualOctaveEquiv)
            val dotCol = if (abs(diffCents) <= PitchSession.IN_TUNE_CENTS) VtColors.Mint else VtColors.Coral
            val frac = (diffCents.coerceIn(-50.0, 50.0) / 50.0).toFloat()
            val dotX = midX + frac * (w * 0.5f - h * 0.45f)
            val dotR = (h * 0.36f).coerceAtLeast(3.dp.toPx())
            drawCircle(color = dotCol, radius = dotR, center = Offset(dotX, midY))
            drawCircle(color = Color(0xE0F0F6F8), radius = dotR, center = Offset(dotX, midY), style = ringStroke)
        } else {
            if (liveDualMode && !refMidi.isNaN()) {
                val rEv = scaleGuide.evaluatePitch(refMidi, scaleRoot)
                val rFrac = (rEv.cents.coerceIn(-50.0, 50.0) / 50.0).toFloat()
                drawGaugeDiamond(midX + rFrac * (w * 0.5f - h * 0.45f))
            }
            if (!midi.isNaN()) {
                val ev = scaleGuide.evaluatePitch(midi, scaleRoot)
                val ac = abs(ev.cents)
                val dotCol = if (liveDualMode) {
                    when {
                        !ev.inScale || ac > 40.0 -> VtColors.Coral
                        ac <= 25.0 -> VtColors.Mint
                        else -> VtColors.Sky
                    }
                } else {
                    when {
                        !ev.inScale || ac > 40.0 -> VtColors.Coral
                        ac > 25.0 -> VtColors.Gold
                        else -> VtColors.Mint
                    }
                }
                val frac = (ev.cents.coerceIn(-50.0, 50.0) / 50.0).toFloat()
                val dotX = midX + frac * (w * 0.5f - h * 0.45f)
                val dotR = (h * 0.36f).coerceAtLeast(3.dp.toPx())
                drawCircle(color = dotCol, radius = dotR, center = Offset(dotX, midY))
                if (liveDualMode) {
                    drawCircle(color = Color(0xE0F0F6F8), radius = dotR, center = Offset(dotX, midY), style = ringStroke)
                }
            }
        }
    }
}
