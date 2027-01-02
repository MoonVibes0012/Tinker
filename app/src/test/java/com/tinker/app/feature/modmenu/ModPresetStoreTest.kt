package com.tinker.app.feature.modmenu

import com.tinker.app.modbridge.ModToggle
import com.tinker.app.modbridge.ModToggleType
import com.tinker.app.modbridge.ModValue
import com.tinker.app.modbridge.ModbridgeSchema
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Tes JVM Rev G — [ModPresetStore] (save/list/delete/persist) + [ModTemplates]. */
class ModPresetStoreTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val pkg = "com.example.game"
    private val speedrun = mapOf(
        "speed" to ModValue.FloatValue(2.5),
        "fps_cap" to ModValue.IntValue(90),
        "mode" to ModValue.EnumValue("bench"),
    )

    private val schema = ModbridgeSchema(
        name = "Game",
        toggles = listOf(
            ModToggle("debug_log", ModToggleType.BOOL, "Verbose log", ModValue.BoolValue(false)),
            ModToggle("fps_cap", ModToggleType.INT, "FPS cap", ModValue.IntValue(60), 30.0, 120.0),
            ModToggle("speed", ModToggleType.FLOAT, "Speed x", ModValue.FloatValue(1.0), 0.5, 3.0),
            ModToggle("mode", ModToggleType.ENUM, "Mode", ModValue.EnumValue("normal"), values = listOf("normal", "debug", "bench")),
        ),
    )

    @Test fun saveListDeleteAndPersistAcrossInstances() = runBlocking {
        val dir = tmp.newFolder("modmenu")
        var now = 1_700_000_000_000L
        val store = ModPresetStore(dir) { now }

        assertTrue(store.list(pkg).isEmpty())
        assertFalse(store.fileFor(pkg).exists())

        val saved = store.save(pkg, targetVersionCode = 42L, name = "Speedrun", toggles = speedrun)
        assertEquals(1, saved.presets.size)
        assertEquals(42L, saved.targetVersionCode)
        assertEquals(pkg, saved.targetPackage)
        val preset = saved.presets[0]
        assertEquals("Speedrun", preset.name)
        assertEquals(now, preset.createdAt)
        assertEquals(speedrun, preset.toggles)

        val file = File(dir, "modmenu_presets_com.example.game.json")
        assertTrue(file.isFile)
        val json = JSONObject(file.readText())
        assertEquals(1, json.getInt("schemaVersion"))
        assertEquals(pkg, json.getString("targetPackage"))
        assertEquals(42L, json.getLong("targetVersionCode"))
        val p0 = json.getJSONArray("presets").getJSONObject(0)
        assertEquals("Speedrun", p0.getString("name"))
        assertEquals(now, p0.getLong("createdAt"))
        assertEquals(2.5, p0.getJSONObject("toggles").getDouble("speed"), 0.0)
        assertEquals(90, p0.getJSONObject("toggles").getInt("fps_cap"))
        assertEquals("bench", p0.getJSONObject("toggles").getString("mode"))

        // Instance baru (restart) membaca berkas yang sama.
        val reborn = ModPresetStore(dir) { now }
        assertEquals(saved.presets, reborn.list(pkg))

        // Preset kedua + overwrite nama sama mempertahankan createdAt lama.
        now += 5_000
        val second = reborn.save(pkg, 43L, "Aman", mapOf("debug_log" to ModValue.BoolValue(false)))
        assertEquals(2, second.presets.size)
        assertEquals(43L, second.targetVersionCode)
        assertEquals(now, second.presets[1].createdAt)

        now += 5_000
        val overwritten = reborn.save(pkg, 44L, "Speedrun", mapOf("fps_cap" to ModValue.IntValue(120)))
        assertEquals(2, overwritten.presets.size)
        assertEquals("Speedrun", overwritten.presets[0].name)
        assertEquals(1_700_000_000_000L, overwritten.presets[0].createdAt)
        assertEquals(mapOf("fps_cap" to ModValue.IntValue(120)), overwritten.presets[0].toggles)

        val afterDelete = reborn.delete(pkg, "Aman")
        assertEquals(listOf("Speedrun"), afterDelete.presets.map { it.name })
        assertEquals(listOf("Speedrun"), ModPresetStore(dir).list(pkg).map { it.name })
        // Hapus nama yang tidak ada: tidak error, isi tetap.
        assertEquals(listOf("Speedrun"), reborn.delete(pkg, "tidak-ada").presets.map { it.name })
    }

    @Test fun presetsAreIsolatedPerTarget() = runBlocking {
        val dir = tmp.newFolder("modmenu")
        val store = ModPresetStore(dir) { 123L }
        store.save("com.a", 1L, "Satu", mapOf("x" to ModValue.IntValue(1)))
        store.save("com.b", 2L, "Dua", mapOf("x" to ModValue.IntValue(2)))
        assertEquals(listOf("Satu"), store.list("com.a").map { it.name })
        assertEquals(listOf("Dua"), store.list("com.b").map { it.name })
        assertTrue(File(dir, "modmenu_presets_com.a.json").isFile)
        assertTrue(File(dir, "modmenu_presets_com.b.json").isFile)
    }

    @Test fun blankNameRejectedAndNothingWritten() = runBlocking {
        val dir = tmp.newFolder("modmenu")
        val store = ModPresetStore(dir) { 1L }
        val r = runCatching { store.save(pkg, 1L, "   ", speedrun) }
        assertTrue(r.exceptionOrNull() is IllegalArgumentException)
        assertTrue(store.list(pkg).isEmpty())
        assertFalse(store.fileFor(pkg).exists())

        val tooLong = runCatching { store.save(pkg, 1L, "x".repeat(41), speedrun) }
        assertTrue(tooLong.exceptionOrNull() is IllegalArgumentException)
    }

    @Test fun corruptFileTreatedAsEmptyAndCanBeOverwritten() = runBlocking {
        val dir = tmp.newFolder("modmenu")
        dir.mkdirs()
        File(dir, "modmenu_presets_com.example.game.json").writeText("{rusak")
        val store = ModPresetStore(dir) { 7L }
        assertTrue(store.list(pkg).isEmpty())
        val saved = store.save(pkg, 9L, "Baru", mapOf("mode" to ModValue.EnumValue("debug")))
        assertEquals(1, saved.presets.size)
        assertEquals(9L, saved.targetVersionCode)
        assertEquals("Baru", ModPresetStore(dir).list(pkg)[0].name)
    }

    @Test fun fileNamesAreSanitized() {
        val dir = tmp.newFolder("modmenu")
        val store = ModPresetStore(dir)
        val evil = store.fileFor("../../evil pkg")
        assertEquals(dir, evil.parentFile)
        assertTrue(evil.name.startsWith("modmenu_presets_"))
        assertTrue(evil.name.endsWith(".json"))
        assertFalse(evil.name.contains("/"))
        assertEquals("com_a_b", ModPresetStore.safeName("com/a:b"))
        assertEquals("unknown", ModPresetStore.safeName("   "))
    }

    @Test fun templatesAssetParsesThreeTemplates() {
        val file = File("src/main/assets/modbridge/templates.json")
        assertTrue(file.isFile)
        val templates = ModTemplates.parse(file.readText())
        assertEquals(listOf("Verbose", "Performance", "Minimal"), templates.map { it.name })
        assertEquals(mapOf("debug_log" to ModValue.BoolValue(true), "mode" to ModValue.EnumValue("debug")), templates[0].map)
        assertEquals(
            mapOf(
                "fps_cap" to ModValue.IntValue(120),
                "speed" to ModValue.FloatValue(2.0),
                "debug_log" to ModValue.BoolValue(false),
            ),
            templates[1].map,
        )
        assertEquals(
            mapOf(
                "debug_log" to ModValue.BoolValue(false),
                "mode" to ModValue.EnumValue("normal"),
                "speed" to ModValue.FloatValue(1.0),
            ),
            templates[2].map,
        )
    }

    @Test fun templateMatchAppliesKnownIdsAndSkipsMissing() {
        val templates = ModTemplates.parse(File("src/main/assets/modbridge/templates.json").readText())
        val verbose = templates.first { it.name == "Verbose" }

        val full = ModTemplates.match(verbose, schema)
        assertEquals(listOf("debug_log", "mode"), full.applied)
        assertTrue(full.skipped.isEmpty())
        assertNull(full.note)
        assertEquals(ModValue.BoolValue(true), full.values["debug_log"])
        assertEquals(ModValue.EnumValue("debug"), full.values["mode"])
        assertEquals(ModValue.IntValue(60), full.values["fps_cap"])
        assertEquals(ModValue.FloatValue(1.0), full.values["speed"])

        // Target kecil: tanpa `speed`, dan `fps_cap` dibatasi 90 → 120 tidak valid.
        val small = ModbridgeSchema(
            name = "Small",
            toggles = listOf(
                ModToggle("debug_log", ModToggleType.BOOL, "Verbose log", ModValue.BoolValue(false)),
                ModToggle("fps_cap", ModToggleType.INT, "FPS cap", ModValue.IntValue(60), 30.0, 90.0),
            ),
        )
        val perf = templates.first { it.name == "Performance" }
        val partial = ModTemplates.match(perf, small)
        assertEquals(listOf("debug_log"), partial.applied)
        assertEquals(listOf("fps_cap", "speed"), partial.skipped)
        assertEquals("Template akan set 1 dari 3 toggle; 2 tidak tersedia", partial.note)
        assertEquals(ModValue.BoolValue(false), partial.values["debug_log"])
        assertEquals(ModValue.IntValue(60), partial.values["fps_cap"])
    }

    @Test fun templateMatchSkipsTypeMismatchAndInvalidValue() {
        val odd = ModbridgeSchema(
            name = "Odd",
            toggles = listOf(
                ModToggle("debug_log", ModToggleType.INT, "Debug level", ModValue.IntValue(1), 0.0, 3.0),
                ModToggle("fps_cap", ModToggleType.INT, "FPS cap", ModValue.IntValue(60), 30.0, 90.0),
            ),
        )
        val perf = ModTemplate(
            "Performance",
            mapOf("debug_log" to ModValue.BoolValue(true), "fps_cap" to ModValue.IntValue(120)),
        )
        val match = ModTemplates.match(perf, odd)
        assertTrue(match.applied.isEmpty())
        assertEquals(listOf("debug_log", "fps_cap"), match.skipped)
        assertEquals("Template akan set 0 dari 2 toggle; 2 tidak tersedia", match.note)
        assertEquals(ModValue.IntValue(1), match.values["debug_log"])
        assertEquals(ModValue.IntValue(60), match.values["fps_cap"])
    }

    @Test fun templateParseToleratesBrokenEntries() {
        val parsed = ModTemplates.parse(
            """{"templates":[{"name":"","map":{}},{"name":"A","map":{"x":true}},{"map":{"y":1}},"bukan object"]}""",
        )
        assertEquals(1, parsed.size)
        assertEquals("A", parsed[0].name)
        assertEquals(ModValue.BoolValue(true), parsed[0].map["x"])
        assertTrue(ModTemplates.parse("rusak").isEmpty())
        assertNotNull(ModTemplates.parse("""{"templates":[]}"""))
    }
}
