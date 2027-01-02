package com.tinker.app.data.inject

import com.tinker.app.core.util.Result
import com.tinker.app.modbridge.ModToggleType
import com.tinker.app.modbridge.ModValue
import com.tinker.app.modbridge.ModbridgeJson
import com.tinker.app.feature.modmenu.ModMenuChips
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Rev G.1 — tes JVM untuk [HookRule] / [HookRules] / [SelfDemoPreset]. */
class HookRulesTest {

    private fun draft(
        kind: HookRuleKind = HookRuleKind.METHOD_RETURN,
        cls: String = "com.tinker.app.modbridge.ModbridgeSelf",
        member: String = "resolveFastLogMonoDp",
        type: HookValueType = HookValueType.INT,
        raw: String = "16",
    ): Result<HookRuleDraft> = HookRules.draft(kind, cls, member, type, raw)

    @Test fun draft_accepts_method_return_int() {
        val d = (draft() as Result.Success).data
        assertEquals(HookRuleKind.METHOD_RETURN, d.kind)
        assertEquals("com.tinker.app.modbridge.ModbridgeSelf", d.className)
        assertEquals(HookValue.IntValue(16), d.value)
    }

    @Test fun draft_accepts_all_value_types() {
        assertEquals(HookValue.BoolValue(true), (draft(type = HookValueType.BOOL, raw = "true") as Result.Success).data.value)
        assertEquals(HookValue.BoolValue(false), (draft(type = HookValueType.BOOL, raw = "FALSE") as Result.Success).data.value)
        assertEquals(HookValue.IntValue(-7), (draft(type = HookValueType.INT, raw = " -7 ") as Result.Success).data.value)
        assertEquals(HookValue.FloatValue(1.5), (draft(type = HookValueType.FLOAT, raw = "1.5") as Result.Success).data.value)
        assertEquals(HookValue.StrValue("hello"), (draft(type = HookValueType.STRING, raw = "hello") as Result.Success).data.value)
    }

    @Test fun draft_rejects_bad_class_member_and_values() {
        assertTrue(draft(cls = "") is Result.Error)
        assertTrue(draft(cls = "NoDotClass") is Result.Error)
        assertTrue(draft(cls = "com.foo.1Bad") is Result.Error)
        assertTrue(draft(cls = "com.foo.Bar Baz") is Result.Error)
        assertTrue(draft(member = "") is Result.Error)
        assertTrue(draft(member = "1abc") is Result.Error)
        assertTrue(draft(member = "a b") is Result.Error)
        assertTrue(draft(type = HookValueType.BOOL, raw = "yes-ish") is Result.Error)
        assertTrue(draft(type = HookValueType.INT, raw = "1.5") is Result.Error)
        assertTrue(draft(type = HookValueType.INT, raw = "99999999999") is Result.Error)
        assertTrue(draft(type = HookValueType.FLOAT, raw = "NaN") is Result.Error)
        assertTrue(draft(type = HookValueType.FLOAT, raw = "1e30") is Result.Error)
        assertTrue(draft(type = HookValueType.STRING, raw = "") is Result.Error)
        assertTrue(draft(type = HookValueType.STRING, raw = "a\nb") is Result.Error)
        assertTrue(draft(type = HookValueType.STRING, raw = "x".repeat(HookRules.MAX_STRING_VALUE + 1)) is Result.Error)
    }

    @Test fun draft_accepts_inner_class_with_dollar() {
        val d = draft(cls = "com.foo.Outer\$Inner", member = "value") as Result.Success
        assertEquals("com.foo.Outer\$Inner", d.data.className)
    }

