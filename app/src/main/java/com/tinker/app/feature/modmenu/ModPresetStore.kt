package com.tinker.app.feature.modmenu

import com.tinker.app.modbridge.ModValue
import com.tinker.app.modbridge.ModbridgeJson
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Satu preset tersimpan untuk sebuah target. */
data class ModPreset(
    val name: String,
    val createdAt: Long,
    val toggles: Map<String, ModValue>,
)

/**
 * Isi berkas `modmenu_presets_<pkg>.json` — struktur persis Rev G:
 * `{"schemaVersion":1,"targetPackage":"...","targetVersionCode":42,
 *   "presets":[{"name":"Speedrun","createdAt":1234567890,
 *               "toggles":{"speed":2.5,"fps_cap":90,"mode":"bench"}}]}`
 */
data class ModPresetFile(
    val schemaVersion: Int = SCHEMA_VERSION,
    val targetPackage: String,
    val targetVersionCode: Long,
    val presets: List<ModPreset>,
) {
    companion object {
        const val SCHEMA_VERSION = 1
    }
}

/**
 * Penyimpanan preset per-target: satu berkas JSON `modmenu_presets_<pkg>.json`
 * di [dir]. Operasi diserialkan dengan [Mutex], tulisan atomik (tmp + rename),
 * dan berkas rusak diperlakukan sebagai kosong (tidak crash).
 *
 * Sengaja berbasis berkas + JSON (bukan DataStore Preferences) supaya struktur
 * yang disepakati di Rev G tetap persis dan bisa diuji di JVM dengan direktori
 * sementara.
 */
class ModPresetStore(
    private val dir: File,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val clockMs: () -> Long = System::currentTimeMillis,
) {
    private val mutex = Mutex()

    fun fileFor(targetPackage: String): File =
        File(dir, "modmenu_presets_${safeName(targetPackage)}.json")

    suspend fun list(targetPackage: String): List<ModPreset> = mutex.withLock { readLocked(targetPackage).presets }

    /**
     * Simpan preset [name] dengan [toggles]. Nama sama → nilai diperbarui,
     * `createdAt` lama dipertahankan. Nama kosong → IllegalArgumentException.
     */
    suspend fun save(
        targetPackage: String,
        targetVersionCode: Long,
        name: String,
        toggles: Map<String, ModValue>,
    ): ModPresetFile = mutex.withLock {
        val clean = name.trim()
        require(clean.isNotEmpty()) { "nama preset kosong" }
        require(clean.length <= MAX_NAME_LENGTH) { "nama preset terlalu panjang (maks $MAX_NAME_LENGTH)" }
        val current = readLocked(targetPackage)
        val now = clockMs()
        val existing = current.presets.firstOrNull { it.name == clean }
        val preset = ModPreset(
            name = clean,
            createdAt = existing?.createdAt ?: now,
            toggles = LinkedHashMap(toggles),
        )
        val presets = if (existing != null) {
            current.presets.map { if (it.name == clean) preset else it }
        } else {
            current.presets + preset
        }
        val next = ModPresetFile(
            schemaVersion = ModPresetFile.SCHEMA_VERSION,
            targetPackage = targetPackage,
            targetVersionCode = targetVersionCode,
            presets = presets,
        )
        writeLocked(next)
        next
    }

    /** Hapus preset bernama [name] (tidak error bila tidak ada). */
    suspend fun delete(targetPackage: String, name: String): ModPresetFile = mutex.withLock {
        val current = readLocked(targetPackage)
        val presets = current.presets.filterNot { it.name == name.trim() }
        val next = current.copy(presets = presets)
        if (presets.size != current.presets.size) writeLocked(next)
        next
    }

    private suspend fun readLocked(targetPackage: String): ModPresetFile = withContext(ioDispatcher) {
        val file = fileFor(targetPackage)
        if (!file.isFile) return@withContext ModPresetFile(targetPackage = targetPackage, targetVersionCode = 0L, presets = emptyList())
        val text = runCatching { file.readText() }.getOrNull()
            ?: return@withContext ModPresetFile(targetPackage = targetPackage, targetVersionCode = 0L, presets = emptyList())
        parse(targetPackage, text)
    }

    private suspend fun writeLocked(data: ModPresetFile) = withContext(ioDispatcher) {
        dir.mkdirs()
        val file = fileFor(data.targetPackage)
        val tmp = File(dir, file.name + ".tmp")
        tmp.writeText(toJson(data).toString())
        if (file.exists() && !file.delete()) {
            // Tetap coba rename; bila gagal, tulis langsung.
        }
        if (!tmp.renameTo(file)) {
            file.writeText(tmp.readText())
            tmp.delete()
        }
    }

    private fun parse(targetPackage: String, text: String): ModPresetFile = try {
        val root = JSONObject(text)
        val presets = ArrayList<ModPreset>()
        val arr = root.optJSONArray("presets") ?: JSONArray()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val name = o.optString("name", "").trim()
            if (name.isEmpty()) continue
            val toggles = LinkedHashMap<String, ModValue>()
            val t = o.optJSONObject("toggles") ?: JSONObject()
            val keys = t.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                ModbridgeJson.valueFromJsonAny(t.opt(key))?.let { toggles[key] = it }
            }
            presets.add(ModPreset(name = name, createdAt = o.optLong("createdAt", 0L), toggles = toggles))
        }
        ModPresetFile(
            schemaVersion = root.optInt("schemaVersion", ModPresetFile.SCHEMA_VERSION),
            targetPackage = root.optString("targetPackage", targetPackage).ifBlank { targetPackage },
            targetVersionCode = root.optLong("targetVersionCode", 0L),
            presets = presets,
        )
    } catch (e: Exception) {
        ModPresetFile(targetPackage = targetPackage, targetVersionCode = 0L, presets = emptyList())
    }

    fun toJson(data: ModPresetFile): JSONObject {
        val root = JSONObject()
        root.put("schemaVersion", data.schemaVersion)
        root.put("targetPackage", data.targetPackage)
        root.put("targetVersionCode", data.targetVersionCode)
        val arr = JSONArray()
        for (p in data.presets) {
            val o = JSONObject()
            o.put("name", p.name)
            o.put("createdAt", p.createdAt)
            val t = JSONObject()
            for ((k, v) in p.toggles) t.put(k, v.toJsonAny())
            o.put("toggles", t)
            arr.put(o)
        }
        root.put("presets", arr)
        return root
    }

    companion object {
        const val MAX_NAME_LENGTH = 40

        /** Nama berkas aman: hanya [A-Za-z0-9._-] (cegah path traversal). */
        fun safeName(targetPackage: String): String =
            targetPackage.trim().replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "unknown" }
    }
}
