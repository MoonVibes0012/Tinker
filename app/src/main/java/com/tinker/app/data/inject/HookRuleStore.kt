package com.tinker.app.data.inject

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Rev G.1 — penyimpanan **rules hook per-target** untuk Mode B (LSPatch):
 * satu berkas JSON `modmenu_hookrules_<pkg>.json` di [dir] (biasanya
 * `filesDir/modmenu`, sebelah `modmenu_presets_<pkg>.json`).
 *
 * Isi: `{"v":1,"rules":[{"id":"rule_1","kind":"method_return","class":"...",
 * "member":"...","value_type":"int","value":16,"label":"..."}]}`.
 *
 * Sama seperti [com.tinker.app.feature.modmenu.ModPresetStore]: berbasis
 * berkas + JSON (bukan DataStore Preferences) supaya struktur yang
 * disepakati persis, atomik (tmp + rename), tahan berkas rusak (→ kosong),
 * dan bisa diuji di JVM dengan direktori sementara.
 */
class HookRuleStore(
    private val dir: File,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val mutex = Mutex()

    fun fileFor(targetPackage: String): File =
        File(dir, "modmenu_hookrules_${safeName(targetPackage)}.json")

    suspend fun load(targetPackage: String): List<HookRule> = mutex.withLock { readLocked(targetPackage) }

    suspend fun save(targetPackage: String, rules: List<HookRule>): List<HookRule> = mutex.withLock {
        val clean = rules.take(HookRules.MAX_RULES)
        withContext(ioDispatcher) {
            dir.mkdirs()
            val file = fileFor(targetPackage)
            val tmp = File(dir, file.name + ".tmp")
            tmp.writeText(HookRules.encodeStore(clean))
            if (file.exists() && !file.delete()) {
                // tetap coba rename; bila gagal tulis langsung
            }
            if (!tmp.renameTo(file)) {
                file.writeText(tmp.readText())
                tmp.delete()
            }
        }
        clean
    }

    private suspend fun readLocked(targetPackage: String): List<HookRule> = withContext(ioDispatcher) {
        val file = fileFor(targetPackage)
        if (!file.isFile) return@withContext emptyList()
        val text = runCatching { file.readText() }.getOrNull() ?: return@withContext emptyList()
        HookRules.parseStore(text)
    }

    companion object {
        /** Nama berkas aman: hanya [A-Za-z0-9._-] (cegah path traversal). */
        fun safeName(targetPackage: String): String =
            targetPackage.trim().replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "unknown" }
    }
}
