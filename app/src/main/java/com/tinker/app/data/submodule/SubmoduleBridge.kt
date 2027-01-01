package com.tinker.app.data.submodule

import com.tinker.app.TinkerNative
import org.json.JSONObject

/** Ringkasan hasil `insertModuleUnsigned` (APK belum ditandatangani). */
data class InsertSummary(
    val unsignedPath: String,
    val module: String,
    val abi: String,
    val inputBytes: Long,
    val outputBytes: Long,
    val warnings: List<String>,
)

/** Hasil panggilan JNI module inserter. */
sealed interface InsertResult {
    data class Success(val summary: InsertSummary) : InsertResult

    data class Error(
        val code: String,
        val message: String,
        val detail: String? = null,
        val location: String? = null,
    ) : InsertResult
}

/**
 * JNI wrapper Kotlin untuk [TinkerNative.insertModuleUnsigned] (rev F).
 *
 * Kontrak JSON dari Rust (flat, beda dari envelope `error` milik T1):
 * - sukses `{"ok":true,"unsigned_path","module","abi","input_bytes","output_bytes","warnings":[...]}`
 * - gagal `{"ok":false,"code","message","detail"?,"location"?}` dengan code
 *   `not_apk`, `invalid_archive`, `abi_unsupported`, `module_missing`,
 *   `zip_write_failed`, `io_error`, `panic`.
 *
 * Parser juga menerima envelope T1 (`{"ok":false,"error":{...}}`) sebagai
 * fallback supaya error argumen JNI tetap tampil dengan kode yang jelas.
 */
object SubmoduleBridge {

    fun insert(
        apkPath: String,
        moduleId: String,
        moduleSoPath: String,
        moduleJsonPath: String,
    ): InsertResult = runCatching {
        parse(
            TinkerNative.insertModuleUnsigned(
                apkPath,
                moduleId,
                moduleSoPath,
                moduleJsonPath,
            ),
        )
    }.getOrElse {
        InsertResult.Error(
            code = "panic",
            message = "Hasil native tidak valid: ${it.message ?: "unknown error"}",
            detail = it.javaClass.simpleName + ": " + (it.message ?: "unknown error"),
        )
    }

    /** Mapping string JSON native → [InsertResult]. Murni — diuji di JVM. */
    fun parse(raw: String): InsertResult {
        val root = runCatching { JSONObject(raw) }.getOrElse {
            return InsertResult.Error(
                code = "panic",
                message = "Hasil native tidak valid: ${it.message ?: "bukan JSON"}",
            )
        }
        if (!root.optBoolean("ok", false)) {
            val nested = root.optJSONObject("error")
            val code = root.optString("code").takeIf { it.isNotEmpty() }
                ?: nested?.optString("code").orEmpty().ifEmpty { "unknown" }
            val message = root.optString("message").takeIf { it.isNotEmpty() }
                ?: nested?.optString("message").orEmpty().ifEmpty { "Sisip modul gagal." }
            val detail = root.optString("detail").takeIf { it.isNotEmpty() && it != "null" }
                ?: nested?.optString("detail")?.takeIf { it.isNotEmpty() && it != "null" }
            val location = root.optString("location").takeIf { it.isNotEmpty() && it != "null" }
                ?: nested?.optString("location")?.takeIf { it.isNotEmpty() && it != "null" }
            return InsertResult.Error(code = code, message = message, detail = detail, location = location)
        }
        return InsertResult.Success(
            InsertSummary(
                unsignedPath = root.optString("unsigned_path"),
                module = root.optString("module"),
                abi = root.optString("abi"),
                inputBytes = root.optLong("input_bytes"),
                outputBytes = root.optLong("output_bytes"),
                warnings = stringList(root, "warnings"),
            ),
        )
    }

    private fun stringList(root: JSONObject, key: String): List<String> {
        val arr = root.optJSONArray(key) ?: return emptyList()
        return buildList {
            for (i in 0 until arr.length()) {
                arr.optString(i).takeIf { it.isNotEmpty() }?.let(::add)
            }
        }
    }
}
