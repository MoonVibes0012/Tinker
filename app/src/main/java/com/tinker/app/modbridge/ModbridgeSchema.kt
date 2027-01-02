package com.tinker.app.modbridge

import com.tinker.app.core.util.Result
import kotlin.math.floor

/** Tipe toggle yang didukung Modbridge schema v1. */
enum class ModToggleType(val wire: String) {
    BOOL("bool"),
    INT("int"),
    FLOAT("float"),
    ENUM("enum");

    companion object {
        fun fromWire(raw: String?): ModToggleType? = entries.firstOrNull { it.wire == raw }
    }
}

/** Nilai satu toggle — satu tipe per [ModToggleType]. */
sealed interface ModValue {
    data class BoolValue(val value: Boolean) : ModValue
    data class IntValue(val value: Int) : ModValue
    data class FloatValue(val value: Double) : ModValue
    data class EnumValue(val value: String) : ModValue

    /** Representasi JSON-native untuk org.json / ContentValues. */
    fun toJsonAny(): Any = when (this) {
        is BoolValue -> value
        is IntValue -> value
        is FloatValue -> value
        is EnumValue -> value
    }
}

/** Satu toggle dalam schema: id unik, label, tipe, default, batas (int/float) atau values (enum). */
data class ModToggle(
    val id: String,
    val type: ModToggleType,
    val label: String,
    val defaultValue: ModValue,
    /** Batas bawah untuk int/float; null untuk bool/enum. */
    val min: Double? = null,
    /** Batas atas untuk int/float; null untuk bool/enum. */
    val max: Double? = null,
    /** Pilihan untuk enum; kosong untuk tipe lain. */
    val values: List<String> = emptyList(),
) {
    /**
     * Apakah [value] boleh dipakai untuk toggle ini (tipe cocok + dalam batas /
     * termasuk values). Dipakai untuk memvalidasi PUT dan nilai preset/template.
     */
    fun accepts(value: ModValue): Boolean {
        return when (type) {
            ModToggleType.BOOL -> value is ModValue.BoolValue
            ModToggleType.INT -> {
                if (value !is ModValue.IntValue) return false
                val lo = min?.toInt() ?: Int.MIN_VALUE
                val hi = max?.toInt() ?: Int.MAX_VALUE
                value.value in lo..hi
            }
            ModToggleType.FLOAT -> {
                if (value !is ModValue.FloatValue) return false
                val v = value.value
                !v.isNaN() && !v.isInfinite() && v >= (min ?: Double.NEGATIVE_INFINITY) && v <= (max ?: Double.POSITIVE_INFINITY)
            }
            ModToggleType.ENUM -> value is ModValue.EnumValue && value.value in values
        }
    }
}

/**
 * Schema Modbridge v1 — dibaca dari meta-data `com.tinker.modbridge.schema`
 * atau dari `content://<pkg>.tinker.modbridge/schema`.
 */
