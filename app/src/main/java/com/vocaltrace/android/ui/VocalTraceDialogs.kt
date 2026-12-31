package com.vocaltrace.android.ui

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.vocaltrace.android.engine.ChordMap
import com.vocaltrace.android.engine.ChordQuality
import com.vocaltrace.android.engine.PitchMap
import com.vocaltrace.android.engine.SongMetadata
import kotlin.math.max

@Composable
fun SearchReferenceDialog(
    metadata: SongMetadata,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val sites = remember(metadata) { SongMetadata.buildSearchSites(metadata) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = VtColors.Surface,
        title = { Text("在线搜索标准原谱", color = VtColors.Ink, fontWeight = FontWeight.Bold, fontSize = 16.sp) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 380.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = "识别曲目：${metadata.displayLabel.ifBlank { metadata.query }}",
                    color = VtColors.Mint,
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = "点击下方网站在浏览器搜索标准人声/吉他谱，下载 .mid / .mxl 或复制和弦文本后在「对照 ▾」导入。",
                    color = VtColors.Muted,
                    fontSize = 11.5.sp
                )
                sites.forEach { site ->
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = VtColors.Page,
                        border = BorderStroke(1.dp, VtColors.Border),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                try {
                                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(site.url)))
                                } catch (_: Exception) {
                                }
                            }
                    ) {
                        Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp)) {
                            Text(site.name, color = VtColors.Gold, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                            Text(site.description, color = VtColors.Muted, fontSize = 11.sp)
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("关闭", color = VtColors.Ink) }
        }
    )
}

@Composable
fun PasteReferenceDialog(
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit
) {
    var text by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = VtColors.Surface,
        title = { Text("粘贴和弦谱 / ChordPro", color = VtColors.Ink, fontWeight = FontWeight.Bold, fontSize = 16.sp) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "支持 ChordPro（如 [Am]突然的 [D]吻）、两行式（和弦在歌词上方）以及 .lab / 声迹时间戳格式；若已加载 LRC 歌词会自动按句对齐。",
                    color = VtColors.Muted,
                    fontSize = 11.5.sp
                )
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    placeholder = { Text("粘贴文本和弦谱…", color = VtColors.Muted, fontSize = 12.sp) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(190.dp),
                    textStyle = androidx.compose.ui.text.TextStyle(
                        color = VtColors.Ink,
                        fontSize = 12.sp,
                        fontFamily = FontFamily.Monospace
                    )
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = text.isNotBlank(),
                onClick = { onConfirm(text); onDismiss() }
            ) {
                Text("解析并导入", color = VtColors.Gold, fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消", color = VtColors.Muted) }
        }
    )
}

@Composable
fun ReferenceOffsetDialog(
    currentOffset: Double,
    onAdjust: (Double) -> Unit,
    onAutoAlign: () -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = VtColors.Surface,
        title = { Text("对照谱时间偏移微调", color = VtColors.Ink, fontWeight = FontWeight.Bold, fontSize = 16.sp) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    text = String.format("当前偏移：%+.2f 秒", currentOffset),
                    color = VtColors.Lavender,
                    fontWeight = FontWeight.Bold,
                    fontSize = 16.sp,
                    fontFamily = FontFamily.Monospace
                )
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    DialogMiniBtn("-2.0s") { onAdjust(currentOffset - 2.0) }
                    DialogMiniBtn("-0.5s") { onAdjust(currentOffset - 0.5) }
                    DialogMiniBtn("-0.1s") { onAdjust(currentOffset - 0.1) }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    DialogMiniBtn("+0.1s") { onAdjust(currentOffset + 0.1) }
                    DialogMiniBtn("+0.5s") { onAdjust(currentOffset + 0.5) }
                    DialogMiniBtn("+2.0s") { onAdjust(currentOffset + 2.0) }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    DialogMiniBtn("归零 (0s)") { onAdjust(0.0) }
                    DialogMiniBtn("自动对齐", highlight = true) { onAutoAlign() }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("完成", color = VtColors.Mint, fontWeight = FontWeight.Bold) }
        }
    )
}