    @Test fun add_assigns_sequential_ids_and_labels() {
        var rules = emptyList<HookRule>()
        rules = (HookRules.add(rules, (draft() as Result.Success).data) as Result.Success).data
        rules = (HookRules.add(rules, (draft(kind = HookRuleKind.FIELD_SET, cls = "com.tinker.app.core.log.TinkerLog", member = "verboseEnabled", type = HookValueType.BOOL, raw = "true") as Result.Success).data) as Result.Success).data
        assertEquals(listOf("rule_1", "rule_2"), rules.map { it.id })
        assertEquals("ModbridgeSelf.resolveFastLogMonoDp → 16", rules[0].label)
        assertEquals("TinkerLog.verboseEnabled = true", rules[1].label)
        rules = HookRules.remove(rules, "rule_1")
        assertEquals(listOf("rule_2"), rules.map { it.id })
        // id berikut = max+1 (bukan mengisi celah) — tetap unik.
        val next = (HookRules.add(rules, (draft() as Result.Success).data) as Result.Success).data
        assertEquals(listOf("rule_2", "rule_3"), next.map { it.id })
    }

    @Test fun add_enforces_max_rules() {
        val many = (1..HookRules.MAX_RULES).map {
            HookRule("rule_$it", HookRuleKind.METHOD_RETURN, "com.foo.Bar", "m", HookValue.IntValue(1), "x")
        }
        assertTrue(HookRules.add(many, (draft() as Result.Success).data) is Result.Error)
        assertTrue(HookRules.add(many.dropLast(1), (draft() as Result.Success).data) is Result.Success)
    }

    @Test fun schema_maps_each_value_type_to_valid_modbridge_toggle() {
        val rules = listOf(
            HookRule("rule_1", HookRuleKind.METHOD_RETURN, "com.a.B", "m", HookValue.IntValue(16), "mono → 16"),
            HookRule("rule_2", HookRuleKind.FIELD_SET, "com.a.B", "flag", HookValue.BoolValue(true), "flag = true"),
            HookRule("rule_3", HookRuleKind.METHOD_RETURN, "com.a.B", "speed", HookValue.FloatValue(1.5), "speed → 1.5"),
            HookRule("rule_4", HookRuleKind.METHOD_RETURN, "com.a.B", "name", HookValue.StrValue("tinker"), "name → tinker"),
        )
        val schema = HookRules.schema("Demo (LSPatch)", rules)
        assertEquals(4, schema.toggles.size)
        assertEquals(listOf("rule_1", "rule_2", "rule_3", "rule_4"), schema.ids())
        assertTrue(schema.injected)
        assertFalse(schema.stubs)
        assertEquals(4, schema.hooksActive)
        assertEquals("LSPatch hook — 4 hook aktif", schema.injectedStatusLabel())

        val int = schema.toggle("rule_1")!!
        assertEquals(ModToggleType.INT, int.type)
        assertEquals(ModValue.IntValue(16), int.defaultValue)
        assertEquals(0.0, int.min!!, 0.0)
        assertEquals(32.0, int.max!!, 0.0)
        assertTrue(int.accepts(ModValue.IntValue(24)))
        assertFalse(int.accepts(ModValue.IntValue(33)))

        val bool = schema.toggle("rule_2")!!
        assertEquals(ModToggleType.BOOL, bool.type)
        assertEquals(ModValue.BoolValue(true), bool.defaultValue)

        val flt = schema.toggle("rule_3")!!
        assertEquals(ModToggleType.FLOAT, flt.type)
        assertEquals(ModValue.FloatValue(1.5), flt.defaultValue)
        assertEquals(0.5, flt.min!!, 1e-9)
        assertEquals(2.5, flt.max!!, 1e-9)

        val str = schema.toggle("rule_4")!!
        assertEquals(ModToggleType.ENUM, str.type)
        assertEquals(listOf("tinker"), str.values)
        assertEquals(ModValue.EnumValue("tinker"), str.defaultValue)
    }

