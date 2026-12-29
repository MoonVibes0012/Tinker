package com.tinker.app.feature.rustify

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RustifyErrorDetailTest {

    @Test
    fun `panic error detail includes payload location file and cache path`() {
        val json = RustifyErrorDetail.build(
            code = "panic",
            message = "Analisis gagal di native (panic).",
            detail = "range start index 1868778515 out of range for slice of length 200",
            location = "src/apk_analyzer.rs:239",
            context = "analyze_apk: /data/user/0/com.tinker.app/cache/rustify/picked-1.apk",
            fileName = "tinker.apk",
            fileSizeBytes = 10_839_309L,
            cachePath = "/data/user/0/com.tinker.app/cache/rustify/picked-1.apk",
            stage = RustifyErrorDetail.STAGE_ANALYZE,
        )

        val obj = JSONObject(json)
        assertEquals("panic", obj.getString("code"))
        assertEquals("analyze", obj.getString("stage"))
        assertEquals("src/apk_analyzer.rs:239", obj.getString("location"))
        assertEquals("tinker.apk", obj.getString("file_name"))
        assertEquals(10_839_309L, obj.getLong("file_size_bytes"))
        assertTrue(obj.getString("detail").contains("out of range"))
        assertTrue(obj.getString("cache_path").contains("rustify/picked-1.apk"))
    }

    @Test
    fun `copy_failed detail omits native fields and records stage copy`() {
        val json = RustifyErrorDetail.build(
            code = "copy_failed",
            message = "berkas kosong (0 byte)",
            detail = "java.io.IOException",
            fileName = "catatan.txt",
            stage = RustifyErrorDetail.STAGE_COPY,
        )

        val obj = JSONObject(json)
        assertEquals("copy_failed", obj.getString("code"))
        assertEquals("copy", obj.getString("stage"))
        assertFalse(obj.has("location"))
        assertFalse(obj.has("cache_path"))
    }
}
