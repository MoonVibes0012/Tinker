package com.tinker.app.feature.submodule

import org.json.JSONArray
import org.json.JSONObject

/**
 * Pembentuk teks detail error Submodul Rust (rev F) yang bisa dilihat /
 * disalin user langsung dari HP tanpa adb: kode, pesan, detail native,
 * lokasi, tahap (`insert` / `sign` / `panic`), nama berkas, path cache,
 * id modul, ukuran, dan warnings dari native bila ada.
 *
 * Murni (tanpa Android) supaya bisa diuji di JVM.
 */
object SubmoduleErrorDetail {

    const val STAGE_INSERT = "insert"
    const val STAGE_SIGN = "sign"

    fun build(
        code: String,
        message: String,
        detail: String? = null,
        location: String? = null,
        stage: String = STAGE_INSERT,
        fileName: String? = null,
        cachePath: String? = null,
        moduleId: String? = null,
        inputBytes: Long? = null,
        outputBytes: Long? = null,
        warnings: List<String>? = null,
    ): String {
        val json = JSONObject()
        json.put("code", code)
        json.put("message", message)
        json.put("stage", stage)
        if (!detail.isNullOrBlank()) json.put("detail", detail)
        if (!location.isNullOrBlank()) json.put("location", location)
        if (!fileName.isNullOrBlank()) json.put("file_name", fileName)
        if (!cachePath.isNullOrBlank()) json.put("cache_path", cachePath)
        if (!moduleId.isNullOrBlank()) json.put("module_id", moduleId)
        if (inputBytes != null) json.put("input_bytes", inputBytes)
        if (outputBytes != null) json.put("output_bytes", outputBytes)
        if (!warnings.isNullOrEmpty()) json.put("warnings", JSONArray(warnings))
        return json.toString(2)
    }
}