    @Test fun schema_int_range_clamps_at_int_edges() {
        val hi = HookRules.schema("X", listOf(HookRule("rule_1", HookRuleKind.METHOD_RETURN, "a.B", "m", HookValue.IntValue(Int.MAX_VALUE), "x")))
        val t = hi.toggle("rule_1")!!
        assertTrue(t.min!! < t.max!!)
        assertEquals(Int.MAX_VALUE.toDouble(), t.max!!, 0.0)
        assertEquals((Int.MAX_VALUE - 16).toDouble(), t.min!!, 0.0)
        val lo = HookRules.schema("X", listOf(HookRule("rule_1", HookRuleKind.METHOD_RETURN, "a.B", "m", HookValue.IntValue(Int.MIN_VALUE), "x")))
        val t2 = lo.toggle("rule_1")!!
        assertTrue(t2.min!! < t2.max!!)
    }

    @Test fun schema_json_roundtrips_through_modbridge_parser_with_flags() {
        val rules = SelfDemoPreset.rules()
        val schema = HookRules.schema("Tinker (LSPatch)", rules)
        val json = ModbridgeJson.schemaToJson(schema)
        val parsed = ModbridgeJson.parseSchema(json)
        assertTrue("schema hasil builder harus lolos parseSchema: $json", parsed is Result.Success)
        val back = (parsed as Result.Success).data
        assertEquals(schema, back)
        assertTrue(back.injected)
        assertFalse(back.stubs)
        assertEquals(2, back.hooksActive)
        assertEquals("LSPatch hook — 2 hook aktif", back.injectedStatusLabel())
        val root = JSONObject(json)
        assertTrue(root.getBoolean("injected"))
        assertEquals(2, root.getInt("hooks_active"))
    }

    @Test fun plain_schema_has_no_injected_status_and_flags_absent() {
        val schema = HookRules.schema("X", SelfDemoPreset.rules()).copy(injected = false, hooksActive = null)
        assertNull(schema.injectedStatusLabel())
        val root = JSONObject(ModbridgeJson.schemaToJson(schema))
        assertFalse(root.has("injected"))
        assertFalse(root.has("stubs"))
        assertFalse(root.has("hooks_active"))
    }

    @Test fun stub_schema_label_parses() {
        val stubJson = """{"v":1,"name":"Demo","injected":true,"stubs":true,"toggles":[{"id":"injected_flag","type":"bool","label":"Injected flag (stub)","default":false}]}"""
        val parsed = ModbridgeJson.parseSchema(stubJson) as Result.Success
        assertTrue(parsed.data.injected)
        assertTrue(parsed.data.stubs)
        assertEquals("Injected stub — 1 toggle (stub)", parsed.data.injectedStatusLabel())
    }

    @Test fun encode_rules_json_contains_rules_and_schema_object() {
        val rules = SelfDemoPreset.rules()
        val schema = HookRules.schema("Tinker (LSPatch)", rules)
        val text = HookRules.encodeRulesJson(rules, schema)
        val root = JSONObject(text)
        assertEquals(1, root.getInt("v"))
        assertEquals("TinkerHookModule", root.getString("module"))
        val arr = root.getJSONArray("rules")
        assertEquals(2, arr.length())
        assertEquals("rule_1", arr.getJSONObject(0).getString("id"))
        assertEquals("method_return", arr.getJSONObject(0).getString("kind"))
        assertEquals("com.tinker.app.modbridge.ModbridgeSelf", arr.getJSONObject(0).getString("class"))
        assertEquals("resolveFastLogMonoDp", arr.getJSONObject(0).getString("member"))
        assertEquals("int", arr.getJSONObject(0).getString("value_type"))
        assertEquals(16, arr.getJSONObject(0).getInt("value"))
        assertEquals("field_set", arr.getJSONObject(1).getString("kind"))
        assertEquals("verboseEnabled", arr.getJSONObject(1).getString("member"))
        assertEquals("bool", arr.getJSONObject(1).getString("value_type"))
        assertTrue(arr.getJSONObject(1).getBoolean("value"))
        // schema adalah object (bukan string) — dibaca injector Rust.
        val schemaObj = root.getJSONObject("schema")
        assertEquals(2, schemaObj.getInt("hooks_active"))
        assertEquals(2, schemaObj.getJSONArray("toggles").length())
    }

