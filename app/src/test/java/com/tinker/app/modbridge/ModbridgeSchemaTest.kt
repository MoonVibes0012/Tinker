package com.tinker.app.modbridge

import com.tinker.app.core.util.Result
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tes JVM Rev G — model schema Modbridge + parser JSON: bool/int/float/enum,
 * default, min/max, values, semua jalur invalid → [Result.Error].
 */
class ModbridgeSchemaTest {

    private val fullSchema = """
        {"v":1,"name":"MyApp","toggles":[
          {"id":"debug_log","type":"bool","label":"Verbose log","default":false},
          {"id":"fps_cap","type":"int","label":"FPS cap","min":30,"max":120,"default":60},
          {"id":"speed","type":"float","label":"Speed x","min":0.5,"max":3.0,"default":1.0},
          {"id":"mode","type":"enum","label":"Mode","values":["normal","debug","bench"],"default":"normal"}
        ]}
    """.trimIndent()

    private fun errorOf(result: Result<ModbridgeSchema>): String {
        assertTrue("harus Error, dapat $result", result is Result.Error)
        return (result as Result.Error).message
    }

    @Test fun parseFullSchema() {
        val r = ModbridgeJson.parseSchema(fullSchema)
        assertTrue(r is Result.Success)
        val s = (r as Result.Success).data
        assertEquals(1, s.version)
        assertEquals("MyApp", s.name)
        assertEquals(listOf("debug_log", "fps_cap", "speed", "mode"), s.ids())

        val b = s.toggle("debug_log")!!
        assertEquals(ModToggleType.BOOL, b.type)
        assertEquals(ModValue.BoolValue(false), b.defaultValue)
        assertNull(b.min)
        assertTrue(b.values.isEmpty())

        val i = s.toggle("fps_cap")!!
        assertEquals(ModToggleType.INT, i.type)
        assertEquals(ModValue.IntValue(60), i.defaultValue)
        assertEquals(30.0, i.min!!, 0.0)
        assertEquals(120.0, i.max!!, 0.0)

        val f = s.toggle("speed")!!
        assertEquals(ModToggleType.FLOAT, f.type)
        assertEquals(ModValue.FloatValue(1.0), f.defaultValue)
        assertEquals(0.5, f.min!!, 0.0)
        assertEquals(3.0, f.max!!, 0.0)

        val e = s.toggle("mode")!!
        assertEquals(ModToggleType.ENUM, e.type)
        assertEquals(listOf("normal", "debug", "bench"), e.values)
        assertEquals(ModValue.EnumValue("normal"), e.defaultValue)
    }

    @Test fun defaultsAndMerge() {
        val s = (ModbridgeJson.parseSchema(fullSchema) as Result.Success).data
        assertEquals(
            mapOf(
                "debug_log" to ModValue.BoolValue(false),
                "fps_cap" to ModValue.IntValue(60),
                "speed" to ModValue.FloatValue(1.0),
                "mode" to ModValue.EnumValue("normal"),
            ),
            s.defaults(),
        )
        val merged = s.merge(
            mapOf(
                "fps_cap" to ModValue.IntValue(90),
                "mode" to ModValue.EnumValue("bench"),
                "unknown" to ModValue.BoolValue(true),
                "speed" to ModValue.FloatValue(9.9), // di luar range → dibuang
                "debug_log" to ModValue.IntValue(1), // tipe salah → dibuang
            ),
        )
        assertEquals(ModValue.IntValue(90), merged["fps_cap"])
        assertEquals(ModValue.EnumValue("bench"), merged["mode"])
        assertEquals(ModValue.FloatValue(1.0), merged["speed"])
        assertEquals(ModValue.BoolValue(false), merged["debug_log"])
        assertFalse(merged.containsKey("unknown"))
    }

    @Test fun acceptsChecksTypeAndRange() {
        val s = (ModbridgeJson.parseSchema(fullSchema) as Result.Success).data
        val int = s.toggle("fps_cap")!!
        assertTrue(int.accepts(ModValue.IntValue(30)))
        assertTrue(int.accepts(ModValue.IntValue(120)))
        assertFalse(int.accepts(ModValue.IntValue(29)))
        assertFalse(int.accepts(ModValue.IntValue(121)))
        assertFalse(int.accepts(ModValue.FloatValue(60.0)))

        val flt = s.toggle("speed")!!
        assertTrue(flt.accepts(ModValue.FloatValue(0.5)))
        assertTrue(flt.accepts(ModValue.FloatValue(3.0)))
        assertFalse(flt.accepts(ModValue.FloatValue(3.01)))
        assertFalse(flt.accepts(ModValue.FloatValue(Double.NaN)))

        val en = s.toggle("mode")!!
        assertTrue(en.accepts(ModValue.EnumValue("debug")))
        assertFalse(en.accepts(ModValue.EnumValue("turbo")))
    }

