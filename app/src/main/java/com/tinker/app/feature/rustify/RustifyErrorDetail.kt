package com.tinker.app.feature.rustify

import org.json.JSONObject

/**
 * Pembentuk teks detail error Rustify yang bisa dibaca / disalin user dari
 * HP (tanpa `adb logcat`): kode, pesan, detail native (panic payload),
 * lokasi panic, konteks panggilan, nama + ukuran berkas, path cache, tahap.
 *
 * Murni (tanpa Android) supaya bisa diuji di JVM.
 */
object RustifyErrorDetail {

    const val STAGE_COPY = "copy"
    const val STAGE_ANALYZE = "analyze"
    const val STAGE_GENERATE = "generate"

    fun build(
        code: String,
        message: String,
        detail: String? = null,
        location: String? = null,
        context: String? = null,
        fileName: String? = null,
        fileSizeBytes: Long? = null,
        cachePath: String? = null,
        stage: String = STAGE_ANALYZE,
    ): String {
        val json = JSONObject()
        json.put("code", code)
        json.put("message", message)
        json.put("stage", stage)
        if (!detail.isNullOrBlank()) json.put("detail", detail)
        if (!location.isNullOrBlank()) json.put("location", location)
        if (!context.isNullOrBlank()) json.put("context", context)
        if (!fileName.isNullOrBlank()) json.put("file_name", fileName)
        if (fileSizeBytes != null) json.put("file_size_bytes", fileSizeBytes)
        if (!cachePath.isNullOrBlank()) json.put("cache_path", cachePath)
        return json.toString(2)
    }
}
