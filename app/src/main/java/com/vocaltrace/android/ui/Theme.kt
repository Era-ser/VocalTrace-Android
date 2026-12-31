package com.vocaltrace.android.ui

import androidx.compose.ui.graphics.Color
import kotlin.math.floor
import kotlin.math.max

object VtColors {
    val Page = Color(0xFF0F1822)
    val Surface = Color(0xFF162431)
    val SurfaceTop = Color(0xFF182F41)
    val SurfaceBottom = Color(0xFF152434)
    val Border = Color(0xFF314451)
    val Ink = Color(0xFFF0F1E7)
    val Muted = Color(0xFFA7B9C1)
    val Gold = Color(0xFFFFCA7A)
    val Mint = Color(0xFF74DFCA)
    val MintBg = Color(0xFF2B4F4F)
    val Coral = Color(0xFFFF707A)
    val Sky = Color(0xFF74C0FF)
    val Lavender = Color(0xFFA898FF)
    val NoteBar = Color(0x525598AC)
    val TraceLow = Color(0xFFFFE8B3)
    val TraceMid = Color(0xFFFFCA7A)
    val TraceHigh = Color(0xFFFF9B70)
    val GridMinor = Color(0xFF243949)
    val GridMajor = Color(0xFF3A5668)
    val BlackRow = Color(0x1A0A121A)
    val WhiteKey = Color(0xFF304658)
    val BlackKey = Color(0xFF121E2A)
    val KeyBorder = Color(0xFF1E2E3C)
}

val KEY_NAMES = arrayOf("C", "C♯", "D", "D♯", "E", "F", "F♯", "G", "G♯", "A", "A♯", "B")

fun formatTime(seconds: Double, fraction: Boolean = true): String {
    val tenths = floor(max(0.0, seconds) * 10.0 + 1e-6).toLong()
    val m = tenths / 600
    val s = (tenths / 10) % 60
    return if (fraction) String.format("%02d:%02d.%d", m, s, tenths % 10)
    else String.format("%02d:%02d", m, s)
}