    @Test fun serializeRoundTrip() {
        val s = (ModbridgeJson.parseSchema(fullSchema) as Result.Success).data
        val json = ModbridgeJson.schemaToJson(s)
        val again = ModbridgeJson.parseSchema(json)
        assertTrue(again is Result.Success)
        assertEquals(s, (again as Result.Success).data)
    }

    @Test fun invalidJson() {
        assertTrue(errorOf(ModbridgeJson.parseSchema("{bukan json")).contains("tidak valid"))
        assertTrue(errorOf(ModbridgeJson.parseSchema("[]")).contains("tidak valid"))
    }

    @Test fun invalidVersionAndName() {
        assertTrue(errorOf(ModbridgeJson.parseSchema("""{"v":2,"name":"A","toggles":[]}""")).contains("versi"))
        assertTrue(errorOf(ModbridgeJson.parseSchema("""{"name":"A","toggles":[]}""")).contains("versi"))
        assertTrue(errorOf(ModbridgeJson.parseSchema("""{"v":1,"name":" ","toggles":[{"id":"a","type":"bool","label":"A","default":true}]}""")).contains("name"))
    }

    @Test fun invalidTogglesArray() {
        assertTrue(errorOf(ModbridgeJson.parseSchema("""{"v":1,"name":"A"}""")).contains("toggles"))
        assertTrue(errorOf(ModbridgeJson.parseSchema("""{"v":1,"name":"A","toggles":{}}""")).contains("toggles"))
        assertTrue(errorOf(ModbridgeJson.parseSchema("""{"v":1,"name":"A","toggles":[]}""")).contains("kosong"))
        assertTrue(errorOf(ModbridgeJson.parseSchema("""{"v":1,"name":"A","toggles":["x"]}""")).contains("bukan object"))
    }

    @Test fun invalidIds() {
        assertTrue(errorOf(ModbridgeJson.parseSchema("""{"v":1,"name":"A","toggles":[{"id":"Bad-Id","type":"bool","label":"A","default":true}]}""")).contains("tidak valid"))
        assertTrue(errorOf(ModbridgeJson.parseSchema("""{"v":1,"name":"A","toggles":[{"id":"a","type":"bool","label":"A","default":true},{"id":"a","type":"bool","label":"B","default":false}]}""")).contains("duplikat"))
        assertTrue(errorOf(ModbridgeJson.parseSchema("""{"v":1,"name":"A","toggles":[{"type":"bool","label":"A","default":true}]}""")).contains("id"))
    }

    @Test fun invalidLabelAndType() {
        assertTrue(errorOf(ModbridgeJson.parseSchema("""{"v":1,"name":"A","toggles":[{"id":"a","type":"bool","label":"","default":true}]}""")).contains("label"))
        assertTrue(errorOf(ModbridgeJson.parseSchema("""{"v":1,"name":"A","toggles":[{"id":"a","type":"string","label":"A","default":"x"}]}""")).contains("tipe"))
    }

    @Test fun invalidBool() {
        assertTrue(errorOf(ModbridgeJson.parseSchema("""{"v":1,"name":"A","toggles":[{"id":"a","type":"bool","label":"A","default":"true"}]}""")).contains("bool"))
        assertTrue(errorOf(ModbridgeJson.parseSchema("""{"v":1,"name":"A","toggles":[{"id":"a","type":"bool","label":"A"}]}""")).contains("default"))
    }

    @Test fun invalidInt() {
        assertTrue(errorOf(ModbridgeJson.parseSchema("""{"v":1,"name":"A","toggles":[{"id":"a","type":"int","label":"A","min":0,"max":10,"default":1.5}]}""")).contains("bulat"))
        assertTrue(errorOf(ModbridgeJson.parseSchema("""{"v":1,"name":"A","toggles":[{"id":"a","type":"int","label":"A","min":0,"max":10,"default":11}]}""")).contains("rentang"))
        assertTrue(errorOf(ModbridgeJson.parseSchema("""{"v":1,"name":"A","toggles":[{"id":"a","type":"int","label":"A","min":10,"max":10,"default":10}]}""")).contains("min"))
        assertTrue(errorOf(ModbridgeJson.parseSchema("""{"v":1,"name":"A","toggles":[{"id":"a","type":"int","label":"A","default":5}]}""")).contains("min"))
        assertTrue(errorOf(ModbridgeJson.parseSchema("""{"v":1,"name":"A","toggles":[{"id":"a","type":"int","label":"A","min":0,"default":5}]}""")).contains("max"))
        assertTrue(errorOf(ModbridgeJson.parseSchema("""{"v":1,"name":"A","toggles":[{"id":"a","type":"int","label":"A","min":0,"max":10,"default":"5"}]}""")).contains("bulat"))
    }

