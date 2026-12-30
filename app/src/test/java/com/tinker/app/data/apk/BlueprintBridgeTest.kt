package com.tinker.app.data.apk

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Tes mapping JSON native → [BlueprintResult] (rev E, Rustify T2). */
class BlueprintBridgeTest {

    @Test
    fun parse_success_json_maps_all_fields() {
        val raw = """
            {
              "ok": true,
              "zip_path": "/cache/rustify/blueprint-123.zip",
              "files": ["blueprint/README.md", "blueprint/rust/Cargo.toml"],
              "classes_included": 3,
              "methods_stubbed": 12,
              "warnings": ["framework class skipped: androidx.foo.Bar"],
              "unknown_types": ["Lcom/foo/Custom;"]
            }
        """.trimIndent()

        val result = BlueprintBridge.parse(raw)
        val summary = (result as BlueprintResult.Success).summary
        assertEquals("/cache/rustify/blueprint-123.zip", summary.zipPath)
        assertEquals(2, summary.files.size)
        assertEquals(3, summary.classesIncluded)
        assertEquals(12, summary.methodsStubbed)
        assertEquals(1, summary.warnings.size)
        assertEquals(listOf("Lcom/foo/Custom;"), summary.unknownTypes)
    }

    @Test
    fun parse_error_json_maps_code_message_detail_location() {
        val raw = """
            {
              "ok": false,
              "code": "no_selection",
              "message": "Belum ada class yang dipilih.",
              "detail": "csv kosong",
              "location": "src/scaffold_gen.rs:100"
            }
        """.trimIndent()

        val result = BlueprintBridge.parse(raw)
        val error = result as BlueprintResult.Error
        assertEquals("no_selection", error.code)
        assertEquals("Belum ada class yang dipilih.", error.message)
        assertEquals("csv kosong", error.detail)
        assertEquals("src/scaffold_gen.rs:100", error.location)
    }

    @Test
    fun parse_invalid_json_becomes_panic_error() {
        val result = BlueprintBridge.parse("bukan json")
        val error = result as BlueprintResult.Error
        assertEquals("panic", error.code)
    }

    @Test
    fun parse_unknown_error_code_defaults() {
        val result = BlueprintBridge.parse("""{"ok":false}""")
        val error = result as BlueprintResult.Error
        assertEquals("unknown", error.code)
        assertEquals("Generate blueprint gagal.", error.message)
    }

    @Test
    fun build_csv_one_descriptor_per_line() {
        val csv = BlueprintBridge.buildCsv(listOf("Lcom/foo/Bar;", "Lcom/foo/Baz;"))
        assertEquals("Lcom/foo/Bar;\nLcom/foo/Baz;", csv)
        assertTrue(csv.lines().all { it.startsWith("L") && it.endsWith(";") })
    }

    @Test
    fun generate_from_native_bridge_smoke() {
        // generate() langsung dipanggil hanya bila libtinker_native.so dimuat
        // (instrumented). Di JVM, parse() yang jadi kontrak utama — di atas.
        // Tes ini memastikan BlueprintBridge berupa objek siap pakai.
        assertTrue(BlueprintBridge.toString().contains("BlueprintBridge"))
    }
}
