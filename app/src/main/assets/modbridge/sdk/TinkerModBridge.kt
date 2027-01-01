package com.tinker.modbridge.sdk

/*
 * TinkerModBridge.kt — SDK snippet Modbridge v1 (salin ke app target Anda).
 *
 * Modbridge adalah channel JUJUR untuk app MILIK SENDIRI: provider kecil dengan
 * permission signature Tinker. Bukan memory access, bukan ptrace, bukan hooking.
 *
 * Cara pakai singkat (detail di README.md):
 *   1. Tambah <uses-permission android:name="com.tinker.permission.MODBRIDGE"/>
 *      + deklarasi <provider> + <meta-data com.tinker.modbridge.schema> di manifest.
 *   2. Buat class provider: `class MyModbridgeProvider : TinkerModBridgeProvider()`.
 *   3. Amati perubahan nilai (WAJIB untuk reaksi real-time):
 *        lifecycleScope.launch {
 *            TinkerModBridge.observe(context, "com.example.myapp.tinker.modbridge")
 *                .collect { values -> applyValues(values) }
 *        }
 *      atau baca SharedPreferences yang sama lewat listener / DataStore Flow.
 *
 * Kontrak URI (authority = "<applicationId>.tinker.modbridge"):
 *   GET  content://<pkg>.tinker.modbridge/ping              -> {ok,v,name}
 *   GET  content://<pkg>.tinker.modbridge/schema            -> schema JSON
 *   GET  content://<pkg>.tinker.modbridge/toggles           -> {id: value, ...}
 *   GET  content://<pkg>.tinker.modbridge/toggles/<id>      -> {value: ...}
 *   PUT  content://<pkg>.tinker.modbridge/toggles/<id>      body {"value": ...}
 *        via ContentResolver.update(uri, ContentValues("json" to body), null, null)
 *        -> 1 sukses; nilai invalid melempar IllegalArgumentException.
 *   call("put", id, extras("json" to body)) -> Bundle "json" = {ok:true}|{ok:false,error}
 *
 * Thread-safe: semua tulis/baca nilai diserialkan lewat lock + SharedPreferences
 * commit sinkron. Nilai juga dipublikasikan lewat StateFlow `values`.
 */

import android.content.ContentProvider
import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.content.SharedPreferences
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.callbackFlow
import org.json.JSONArray
import org.json.JSONObject

object TinkerModBridge {
    const val PERMISSION = "com.tinker.permission.MODBRIDGE"
    const val META_DATA_SCHEMA = "com.tinker.modbridge.schema"
    const val COLUMN_JSON = "json"
    const val VALUE_JSON = "json"
    const val METHOD_PUT = "put"
    const val PREFS_NAME = "tinker_modbridge_target"

    fun authority(packageName: String): String = "$packageName.tinker.modbridge"

    fun uri(packageName: String, path: String): Uri =
        Uri.parse("content://${authority(packageName)}/$path")

    /** Baca JSON dari query (satu kolom `json`). */
    fun readJson(resolver: ContentResolver, packageName: String, path: String): String {
        val uri = uri(packageName, path)
        resolver.query(uri, arrayOf(COLUMN_JSON), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) return cursor.getString(0)
        }
        throw IllegalStateException("Modbridge tidak mengembalikan data: $uri")
    }

    /**
     * Amati perubahan nilai tanpa polling: ContentObserver di atas URI `toggles`.
     * Provider memanggil `notifyChange` setiap nilai berubah.
     */
    fun observe(resolver: ContentResolver, packageName: String): Flow<Map<String, Any?>> = callbackFlow {
        val uri = uri(packageName, "toggles")
        fun emitNow() {
            runCatching {
                val json = JSONObject(readJson(resolver, packageName, "toggles"))
                val map = LinkedHashMap<String, Any?>()
                val keys = json.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    map[k] = json.opt(k)
                }
                trySend(map)
            }
        }
        val observer = object : android.database.ContentObserver(android.os.Handler(android.os.Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) = emitNow()
        }
        resolver.registerContentObserver(uri, true, observer)
        emitNow()
        awaitClose { resolver.unregisterContentObserver(observer) }
    }
}

/** Toggle hasil parse schema (dipakai validasi + editor). */
data class ModbridgeToggleDef(
    val id: String,
    val type: String,
    val label: String,
    val default: Any,
    val min: Double?,
    val max: Double?,
    val values: List<String>,
)

