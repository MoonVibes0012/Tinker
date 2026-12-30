package com.tinker.app.data.apk

import com.tinker.app.TinkerNative
import com.tinker.app.domain.model.AppClassCandidate
import com.tinker.app.domain.model.ApkReport
import com.tinker.app.domain.model.DexInfo
import com.tinker.app.domain.model.HotCandidate
import com.tinker.app.domain.model.PortabilityEntry
import org.json.JSONArray
import org.json.JSONObject

/** Hasil analisis APK — sukses berisi [ApkReport], gagal berisi kode + pesan. */
sealed interface AnalyzeResult {
    data class Success(val report: ApkReport) : AnalyzeResult

    /**
     * Gagal dengan kode machine-readable (`not_apk`, `no_dex`,
     * `invalid_archive`, `dex_parse_error`, `dex_too_large`, `unreadable`,
     * `panic`, …) plus detail teknis opsional yang bisa ditampilkan/disalin
     * user dari HP tanpa adb.
     */
    data class Error(
        val code: String,
        val message: String,
        val detail: String? = null,
        val location: String? = null,
        val context: String? = null,
    ) : AnalyzeResult
}

/**
 * JNI wrapper Kotlin untuk [TinkerNative.analyzeApk].
 *
 * Native selalu mengembalikan JSON string; kelas ini memetakan:
 * - `{"ok":true,...}` → [AnalyzeResult.Success]
 * - `{"ok":false,"error":{code,message}}` → [AnalyzeResult.Error]
 *
 * Error tidak ditelan: kode (`not_apk` / `no_dex` / `unreadable` / `panic`)
 * diteruskan ke UI agar pesannya jelas.
 */
object ApkAnalyzerBridge {

    /** Panggil native dengan path absolut berkas APK di cache internal. */
    fun analyze(absolutePath: String): AnalyzeResult =
        runCatching { parse(TinkerNative.analyzeApk(absolutePath)) }
            .getOrElse {
                AnalyzeResult.Error(
                    code = "panic",
                    message = "Hasil native tidak valid: ${it.message ?: "unknown error"}",
                    detail = it.javaClass.simpleName + ": " + (it.message ?: "unknown error"),
                    context = "analyzeApk: $absolutePath",
                )
            }

    internal fun parse(raw: String): AnalyzeResult {
        val root = JSONObject(raw)
        if (!root.optBoolean("ok", false)) {
            val err = root.optJSONObject("error")
            return AnalyzeResult.Error(
                code = err?.optString("code").orEmpty().ifEmpty { "unknown" },
                message = err?.optString("message").orEmpty().ifEmpty { "Analisis gagal." },
                detail = err?.optString("detail")?.takeIf { it.isNotEmpty() && it != "null" },
                location = err?.optString("location")?.takeIf { it.isNotEmpty() && it != "null" },
                context = err?.optString("context")?.takeIf { it.isNotEmpty() && it != "null" },
            )
        }

        val dexes = jsonArray(root.optJSONArray("dexes")).map { o ->
            DexInfo(
                name = o.optString("name"),
                version = o.optString("version"),
                headerSize = o.optInt("header_size"),
                fileSize = o.optInt("file_size"),
                stringIds = o.optInt("string_ids"),
                typeIds = o.optInt("type_ids"),
                protoIds = o.optInt("proto_ids"),
                fieldIds = o.optInt("field_ids"),
                methodIds = o.optInt("method_ids"),
                classDefs = o.optInt("class_defs"),
            )
        }
        val candidates = jsonArray(root.optJSONArray("candidates")).map { o ->
            HotCandidate(
                className = o.optString("class_name"),
                methodName = o.optString("method_name"),
                score = o.optInt("score"),
                reason = o.optString("reason"),
                // Field rev D opsional: JSON lama (tanpa field ini) tetap aman.
                packageName = o.optString("package"),
                fullName = o.optString("full_name").ifEmpty { o.optString("class_name") },
                isFramework = o.optBoolean("is_framework", false),
                // Field rev E.1 opsional: JSON lama tanpa descriptor → selectionKey menurunkan dari fullName.
                descriptor = o.optString("descriptor"),
            )
        }
        val portability = jsonArray(root.optJSONArray("portability")).map { o ->
            PortabilityEntry(
                className = o.optString("class_name"),
                score = o.optInt("score"),
                note = o.optString("note"),
                packageName = o.optString("package"),
                fullName = o.optString("full_name").ifEmpty { o.optString("class_name") },
                isFramework = o.optBoolean("is_framework", false),
                category = o.optString("category"),
                descriptor = o.optString("descriptor"),
            )
        }
        // Field rev E opsional: laporan lama tanpa app_classes tetap aman.
        val appClasses = jsonArray(root.optJSONArray("app_classes")).map { o ->
            AppClassCandidate(
                descriptor = o.optString("descriptor"),
                fullName = o.optString("full_name"),
                packageName = o.optString("package"),
                methodCount = o.optInt("method_count"),
                category = o.optString("category"),
            )
        }
        val nativeLibs = buildList {
            val arr = root.optJSONArray("native_libs") ?: return@buildList
            for (i in 0 until arr.length()) add(arr.optString(i))
        }

        return AnalyzeResult.Success(
            ApkReport(
                fileName = root.optString("file_name"),
                fileSizeBytes = root.optLong("file_size_bytes"),
                dexCount = root.optInt("dex_count"),
                dexSizeBytes = root.optLong("dex_total_size_bytes"),
                dexes = dexes,
                nativeLibCount = root.optInt("native_lib_count"),
                nativeTotalBytes = root.optLong("native_total_size_bytes"),
                nativeLibs = nativeLibs,
                classCount = root.optInt("class_count"),
                candidates = candidates,
                portability = portability,
                appClasses = appClasses,
                rawJson = raw,
            ),
        )
    }

    private fun jsonArray(array: JSONArray?): List<JSONObject> {
        val arr = array ?: return emptyList()
        return buildList {
            for (i in 0 until arr.length()) {
                arr.optJSONObject(i)?.let(::add)
            }
        }
    }
}
