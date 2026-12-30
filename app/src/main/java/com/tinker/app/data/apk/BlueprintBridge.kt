package com.tinker.app.data.apk

import com.tinker.app.TinkerNative
import org.json.JSONArray
import org.json.JSONObject

/** Ringkasan blueprint sukses (rev E, Rustify T2). */
data class BlueprintSummary(
    val zipPath: String,
    val files: List<String>,
    val classesIncluded: Int,
    val methodsStubbed: Int,
    val warnings: List<String>,
    val unknownTypes: List<String>,
)

/** Hasil generateBlueprint — sukses [BlueprintSummary], gagal kode + pesan. */
sealed interface BlueprintResult {
    data class Success(val summary: BlueprintSummary) : BlueprintResult
    data class Error(
        val code: String,
        val message: String,
        val detail: String? = null,
        val location: String? = null,
    ) : BlueprintResult
}

/**
 * JNI wrapper Kotlin untuk [TinkerNative.generateBlueprint] (rev E).
 *
 * Kontrak JSON T2 (beda envelope dari T1):
 * - sukses `{"ok":true,"zip_path","files","classes_included","methods_stubbed","warnings","unknown_types"}`
 * - gagal `{"ok":false,"code","message","detail","location"}`
 *
 * Kode error: `no_selection`, `too_many_classes`, `invalid_apk`,
 * `unknown_class`, `generate_failed`, `zip_too_large`, `panic`.
 */
object BlueprintBridge {

    /** Panggil native. [classesCsv] = descriptor dipisah newline. */
    fun generate(apkPath: String, classesCsv: String): BlueprintResult =
        runCatching { parse(TinkerNative.generateBlueprint(apkPath, classesCsv)) }
            .getOrElse {
                BlueprintResult.Error(
                    code = "panic",
                    message = "Hasil native tidak valid: ${it.message ?: "unknown error"}",
                    detail = it.javaClass.simpleName + ": " + (it.message ?: "unknown error"),
                )
            }

    /** Mapping string JSON native → [BlueprintResult]. Murni — diuji di JVM. */
    fun parse(raw: String): BlueprintResult {
        val root = runCatching { JSONObject(raw) }.getOrElse {
            return BlueprintResult.Error(
                code = "panic",
                message = "Hasil native tidak valid: ${it.message ?: "bukan JSON"}",
            )
        }
        if (!root.optBoolean("ok", false)) {
            return BlueprintResult.Error(
                code = root.optString("code").ifEmpty { "unknown" },
                message = root.optString("message").ifEmpty { "Generate blueprint gagal." },
                detail = root.optString("detail").takeIf { it.isNotEmpty() && it != "null" },
                location = root.optString("location").takeIf { it.isNotEmpty() && it != "null" },
            )
        }
        return BlueprintResult.Success(
            BlueprintSummary(
                zipPath = root.optString("zip_path"),
                files = root.stringList("files"),
                classesIncluded = root.optInt("classes_included"),
                methodsStubbed = root.optInt("methods_stubbed"),
                warnings = root.stringList("warnings"),
                unknownTypes = root.stringList("unknown_types"),
            ),
        )
    }

    /** Bangun CSV pilihan: satu descriptor per baris (format kontrak T2). */
    fun buildCsv(selected: Collection<String>): String =
        selected.joinToString("\n") { it.trim() }.trim()

    private fun JSONObject.stringList(key: String): List<String> {
        val arr = optJSONArray(key) ?: return emptyList()
        return buildList {
            for (i in 0 until arr.length()) {
                arr.optString(i).takeIf { it.isNotEmpty() }?.let(::add)
            }
        }
    }
}
