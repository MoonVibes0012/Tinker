package com.tinker.app.data.inject

import com.tinker.app.core.util.Result
import com.tinker.app.modbridge.ModToggle
import com.tinker.app.modbridge.ModToggleType
import com.tinker.app.modbridge.ModValue
import com.tinker.app.modbridge.ModbridgeJson
import com.tinker.app.modbridge.ModbridgeSchema
import org.json.JSONArray
import org.json.JSONObject

/** Jenis hook yang didukung TinkerHookModule (Rev G.1). */
enum class HookRuleKind(val wire: String, val label: String) {
    /** Override nilai return method (semua overload dengan tipe return cocok). */
    METHOD_RETURN("method_return", "Method return"),

    /** Set nilai field (static saat hook dipasang; instance setelah constructor / sebelum method). */
    FIELD_SET("field_set", "Field set");

    companion object {
        fun fromWire(raw: String?): HookRuleKind? = entries.firstOrNull { it.wire == raw }
    }
}

/** Tipe nilai rule — dipetakan ke tipe Java (boolean/int/float/String). */
enum class HookValueType(val wire: String) {
    BOOL("bool"),
    INT("int"),
    FLOAT("float"),
    STRING("string");

    companion object {
        fun fromWire(raw: String?): HookValueType? = entries.firstOrNull { it.wire == raw }
    }
}

/** Nilai rule yang bertipe. */
sealed interface HookValue {
    val type: HookValueType
    fun toJsonAny(): Any
    fun display(): String

    data class BoolValue(val value: Boolean) : HookValue {
        override val type: HookValueType get() = HookValueType.BOOL
        override fun toJsonAny(): Any = value
        override fun display(): String = value.toString()
    }

    data class IntValue(val value: Int) : HookValue {
        override val type: HookValueType get() = HookValueType.INT
        override fun toJsonAny(): Any = value
        override fun display(): String = value.toString()
    }

    data class FloatValue(val value: Double) : HookValue {
        override val type: HookValueType get() = HookValueType.FLOAT
        override fun toJsonAny(): Any = value
        override fun display(): String = value.toString()
    }

    data class StrValue(val value: String) : HookValue {
        override val type: HookValueType get() = HookValueType.STRING
        override fun toJsonAny(): Any = value
        override fun display(): String = value
    }
}

/**
 * Satu rule hook LSPatch untuk target (Rev G.1).
 *
 * - [id] `rule_<n>` — sekaligus id toggle di schema Modbridge hasil suntikan
 *   (kunci SharedPreferences `tinker_hook_config` yang dibaca modul).
 * - [kind] `method_return` (class + nama method + tipe return + nilai) atau
 *   `field_set` (class + nama field + tipe + nilai).
 */
data class HookRule(
    val id: String,
    val kind: HookRuleKind,
    val className: String,
    val member: String,
    val value: HookValue,
    val label: String,
) {
    val valueType: HookValueType get() = value.type

    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("kind", kind.wire)
        .put("class", className)
        .put("member", member)
        .put("value_type", valueType.wire)
        .put("value", value.toJsonAny())
        .put("label", label)

    companion object {
        fun fromJson(o: JSONObject): HookRule? {
            val id = o.optString("id", "").trim()
            val kind = HookRuleKind.fromWire(o.optString("kind", "")) ?: return null
            val className = o.optString("class", "").trim()
            val member = o.optString("member", "").trim()
            val valueType = HookValueType.fromWire(o.optString("value_type", "")) ?: return null
            if (id.isEmpty() || className.isEmpty() || member.isEmpty()) return null
            val raw = o.opt("value")
            val value: HookValue = when (valueType) {
                HookValueType.BOOL -> if (raw is Boolean) HookValue.BoolValue(raw) else return null
                HookValueType.INT -> when (raw) {
                    is Int -> HookValue.IntValue(raw)
                    is Long -> if (raw in Int.MIN_VALUE..Int.MAX_VALUE) HookValue.IntValue(raw.toInt()) else return null
                    else -> return null
                }
                HookValueType.FLOAT -> if (raw is Number) HookValue.FloatValue(raw.toDouble()) else return null
                HookValueType.STRING -> if (raw is String) HookValue.StrValue(raw) else return null
            }
            val label = o.optString("label", "").trim().ifEmpty { defaultLabel(kind, className, member, value) }
            return HookRule(id, kind, className, member, value, label)
        }

        fun defaultLabel(kind: HookRuleKind, className: String, member: String, value: HookValue): String {
            val simple = className.substringAfterLast('.')
            val text = when (kind) {
                HookRuleKind.METHOD_RETURN -> "$simple.$member → ${value.display()}"
                HookRuleKind.FIELD_SET -> "$simple.$member = ${value.display()}"
            }
            return if (text.length <= HookRules.MAX_LABEL) text else text.take(HookRules.MAX_LABEL - 1) + "…"
        }
    }
}

/** Draf rule tervalidasi (sebelum diberi id + label). */
data class HookRuleDraft(
    val kind: HookRuleKind,
    val className: String,
    val member: String,
    val value: HookValue,
)

