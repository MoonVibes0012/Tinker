package com.tinker.app.data.submodule

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Tes JVM Rev F — [ModuleCatalog]: metadata `assets/modules/opt/module.json`
 * yang di-commit benar-benar cocok dengan katalog (id, abi, exports) dan
 * parser menolak JSON yang tidak lengkap.
 */
class ModuleCatalogTest {

    private fun realModuleJson(): String {
        val candidates = listOf(
            File("src/main/assets/modules/opt/module.json"),
            File("app/src/main/assets/modules/opt/module.json"),
        )
        return (candidates.firstOrNull { it.isFile }
            ?: error("module.json tidak ditemukan (cwd=${File(".").absolutePath})")).readText()
    }

    @Test
    fun parse_committed_opt_module_json() {
        val json = realModuleJson()
        val info = ModuleCatalog.parse(json)
        assertNotNull("module.json opt harus valid: $json", info)
        info!!
        assertEquals("opt", info.id)
        assertEquals("Optimization helper", info.name)
        assertEquals("arm64-v8a", info.abi)
        assertEquals("0.1.0", info.version)
        assertTrue("ukuran .so harus > 0", info.sizeBytes > 0)
        assertTrue("sha256 64 hex", Regex("^[0-9a-f]{64}$").matches(info.sha256))
        assertTrue(info.exports.isNotEmpty())
        assertTrue(info.exportsSummary.isNotEmpty())
        assertEquals("modules/arm64-v8a/libtinker_opt.so", info.soAssetPath)
        assertEquals("modules/opt/module.json", info.jsonAssetPath)
    }

    @Test
    fun parse_full_json_reads_all_fields() {
        val json = JSONObject()
            .put("id", "opt").put("name", "Optimization helper").put("version", "1.2.3")
            .put("abi", "arm64-v8a").put("size", 123).put("sha256", "ab".repeat(32))
            .put("exports", org.json.JSONArray(listOf("version", "ping", "checksum")))
            .toString()
        val info = ModuleCatalog.parse(json)!!
        assertEquals("1.2.3", info.version)
        assertEquals(123L, info.sizeBytes)
        assertEquals("ab".repeat(32), info.sha256)
        assertEquals(listOf("version", "ping", "checksum"), info.exports)
        assertEquals("version, ping, checksum", info.exportsSummary)
    }

    @Test
    fun parse_missing_required_field_returns_null() {
        assertNull(ModuleCatalog.parse("""{"id":"opt","name":"x","version":"1","abi":""}"""))
        assertNull(ModuleCatalog.parse("""{"id":"opt","name":"x"}"""))
        assertNull(ModuleCatalog.parse("""{"id":"","name":"x","version":"1","abi":"arm64-v8a"}"""))
    }

    @Test
    fun parse_broken_json_returns_null() {
        assertNull(ModuleCatalog.parse("{bukan json"))
        assertNull(ModuleCatalog.parse(""))
    }

    @Test
    fun parse_without_exports_is_allowed() {
        val info = ModuleCatalog.parse("""{"id":"m","name":"M","version":"1","abi":"arm64-v8a"}""")!!
        assertEquals(emptyList<String>(), info.exports)
        assertEquals("", info.exportsSummary)
        assertEquals(0L, info.sizeBytes)
    }
}