@Composable
fun ReferenceMetricsDialog(
    summary: String,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = VtColors.Surface,
        title = { Text("AI 与标准对照谱比对统计", color = VtColors.Ink, fontWeight = FontWeight.Bold, fontSize = 16.sp) },
        text = {
            Text(summary, color = VtColors.Ink, fontSize = 13.sp, lineHeight = 20.sp)
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("知道了", color = VtColors.Mint, fontWeight = FontWeight.Bold) }
        }
    )
}

@Composable
fun MidiTrackPickerDialog(
    pending: PendingMidiImport,
    onConfirm: (melodyTrack: Int, chordTrack: Int, autoAlign: Boolean) -> Unit,
    onDismiss: () -> Unit
) {
    var melIdx by remember(pending) { mutableIntStateOf(pending.suggestedMelodyTrack) }
    var chIdx by remember(pending) { mutableIntStateOf(pending.suggestedChordTrack) }
    var autoAlign by remember(pending) { mutableStateOf(true) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = VtColors.Surface,
        title = { Text("选择 MIDI 对照轨道", color = VtColors.Ink, fontWeight = FontWeight.Bold, fontSize = 16.sp) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 390.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text("文件：${pending.fileName}", color = VtColors.Mint, fontSize = 12.sp)
                Text("人声旋律轨（单选）：", color = VtColors.Gold, fontWeight = FontWeight.Bold, fontSize = 12.sp)
                TrackOptionRow("不使用人声轨", melIdx == -1) { melIdx = -1 }
                pending.tracks.forEach { t ->
                    TrackOptionRow(t.displayText, melIdx == t.trackIndex) { melIdx = t.trackIndex }
                }
                HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                Text("吉他 / 伴奏和弦轨（单选）：", color = VtColors.Lavender, fontWeight = FontWeight.Bold, fontSize = 12.sp)
                TrackOptionRow("不使用和弦轨", chIdx == -1) { chIdx = -1 }
                pending.tracks.forEach { t ->
                    TrackOptionRow(t.displayText, chIdx == t.trackIndex) { chIdx = t.trackIndex }
                }
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 4.dp)) {
                    Checkbox(checked = autoAlign, onCheckedChange = { autoAlign = it })
                    Text("自动搜索最佳时间偏移对齐音频", color = VtColors.Ink, fontSize = 12.sp)
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = melIdx >= 0 || chIdx >= 0,
                onClick = { onConfirm(melIdx, chIdx, autoAlign) }
            ) {
                Text("导入对照谱", color = VtColors.Gold, fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消", color = VtColors.Muted) }
        }
    )
}

@Composable
private fun TrackOptionRow(label: String, selected: Boolean, onClick: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(6.dp),
        color = if (selected) VtColors.MintBg else VtColors.Page,
        border = BorderStroke(1.dp, if (selected) VtColors.Mint else VtColors.Border),
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
    ) {
        Text(
            text = (if (selected) "✓ " else "") + label,
            color = if (selected) VtColors.Mint else VtColors.Ink,
            fontSize = 11.5.sp,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp)
        )
    }
}

@Composable
fun PasteLyricsDialog(
    senseVoiceAvailable: Boolean,
    onConfirm: (String, Boolean) -> Unit,
    onDismiss: () -> Unit
) {
    var text by remember { mutableStateOf("") }
    var useNeural by remember { mutableStateOf(senseVoiceAvailable) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = VtColors.Surface,
        title = { Text("粘贴歌词文本", color = VtColors.Ink, fontWeight = FontWeight.Bold, fontSize = 16.sp) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "支持 LRC / 增强 LRC / ASS / 纯文本（支持日语假名注音如 突(とつ)然(ぜん)）。无时间轴纯文本将自动逐字对齐人声曲线。",
                    color = VtColors.Muted,
                    fontSize = 11.5.sp
                )
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    placeholder = { Text("在此粘贴歌词…", color = VtColors.Muted, fontSize = 12.sp) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(180.dp),
                    textStyle = androidx.compose.ui.text.TextStyle(color = VtColors.Ink, fontSize = 12.5.sp)
                )
                if (senseVoiceAvailable) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = useNeural, onCheckedChange = { useNeural = it })
                        Text("使用 SenseVoice 本地 AI 语音模型精准逐字对齐", color = VtColors.Mint, fontSize = 12.sp)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = text.isNotBlank(),
                onClick = { onConfirm(text, useNeural); onDismiss() }
            ) {
                Text("导入并对齐", color = VtColors.Gold, fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消", color = VtColors.Muted) }
        }
    )
}