    @Test fun store_codec_roundtrips_all_rule_fields() {
        val rules = SelfDemoPreset.rules()
        val text = HookRules.encodeStore(rules)
        assertEquals(rules, HookRules.parseStore(text))
        assertEquals(emptyList<HookRule>(), HookRules.parseStore("bukan json"))
        assertEquals(emptyList<HookRule>(), HookRules.parseStore("{}"))
    }

    @Test fun self_demo_preset_targets_existing_tinker_members() {
        val rules = SelfDemoPreset.rules()
        assertEquals(2, rules.size)
        assertEquals("com.tinker.app", SelfDemoPreset.TARGET_PACKAGE)
        val mono = rules[0]
        assertEquals(HookRuleKind.METHOD_RETURN, mono.kind)
        assertEquals("com.tinker.app.modbridge.ModbridgeSelf", mono.className)
        assertEquals("resolveFastLogMonoDp", mono.member)
        assertEquals(HookValue.IntValue(16), mono.value)
        val verbose = rules[1]
        assertEquals(HookRuleKind.FIELD_SET, verbose.kind)
        assertEquals("com.tinker.app.core.log.TinkerLog", verbose.className)
        assertEquals("verboseEnabled", verbose.member)
        assertEquals(HookValue.BoolValue(true), verbose.value)
        // id preset valid untuk schema Modbridge.
        for (r in rules) assertNotNull(ModbridgeSchemaIdCheck.valid(r.id))
    }

    @Test fun dex_patch_schema_mode_is_parsed_labeled_and_roundtrips() {
        val json = """{"v":1,"name":"Tinker (Dex Patch)","injected":true,"stubs":false,"hooks_active":1,"mode":"dex_patch","toggles":[{"id":"rule_1","type":"int","label":"FastLog mono → 16dp","default":16,"min":0,"max":32},{"id":"rule_2","type":"bool","label":"TinkerLog verbose → true (skip: field_set_unsupported)","default":true,"stub":true,"skip_reason":"field_set_unsupported"}]}"""
        val parsed = ModbridgeJson.parseSchema(json) as Result.Success
        val schema = parsed.data
        assertEquals("dex_patch", schema.mode)
        assertTrue(schema.injected)
        assertFalse(schema.stubs)
        assertEquals(1, schema.hooksActive)
        assertEquals("Dex patch — 1 method aktif", schema.injectedStatusLabel())
        assertEquals("Dex patch — 1 method aktif", ModMenuChips.detectedChip(schema))
        // toggle skip (stub:true / skip_reason) tetap toggle Modbridge valid.
        assertEquals(2, schema.toggles.size)
        assertEquals(16, (schema.toggle("rule_1")!!.defaultValue as com.tinker.app.modbridge.ModValue.IntValue).value)
        // Serialisasi ulang mempertahankan mode → label tetap Dex patch.
        val again = (ModbridgeJson.parseSchema(ModbridgeJson.schemaToJson(schema)) as Result.Success).data
        assertEquals(schema, again)
        assertEquals("dex_patch", again.mode)
        assertEquals("Dex patch — 1 method aktif", again.injectedStatusLabel())
    }

    @Test fun schema_without_mode_keeps_old_labels() {
        val lspatch = """{"v":1,"name":"X","injected":true,"hooks_active":2,"toggles":[{"id":"a","type":"bool","label":"A","default":false}]}"""
        val s1 = (ModbridgeJson.parseSchema(lspatch) as Result.Success).data
        assertNull(s1.mode)
        assertEquals("LSPatch hook — 2 hook aktif", s1.injectedStatusLabel())
    }
}

private object ModbridgeSchemaIdCheck {
    fun valid(id: String): String? = if (Regex("^[a-z][a-z0-9_]{0,39}$").matches(id)) id else null
}
