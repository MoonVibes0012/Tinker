package com.tinker.app.modbridge

import com.tinker.app.core.log.TinkerLog
import com.tinker.app.core.util.Result
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/**
 * Tes JVM Rev G — kontrak Modbridge self-provider Tinker:
 * ping/schema/toggles/get + put (valid/invalid), persistensi lewat store,
 * verbose_log → TinkerLog.v, fastlog_mono_dp 10..18, dan kesesuaian
 * meta-data manifest dengan [ModbridgeSelf.schema].
 */
class ModbridgeEngineTest {

    private val sample = ModbridgeSchema(
        name = "Demo",
        toggles = listOf(
            ModToggle("debug_log", ModToggleType.BOOL, "Verbose log", ModValue.BoolValue(false)),
            ModToggle("fps_cap", ModToggleType.INT, "FPS cap", ModValue.IntValue(60), 30.0, 120.0),
            ModToggle("speed", ModToggleType.FLOAT, "Speed x", ModValue.FloatValue(1.0), 0.5, 3.0),
            ModToggle("mode", ModToggleType.ENUM, "Mode", ModValue.EnumValue("normal"), values = listOf("normal", "debug", "bench")),
        ),
    )

    private lateinit var store: InMemoryModbridgeStore
    private lateinit var engine: ModbridgeEngine
    private val changed = mutableListOf<Pair<String, ModValue>>()

    @Before
    fun setUp() {
        TinkerLog.resetForTest()
        ModbridgeSelf.resetForTest()
        store = InMemoryModbridgeStore()
        engine = ModbridgeEngine(sample, store) { id, v -> changed.add(id to v) }
    }

    @After
    fun tearDown() {
        ModbridgeSelf.resetForTest()
        TinkerLog.resetForTest()
    }

    private fun errorOf(r: Result<Unit>): String {
        assertTrue("harus Error, dapat $r", r is Result.Error)
        return (r as Result.Error).message
    }

    @Test fun pingSchemaTogglesAndSingleGet() {
        val ping = JSONObject(engine.query(ModbridgeRoute.Ping)!!)
        assertEquals(true, ping.getBoolean("ok"))
        assertEquals(1, ping.getInt("v"))
        assertEquals("Demo", ping.getString("name"))

        val schema = ModbridgeJson.parseSchema(engine.query(ModbridgeRoute.Schema)!!)
        assertEquals(Result.Success(sample), schema)

        val toggles = JSONObject(engine.query(ModbridgeRoute.Toggles)!!)
        assertEquals(4, toggles.length())
        assertEquals(false, toggles.getBoolean("debug_log"))
        assertEquals(60, toggles.getInt("fps_cap"))
        assertEquals(1.0, toggles.getDouble("speed"), 0.0)
        assertEquals("normal", toggles.getString("mode"))

        assertEquals(false, JSONObject(engine.query(ModbridgeRoute.Toggle("debug_log"))!!).getBoolean("value"))
        assertEquals("normal", JSONObject(engine.query(ModbridgeRoute.Toggle("mode"))!!).getString("value"))
        assertNull(engine.query(ModbridgeRoute.Toggle("tidak_ada")))
        assertNull(engine.query(ModbridgeRoute.Unknown))
        assertNull(engine.query(ModbridgeRoute.Toggle("")))
    }

    @Test fun putValidPersistsAndReflectsInQueries() {
        assertEquals(Result.Success(Unit), engine.put("fps_cap", """{"value":90}"""))
        assertEquals(Result.Success(Unit), engine.put("mode", """{"value":"bench"}"""))
        assertEquals(Result.Success(Unit), engine.put("debug_log", """{"value":true}"""))
        assertEquals(Result.Success(Unit), engine.put("speed", """{"value":2.5}"""))
        assertEquals(listOf("fps_cap" to ModValue.IntValue(90), "mode" to ModValue.EnumValue("bench")), changed.take(2))

        assertEquals(90, JSONObject(engine.query(ModbridgeRoute.Toggles)!!).getInt("fps_cap"))
        assertEquals(90, JSONObject(engine.query(ModbridgeRoute.Toggle("fps_cap"))!!).getInt("value"))
        assertEquals("bench", JSONObject(engine.query(ModbridgeRoute.Toggle("mode"))!!).getString("value"))

        // Store mentah berisi {"value": ...}; engine baru dengan store sama membaca ulang.
        assertTrue(store.get("fps_cap")!!.contains("90"))
        val reborn = ModbridgeEngine(sample, store)
        assertEquals(90, JSONObject(reborn.query(ModbridgeRoute.Toggles)!!).getInt("fps_cap"))
        assertEquals(
            mapOf(
                "debug_log" to ModValue.BoolValue(true),
                "fps_cap" to ModValue.IntValue(90),
                "speed" to ModValue.FloatValue(2.5),
                "mode" to ModValue.EnumValue("bench"),
            ),
            reborn.storedOverrides(),
        )
    }

