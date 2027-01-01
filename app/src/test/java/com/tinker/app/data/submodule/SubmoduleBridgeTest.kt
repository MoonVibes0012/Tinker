package com.tinker.app.data.submodule

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tes JVM Rev F — [SubmoduleBridge.parse]: kontrak JSON flat dari
 * `module_inserter.rs` (sukses + semua kode error), fallback envelope T1,
 * dan hasil native yang tidak valid → error `panic`.
 */
class SubmoduleBridgeTest {

    @Test
    fun parse_success_maps_all_fields_and_warnings() {
        val raw = """
            {"ok":true,"unsigned_path":"/cache/submodule/unsigned-1.apk","module":"opt",
             "abi":"arm64-v8a","input_bytes":120,"output_bytes":4096,
             "warnings":["replaced_existing"]}
        """.trimIndent()
        val result = SubmoduleBridge.parse(raw)
        assertTrue(result is InsertResult.Success)
        val s = (result as InsertResult.Success).summary
        assertEquals("/cache/submodule/unsigned-1.apk", s.unsignedPath)
        assertEquals("opt", s.module)
        assertEquals("arm64-v8a", s.abi)
        assertEquals(120L, s.inputBytes)
        assertEquals(4096L, s.outputBytes)
        assertEquals(listOf("replaced_existing"), s.warnings)
    }

    @Test
    fun parse_success_without_warnings_gives_empty_list() {
        val raw = """{"ok":true,"unsigned_path":"/x/u.apk","module":"opt","abi":"arm64-v8a","input_bytes":1,"output_bytes":2}"""
        val s = (SubmoduleBridge.parse(raw) as InsertResult.Success).summary
        assertEquals(emptyList<String>(), s.warnings)
    }

    @Test
    fun parse_error_codes_pass_through() {
        val codes = listOf(
            "not_apk", "invalid_archive", "abi_unsupported",
            "module_missing", "zip_write_failed", "io_error", "panic",
        )
        for (code in codes) {
            val raw = """{"ok":false,"code":"$code","message":"pesan $code","detail":"detil $code","location":"modul.rs:1"}"""
            val result = SubmoduleBridge.parse(raw)
            assertTrue("$code harus Error", result is InsertResult.Error)
            val e = result as InsertResult.Error
            assertEquals(code, e.code)
            assertEquals("pesan $code", e.message)
            assertEquals("detil $code", e.detail)
            assertEquals("modul.rs:1", e.location)
        }
    }

    @Test
    fun parse_error_without_detail_or_location_gives_null() {
        val raw = """{"ok":false,"code":"abi_unsupported","message":"Hanya armeabi-v7a."}"""
        val e = SubmoduleBridge.parse(raw) as InsertResult.Error
        assertEquals("abi_unsupported", e.code)
        assertEquals("Hanya armeabi-v7a.", e.message)
        assertNull(e.detail)
        assertNull(e.location)
    }

    @Test
    fun parse_falls_back_to_t1_nested_error_envelope() {
        val raw = """{"ok":false,"error":{"code":"io_error","message":"gagal args","detail":"null","location":"jni_bridge.rs"}}"""
        val e = SubmoduleBridge.parse(raw) as InsertResult.Error
        assertEquals("io_error", e.code)
        assertEquals("gagal args", e.message)
        assertNull(e.detail)
        assertEquals("jni_bridge.rs", e.location)
    }

    @Test
    fun parse_invalid_json_becomes_panic_error() {
        val e = SubmoduleBridge.parse("bukan json") as InsertResult.Error
        assertEquals("panic", e.code)
        assertTrue(e.message.contains("tidak valid"))
    }

    @Test
    fun parse_missing_code_and_message_uses_unknown_defaults() {
        val e = SubmoduleBridge.parse("""{"ok":false}""") as InsertResult.Error
        assertEquals("unknown", e.code)
        assertTrue(e.message.isNotEmpty())
    }

    @Test
    fun parse_non_string_warning_entries_are_ignored_safely() {
        val raw = """{"ok":true,"unsigned_path":"/u.apk","module":"opt","abi":"arm64-v8a","input_bytes":1,"output_bytes":2,"warnings":["", "w1"]}"""
        val s = (SubmoduleBridge.parse(raw) as InsertResult.Success).summary
        assertEquals(listOf("w1"), s.warnings)
    }
}
