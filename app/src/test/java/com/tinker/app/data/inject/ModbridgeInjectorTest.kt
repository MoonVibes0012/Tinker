package com.tinker.app.data.inject

import com.tinker.app.data.submodule.SignResult
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Rev G.1 — tes JVM [ModbridgeInjectBridge] + [ModbridgeInjector] (fake env/JNI/signer). */
class ModbridgeInjectorTest {

    @get:Rule
    val tmp = TemporaryFolder()

    // ── Bridge ──────────────────────────────────────────────────────────────

    @Test fun bridge_parses_stub_success() {
        val json = """{"ok":true,"mode":"stub","unsigned_path":"/cache/unsigned-1.apk","package":"com.example.demo","authority":"com.example.demo.tinker.modbridge","dex_entry":"classes2.dex","schema_json":"{\"v\":1}","toggles":1,"input_bytes":100,"output_bytes":200,"warnings":["w1"]}"""
        val r = ModbridgeInjectBridge.parse(json) as InjectBridgeResult.StubSuccess
        assertEquals("/cache/unsigned-1.apk", r.unsignedPath)
        assertEquals("com.example.demo", r.packageName)
        assertEquals("classes2.dex", r.dexEntry)
        assertEquals(1, r.toggles)
        assertEquals(100L, r.inputBytes)
        assertEquals(200L, r.outputBytes)
        assertEquals(listOf("w1"), r.warnings)
    }

    @Test fun bridge_parses_lspatch_success() {
        val json = """{"ok":true,"mode":"lspatch","unsigned_path":"/cache/unsigned-2.apk","package":"com.tinker.app","authority":"com.tinker.app.tinker.modbridge","module":"TinkerHookModule","module_package":"com.tinker.modbridge.hook","rules_applied":2,"hooks_active":2,"provider_real":true,"android_min":28,"dex_entry":"classes3.dex","input_bytes":10,"output_bytes":20,"warnings":[]}"""
        val r = ModbridgeInjectBridge.parse(json) as InjectBridgeResult.LspatchSuccess
        assertEquals("TinkerHookModule", r.module)
        assertEquals(2, r.rulesApplied)
        assertEquals(2, r.hooksActive)
        assertTrue(r.providerReal)
        assertEquals(28, r.androidMin)
        assertEquals("classes3.dex", r.dexEntry)
    }

    @Test fun bridge_parses_structured_error() {
        val json = """{"ok":false,"code":"authority_conflict","message":"Authority sudah ada.","detail":"com.foo.tinker.modbridge"}"""
        val r = ModbridgeInjectBridge.parse(json) as InjectBridgeResult.Error
        assertEquals("authority_conflict", r.code)
        assertEquals("Authority sudah ada.", r.message)
        assertEquals("com.foo.tinker.modbridge", r.detail)
        val noDetail = ModbridgeInjectBridge.parse("""{"ok":false,"code":"not_apk","message":"bukan apk"}""") as InjectBridgeResult.Error
        assertNull(noDetail.detail)
        val bad = ModbridgeInjectBridge.parse("bukan json") as InjectBridgeResult.Error
        assertEquals("invalid_json", bad.code)
        val unknown = ModbridgeInjectBridge.parse("""{"ok":true,"mode":"ajaib"}""") as InjectBridgeResult.Error
        assertEquals("invalid_json", unknown.code)
    }

    // ── Fake env ────────────────────────────────────────────────────────────

    private class FakeEnv(workDir: File, val assets: MutableMap<String, ByteArray>) : InjectEnv {
        override val workDir: File = workDir
        override fun readAsset(path: String): ByteArray? = assets[path]
        override fun listAssets(dir: String): List<String> = assets.keys
            .filter { it.startsWith("$dir/") }
            .mapNotNull { it.removePrefix("$dir/").substringBefore('/').takeIf { s -> s.isNotEmpty() && s != it.removePrefix("$dir/") } }
            .distinct()
    }