    @Test fun invalidFloat() {
        assertTrue(errorOf(ModbridgeJson.parseSchema("""{"v":1,"name":"A","toggles":[{"id":"a","type":"float","label":"A","min":0.5,"max":2.0,"default":2.5}]}""")).contains("rentang"))
        assertTrue(errorOf(ModbridgeJson.parseSchema("""{"v":1,"name":"A","toggles":[{"id":"a","type":"float","label":"A","min":2.0,"max":1.0,"default":1.5}]}""")).contains("min"))
        assertTrue(errorOf(ModbridgeJson.parseSchema("""{"v":1,"name":"A","toggles":[{"id":"a","type":"float","label":"A","default":1.0}]}""")).contains("min"))
        assertTrue(errorOf(ModbridgeJson.parseSchema("""{"v":1,"name":"A","toggles":[{"id":"a","type":"float","label":"A","min":0.5,"max":2.0,"default":"x"}]}""")).contains("angka"))
    }

    @Test fun invalidEnum() {
        assertTrue(errorOf(ModbridgeJson.parseSchema("""{"v":1,"name":"A","toggles":[{"id":"a","type":"enum","label":"A","values":[],"default":"x"}]}""")).contains("kosong"))
        assertTrue(errorOf(ModbridgeJson.parseSchema("""{"v":1,"name":"A","toggles":[{"id":"a","type":"enum","label":"A","values":["x","x"],"default":"x"}]}""")).contains("duplikat"))
        assertTrue(errorOf(ModbridgeJson.parseSchema("""{"v":1,"name":"A","toggles":[{"id":"a","type":"enum","label":"A","values":["x","y"],"default":"z"}]}""")).contains("default"))
        assertTrue(errorOf(ModbridgeJson.parseSchema("""{"v":1,"name":"A","toggles":[{"id":"a","type":"enum","label":"A","values":["x",""],"default":"x"}]}""")).contains("string"))
        assertTrue(errorOf(ModbridgeJson.parseSchema("""{"v":1,"name":"A","toggles":[{"id":"a","type":"enum","label":"A","default":"x"}]}""")).contains("values"))
    }

    @Test fun parsePutValueValid() {
        val s = (ModbridgeJson.parseSchema(fullSchema) as Result.Success).data
        assertEquals(
            Result.Success(ModValue.BoolValue(true)),
            ModbridgeJson.parsePutValue(s.toggle("debug_log")!!, """{"value":true}"""),
        )
        assertEquals(
            Result.Success(ModValue.IntValue(90)),
            ModbridgeJson.parsePutValue(s.toggle("fps_cap")!!, """{"value":90}"""),
        )
        assertEquals(
            Result.Success(ModValue.FloatValue(2.5)),
            ModbridgeJson.parsePutValue(s.toggle("speed")!!, """{"value":2.5}"""),
        )
        assertEquals(
            Result.Success(ModValue.FloatValue(2.0)),
            ModbridgeJson.parsePutValue(s.toggle("speed")!!, """{"value":2}"""),
        )
        assertEquals(
            Result.Success(ModValue.EnumValue("bench")),
            ModbridgeJson.parsePutValue(s.toggle("mode")!!, """{"value":"bench"}"""),
        )
    }

    @Test fun parsePutValueInvalid() {
        val s = (ModbridgeJson.parseSchema(fullSchema) as Result.Success).data
        fun err(id: String, body: String): String {
            val r = ModbridgeJson.parsePutValue(s.toggle(id)!!, body)
            assertTrue("harus Error untuk $body, dapat $r", r is Result.Error)
            return (r as Result.Error).message
        }
        assertTrue(err("debug_log", "bukan json").contains("JSON"))
        assertTrue(err("debug_log", """{"val":true}""").contains("value"))
        assertTrue(err("debug_log", """{"value":1}""").contains("bool"))
        assertTrue(err("fps_cap", """{"value":1.5}""").contains("bulat"))
        assertTrue(err("fps_cap", """{"value":"60"}""").contains("bulat"))
        assertTrue(err("fps_cap", """{"value":121}""").contains("rentang"))
        assertTrue(err("fps_cap", """{"value":29}""").contains("rentang"))
        assertTrue(err("speed", """{"value":true}""").contains("angka"))
        assertTrue(err("speed", """{"value":0.4}""").contains("rentang"))
        assertTrue(err("mode", """{"value":1}""").contains("string"))
        assertTrue(err("mode", """{"value":"turbo"}""").contains("tidak ada"))
    }

