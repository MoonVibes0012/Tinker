package com.tinker.app.modbridge

import com.tinker.app.core.util.Result

/**
 * Penyimpanan mentah nilai toggle (satu string JSON `{"value": ...}` per id).
 * Implementasi Android: SharedPreferences; di tes JVM: map in-memory.
 */
interface ModbridgeValueStore {
    fun get(key: String): String?
    fun put(key: String, value: String)
}

/** Store in-memory untuk unit test JVM. */
class InMemoryModbridgeStore(initial: Map<String, String> = emptyMap()) : ModbridgeValueStore {
    private val map = LinkedHashMap<String, String>(initial)
    override fun get(key: String): String? = map[key]
    override fun put(key: String, value: String) {
        map[key] = value
    }
}

/**
 * Logika provider Modbridge — murni Kotlin (tanpa Android) supaya kontrak
 * query/ping/schema/toggles/get + put bisa diuji langsung di JVM.
 *
 * Thread-safe: semua operasi diserialkan lewat [lock]; store juga harus aman
 * dari thread lain (SharedPreferences commit sinkron).
 */
class ModbridgeEngine(
    val schema: ModbridgeSchema,
    private val store: ModbridgeValueStore,
    /** Dipanggil setelah nilai tersimpan berhasil diubah (di luar urusan I/O). */
    private val onChanged: (id: String, value: ModValue) -> Unit = { _, _ -> },
) {
    private val lock = Any()

    /** Override yang tersimpan & valid (tanpa default) — dipakai fallback konsumen. */
    fun storedOverrides(): Map<String, ModValue> = synchronized(lock) { loadOverridesLocked() }

    /** Semua nilai efektif: default ditimpa override tersimpan. */
    fun snapshot(): Map<String, ModValue> = synchronized(lock) { schema.merge(loadOverridesLocked()) }

    /**
     * Jawab query GET untuk [route]. `null` = route tidak dikenal (provider
     * melempar IllegalArgumentException → ContentResolver dapat error jelas).
     */
    fun query(route: ModbridgeRoute): String? = synchronized(lock) {
        when (route) {
            ModbridgeRoute.Ping -> ModbridgeJson.encodePing(schema)
            ModbridgeRoute.Schema -> ModbridgeJson.schemaToJson(schema)
            ModbridgeRoute.Toggles -> ModbridgeJson.encodeToggles(schema, loadOverridesLocked())
            is ModbridgeRoute.Toggle -> {
                val toggle = schema.toggle(route.id) ?: return null
                val value = loadOverridesLocked()[toggle.id] ?: toggle.defaultValue
                ModbridgeJson.encodeValue(value)
            }
            ModbridgeRoute.Unknown -> null
        }
    }

    /**
     * Set satu toggle dari body PUT `{"value": ...}`. Validasi tipe + batas;
     * gagal → [Result.Error] tanpa mengubah nilai lama.
     */
    fun put(id: String, body: String): Result<Unit> = synchronized(lock) {
        val toggle = schema.toggle(id) ?: return Result.Error("toggle tidak dikenal: $id")
        when (val parsed = ModbridgeJson.parsePutValue(toggle, body)) {
            is Result.Error -> parsed
            is Result.Success -> {
                store.put(id, ModbridgeJson.encodeValue(parsed.data))
                onChanged(id, parsed.data)
                Result.Success(Unit)
            }
        }
    }

    private fun loadOverridesLocked(): Map<String, ModValue> {
        val out = LinkedHashMap<String, ModValue>()
        for (toggle in schema.toggles) {
            val raw = store.get(toggle.id) ?: continue
            val value = parseStored(toggle, raw) ?: continue
            out[toggle.id] = value
        }
        return out
    }

    private fun parseStored(toggle: ModToggle, raw: String): ModValue? = try {
        val root = org.json.JSONObject(raw)
        if (!root.has("value")) null else ModbridgeJson.coerce(toggle, root.opt("value"))
    } catch (e: Exception) {
        null
    }
}