    private fun fullAssets(): MutableMap<String, ByteArray> = mutableMapOf(
        ModbridgeInjector.PROVIDER_DEX_ASSET to "dex\n035\u0000PROVIDER".toByteArray(),
        ModbridgeInjector.MODULE_APK_ASSET to "PK-module".toByteArray(),
        "lspatch/loader.dex" to "dex\n035\u0000LOADER".toByteArray(),
        "lspatch/metaloader.dex" to "dex\n035\u0000METALOADER".toByteArray(),
        "lspatch/so/arm64-v8a/liblspatch.so" to "SO64".toByteArray(),
        "lspatch/so/armeabi-v7a/liblspatch.so" to "SO32".toByteArray(),
        "signing/tinker-module-signer.p12" to "P12".toByteArray(),
    )

    private fun fakeSigner(): (String, ByteArray) -> SignResult = { unsignedPath, keystore ->
        val unsigned = File(unsignedPath)
        if (!unsigned.isFile) {
            SignResult.Error("unsigned tidak ada")
        } else if (!keystore.contentEquals("P12".toByteArray())) {
            SignResult.Error("keystore salah")
        } else {
            val signed = File(unsigned.parentFile, "signed-" + unsigned.name)
            signed.writeBytes(unsigned.readBytes() + "SIGNED".toByteArray())
            SignResult.Success(signed.absolutePath, signed.length(), verifiedV1 = true, verifiedV2 = true)
        }
    }

    private fun unsignedFile(name: String): String {
        val f = File(tmp.root, name)
        f.writeBytes("UNSIGNED-APK".toByteArray())
        return f.absolutePath
    }

    private fun sourceApk(name: String = "picked.apk"): String {
        val f = File(tmp.root, name)
        f.writeBytes("SOURCE-APK".toByteArray())
        return f.absolutePath
    }

    // ── Mode A ──────────────────────────────────────────────────────────────

    @Test fun stub_flow_prepares_asset_calls_native_signs_and_deletes_unsigned() {
        val assets = fullAssets()
        val env = FakeEnv(File(tmp.root, "work"), assets)
        var captured: Triple<String, String, String>? = null
        var stagedBytesAtCall: String? = null
        val unsigned = unsignedFile("unsigned-stub.apk")
        val source = sourceApk()
        val injector = ModbridgeInjector(
            env = env,
            injectStubFn = { apk, label, dex ->
                captured = Triple(apk, label, dex)
                stagedBytesAtCall = File(apk).readText()
                JSONObject()
                    .put("ok", true).put("mode", "stub").put("unsigned_path", unsigned)
                    .put("package", "com.example.demo").put("authority", "com.example.demo.tinker.modbridge")
                    .put("dex_entry", "classes2.dex").put("schema_json", "{\"v\":1}")
                    .put("toggles", 1).put("input_bytes", 100).put("output_bytes", 200)
                    .put("warnings", org.json.JSONArray().put("w1"))
                    .toString()
            },
            signFn = fakeSigner(),
        )
        val outcome = injector.injectStub(source, "Demo App")
        val s = (outcome as InjectOutcome.Success).summary
        assertEquals(InjectMode.STUB, s.mode)
        assertEquals("Demo App", s.label)
        assertEquals("com.example.demo", s.packageName)
        assertEquals(1, s.toggles)
        assertEquals(0, s.rulesApplied)
        assertEquals(0, s.hooksActive)
        assertFalse(s.providerReal)
        assertNull(s.module)
        assertEquals(26, s.androidMin)
        assertTrue(s.verifiedV1 && s.verifiedV2)
        assertEquals(listOf("w1"), s.warnings)
        assertTrue(s.signedPath.contains("signed-unsigned-stub.apk"))
        assertTrue(File(s.signedPath).isFile)
        assertEquals("UNSIGNED-APK".toByteArray().size + 6L, s.outputBytes)
        // APK sumber di-stage ke cache kerja lalu path salinannya dikirim ke native.
        val (apk, label, dexPath) = captured!!
        assertTrue(File(apk).name.startsWith("input-"))
        assertEquals(env.workDir.absolutePath, File(apk).parentFile.absolutePath)
        assertEquals("SOURCE-APK", stagedBytesAtCall)
        assertEquals("Demo App", label)
        assertEquals("dex\n035\u0000PROVIDER", File(dexPath).readText())
        // Berkas unsigned dihapus setelah signing; input staged & sumber tetap ada.
        assertFalse(File(unsigned).exists())
        assertFalse(File(apk).exists())
        assertTrue(File(source).isFile)
    }

