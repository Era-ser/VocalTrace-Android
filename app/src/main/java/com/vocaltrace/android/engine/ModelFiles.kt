package com.vocaltrace.android.engine

import android.content.Context
import java.io.File
import java.io.FileOutputStream

/**
 * Shared helper for verifying and atomically extracting ONNX models bundled in assets/models/.
 */
object ModelFiles {
    fun hasAssetModel(context: Context, assetRelPath: String): Boolean {
        return try {
            context.assets.open("models/$assetRelPath").use { true }
        } catch (_: Exception) {
            false
        }
    }

    fun ensureAssetModel(context: Context, assetRelPath: String, fileName: String = assetRelPath): File? {
        val dir = File(context.filesDir, "models")
        val dest = File(dir, fileName)
        dest.parentFile?.let { if (!it.exists()) it.mkdirs() }

        val expectedSize = try {
            context.assets.openFd("models/$assetRelPath").use { it.length }
        } catch (_: Exception) {
            -1L
        }

        if (dest.exists() && dest.length() > 1024L && (expectedSize <= 0L || dest.length() == expectedSize)) {
            return dest
        }

        val tmp = File(dest.parentFile, "${dest.name}.tmp")
        return try {
            if (tmp.exists()) tmp.delete()
            context.assets.open("models/$assetRelPath").use { inp ->
                FileOutputStream(tmp).use { out ->
                    inp.copyTo(out, bufferSize = 65536)
                    out.flush()
                }
            }
            if (tmp.length() <= 1024L) {
                tmp.delete()
                return null
            }
            if (dest.exists()) dest.delete()
            if (!tmp.renameTo(dest)) {
                tmp.copyTo(dest, overwrite = true)
                tmp.delete()
            }
            dest
        } catch (_: Exception) {
            try { if (tmp.exists()) tmp.delete() } catch (_: Exception) {}
            if (dest.exists() && dest.length() > 1024L) dest else null
        }
    }
}