@Composable
fun ChordLongPressDialog(
    vm: VocalTraceViewModel,
    segIndex: Int,
    clickedTime: Double,
    onDismiss: () -> Unit
) {
    val song = vm.song ?: return
    val seg = song.chords.segments.getOrNull(segIndex) ?: return
    val refChord = song.reference?.chordAt(clickedTime)
    var selRoot by remember(segIndex) { mutableIntStateOf(seg.root) }
    var selQuality by remember(segIndex) { mutableStateOf(seg.quality) }

    val curLabel = if (seg.isRest) "N.C." else ChordMap.formatChord(seg.root, seg.quality, vm.transpose, vm.guitarCapo)
    val canSplit = clickedTime > seg.start + 0.15 && clickedTime < seg.end - 0.15
    val canMerge = segIndex + 1 < song.chords.segments.size

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = VtColors.Surface,
        title = {
            Text(
                "编辑和弦段：$curLabel (${formatTime(seg.start)}–${formatTime(seg.end)})",
                color = VtColors.Gold,
                fontWeight = FontWeight.Bold,
                fontSize = 14.5.sp
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (refChord != null && !refChord.isRest && (refChord.root != seg.root || refChord.quality != seg.quality)) {
                    val refLabel = ChordMap.formatChord(refChord.root, refChord.quality, vm.transpose, vm.guitarCapo)
                    DialogMiniBtn("一键采用对照谱和弦：$refLabel", highlight = true, fullWidth = true) {
                        vm.editChordReplace(segIndex, refChord.root, refChord.quality)
                        onDismiss()
                    }
                }

                Text("选择根音（原调基准）：", color = VtColors.Muted, fontSize = 11.5.sp)
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    DialogMiniBtn("N.C.", highlight = selRoot < 0) { selRoot = -1 }
                    for (r in 0 until 12) {
                        DialogMiniBtn(ChordMap.rootName(r), highlight = selRoot == r) { selRoot = r }
                    }
                }

                if (selRoot >= 0) {
                    Text("选择和弦性质：", color = VtColors.Muted, fontSize = 11.5.sp)
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        val labels = listOf(
                            ChordQuality.Major to "Maj",
                            ChordQuality.Minor to "m",
                            ChordQuality.Dom7 to "7",
                            ChordQuality.Min7 to "m7",
                            ChordQuality.Maj7 to "maj7",
                            ChordQuality.Sus4 to "sus4"
                        )
                        labels.forEach { (q, lbl) ->
                            DialogMiniBtn(lbl, highlight = selQuality == q) { selQuality = q }
                        }
                    }
                }

                HorizontalDivider(modifier = Modifier.padding(vertical = 2.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (canSplit) {
                        DialogMiniBtn("在 ${formatTime(clickedTime)} 拆分") {
                            vm.editChordSplit(segIndex, clickedTime)
                            onDismiss()
                        }
                    }
                    if (canMerge) {
                        DialogMiniBtn("合并下一段") {
                            vm.editChordMergeNext(segIndex)
                            onDismiss()
                        }
                    }
                }
                DialogMiniBtn("还原 AI 自动识别和弦", danger = true) {
                    vm.resetAutoChords()
                    onDismiss()
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                vm.editChordReplace(segIndex, selRoot, selQuality)
                onDismiss()
            }) {
                Text("应用修改", color = VtColors.Mint, fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消", color = VtColors.Muted) }
        }
    )
}