/**
 * Validasi + serialisasi + schema builder untuk rules hook (murni Kotlin,
 * tanpa Android — diuji di JVM).
 */
object HookRules {
    const val MAX_RULES = 16
    const val MAX_LABEL = 96
    const val MAX_STRING_VALUE = 120
    const val MODULE_NAME = "TinkerHookModule"
    const val RULES_JSON_VERSION = 1

    /** `com.foo.Bar` atau `com.foo.Outer$Inner` — minimal 1 titik, tanpa spasi. */
    val CLASS_REGEX = Regex("^[A-Za-z_$][A-Za-z0-9_$]*(\\.[A-Za-z_$][A-Za-z0-9_$]*)+$")

    /** Nama method/field Java. */
    val MEMBER_REGEX = Regex("^[A-Za-z_$][A-Za-z0-9_$]*$")

    val ID_REGEX = Regex("^rule_[0-9]{1,3}$")

    const val MAX_FLOAT_ABS = 1_000_000_000.0
    const val INT_RANGE_SPAN = 16
    const val FLOAT_RANGE_SPAN = 1.0

    /**
     * Validasi input editor → [HookRuleDraft] atau [Result.Error] dengan pesan
     * yang bisa ditampilkan langsung di UI.
     */
    fun draft(kind: HookRuleKind, classNameRaw: String, memberRaw: String, valueType: HookValueType, valueRaw: String): Result<HookRuleDraft> {
        val className = classNameRaw.trim()
        if (className.isEmpty()) return Result.Error("Nama class wajib diisi (contoh: com.tinker.app.modbridge.ModbridgeSelf).")
        if (className.length > 240) return Result.Error("Nama class terlalu panjang (maks 240).")
        if (!CLASS_REGEX.matches(className)) {
            return Result.Error("Nama class tidak valid: $className (format com.paket.Class, tanpa spasi).")
        }
        val member = memberRaw.trim()
        if (member.isEmpty()) return Result.Error("Nama ${if (kind == HookRuleKind.METHOD_RETURN) "method" else "field"} wajib diisi.")
        if (member.length > 120) return Result.Error("Nama member terlalu panjang (maks 120).")
        if (!MEMBER_REGEX.matches(member)) {
            return Result.Error("Nama member tidak valid: $member (huruf/angka/_/$, tidak diawali angka).")
        }
        val raw = valueRaw.trim()
        val value: HookValue = when (valueType) {
            HookValueType.BOOL -> when (raw.lowercase()) {
                "true", "1", "ya" -> HookValue.BoolValue(true)
                "false", "0", "tidak" -> HookValue.BoolValue(false)
                else -> return Result.Error("Nilai bool harus true atau false.")
            }
            HookValueType.INT -> {
                val n = raw.toIntOrNull() ?: return Result.Error("Nilai int harus bilangan bulat (contoh: 16).")
                HookValue.IntValue(n)
            }
            HookValueType.FLOAT -> {
                val d = raw.toDoubleOrNull()
                if (d == null || d.isNaN() || d.isInfinite()) return Result.Error("Nilai float harus angka (contoh: 1.5).")
                if (d < -MAX_FLOAT_ABS || d > MAX_FLOAT_ABS) return Result.Error("Nilai float di luar jangkauan (±$MAX_FLOAT_ABS).")
                HookValue.FloatValue(d)
            }
            HookValueType.STRING -> {
                if (raw.isEmpty()) return Result.Error("Nilai string wajib diisi.")
                if (raw.length > MAX_STRING_VALUE) return Result.Error("Nilai string terlalu panjang (maks $MAX_STRING_VALUE).")
                if (raw.any { it.code < 0x20 }) return Result.Error("Nilai string tidak boleh berisi karakter kontrol.")
                HookValue.StrValue(raw)
            }
        }
        return Result.Success(HookRuleDraft(kind, className, member, value))
    }

    /** Id berikutnya: `rule_<max+1>` yang belum dipakai. */
    fun nextId(existing: List<HookRule>): String {
        val used = existing.map { it.id }.toSet()
        var n = (existing.mapNotNull { it.id.removePrefix("rule_").toIntOrNull() }.maxOrNull() ?: 0) + 1
        while ("rule_$n" in used) n++
        return "rule_$n"
    }

    /** Tambah [draft] ke [rules] (maks [MAX_RULES]); id + label dibentuk otomatis. */
    fun add(rules: List<HookRule>, draft: HookRuleDraft): Result<List<HookRule>> {
        if (rules.size >= MAX_RULES) return Result.Error("Maksimal $MAX_RULES rule per target.")
        val id = nextId(rules)
        val label = HookRule.defaultLabel(draft.kind, draft.className, draft.member, draft.value)
        val rule = HookRule(id, draft.kind, draft.className, draft.member, draft.value, label)
        return Result.Success(rules + rule)
    }

    fun remove(rules: List<HookRule>, id: String): List<HookRule> = rules.filterNot { it.id == id }