    @Test fun stub_missing_source_apk_returns_io_error_before_native() {
        val env = FakeEnv(File(tmp.root, "work-missing"), fullAssets())
        var called = false
        val injector = ModbridgeInjector(
            env = env,
            injectStubFn = { _, _, _ -> called = true; "{}" },
            signFn = fakeSigner(),
        )
        val f = injector.injectStub(File(tmp.root, "tidak-ada.apk").absolutePath, "X") as InjectOutcome.Failure
        assertEquals("io_error", f.code)
        assertEquals(InjectOutcome.STAGE_PREPARE, f.stage)
        assertFalse(called)
    }

    @Test fun stub_missing_asset_returns_asset_missing_before_native() {
        val assets = fullAssets()
        assets.remove(ModbridgeInjector.PROVIDER_DEX_ASSET)
        val env = FakeEnv(File(tmp.root, "work2"), assets)
        var called = false
        val injector = ModbridgeInjector(
            env = env,
            injectStubFn = { _, _, _ -> called = true; "{}" },
            signFn = fakeSigner(),
        )
        val f = injector.injectStub(sourceApk("missing-asset.apk"), "X") as InjectOutcome.Failure
        assertEquals("asset_missing", f.code)
        assertEquals(InjectOutcome.STAGE_PREPARE, f.stage)
        assertFalse(called)
    }

    @Test fun stub_native_error_passes_code_through() {
        val env = FakeEnv(File(tmp.root, "work3"), fullAssets())
        val injector = ModbridgeInjector(
            env = env,
            injectStubFn = { _, _, _ -> """{"ok":false,"code":"authority_conflict","message":"sudah ada","detail":"d"}""" },
            signFn = fakeSigner(),
        )
        val f = injector.injectStub(sourceApk("conflict.apk"), "X") as InjectOutcome.Failure
        assertEquals("authority_conflict", f.code)
        assertEquals("sudah ada", f.message)
        assertEquals("d", f.detail)
        assertEquals(InjectOutcome.STAGE_INJECT, f.stage)
    }

    @Test fun stub_sign_failure_returns_sign_failed_and_removes_unsigned() {
        val env = FakeEnv(File(tmp.root, "work4"), fullAssets())
        val unsigned = unsignedFile("unsigned-signfail.apk")
        val injector = ModbridgeInjector(
            env = env,
            injectStubFn = { _, _, _ ->
                """{"ok":true,"mode":"stub","unsigned_path":"${unsigned.replace("\\", "\\\\")}","package":"com.x","authority":"com.x.tinker.modbridge","dex_entry":"classes2.dex","schema_json":"{}","toggles":1,"input_bytes":1,"output_bytes":2,"warnings":[]}"""
            },
            signFn = { _, _ -> SignResult.Error("kunci rusak", "detail sign") },
        )
        val f = injector.injectStub(sourceApk("signfail.apk"), "X") as InjectOutcome.Failure
        assertEquals("sign_failed", f.code)
        assertEquals(InjectOutcome.STAGE_SIGN, f.stage)
        assertEquals("detail sign", f.detail)
        assertFalse(File(unsigned).exists())
    }

    // ── Mode B ──────────────────────────────────────────────────────────────