@Composable
fun MelodyLongPressDialog(
    vm: VocalTraceViewModel,
    clickedTime: Double,
    onDismiss: () -> Unit
) {
    val song = vm.song ?: return
    val useLoop = vm.loopStart != null && vm.loopEnd != null && clickedTime in vm.loopStart!!..vm.loopEnd!!
    val hitNote = if (useLoop) null else song.map.findNoteAt(clickedTime, 0.14)
    val rangeStart = when {
        useLoop -> vm.loopStart!!
        hitNote != null -> hitNote.start
        else -> max(0.0, clickedTime - 0.5)
    }
    val rangeEnd = when {
        useLoop -> vm.loopEnd!!
        hitNote != null -> hitNote.end
        else -> minOf(song.map.duration, clickedTime + 0.5)
    }
    val scopeTitle = when {
        useLoop -> "AB 循环区间 (${formatTime(rangeStart)}–${formatTime(rangeEnd)})"
        hitNote != null -> "当前音符 ${PitchMap.name(hitNote.midi + vm.transpose)} (${formatTime(rangeStart)}–${formatTime(rangeEnd)})"
        else -> "局部区间 (${formatTime(rangeStart)}–${formatTime(rangeEnd)})"
    }

    val lrc = vm.lyrics
    val syllIdx = remember(lrc, clickedTime) { lrc?.findSyllableIndexAt(clickedTime, 0.18) ?: -1 }
    val syll = if (lrc != null && syllIdx in lrc.syllables.indices) lrc.syllables[syllIdx] else null
    var editSyllText by remember(syllIdx) { mutableStateOf(syll?.text ?: "") }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = VtColors.Surface,
        title = { Text("谱面手动微调", color = VtColors.Ink, fontWeight = FontWeight.Bold, fontSize = 15.5.sp) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text("音高操作范围：$scopeTitle", color = VtColors.Mint, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    DialogMiniBtn("升八度 (+12)", highlight = true) {
                        vm.editMelodyShift(rangeStart, rangeEnd, 12); onDismiss()
                    }
                    DialogMiniBtn("降八度 (-12)", highlight = true) {
                        vm.editMelodyShift(rangeStart, rangeEnd, -12); onDismiss()
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    DialogMiniBtn("清除误检音符", danger = true) {
                        vm.editMelodyClear(rangeStart, rangeEnd); onDismiss()
                    }
                    DialogMiniBtn("还原 AI 人声") {
                        vm.resetAutoPitch(); onDismiss()
                    }
                }

                if (syll != null) {
                    HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                    Text(
                        "歌词音节微调：「${syll.text}」 (${formatTime(syll.start)}–${formatTime(syll.end)})",
                        color = VtColors.Gold,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        DialogMiniBtn("提前 50ms") {
                            vm.editSyllable(syllIdx, max(0.0, syll.start - 0.05), max(0.06, syll.end - 0.05), syll.text)
                            onDismiss()
                        }
                        DialogMiniBtn("延后 50ms") {
                            vm.editSyllable(syllIdx, syll.start + 0.05, syll.end + 0.05, syll.text)
                            onDismiss()
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        OutlinedTextField(
                            value = editSyllText,
                            onValueChange = { editSyllText = it },
                            singleLine = true,
                            label = { Text("音节文字", fontSize = 11.sp) },
                            modifier = Modifier.weight(1f),
                            textStyle = androidx.compose.ui.text.TextStyle(color = VtColors.Ink, fontSize = 13.sp)
                        )
                        DialogMiniBtn("保存文字", highlight = true) {
                            vm.editSyllable(syllIdx, syll.start, syll.end, editSyllText.trim())
                            onDismiss()
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("关闭", color = VtColors.Muted) }
        }
    )
}

@Composable
private fun DialogMiniBtn(
    text: String,
    highlight: Boolean = false,
    danger: Boolean = false,
    fullWidth: Boolean = false,
    onClick: () -> Unit
) {
    val border = when {
        danger -> VtColors.Coral
        highlight -> VtColors.Mint
        else -> VtColors.Border
    }
    val fg = when {
        danger -> VtColors.Coral
        highlight -> VtColors.Mint
        else -> VtColors.Ink
    }
    val bg = when {
        danger -> VtColors.Coral.copy(alpha = 0.14f)
        highlight -> VtColors.MintBg
        else -> VtColors.Page
    }
    OutlinedButton(
        onClick = onClick,
        shape = RoundedCornerShape(7.dp),
        border = BorderStroke(1.dp, border),
        colors = ButtonDefaults.outlinedButtonColors(containerColor = bg, contentColor = fg),
        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
        modifier = (if (fullWidth) Modifier.fillMaxWidth() else Modifier).height(32.dp)
    ) {
        Text(text, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
    }
}
