package com.tinker.app.feature.modmenu

import com.tinker.app.modbridge.ModValue
import com.tinker.app.modbridge.ModbridgeJson
import com.tinker.app.modbridge.ModbridgeSchema
import org.json.JSONObject

/** Template toggle siap pakai (assets/modbridge/templates.json). */
data class ModTemplate(
    val name: String,
    val map: Map<String, ModValue>,
)

/**
 * Hasil pencocokan template ke schema target: id yang cocok diterapkan, id
 * yang tidak ada (atau tipe/nilainya tidak valid) di-skip + catatan UI.
 */
data class TemplateMatch(
    val template: ModTemplate,
    /** Nilai akhir = default schema ditimpa template yang cocok. */
    val values: Map<String, ModValue>,
    val applied: List<String>,
    val skipped: List<String>,
    /** Contoh: "Template akan set 3 dari 5 toggle; 2 tidak tersedia" (null bila semua cocok). */
    val note: String?,
)

object ModTemplates {
    const val ASSET_PATH = "modbridge/templates.json"

    /** Parse `{"templates":[{"name":..,"map":{..}}]}`; entri rusak dilewati. */
    fun parse(json: String): List<ModTemplate> {
        val root = try {
            JSONObject(json)
        } catch (e: Exception) {
            return emptyList()
        }
        val arr = root.optJSONArray("templates") ?: return emptyList()
        val out = ArrayList<ModTemplate>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val name = o.optString("name", "").trim()
            if (name.isEmpty()) continue
            val mapObj = o.optJSONObject("map") ?: JSONObject()
            val map = LinkedHashMap<String, ModValue>()
            val keys = mapObj.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                ModbridgeJson.valueFromJsonAny(mapObj.opt(key))?.let { map[key] = it }
            }
            out.add(ModTemplate(name, map))
        }
        return out
    }

    /**
     * Cocokkan [template] ke [schema] by id. Id yang tidak ada di schema atau
     * nilainya tidak valid untuk tipe toggle di-skip (tetap pakai default).
     */
    fun match(template: ModTemplate, schema: ModbridgeSchema): TemplateMatch {
        val values = LinkedHashMap(schema.defaults())
        val applied = ArrayList<String>()
        // Iterasi schema → urutan `applied` deterministik (urutan toggle target).
        for (toggle in schema.toggles) {
            val raw = template.map[toggle.id] ?: continue
            val coerced = ModbridgeJson.coerce(toggle, raw.toJsonAny()) ?: continue
            values[toggle.id] = coerced
            applied.add(toggle.id)
        }
        // Id template yang tidak ada di schema atau nilainya invalid → skip.
        val skipped = template.map.keys.filter { it !in applied }.sorted()
        val total = template.map.size
        val note = if (skipped.isEmpty()) {
            null
        } else {
            "Template akan set ${applied.size} dari $total toggle; ${skipped.size} tidak tersedia"
        }
        return TemplateMatch(template, values, applied, skipped, note)
    }
}
