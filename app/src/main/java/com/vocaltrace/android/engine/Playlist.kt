package com.vocaltrace.android.engine

import android.content.Context
import android.net.Uri
import java.io.File

enum class PlaylistItemState {
    Queued,
    Analyzing,
    Ready,
    Failed
}

enum class PlayOrderMode {
    Sequential,
    LoopList,
    LoopSingle;

    fun label(): String = when (this) {
        Sequential -> "顺序播放"
        LoopList -> "列表循环"
        LoopSingle -> "单曲循环"
    }

    fun next(): PlayOrderMode = when (this) {
        Sequential -> LoopList
        LoopList -> LoopSingle
        LoopSingle -> Sequential
    }
}

data class PlaylistItem(
    val uriString: String,
    val name: String,
    val separate: Boolean,
    val state: PlaylistItemState = PlaylistItemState.Queued,
    val progress: Int = 0,
    val metaInfo: String = "",
    val errorMessage: String? = null
) {
    val uri: Uri get() = Uri.parse(uriString)
}

object PlaylistStore {
    private fun storeFile(context: Context): File = File(context.filesDir, "playlist_v2.txt")

    fun load(context: Context): List<PlaylistItem> {
        val f = storeFile(context)
        if (!f.exists()) return emptyList()
        val result = mutableListOf<PlaylistItem>()
        try {
            for (line in f.readLines(Charsets.UTF_8)) {
                if (line.isBlank()) continue
                val parts = line.split("\t")
                if (parts.size < 3) continue
                val sep = parts[0] == "1"
                val name = parts[1]
                val uriStr = parts[2]
                val meta = if (parts.size >= 4) parts[3] else ""
                result.add(PlaylistItem(uriStr, name, sep, PlaylistItemState.Queued, 0, meta))
            }
        } catch (_: Exception) {
        }
        return result
    }

    fun save(context: Context, items: List<PlaylistItem>) {
        try {
            val sb = StringBuilder()
            for (it in items) {
                val safeName = it.name.replace('\t', ' ').replace('\n', ' ')
                val safeMeta = it.metaInfo.replace('\t', ' ').replace('\n', ' ')
                sb.append(if (it.separate) "1" else "0")
                    .append('\t').append(safeName)
                    .append('\t').append(it.uriString)
                    .append('\t').append(safeMeta)
                    .append('\n')
            }
            storeFile(context).writeText(sb.toString(), Charsets.UTF_8)
        } catch (_: Exception) {
        }
    }
}
