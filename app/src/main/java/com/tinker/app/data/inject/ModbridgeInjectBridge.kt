package com.tinker.app.data.inject

import org.json.JSONArray
import org.json.JSONObject

/** Mode "Suntik SDK (paksa)" — Rev G.1. */
enum class InjectMode(val wire: String) {
    /** Mode A — provider stub: toggle tersimpan, tidak mengubah perilaku app. */
    STUB("stub"),

    /** Mode B — LSPatch: loader + modul hook, toggle berefek nyata sesuai rules. */
    LSPATCH("lspatch"),
}

/** Hasil mentah JNI `injectStubProvider` / `injectLspatch` (setelah di-parse). */
sealed interface InjectBridgeResult {
    data class StubSuccess(
        val unsignedPath: String,
        val packageName: String,
        val authority: String,
        val dexEntry: String,
        val schemaJson: String,
        val toggles: Int,
        val inputBytes: Long,
        val outputBytes: Long,
        val warnings: List<String>,
    ) : InjectBridgeResult

    data class LspatchSuccess(
        val unsignedPath: String,
        val packageName: String,
        val authority: String,
        val module: String,
        val modulePackage: String,
        val rulesApplied: Int,
        val hooksActive: Int,
        val providerReal: Boolean,
        val androidMin: Int,
        val dexEntry: String,
        val inputBytes: Long,
        val outputBytes: Long,
        val warnings: List<String>,
    ) : InjectBridgeResult

    data class Error(
        val code: String,
        val message: String,
        val detail: String? = null,
    ) : InjectBridgeResult
}

/**
 * Parser JSON hasil `modbridge_injector` (Rust) — murni, bisa diuji di JVM
 * tanpa memuat libtinker_native.
 */
object ModbridgeInjectBridge {

    fun parse(json: String): InjectBridgeResult {
        val root = try {
            JSONObject(json)
        } catch (e: Exception) {
            return InjectBridgeResult.Error("invalid_json", "Respons native bukan JSON valid: ${e.message ?: "parse gagal"}")
        }
        if (!root.optBoolean("ok", false)) {
            return InjectBridgeResult.Error(
                code = root.optString("code", "unknown").ifBlank { "unknown" },
                message = root.optString("message", "Injeksi gagal.").ifBlank { "Injeksi gagal." },
                detail = root.optString("detail", "").ifBlank { null },
            )
        }
        return when (root.optString("mode", "")) {
            InjectMode.STUB.wire -> parseStub(root)
            InjectMode.LSPATCH.wire -> parseLspatch(root)
            else -> InjectBridgeResult.Error("invalid_json", "Mode hasil injeksi tidak dikenal: '${root.optString("mode", "")}'.")
        }
    }

    private fun parseStub(root: JSONObject): InjectBridgeResult {
        val path = root.optString("unsigned_path", "")
        val pkg = root.optString("package", "")
        if (path.isBlank() || pkg.isBlank()) {
            return InjectBridgeResult.Error("invalid_json", "Hasil injeksi stub tidak lengkap (unsigned_path/package kosong).")
        }
        return InjectBridgeResult.StubSuccess(
            unsignedPath = path,
            packageName = pkg,
            authority = root.optString("authority", "$pkg.tinker.modbridge"),
            dexEntry = root.optString("dex_entry", ""),
            schemaJson = root.optString("schema_json", ""),
            toggles = root.optInt("toggles", 1),
            inputBytes = root.optLong("input_bytes", 0L),
            outputBytes = root.optLong("output_bytes", 0L),
            warnings = warnings(root),
        )
    }

    private fun parseLspatch(root: JSONObject): InjectBridgeResult {
        val path = root.optString("unsigned_path", "")
        val pkg = root.optString("package", "")
        if (path.isBlank() || pkg.isBlank()) {
            return InjectBridgeResult.Error("invalid_json", "Hasil injeksi LSPatch tidak lengkap (unsigned_path/package kosong).")
        }
        return InjectBridgeResult.LspatchSuccess(
            unsignedPath = path,
            packageName = pkg,
            authority = root.optString("authority", "$pkg.tinker.modbridge"),
            module = root.optString("module", HookRules.MODULE_NAME),
            modulePackage = root.optString("module_package", "com.tinker.modbridge.hook"),
            rulesApplied = root.optInt("rules_applied", 0),
            hooksActive = root.optInt("hooks_active", 0),
            providerReal = root.optBoolean("provider_real", true),
            androidMin = root.optInt("android_min", 28),
            dexEntry = root.optString("dex_entry", ""),
            inputBytes = root.optLong("input_bytes", 0L),
            outputBytes = root.optLong("output_bytes", 0L),
            warnings = warnings(root),
        )
    }

    private fun warnings(root: JSONObject): List<String> {
        val arr: JSONArray = root.optJSONArray("warnings") ?: return emptyList()
        val out = ArrayList<String>(arr.length())
        for (i in 0 until arr.length()) {
            val w = arr.optString(i, "").trim()
            if (w.isNotEmpty()) out.add(w)
        }
        return out
    }
}