/** Parser schema v1 — kembalikan daftar toggle; lempar IllegalArgumentException bila invalid. */
fun parseModbridgeSchema(json: String): List<ModbridgeToggleDef> {
    val root = JSONObject(json)
    require(root.optInt("v") == 1) { "versi schema tidak didukung" }
    val arr = root.optJSONArray("toggles") ?: throw IllegalArgumentException("toggles wajib array")
    val out = ArrayList<ModbridgeToggleDef>()
    val seen = HashSet<String>()
    for (i in 0 until arr.length()) {
        val o = arr.getJSONObject(i)
        val id = o.getString("id")
        require(Regex("^[a-z][a-z0-9_]{0,39}$").matches(id)) { "id tidak valid: $id" }
        require(seen.add(id)) { "id duplikat: $id" }
        val type = o.getString("type")
        require(type in setOf("bool", "int", "float", "enum")) { "tipe tidak dikenal: $type" }
        val label = o.optString("label", id)
        require(o.has("default")) { "default wajib: $id" }
        val values = ArrayList<String>()
        if (type == "enum") {
            val va = o.optJSONArray("values") ?: throw IllegalArgumentException("values wajib: $id")
            for (j in 0 until va.length()) values.add(va.getString(j))
            require(values.isNotEmpty()) { "values kosong: $id" }
        }
        val rawDefault: Any = when (type) {
            "bool" -> o.getBoolean("default")
            "int" -> o.getInt("default")
            "float" -> o.getDouble("default")
            else -> o.getString("default")
        }
        val def = ModbridgeToggleDef(
            id = id,
            type = type,
            label = label,
            default = rawDefault,
            min = if (o.has("min")) o.getDouble("min") else null,
            max = if (o.has("max")) o.getDouble("max") else null,
            values = values,
        )
        validateValue(def, def.default)
        out.add(def)
    }
    require(out.isNotEmpty()) { "toggles kosong" }
    return out
}

/** Validasi tipe + batas/values; lempar IllegalArgumentException dengan pesan jelas. */
fun validateValue(def: ModbridgeToggleDef, value: Any): Any = when (def.type) {
    "bool" -> (value as? Boolean) ?: throw IllegalArgumentException("nilai bool harus true/false")
    "int" -> {
        val n = when (value) {
            is Int -> value
            is Long -> value.toInt()
            is Number -> {
                val d = value.toDouble()
                require(d == Math.floor(d)) { "nilai int harus bilangan bulat" }
                d.toInt()
            }
            else -> throw IllegalArgumentException("nilai int harus bilangan bulat")
        }
        require(def.min == null || n >= def.min) { "nilai $n di bawah min ${def.min}" }
        require(def.max == null || n <= def.max) { "nilai $n di atas max ${def.max}" }
        n
    }
    "float" -> {
        val n = (value as? Number)?.toDouble() ?: throw IllegalArgumentException("nilai float harus angka")
        require(def.min == null || n >= def.min) { "nilai $n di bawah min ${def.min}" }
        require(def.max == null || n <= def.max) { "nilai $n di atas max ${def.max}" }
        n
    }
    "enum" -> {
        val s = value as? String ?: throw IllegalArgumentException("nilai enum harus string")
        require(s in def.values) { "nilai '$s' tidak ada di values ${def.values}" }
        s
    }
    else -> throw IllegalArgumentException("tipe tidak dikenal: ${def.type}")
}

/**
 * Base class provider Modbridge. Subclass cukup:
 *   class MyModbridgeProvider : TinkerModBridgeProvider()
 *
 * Schema dibaca dari <meta-data android:name="com.tinker.modbridge.schema">.
 * Nilai disimpan di SharedPreferences + dipublikasikan lewat [values] StateFlow
 * dan ContentObserver (notifyChange) supaya app target bisa bereaksi real-time.
 */
abstract class TinkerModBridgeProvider : ContentProvider() {

    private val lock = Any()
    private lateinit var prefs: SharedPreferences
    private var schema: List<ModbridgeToggleDef> = emptyList()
    private var schemaJson: String = ""

    private val _values = MutableStateFlow<Map<String, Any>>(emptyMap())

    /** Nilai efektif terkini (default + override) — aman dibaca dari thread mana pun. */
    val values: StateFlow<Map<String, Any>> get() = _values