    @Test fun encodeResponses() {
        val s = (ModbridgeJson.parseSchema(fullSchema) as Result.Success).data
        val ping = org.json.JSONObject(ModbridgeJson.encodePing(s))
        assertEquals(true, ping.getBoolean("ok"))
        assertEquals(1, ping.getInt("v"))
        assertEquals("MyApp", ping.getString("name"))
        assertEquals(true, org.json.JSONObject(ModbridgeJson.encodePutValue(ModValue.BoolValue(true))).getBoolean("value"))
        assertEquals(2.5, org.json.JSONObject(ModbridgeJson.encodeValue(ModValue.FloatValue(2.5))).getDouble("value"), 0.0)
        assertEquals(true, org.json.JSONObject(ModbridgeJson.encodeOk()).getBoolean("ok"))
        val err = org.json.JSONObject(ModbridgeJson.encodeError("x"))
        assertEquals(false, err.getBoolean("ok"))
        assertEquals("x", err.getString("error"))

        val toggles = org.json.JSONObject(
            ModbridgeJson.encodeToggles(s, mapOf("fps_cap" to ModValue.IntValue(90), "zzz" to ModValue.BoolValue(true))),
        )
        assertEquals(4, toggles.length())
        assertEquals(90, toggles.getInt("fps_cap"))
        assertEquals(false, toggles.getBoolean("debug_log"))
        assertEquals("normal", toggles.getString("mode"))
        assertFalse(toggles.has("zzz"))
    }

    @Test fun coerceFromJsonAny() {
        val s = (ModbridgeJson.parseSchema(fullSchema) as Result.Success).data
        assertEquals(ModValue.IntValue(90), ModbridgeJson.coerce(s.toggle("fps_cap")!!, 90L))
        assertNull(ModbridgeJson.coerce(s.toggle("fps_cap")!!, 90.5))
        assertNull(ModbridgeJson.coerce(s.toggle("fps_cap")!!, 200))
        assertEquals(ModValue.FloatValue(2.0), ModbridgeJson.coerce(s.toggle("speed")!!, 2))
        assertEquals(ModValue.EnumValue("debug"), ModbridgeJson.coerce(s.toggle("mode")!!, "debug"))
        assertNull(ModbridgeJson.coerce(s.toggle("mode")!!, "turbo"))
        assertNull(ModbridgeJson.coerce(s.toggle("debug_log")!!, "true"))
    }

    @Test fun routeParsing() {
        assertEquals(ModbridgeRoute.Ping, ModbridgeContract.parsePath("/ping"))
        assertEquals(ModbridgeRoute.Schema, ModbridgeContract.parsePath("schema"))
        assertEquals(ModbridgeRoute.Toggles, ModbridgeContract.parsePath("toggles"))
        assertEquals(ModbridgeRoute.Toggle("fps_cap"), ModbridgeContract.parsePath("toggles/fps_cap"))
        assertEquals(ModbridgeRoute.Unknown, ModbridgeContract.parsePath(null))
        assertEquals(ModbridgeRoute.Unknown, ModbridgeContract.parsePath(""))
        assertEquals(ModbridgeRoute.Toggles, ModbridgeContract.parsePath("toggles/"))
        assertEquals(ModbridgeRoute.Unknown, ModbridgeContract.parsePath("toggles//x"))
        assertEquals(ModbridgeRoute.Unknown, ModbridgeContract.parsePath("toggles/a/b"))
        assertEquals(ModbridgeRoute.Unknown, ModbridgeContract.parsePath("lain"))
        assertEquals("content://com.x.tinker.modbridge/toggles/fps_cap", ModbridgeContract.toggle("com.x", "fps_cap"))
        assertNotNull(ModbridgeContract.authority("com.tinker.app"))
        assertEquals("com.tinker.app.tinker.modbridge", ModbridgeContract.authority("com.tinker.app"))
    }
}