    @Test fun lspatch_flow_writes_rules_and_lspatch_assets_then_returns_summary() {
        val env = FakeEnv(File(tmp.root, "work5"), fullAssets())
        var capturedRules: File? = null
        var capturedDir: File? = null
        var capturedModule: String? = null
        var capturedApk: String? = null
        val unsigned = unsignedFile("unsigned-lsp.apk")
        val source = sourceApk("picked-lsp.apk")
        val injector = ModbridgeInjector(
            env = env,
            injectLspatchFn = { apk, module, rules, dir, dex ->
                assertTrue(File(apk).name.startsWith("input-"))
                assertEquals("SOURCE-APK", File(apk).readText())
                capturedApk = apk
                capturedModule = module
                capturedRules = File(rules)
                capturedDir = File(dir)
                assertTrue(File(dex).isFile)
                JSONObject()
                    .put("ok", true).put("mode", "lspatch").put("unsigned_path", unsigned)
                    .put("package", "com.tinker.app").put("authority", "com.tinker.app.tinker.modbridge")
                    .put("module", "TinkerHookModule").put("module_package", "com.tinker.modbridge.hook")
                    .put("rules_applied", 2).put("hooks_active", 2).put("provider_real", true)
                    .put("android_min", 28).put("dex_entry", "classes3.dex")
                    .put("input_bytes", 10).put("output_bytes", 20)
                    .put("warnings", org.json.JSONArray())
                    .toString()
            },
            signFn = fakeSigner(),
        )
        val outcome = injector.injectLspatch(source, "Tinker", SelfDemoPreset.rules())
        val s = (outcome as InjectOutcome.Success).summary
        assertEquals(InjectMode.LSPATCH, s.mode)
        assertEquals(2, s.toggles)
        assertEquals(2, s.rulesApplied)
        assertEquals(2, s.hooksActive)
        assertTrue(s.providerReal)
        assertEquals(28, s.androidMin)
        assertEquals("TinkerHookModule", s.module)
        assertEquals("classes3.dex", s.dexEntry)
        assertTrue(File(s.signedPath).isFile)
        assertFalse(File(unsigned).exists())
        assertFalse(File(capturedApk!!).exists())
        // rules.json di cache memuat rules + schema (nama "Tinker (LSPatch)").
        val rulesRoot = JSONObject(capturedRules!!.readText())
        assertEquals(2, rulesRoot.getJSONArray("rules").length())
        assertEquals("Tinker (LSPatch)", rulesRoot.getJSONObject("schema").getString("name"))
        assertEquals(2, rulesRoot.getJSONObject("schema").getInt("hooks_active"))
        assertTrue(s.schemaJson.contains("hooks_active"))
        // Aset LSPatch tersalin ke cache/lspatch.
        val dir = capturedDir!!
        assertEquals("dex\n035\u0000LOADER", File(dir, "loader.dex").readText())
        assertEquals("dex\n035\u0000METALOADER", File(dir, "metaloader.dex").readText())
        assertEquals("SO64", File(dir, "so/arm64-v8a/liblspatch.so").readText())
        assertEquals("SO32", File(dir, "so/armeabi-v7a/liblspatch.so").readText())
        assertFalse(File(dir, "so/x86/liblspatch.so").exists())
        assertEquals("PK-module", File(capturedModule!!).readText())
    }

    @Test fun lspatch_rejects_empty_rules_before_native() {
        val env = FakeEnv(File(tmp.root, "work6"), fullAssets())
        var called = false
        val injector = ModbridgeInjector(
            env = env,
            injectLspatchFn = { _, _, _, _, _ -> called = true; "{}" },
            signFn = fakeSigner(),
        )
        val f = injector.injectLspatch(sourceApk("empty-rules.apk"), "X", emptyList()) as InjectOutcome.Failure
        assertEquals("rules_invalid", f.code)
        assertFalse(called)
    }

    @Test fun lspatch_missing_lspatch_assets_returns_asset_missing() {
        val assets = fullAssets()
        assets.remove("lspatch/so/arm64-v8a/liblspatch.so")
        val env = FakeEnv(File(tmp.root, "work7"), assets)
        val injector = ModbridgeInjector(
            env = env,
            injectLspatchFn = { _, _, _, _, _ -> "{}" },
            signFn = fakeSigner(),
        )
        val f = injector.injectLspatch(sourceApk("no-lsp-assets.apk"), "X", SelfDemoPreset.rules()) as InjectOutcome.Failure
        assertEquals("asset_missing", f.code)
        assertEquals(InjectOutcome.STAGE_PREPARE, f.stage)
    }

    @Test fun lspatch_native_exception_becomes_panic_failure() {
        val env = FakeEnv(File(tmp.root, "work8"), fullAssets())
        val injector = ModbridgeInjector(
            env = env,
            injectLspatchFn = { _, _, _, _, _ -> throw IllegalStateException("boom") },
            signFn = fakeSigner(),
        )
        val f = injector.injectLspatch(sourceApk("panic.apk"), "X", SelfDemoPreset.rules()) as InjectOutcome.Failure
        assertEquals("panic", f.code)
        assertTrue(f.message.contains("boom"))
    }
}