data class ModbridgeSchema(
    val version: Int = VERSION,
    val name: String,
    val toggles: List<ModToggle>,
    /** Rev G.1: schema ditanam injector Tinker ("Suntik SDK paksa"), bukan SDK source. */
    val injected: Boolean = false,
    /** Rev G.1: semua toggle hanya stub — nilai tersimpan tapi tidak mengubah perilaku app. */
    val stubs: Boolean = false,
    /** Rev G.1: jumlah hook aktif (Mode B LSPatch / Mode C Dex Patch); null untuk schema SDK biasa. */
    val hooksActive: Int? = null,
    /** Rev G.2: mode injector yang menanam schema ini (`"dex_patch"` untuk Mode C); null untuk SDK/Mode A/B. */
    val mode: String? = null,
) {
    /** Chip status yang jujur untuk schema hasil suntikan (null = schema SDK biasa). */
    fun injectedStatusLabel(): String? = when {
        !injected -> null
        mode == MODE_DEX_PATCH -> "Dex patch — ${hooksActive ?: 0} method aktif"
        stubs -> "Injected stub — ${toggles.size} toggle (stub)"
        hooksActive != null -> "LSPatch hook — $hooksActive hook aktif"
        else -> "Injected — ${toggles.size} toggle"
    }

    fun toggle(id: String): ModToggle? = toggles.firstOrNull { it.id == id }

    fun ids(): List<String> = toggles.map { it.id }

    /** Nilai default semua toggle (urutan schema). */
    fun defaults(): Map<String, ModValue> = toggles.associate { it.id to it.defaultValue }

    /** Ambil hanya nilai yang valid untuk schema ini; id asing / nilai invalid dibuang. */
    fun sanitize(values: Map<String, ModValue>): Map<String, ModValue> {
        val out = LinkedHashMap<String, ModValue>()
        for (toggle in toggles) {
            val v = values[toggle.id]
            if (v != null && toggle.accepts(v)) out[toggle.id] = v
        }
        return out
    }

    /** Default dulu, lalu timpa dengan nilai valid dari [overrides]. */
    fun merge(overrides: Map<String, ModValue>): Map<String, ModValue> {
        val out = LinkedHashMap(defaults())
        out.putAll(sanitize(overrides))
        return out
    }

    companion object {
        const val VERSION = 1
        const val MAX_TOGGLES = 64
        const val MODE_DEX_PATCH = "dex_patch"
        val ID_REGEX = Regex("^[a-z][a-z0-9_]{0,39}$")
    }
}

/** Route URI Modbridge. */
sealed interface ModbridgeRoute {
    data object Ping : ModbridgeRoute
    data object Schema : ModbridgeRoute
    data object Toggles : ModbridgeRoute
    data class Toggle(val id: String) : ModbridgeRoute
    data object Unknown : ModbridgeRoute
}

/** Konstanta kontrak Modbridge (dipakai provider Tinker, SDK snippet, dan Mod Menu). */
object ModbridgeContract {
    const val PERMISSION = "com.tinker.permission.MODBRIDGE"
    const val META_DATA_SCHEMA = "com.tinker.modbridge.schema"
    const val AUTHORITY_SUFFIX = ".tinker.modbridge"

    /** Kolom tunggal MatrixCursor untuk semua respons query. */
    const val COLUMN_JSON = "json"

    /** Key ContentValues untuk body PUT `{"value": ...}` (ContentResolver.update). */
    const val VALUE_JSON = "json"

    /** Method ContentProvider.call untuk PUT yang mengembalikan envelope {ok:...}. */
    const val METHOD_PUT = "put"
    const val EXTRA_JSON = "json"

    fun authority(pkg: String): String = "$pkg$AUTHORITY_SUFFIX"

    fun ping(pkg: String): String = "content://${authority(pkg)}/ping"

    fun schema(pkg: String): String = "content://${authority(pkg)}/schema"

    fun toggles(pkg: String): String = "content://${authority(pkg)}/toggles"

    fun toggle(pkg: String, id: String): String = "content://${authority(pkg)}/toggles/$id"

    /** Parse path URI (`ping`, `schema`, `toggles`, `toggles/<id>`). */
    fun parsePath(path: String?): ModbridgeRoute {
        val clean = path?.trim('/') ?: return ModbridgeRoute.Unknown
        if (clean.isEmpty()) return ModbridgeRoute.Unknown
        val parts = clean.split('/')
        return when {
            parts.size == 1 && parts[0] == "ping" -> ModbridgeRoute.Ping
            parts.size == 1 && parts[0] == "schema" -> ModbridgeRoute.Schema
            parts.size == 1 && parts[0] == "toggles" -> ModbridgeRoute.Toggles
            parts.size == 2 && parts[0] == "toggles" && parts[1].isNotBlank() -> ModbridgeRoute.Toggle(parts[1])
            else -> ModbridgeRoute.Unknown
        }
    }
}

/**
 * Parser + serializer JSON Modbridge v1. Semua error dikembalikan sebagai
 * [Result.Error] dengan pesan yang bisa ditampilkan — tidak melempar.
 */
object ModbridgeJson {

    fun parseSchema(json: String): Result<ModbridgeSchema> {
        val root = try {
            org.json.JSONObject(json)
        } catch (e: Exception) {
            return Result.Error("JSON schema tidak valid: ${e.message ?: "parse gagal"}")
        }
        return parseSchema(root)
    }