    override fun onCreate(): Boolean {
        val ctx = context?.applicationContext ?: return false
        prefs = ctx.getSharedPreferences(TinkerModBridge.PREFS_NAME, Context.MODE_PRIVATE)
        val meta = ctx.packageManager.getApplicationInfo(ctx.packageName, android.content.pm.PackageManager.GET_META_DATA)
            .metaData?.getString(TinkerModBridge.META_DATA_SCHEMA)
            ?: return false
        schemaJson = meta
        schema = parseModbridgeSchema(meta)
        _values.value = loadLocked()
        return true
    }

    private fun loadLocked(): Map<String, Any> {
        val out = LinkedHashMap<String, Any>()
        for (def in schema) {
            val raw = prefs.getString(def.id, null)
            val value = if (raw == null) {
                def.default
            } else {
                runCatching { validateValue(def, JSONObject(raw).opt("value")) }.getOrDefault(def.default)
            }
            out[def.id] = value
        }
        return out
    }

    private fun parseValue(def: ModbridgeToggleDef, body: String): Any {
        val root = JSONObject(body)
        require(root.has("value")) { "field 'value' wajib ada" }
        return validateValue(def, root.opt("value") ?: throw IllegalArgumentException("field 'value' wajib ada"))
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor {
        val path = uri.path?.trim('/') ?: ""
        val json = synchronized(lock) {
            when {
                path == "ping" -> JSONObject().put("ok", true).put("v", 1)
                    .put("name", context?.applicationInfo?.loadLabel(context!!.packageManager) ?: "app").toString()
                path == "schema" -> schemaJson
                path == "toggles" -> JSONObject().apply { _values.value.forEach { (k, v) -> put(k, v) } }.toString()
                path.startsWith("toggles/") -> {
                    val id = path.removePrefix("toggles/")
                    val value = _values.value[id] ?: throw IllegalArgumentException("toggle tidak dikenal: $id")
                    JSONObject().put("value", value).toString()
                }
                else -> throw IllegalArgumentException("route tidak dikenal: $path")
            }
        }
        val cols = projection?.takeIf { it.isNotEmpty() } ?: arrayOf(TinkerModBridge.COLUMN_JSON)
        return MatrixCursor(cols).apply { addRow(cols.map { if (it == TinkerModBridge.COLUMN_JSON) json else null }.toTypedArray()) }
    }

    /** PUT `{"value": ...}` → 1; invalid → IllegalArgumentException; lalu notifyChange. */
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int {
        val id = uri.path?.trim('/')?.removePrefix("toggles/")?.takeIf { it.isNotEmpty() && uri.path?.trim('/') != "toggles" }
            ?: throw IllegalArgumentException("update hanya untuk /toggles/<id>")
        val body = values?.getAsString(TinkerModBridge.VALUE_JSON)
            ?: throw IllegalArgumentException("body PUT wajib di kolom 'json'")
        synchronized(lock) {
            val def = schema.firstOrNull { it.id == id } ?: throw IllegalArgumentException("toggle tidak dikenal: $id")
            val parsed = parseValue(def, body)
            prefs.edit().putString(id, JSONObject().put("value", parsed).toString()).commit()
            _values.value = _values.value + (id to parsed)
        }
        context?.contentResolver?.notifyChange(uri, null)
        return 1
    }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        if (method != TinkerModBridge.METHOD_PUT) throw UnsupportedOperationException("method tidak didukung: $method")
        val id = arg ?: throw IllegalArgumentException("arg wajib toggle id")
        val body = extras?.getString(TinkerModBridge.COLUMN_JSON) ?: "{}"
        val def = synchronized(lock) { schema.firstOrNull { it.id == id } }
        val json = try {
            requireNotNull(def) { "toggle tidak dikenal: $id" }
            val parsed = parseValue(def, body)
            synchronized(lock) {
                prefs.edit().putString(id, JSONObject().put("value", parsed).toString()).commit()
                _values.value = _values.value + (id to parsed)
            }
            context?.contentResolver?.notifyChange(TinkerModBridge.uri(context!!.packageName, "toggles/$id"), null)
            JSONObject().put("ok", true).toString()
        } catch (e: Exception) {
            JSONObject().put("ok", false).put("error", e.message ?: "error").toString()
        }
        return Bundle().apply { putString(TinkerModBridge.COLUMN_JSON, json) }
    }

    override fun getType(uri: Uri): String = "application/vnd.tinker.modbridge+json"

    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException("insert tidak didukung")

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException("delete tidak didukung")
}