    @Test fun putInvalidDoesNotChangeOldValueOrNotify() {
        engine.put("fps_cap", """{"value":90}""")
        changed.clear()

        assertEquals("toggle tidak dikenal: nope", errorOf(engine.put("nope", """{"value":1}""")))
        assertTrue(errorOf(engine.put("fps_cap", """{"value":121}""")).contains("rentang"))
        assertTrue(errorOf(engine.put("fps_cap", """{"value":1.5}""")).contains("bulat"))
        assertTrue(errorOf(engine.put("fps_cap", """{"value":"90"}""")).contains("bulat"))
        assertTrue(errorOf(engine.put("debug_log", """{"value":1}""")).contains("bool"))
        assertTrue(errorOf(engine.put("mode", """{"value":"turbo"}""")).contains("tidak ada"))
        assertTrue(errorOf(engine.put("speed", """{"value":0.1}""")).contains("rentang"))
        assertTrue(errorOf(engine.put("speed", "bukan json")).contains("JSON"))
        assertTrue(errorOf(engine.put("speed", """{"val":1.0}""")).contains("value"))

        assertTrue(changed.isEmpty())
        assertEquals(90, JSONObject(engine.query(ModbridgeRoute.Toggle("fps_cap"))!!).getInt("value"))
    }

    @Test fun corruptStoredValueFallsBackToDefault() {
        val dirty = InMemoryModbridgeStore(mapOf("fps_cap" to "{rusak", "mode" to """{"value":"turbo"}"""))
        val eng = ModbridgeEngine(sample, dirty)
        assertEquals(60, JSONObject(eng.query(ModbridgeRoute.Toggle("fps_cap"))!!).getInt("value"))
        assertEquals("normal", JSONObject(eng.query(ModbridgeRoute.Toggle("mode"))!!).getString("value"))
        assertTrue(eng.storedOverrides().isEmpty())
    }

    @Test fun selfSchemaHasTwoRealToggles() {
        val s = ModbridgeSelf.schema
        assertEquals("Tinker", s.name)
        assertEquals(listOf("verbose_log", "fastlog_mono_dp"), s.ids())

        val verbose = s.toggle("verbose_log")!!
        assertEquals(ModToggleType.BOOL, verbose.type)
        assertEquals(ModValue.BoolValue(false), verbose.defaultValue)

        val mono = s.toggle("fastlog_mono_dp")!!
        assertEquals(ModToggleType.INT, mono.type)
        assertEquals(ModValue.IntValue(13), mono.defaultValue)
        assertEquals(10.0, mono.min!!, 0.0)
        assertEquals(18.0, mono.max!!, 0.0)

        // Round-trip JSON schema self-provider.
        assertEquals(Result.Success(s), ModbridgeJson.parseSchema(ModbridgeSelf.schemaJson))
    }

    @Test fun selfProviderVerboseToggleControlsTinkerLogV() {
        val selfEngine = ModbridgeSelf.createEngine(InMemoryModbridgeStore())
        ModbridgeSelf.installEngineForTest(selfEngine)
        TinkerLog.pidProvider = { 1 }
        TinkerLog.tidProvider = { 1L }
        TinkerLog.clockMs = { 1_767_000_000_000L }

        assertFalse(TinkerLog.isVerbose())
        TinkerLog.v("Test", "tersembunyi")
        assertTrue(TinkerLog.snapshot().isEmpty())

        assertEquals(Result.Success(Unit), selfEngine.put("verbose_log", """{"value":true}"""))
        assertTrue(ModbridgeSelf.isVerbose())
        assertTrue(TinkerLog.isVerbose())
        TinkerLog.v("Test", "terlihat")
        assertTrue(TinkerLog.snapshot().any { it.contains(" V Test: terlihat") })
        assertTrue(TinkerLog.snapshot().any { it.contains(" V Modbridge: set verbose_log=true") })

        // Event penting (i) tetap tercatat walau verbose false.
        selfEngine.put("verbose_log", """{"value":false}""")
        TinkerLog.v("Test", "lagi-lagi tersembunyi")
        TinkerLog.i("Test", "penting")
        val snap = TinkerLog.snapshot()
        assertFalse(snap.any { it.contains("lagi-lagi tersembunyi") })
        assertTrue(snap.any { it.contains(" I Test: penting") })
    }

