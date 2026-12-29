package com.tinker.app.data.apk

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ApkAnalyzerBridgeTest {

    @Test
    fun `error json not_apk maps to Error result`() {
        val raw = """{"ok":false,"error":{"code":"not_apk","message":"Bukan APK valid."}}"""

        val result = ApkAnalyzerBridge.parse(raw)

        assertTrue(result is AnalyzeResult.Error)
        assertEquals("not_apk", (result as AnalyzeResult.Error).code)
    }

    @Test
    fun `error json no_dex keeps code and message`() {
        val raw = """{"ok":false,"error":{"code":"no_dex","message":"Tidak ada DEX."}}"""

        val result = ApkAnalyzerBridge.parse(raw)

        assertTrue(result is AnalyzeResult.Error)
        val error = result as AnalyzeResult.Error
        assertEquals("no_dex", error.code)
        assertTrue(error.message.contains("DEX"))
    }

    @Test
    fun `panic error json keeps detail location and context`() {
        val raw = """{"ok":false,"error":{"code":"panic","message":"Analisis gagal di native (panic).","detail":"range start index 1868778515 out of range","location":"src/apk_analyzer.rs:239","context":"analyze_apk: /cache/rustify/picked-1.apk"}}"""

        val result = ApkAnalyzerBridge.parse(raw)

        assertTrue(result is AnalyzeResult.Error)
        val error = result as AnalyzeResult.Error
        assertEquals("panic", error.code)
        assertEquals("range start index 1868778515 out of range", error.detail)
        assertEquals("src/apk_analyzer.rs:239", error.location)
        assertEquals("analyze_apk: /cache/rustify/picked-1.apk", error.context)
    }

    @Test
    fun `dex_parse_error maps to Error without detail when absent`() {
        val raw = """{"ok":false,"error":{"code":"dex_parse_error","message":"DEX tidak bisa dibaca."}}"""

        val result = ApkAnalyzerBridge.parse(raw) as AnalyzeResult.Error

        assertEquals("dex_parse_error", result.code)
        assertEquals(null, result.detail)
        assertEquals(null, result.location)
        assertEquals(null, result.context)
    }

    @Test
    fun `success json maps to report stats and lists`() {
        val raw = """{
          "ok": true,
          "file_name": "demo.apk",
          "file_size_bytes": 12345,
          "dex_count": 2,
          "dex_total_size_bytes": 9000,
          "dexes": [{"name":"classes.dex","version":"035","header_size":112,"file_size":9000,"string_ids":10,"type_ids":4,"proto_ids":2,"field_ids":3,"method_ids":20,"class_defs":5}],
          "native_lib_count": 1,
          "native_total_size_bytes": 1000,
          "native_libs": ["lib/arm64-v8a/libdemo.so"],
          "class_count": 5,
          "candidates": [{"class_name":"Loader","method_name":"load","score":60,"reason":"keyword: load"}],
          "portability": [{"class_name":"Model","score":100,"note":"plain class"}]
        }"""

        val result = ApkAnalyzerBridge.parse(raw)

        assertTrue(result is AnalyzeResult.Success)
        val report = (result as AnalyzeResult.Success).report
        assertEquals("demo.apk", report.fileName)
        assertEquals(2, report.dexCount)
        assertEquals(1, report.nativeLibCount)
        assertEquals(5, report.classCount)
        assertEquals(1, report.candidates.size)
        assertEquals(60, report.candidates[0].score)
        assertEquals(100, report.portability[0].score)
        assertEquals("lib/arm64-v8a/libdemo.so", report.nativeLibs.first())
    }
}