    /**
     * Schema Modbridge untuk rules: satu toggle per rule, `id = rule.id`.
     *
     * Pemetaan tipe: bool→bool; int→int dengan rentang `nilai±16`; float→float
     * rentang `nilai±1.0`; string→enum dengan satu nilai (informatif — nilai
     * string tidak bisa diubah dari overlay karena schema v1 tak punya input teks).
     */
    fun schema(name: String, rules: List<HookRule>): ModbridgeSchema {
        val cleanName = name.trim().ifEmpty { "Tinker" }.take(48)
        val toggles = rules.map { rule ->
            when (val v = rule.value) {
                is HookValue.BoolValue -> ModToggle(rule.id, ModToggleType.BOOL, rule.label, ModValue.BoolValue(v.value))
                is HookValue.IntValue -> {
                    val lo = (v.value.toLong() - INT_RANGE_SPAN).coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt()
                    val hi = (v.value.toLong() + INT_RANGE_SPAN).coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt()
                    ModToggle(rule.id, ModToggleType.INT, rule.label, ModValue.IntValue(v.value), lo.toDouble(), hi.toDouble())
                }
                is HookValue.FloatValue -> {
                    val lo = (v.value - FLOAT_RANGE_SPAN).coerceIn(-MAX_FLOAT_ABS, MAX_FLOAT_ABS)
                    val hi = (v.value + FLOAT_RANGE_SPAN).coerceIn(-MAX_FLOAT_ABS, MAX_FLOAT_ABS)
                    ModToggle(rule.id, ModToggleType.FLOAT, rule.label, ModValue.FloatValue(v.value), minOf(lo, v.value), maxOf(hi, v.value))
                }
                is HookValue.StrValue -> ModToggle(rule.id, ModToggleType.ENUM, rule.label, ModValue.EnumValue(v.value), values = listOf(v.value))
            }
        }
        return ModbridgeSchema(
            version = ModbridgeSchema.VERSION,
            name = cleanName,
            toggles = toggles,
            injected = true,
            stubs = false,
            hooksActive = rules.size,
        )
    }

    /**
     * Isi `assets/tinker_modbridge/rules.json` yang di-embed ke APK hasil
     * injeksi Mode B: `{"v":1,"module":"TinkerHookModule","rules":[...],
     * "schema":{...}}`. Modul membaca `rules`; injector Rust menyalin `schema`
     * ke meta-data manifest.
     */
    fun encodeRulesJson(rules: List<HookRule>, schema: ModbridgeSchema): String {
        val root = JSONObject()
        root.put("v", RULES_JSON_VERSION)
        root.put("module", MODULE_NAME)
        val arr = JSONArray()
        rules.forEach { arr.put(it.toJson()) }
        root.put("rules", arr)
        root.put("schema", JSONObject(ModbridgeJson.schemaToJson(schema)))
        return root.toString()
    }

    /** Isi berkas simpanan per-target: `{"v":1,"rules":[...]}`. */
    fun encodeStore(rules: List<HookRule>): String {
        val root = JSONObject()
        root.put("v", RULES_JSON_VERSION)
        val arr = JSONArray()
        rules.forEach { arr.put(it.toJson()) }
        root.put("rules", arr)
        return root.toString()
    }

    /** Parse daftar rule dari `{"v":1,"rules":[...]}` (atau root berisi `rules`). */
    fun parseStore(text: String): List<HookRule> = try {
        val root = JSONObject(text)
        val arr = root.optJSONArray("rules") ?: return emptyList()
        val out = ArrayList<HookRule>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            HookRule.fromJson(o)?.let { out.add(it) }
            if (out.size >= MAX_RULES) break
        }
        out
    } catch (e: Exception) {
        emptyList()
    }
}

/**
 * Preset "Self-demo hook" — menarget method/field Tinker sendiri supaya
 * mekanisme Mode B bisa dibuktikan tanpa app lain:
 *
 * 1. `ModbridgeSelf.resolveFastLogMonoDp` → return `16` (int): ukuran font
 *    mono FastLog dipaksa 16dp (terlihat di layar FastLog Own).
 * 2. `TinkerLog.verboseEnabled` → set `true` (bool, field static): log verbose
 *    (`TinkerLog.v`) ikut tercatat → muncul di FastLog Own live.
 */
object SelfDemoPreset {
    const val TARGET_PACKAGE = "com.tinker.app"
    const val RULE_MONO_DP_ID = "rule_1"
    const val RULE_VERBOSE_ID = "rule_2"
    const val MONO_DP_VALUE = 16

    fun rules(): List<HookRule> = listOf(
        HookRule(
            id = RULE_MONO_DP_ID,
            kind = HookRuleKind.METHOD_RETURN,
            className = "com.tinker.app.modbridge.ModbridgeSelf",
            member = "resolveFastLogMonoDp",
            value = HookValue.IntValue(MONO_DP_VALUE),
            label = "FastLog mono → 16dp",
        ),
        HookRule(
            id = RULE_VERBOSE_ID,
            kind = HookRuleKind.FIELD_SET,
            className = "com.tinker.app.core.log.TinkerLog",
            member = "verboseEnabled",
            value = HookValue.BoolValue(true),
            label = "TinkerLog verbose → true",
        ),
    )
}