    @Test fun selfProviderMonoDpRangeAndFallbackState() {
        val selfEngine = ModbridgeSelf.createEngine(InMemoryModbridgeStore())
        ModbridgeSelf.installEngineForTest(selfEngine)

        // Belum di-set → null (FastLog memakai fallback DataStore/Settings).
        assertNull(ModbridgeSelf.monoDp())

        assertTrue((selfEngine.put("fastlog_mono_dp", """{"value":9}""") as Result.Error).message.contains("rentang"))
        assertTrue((selfEngine.put("fastlog_mono_dp", """{"value":19}""") as Result.Error).message.contains("rentang"))
        assertTrue((selfEngine.put("fastlog_mono_dp", """{"value":13.5}""") as Result.Error).message.contains("bulat"))
        assertNull(ModbridgeSelf.monoDp())

        assertEquals(Result.Success(Unit), selfEngine.put("fastlog_mono_dp", """{"value":10}"""))
        assertEquals(10, ModbridgeSelf.monoDp())
        assertEquals(Result.Success(Unit), selfEngine.put("fastlog_mono_dp", """{"value":18}"""))
        assertEquals(18, ModbridgeSelf.monoDp())
        assertEquals(18, JSONObject(selfEngine.query(ModbridgeRoute.Toggle("fastlog_mono_dp"))!!).getInt("value"))
        assertEquals(1, JSONObject(selfEngine.query(ModbridgeRoute.Ping)!!).getInt("v"))
    }

    @Test fun selfProviderPersistsAcrossEngineRecreation() {
        val shared = InMemoryModbridgeStore()
        val first = ModbridgeSelf.createEngine(shared)
        first.put("verbose_log", """{"value":true}""")
        first.put("fastlog_mono_dp", """{"value":16}""")

        // "Restart proses": engine baru dari store yang sama.
        ModbridgeSelf.resetForTest()
        val second = ModbridgeSelf.createEngine(shared)
        ModbridgeSelf.installEngineForTest(second)
        assertTrue(ModbridgeSelf.isVerbose())
        assertEquals(16, ModbridgeSelf.monoDp())
        assertEquals(16, JSONObject(second.query(ModbridgeRoute.Toggle("fastlog_mono_dp"))!!).getInt("value"))
    }

    @Test fun manifestDeclaresSelfProviderAndMatchingSchema() {
        val manifest = File("src/main/AndroidManifest.xml")
        assertTrue("AndroidManifest.xml tidak ditemukan di ${manifest.absolutePath}", manifest.isFile)
        val text = manifest.readText()

        assertTrue(text.contains("""android:name="com.tinker.permission.MODBRIDGE""""))
        assertTrue(text.contains("""android:protectionLevel="signature""""))
        assertTrue(text.contains("""android:name=".modbridge.ModbridgeProvider""""))
        assertTrue(text.contains("""android:authorities="${'$'}{applicationId}.tinker.modbridge""""))
        assertTrue(text.contains("""android:exported="true""""))
        assertTrue(text.contains("""android:permission="com.tinker.permission.MODBRIDGE""""))

        val meta = Regex("""android:name="com\.tinker\.modbridge\.schema"\s+android:value='([^']+)'""")
            .find(text)?.groupValues?.get(1)
        assertTrue("meta-data com.tinker.modbridge.schema tidak ditemukan", meta != null)
        val parsed = ModbridgeJson.parseSchema(meta!!)
        assertEquals(Result.Success(ModbridgeSelf.schema), parsed)
    }

    @Test fun fastLogMonoDpUsesOverrideAndFallsBackToSettings() {
        // Belum pernah di-set → fallback Settings/DataStore.
        assertEquals(15, ModbridgeSelf.resolveFastLogMonoDp(emptyMap(), fallbackSp = 15))
        // Override provider menang atas fallback.
        val override = mapOf(ModbridgeSelf.TOGGLE_FASTLOG_MONO_DP to ModValue.IntValue(17))
        assertEquals(17, ModbridgeSelf.resolveFastLogMonoDp(override, fallbackSp = 15))
        // Nilai di luar 10..18 di-clamp; tipe salah diabaikan → fallback.
        val tooBig = mapOf(ModbridgeSelf.TOGGLE_FASTLOG_MONO_DP to ModValue.IntValue(99))
        assertEquals(18, ModbridgeSelf.resolveFastLogMonoDp(tooBig, fallbackSp = 15))
        val wrongType = mapOf(ModbridgeSelf.TOGGLE_FASTLOG_MONO_DP to ModValue.BoolValue(true))
        assertEquals(15, ModbridgeSelf.resolveFastLogMonoDp(wrongType, fallbackSp = 15))
    }
}
