package com.tinker.app.data.apk

import com.tinker.app.domain.model.PortabilityEntry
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
        // JSON lama (rev B/C) tanpa field rev D → default aman, bukan crash.
        assertEquals("", report.candidates[0].packageName)
        assertEquals("Loader", report.candidates[0].fullName)
        assertEquals(false, report.candidates[0].isFramework)
        assertEquals("Loader.load", report.candidates[0].displayName)
        assertEquals("", report.portability[0].packageName)
        assertEquals("Model", report.portability[0].fullName)
        assertEquals(false, report.portability[0].isFramework)
        assertEquals("", report.portability[0].category)
        assertEquals("Model", report.portability[0].displayName)
    }

    @Test
    fun `rev D json maps package full name is framework and category`() {
        val raw = """{
          "ok": true,
          "file_name": "revd.apk",
          "file_size_bytes": 1000,
          "dex_count": 1,
          "dex_total_size_bytes": 900,
          "dexes": [],
          "native_lib_count": 0,
          "native_total_size_bytes": 0,
          "native_libs": [],
          "class_count": 2,
          "candidates": [
            {"class_name":"Calc","method_name":"compute","score":60,"reason":"keyword: compute","package":"com.example.app","full_name":"com.example.app.Calc","is_framework":false},
            {"class_name":"Bar","method_name":"decode","score":30,"reason":"framework/library · keyword: decode","package":"androidx.foo","full_name":"androidx.foo.Bar","is_framework":true}
          ],
          "portability": [
            {"class_name":"Calc","score":100,"note":"plain logic class — kandidat portabel","package":"com.example.app","full_name":"com.example.app.Calc","is_framework":false,"category":"plain"},
            {"class_name":"Bar","score":0,"note":"framework/library — bukan kode app","package":"androidx.foo","full_name":"androidx.foo.Bar","is_framework":true,"category":"framework"}
          ]
        }"""

        val report = (ApkAnalyzerBridge.parse(raw) as AnalyzeResult.Success).report
        assertEquals("com.example.app.Calc", report.candidates[0].fullName)
        assertEquals("com.example.app", report.candidates[0].packageName)
        assertEquals(false, report.candidates[0].isFramework)
        assertEquals("com.example.app.Calc.compute", report.candidates[0].displayName)
        assertEquals("androidx.foo.Bar", report.candidates[1].fullName)
        assertEquals(true, report.candidates[1].isFramework)

        assertEquals("com.example.app.Calc", report.portability[0].displayName)
        assertEquals("app", report.portability[0].badge)
        assertEquals("plain", report.portability[0].category)
        assertEquals("androidx.foo.Bar", report.portability[1].displayName)
        assertEquals("framework/library", report.portability[1].badge)
        assertEquals(true, report.portability[1].isFramework)
        assertEquals(0, report.portability[1].score)
    }

    @Test
    fun `rev E json maps canonical descriptors and app classes`() {
        val raw = """{
          "ok": true,
          "file_name": "reve.apk",
          "file_size_bytes": 1000,
          "dex_count": 1,
          "dex_total_size_bytes": 900,
          "dexes": [],
          "native_lib_count": 0,
          "native_total_size_bytes": 0,
          "native_libs": [],
          "class_count": 3,
          "candidates": [
            {"class_name":"Calc","method_name":"compute","score":60,"reason":"keyword: compute","package":"com.example.app","full_name":"com.example.app.Calc","is_framework":false,"descriptor":"Lcom/example/app/Calc;"}
          ],
          "portability": [
            {"class_name":"Inner","score":100,"note":"plain","package":"com.example.app","full_name":"com.example.app.Outer${'$'}Inner","is_framework":false,"category":"plain","descriptor":"Lcom/example/app/Outer${'$'}Inner;"}
          ],
          "app_classes": [
            {"descriptor":"Lcom/example/app/ControlSpec;","full_name":"com.example.app.ControlSpec","package":"com.example.app","method_count":35,"category":"plain"}
          ]
        }"""

        val report = (ApkAnalyzerBridge.parse(raw) as AnalyzeResult.Success).report
        assertEquals("Lcom/example/app/Calc;", report.candidates[0].descriptor)
        assertEquals("Lcom/example/app/Calc;", report.candidates[0].selectionKey)
        assertEquals("Lcom/example/app/Outer${'$'}Inner;", report.portability[0].selectionKey)
        assertEquals("Lcom/example/app/ControlSpec;", report.appClasses[0].descriptor)
        assertEquals("Lcom/example/app/ControlSpec;", report.appClasses[0].selectionKey)
        assertEquals(35, report.appClasses[0].methodCount)
        assertEquals("plain", report.appClasses[0].category)
        assertEquals(true, report.appClasses[0].selectable)
    }

    @Test
    fun `legacy json without descriptor falls back to dotted full name`() {
        val raw = """{
          "ok": true,
          "file_name": "old.apk",
          "file_size_bytes": 1000,
          "dex_count": 1,
          "dex_total_size_bytes": 900,
          "dexes": [],
          "native_lib_count": 0,
          "native_total_size_bytes": 0,
          "native_libs": [],
          "class_count": 1,
          "candidates": [
            {"class_name":"Calc","method_name":"compute","score":60,"reason":"keyword: compute","package":"com.example.app","full_name":"com.example.app.Calc","is_framework":false}
          ],
          "portability": [
            {"class_name":"Calc","score":100,"note":"plain","package":"com.example.app","full_name":"com.example.app.Calc","is_framework":false,"category":"plain"}
          ]
        }"""

        val report = (ApkAnalyzerBridge.parse(raw) as AnalyzeResult.Success).report
        assertEquals("", report.candidates[0].descriptor)
        assertEquals("Lcom/example/app/Calc;", report.candidates[0].selectionKey)
        assertEquals("Lcom/example/app/Calc;", report.portability[0].selectionKey)
        // JSON rev E lama tanpa app_classes → daftar kosong, bukan crash.
        assertEquals(0, report.appClasses.size)
    }

    @Test
    fun `android dependent entry badge is explicit`() {
        val entry = PortabilityEntry(
            className = "MainActivity",
            fullName = "com.example.app.MainActivity",
            score = 47,
            category = "android",
        )
        assertEquals("Android-dependent", entry.badge)
        assertEquals("com.example.app.MainActivity", entry.displayName)
    }
}
