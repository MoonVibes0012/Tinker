package com.tinker.app.data.submodule

import org.json.JSONObject

/**
 * Metadata satu modul Rust prebuilt di `assets/modules/<id>/module.json`
 * (rev F): id, name, version, abi, size (byte), sha256, exports ringkas.
 */
data class ModuleInfo(
    val id: String,
    val name: String,
    val version: String,
    val abi: String,
    val sizeBytes: Long,
    val sha256: String,
    val exports: List<String> = emptyList(),
) {
    /** Asset `.so` hasil build CI (`modules/arm64-v8a/libtinker_opt.so`). */
    val soAssetPath: String get() = "modules/$abi/libtinker_$id.so"

    /** Asset metadata modul. */
    val jsonAssetPath: String get() = "modules/$id/module.json"

    /** Ringkasan exports untuk kartu modul. */
    val exportsSummary: String get() = exports.joinToString(", ")
}

/**
 * Katalog modul dari assets APK. Hanya membaca JSON — file `.so` tidak
 * dibaca di sini (disalin ke cache lewat [SubmoduleEnv.readAsset] saat
 * menyisipkan).
 */
object ModuleCatalog {
    const val MODULES_ROOT = "modules"

    /** Parse `module.json`; `null` bila field wajib kosong / JSON rusak. */
    fun parse(json: String): ModuleInfo? = runCatching {
        val obj = JSONObject(json)
        val id = obj.optString("id")
        val name = obj.optString("name")
        val version = obj.optString("version")
        val abi = obj.optString("abi")
        if (id.isEmpty() || name.isEmpty() || version.isEmpty() || abi.isEmpty()) return null
        val exports = buildList {
            val arr = obj.optJSONArray("exports") ?: return@buildList
            for (i in 0 until arr.length()) {
                arr.optString(i).takeIf { it.isNotEmpty() }?.let(::add)
            }
        }
        ModuleInfo(
            id = id,
            name = name,
            version = version,
            abi = abi,
            sizeBytes = obj.optLong("size"),
            sha256 = obj.optString("sha256"),
            exports = exports,
        )
    }.getOrNull()

    /**
     * Daftar modul di `assets/modules/<id>/module.json` lewat [SubmoduleEnv]
     * (urut id, deterministik). Modul yang JSON-nya rusak / id tidak cocok
     * dengan nama foldernya dilewati — tidak pernah melempar.
     */
    fun list(env: SubmoduleEnv): List<ModuleInfo> {
        val entries = env.listAssets(MODULES_ROOT).sorted()
        return entries.mapNotNull { entry ->
            val bytes = env.readAsset("$MODULES_ROOT/$entry/module.json") ?: return@mapNotNull null
            parse(String(bytes, Charsets.UTF_8))?.takeIf { it.id == entry }
        }
    }
}