    fun parseSchema(root: org.json.JSONObject): Result<ModbridgeSchema> {
        val v = root.opt("v")
        if (v !is Number || v.toDouble() != ModbridgeSchema.VERSION.toDouble()) {
            return Result.Error("versi schema tidak didukung: ${v ?: "tidak ada"} (harus v=1)")
        }
        val name = root.opt("name") as? String
        if (name.isNullOrBlank()) return Result.Error("name schema kosong")
        val arr = root.optJSONArray("toggles")
            ?: return Result.Error("toggles harus berupa array")
        if (arr.length() == 0) return Result.Error("toggles kosong — minimal 1 toggle")
        if (arr.length() > ModbridgeSchema.MAX_TOGGLES) {
            return Result.Error("terlalu banyak toggle: ${arr.length()} (maks ${ModbridgeSchema.MAX_TOGGLES})")
        }
        val toggles = ArrayList<ModToggle>(arr.length())
        val seen = HashSet<String>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: return Result.Error("toggle[$i] bukan object")
            val parsed = parseToggle(obj, i)
            if (parsed is Result.Error) return parsed
            val toggle = (parsed as Result.Success).data
            if (!seen.add(toggle.id)) return Result.Error("id toggle duplikat: ${toggle.id}")
            toggles.add(toggle)
        }
        val injected = root.optBoolean("injected", false)
        val stubs = root.optBoolean("stubs", false)
        val hooksActive = (root.opt("hooks_active") as? Number)?.toInt()?.takeIf { it >= 0 }
        val mode = (root.opt("mode") as? String)?.trim()?.takeIf { it.isNotEmpty() }
        return Result.Success(
            ModbridgeSchema(
                version = ModbridgeSchema.VERSION,
                name = name,
                toggles = toggles,
                injected = injected,
                stubs = stubs,
                hooksActive = hooksActive,
                mode = mode,
            ),
        )
    }

    private fun parseToggle(obj: org.json.JSONObject, index: Int): Result<ModToggle> {
        val id = obj.opt("id") as? String
            ?: return Result.Error("toggle[$index]: id wajib string")
        if (!ModbridgeSchema.ID_REGEX.matches(id)) {
            return Result.Error("toggle[$index]: id '$id' tidak valid (lowercase, angka, underscore; maks 40)")
        }
        val label = obj.opt("label") as? String
        if (label.isNullOrBlank()) return Result.Error("toggle '$id': label kosong")
        val typeRaw = obj.opt("type") as? String
        val type = ModToggleType.fromWire(typeRaw)
            ?: return Result.Error("toggle '$id': tipe tidak dikenal '${typeRaw ?: ""}'")
        if (!obj.has("default")) return Result.Error("toggle '$id': default wajib ada")
        val defRaw = obj.opt("default")

        return when (type) {
            ModToggleType.BOOL -> {
                if (defRaw !is Boolean) return Result.Error("toggle '$id': default bool harus true/false")
                Result.Success(ModToggle(id, type, label, ModValue.BoolValue(defRaw)))
            }

            ModToggleType.INT -> {
                val def = asInt(defRaw) ?: return Result.Error("toggle '$id': default int harus bilangan bulat")
                val minRaw = obj.opt("min")
                val maxRaw = obj.opt("max")
                val min = asInt(minRaw) ?: return Result.Error("toggle '$id': min int wajib ada")
                val max = asInt(maxRaw) ?: return Result.Error("toggle '$id': max int wajib ada")
                if (min >= max) return Result.Error("toggle '$id': min ($min) harus < max ($max)")
                if (def !in min..max) return Result.Error("toggle '$id': default $def di luar rentang $min..$max")
                Result.Success(
                    ModToggle(id, type, label, ModValue.IntValue(def), min.toDouble(), max.toDouble()),
                )
            }

            ModToggleType.FLOAT -> {
                val def = asDouble(defRaw) ?: return Result.Error("toggle '$id': default float harus angka")
                val min = asDouble(obj.opt("min")) ?: return Result.Error("toggle '$id': min float wajib ada")
                val max = asDouble(obj.opt("max")) ?: return Result.Error("toggle '$id': max float wajib ada")
                if (min >= max) return Result.Error("toggle '$id': min ($min) harus < max ($max)")
                if (def < min || def > max) return Result.Error("toggle '$id': default $def di luar rentang $min..$max")
                Result.Success(ModToggle(id, type, label, ModValue.FloatValue(def), min, max))
            }

            ModToggleType.ENUM -> {
                val valuesArr = obj.optJSONArray("values")
                    ?: return Result.Error("toggle '$id': values enum harus array")
                if (valuesArr.length() == 0) return Result.Error("toggle '$id': values enum kosong")
                val values = ArrayList<String>(valuesArr.length())
                for (j in 0 until valuesArr.length()) {
                    val s = valuesArr.opt(j) as? String
                    if (s.isNullOrBlank()) return Result.Error("toggle '$id': values[$j] harus string tidak kosong")
                    if (s in values) return Result.Error("toggle '$id': values duplikat '$s'")
                    values.add(s)
                }
                if (defRaw !is String || defRaw !in values) {
                    return Result.Error("toggle '$id': default enum harus salah satu dari values")
                }
                Result.Success(ModToggle(id, type, label, ModValue.EnumValue(defRaw), values = values))
            }
        }
    }

    /** Serialize schema ke JSON (round-trip dengan [parseSchema]). */
    fun schemaToJson(schema: ModbridgeSchema): String {
        val root = org.json.JSONObject()
        root.put("v", schema.version)
        root.put("name", schema.name)
        if (schema.injected) root.put("injected", true)
        if (schema.stubs) root.put("stubs", true)
        schema.hooksActive?.let { root.put("hooks_active", it) }
        schema.mode?.let { root.put("mode", it) }
        val arr = org.json.JSONArray()
        for (t in schema.toggles) {
            val o = org.json.JSONObject()
            o.put("id", t.id)
            o.put("type", t.type.wire)
            o.put("label", t.label)
            o.put("default", t.defaultValue.toJsonAny())
            when (t.type) {
                ModToggleType.INT -> {
                    o.put("min", t.min?.toInt() ?: 0)
                    o.put("max", t.max?.toInt() ?: 0)
                }
                ModToggleType.FLOAT -> {
                    o.put("min", t.min ?: 0.0)
                    o.put("max", t.max ?: 0.0)
                }
                ModToggleType.ENUM -> {
                    val vals = org.json.JSONArray()
                    t.values.forEach { vals.put(it) }
                    o.put("values", vals)
                }
                ModToggleType.BOOL -> Unit
            }
            arr.put(o)
        }
        root.put("toggles", arr)
        return root.toString()
    }

    /**
     * Parse body PUT `{"value": ...}` sesuai tipe toggle. Tipe harus cocok
     * persis (bool bukan angka, int harus bulat, float angka, enum string) dan
     * nilai harus dalam batas/values.
     */
    fun parsePutValue(toggle: ModToggle, body: String): Result<ModValue> {
        val root = try {
            org.json.JSONObject(body)
        } catch (e: Exception) {
            return Result.Error("body PUT bukan JSON valid")
        }
        if (!root.has("value")) return Result.Error("field 'value' wajib ada")
        val raw = root.opt("value")
        val value: ModValue = when (toggle.type) {
            ModToggleType.BOOL -> {
                if (raw !is Boolean) return Result.Error("nilai bool harus true/false")
                ModValue.BoolValue(raw)
            }
            ModToggleType.INT -> {
                val n = asInt(raw) ?: return Result.Error("nilai int harus bilangan bulat")
                ModValue.IntValue(n)
            }
            ModToggleType.FLOAT -> {
                val n = asDouble(raw) ?: return Result.Error("nilai float harus angka")
                ModValue.FloatValue(n)
            }
            ModToggleType.ENUM -> {
                if (raw !is String) return Result.Error("nilai enum harus string")
                ModValue.EnumValue(raw)
            }
        }
        if (!toggle.accepts(value)) {
            return Result.Error(
                when (toggle.type) {
                    ModToggleType.INT -> "nilai ${(value as ModValue.IntValue).value} di luar rentang ${rangeText(toggle)}"
                    ModToggleType.FLOAT -> "nilai ${(value as ModValue.FloatValue).value} di luar rentang ${rangeText(toggle)}"
                    ModToggleType.ENUM -> "nilai '${(value as ModValue.EnumValue).value}' tidak ada di values ${toggle.values}"
                    ModToggleType.BOOL -> "nilai tidak valid"
                },
            )
        }
        return Result.Success(value)
    }

    fun encodePutValue(value: ModValue): String = org.json.JSONObject().put("value", value.toJsonAny()).toString()

    fun encodeValue(value: ModValue): String = org.json.JSONObject().put("value", value.toJsonAny()).toString()

    fun encodePing(schema: ModbridgeSchema): String = org.json.JSONObject()
        .put("ok", true)
        .put("v", schema.version)
        .put("name", schema.name)
        .toString()

    /** `{id: value, ...}` — hanya toggle yang ada di schema, fallback default. */
    fun encodeToggles(schema: ModbridgeSchema, values: Map<String, ModValue>): String {
        val merged = schema.merge(values)
        val out = org.json.JSONObject()
        for (t in schema.toggles) out.put(t.id, merged[t.id]!!.toJsonAny())
        return out.toString()
    }

    fun encodeOk(): String = org.json.JSONObject().put("ok", true).toString()

    fun encodeError(message: String): String = org.json.JSONObject().put("ok", false).put("error", message).toString()

    /** `{ok:true}` atau `{ok:false,error}` — dipakai provider untuk respons update/call. */
    fun encodeResult(result: Result<Unit>): String = when (result) {
        is Result.Success -> encodeOk()
        is Result.Error -> encodeError(result.message)
    }

    /** Baca satu nilai JSON bertipe apa adanya (untuk parsing preset/template). */
    fun valueFromJsonAny(raw: Any?): ModValue? = when (raw) {
        is Boolean -> ModValue.BoolValue(raw)
        is Int -> ModValue.IntValue(raw)
        is Long -> if (raw in Int.MIN_VALUE..Int.MAX_VALUE) ModValue.IntValue(raw.toInt()) else null
        is Number -> ModValue.FloatValue(raw.toDouble())
        is String -> ModValue.EnumValue(raw)
        else -> null
    }

    /** Coerce nilai JSON ke tipe toggle (dipakai preset/template; ketat: int hanya dari bilangan bulat). */
    fun coerce(toggle: ModToggle, raw: Any?): ModValue? {
        val value = when (toggle.type) {
            ModToggleType.BOOL -> if (raw is Boolean) ModValue.BoolValue(raw) else null
            ModToggleType.INT -> asInt(raw)?.let { ModValue.IntValue(it) }
            ModToggleType.FLOAT -> asDouble(raw)?.let { ModValue.FloatValue(it) }
            ModToggleType.ENUM -> if (raw is String) ModValue.EnumValue(raw) else null
        } ?: return null
        return if (toggle.accepts(value)) value else null
    }

    private fun rangeText(toggle: ModToggle): String {
        val lo = toggle.min?.let { if (toggle.type == ModToggleType.INT) it.toInt().toString() else it.toString() }
        val hi = toggle.max?.let { if (toggle.type == ModToggleType.INT) it.toInt().toString() else it.toString() }
        return "$lo..$hi"
    }

    private fun asInt(raw: Any?): Int? = when (raw) {
        is Int -> raw
        is Long -> if (raw in Int.MIN_VALUE..Int.MAX_VALUE) raw.toInt() else null
        is Number -> {
            val d = raw.toDouble()
            if (!d.isNaN() && !d.isInfinite() && floor(d) == d && d >= Int.MIN_VALUE && d <= Int.MAX_VALUE) d.toInt() else null
        }
        else -> null
    }

    private fun asDouble(raw: Any?): Double? = when (raw) {
        is Number -> raw.toDouble().takeIf { !it.isNaN() && !it.isInfinite() }
        else -> null
    }
}
