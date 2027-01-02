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

    // ── Mode C — Dex Patch (Rev G.2) ────────────────────────────────────────

    @Test fun bridge_parses_dex_patch_success() {
        val json = """{"ok":true,"mode":"dex_patch","unsigned_path":"/cache/unsigned-3.apk","package":"com.example.demo","authority":"com.example.demo.tinker.modbridge","rules_total":2,"rules_patched":1,"rules_skipped":1,"skipped_reasons":["rule_2: field_set_unsupported"],"patched_methods":1,"dex_patched":["classes.dex"],"dex_entry":"classes2.dex","schema_json":"{\"v\":1,\"mode\":\"dex_patch\"}","toggles":2,"input_bytes":100,"output_bytes":200,"warnings":["w1"]}"""
        val r = ModbridgeInjectBridge.parse(json) as InjectBridgeResult.DexPatchSuccess
        assertEquals("/cache/unsigned-3.apk", r.unsignedPath)
        assertEquals("com.example.demo", r.packageName)
        assertEquals(2, r.rulesTotal)
        assertEquals(1, r.rulesPatched)
        assertEquals(1, r.rulesSkipped)
        assertEquals(listOf("rule_2: field_set_unsupported"), r.skippedReasons)
        assertEquals(1, r.patchedMethods)
        assertEquals(listOf("classes.dex"), r.dexPatched)
        assertEquals("classes2.dex", r.dexEntry)
        assertEquals(2, r.toggles)
        assertEquals(listOf("w1"), r.warnings)
        // unsigned_path kosong → error invalid_json.
        val bad = ModbridgeInjectBridge.parse("""{"ok":true,"mode":"dex_patch","unsigned_path":"","package":"x"}""") as InjectBridgeResult.Error
        assertEquals("invalid_json", bad.code)
    }

    @Test fun dexpatch_flow_writes_rules_calls_native_signs_and_summarizes() {
        val assets = fullAssets()
        val env = FakeEnv(File(tmp.root, "work-dexp"), assets)
        var captured: Triple<String, String, String>? = null // apk, label, providerDexPath
        var capturedRules: String? = null
        var providerBytesAtCall: String? = null
        var rulesAtCall: String? = null
        val unsigned = unsignedFile("unsigned-dexp.apk")
        val source = sourceApk("dexp-source.apk")
        val injector = ModbridgeInjector(
            env = env,
            injectDexPatchFn = { apk, label, rulesPath, providerDexPath ->
                captured = Triple(apk, label, providerDexPath)
                capturedRules = rulesPath
                rulesAtCall = File(rulesPath).readText()
                providerBytesAtCall = File(providerDexPath).readText()
                JSONObject()
                    .put("ok", true).put("mode", "dex_patch").put("unsigned_path", unsigned)
                    .put("package", "com.example.demo").put("authority", "com.example.demo.tinker.modbridge")
                    .put("rules_total", 2).put("rules_patched", 1).put("rules_skipped", 1)
                    .put("skipped_reasons", org.json.JSONArray().put("rule_2: field_set_unsupported"))
                    .put("patched_methods", 1)
                    .put("dex_patched", org.json.JSONArray().put("classes.dex"))
                    .put("dex_entry", "classes2.dex")
                    .put("schema_json", "{\"v\":1,\"mode\":\"dex_patch\",\"injected\":true,\"stubs\":false,\"hooks_active\":1,\"toggles\":[]}")
                    .put("toggles", 2).put("input_bytes", 100).put("output_bytes", 200)
                    .put("warnings", org.json.JSONArray().put("1 field_set rule tidak didukung di Mode C (API 26–27) — akan dilewati; gunakan SDK manual atau LSPatch (API 28+) untuk field_set"))
                    .toString()
            },
            signFn = fakeSigner(),
        )
        val outcome = injector.injectDexPatch(source, "Demo", SelfDemoPreset.rules())
        val s = (outcome as InjectOutcome.Success).summary
        assertEquals(InjectMode.DEX_PATCH, s.mode)
        assertEquals("com.example.demo", s.packageName)
        assertEquals("com.example.demo.tinker.modbridge", s.authority)
        assertEquals(2, s.toggles)
        assertEquals(2, s.rulesTotal)
        assertEquals(1, s.rulesPatched)
        assertEquals(1, s.rulesSkipped)
        assertEquals(listOf("rule_2: field_set_unsupported"), s.skippedReasons)
        assertEquals(1, s.patchedMethods)
        assertEquals(listOf("classes.dex"), s.dexPatched)
        assertEquals(1, s.rulesApplied)
        assertEquals(1, s.hooksActive)
        assertTrue(s.providerReal)
        assertEquals(26, s.androidMin)
        assertEquals("classes2.dex", s.dexEntry)
        assertNull(s.module)
        assertTrue(s.verifiedV1)
        assertTrue(s.verifiedV2)
        assertEquals("{\"v\":1,\"mode\":\"dex_patch\",\"injected\":true,\"stubs\":false,\"hooks_active\":1,\"toggles\":[]}", s.schemaJson)
        assertEquals(1, s.warnings.size)
        assertTrue(s.warnings[0].contains("field_set"))
        assertTrue(File(s.signedPath).isFile)
        assertFalse(File(unsigned).exists())
        assertFalse("input staged dihapus", File(captured!!.first).exists())
        assertEquals("Demo", captured!!.second)
        assertEquals("dex\n035\u0000PROVIDER", providerBytesAtCall)
        val rulesRoot = JSONObject(rulesAtCall!!)
        assertEquals(2, rulesRoot.getJSONArray("rules").length())
        assertEquals("rule_1", rulesRoot.getJSONArray("rules").getJSONObject(0).getString("id"))
        assertEquals("field_set", rulesRoot.getJSONArray("rules").getJSONObject(1).getString("kind"))
        assertEquals("Demo (Dex Patch)", rulesRoot.getJSONObject("schema").getString("name"))
        assertTrue(capturedRules!!.endsWith("rules-dexpatch.json"))
    }

    @Test fun dexpatch_rejects_empty_rules_before_native() {
        val env = FakeEnv(File(tmp.root, "work-dexp2"), fullAssets())
        var called = false
        val injector = ModbridgeInjector(
            env = env,
            injectDexPatchFn = { _, _, _, _ -> called = true; "{}" },
            signFn = fakeSigner(),
        )
        val f = injector.injectDexPatch(sourceApk("dexp-empty.apk"), "X", emptyList()) as InjectOutcome.Failure
        assertEquals("rules_invalid", f.code)
        assertEquals(InjectOutcome.STAGE_PREPARE, f.stage)
        assertFalse(called)
    }

    @Test fun dexpatch_missing_provider_asset_returns_asset_missing() {
        val assets = fullAssets()
        assets.remove(ModbridgeInjector.PROVIDER_DEX_ASSET)
        val env = FakeEnv(File(tmp.root, "work-dexp3"), assets)
        val injector = ModbridgeInjector(
            env = env,
            injectDexPatchFn = { _, _, _, _ -> "{}" },
            signFn = fakeSigner(),
        )
        val f = injector.injectDexPatch(sourceApk("dexp-noasset.apk"), "X", SelfDemoPreset.rules()) as InjectOutcome.Failure
        assertEquals("asset_missing", f.code)
        assertEquals(InjectOutcome.STAGE_PREPARE, f.stage)
    }

    @Test fun dexpatch_native_error_and_sign_failure_pass_through() {
        val env = FakeEnv(File(tmp.root, "work-dexp4"), fullAssets())
        val injector = ModbridgeInjector(
            env = env,
            injectDexPatchFn = { _, _, _, _ ->
                """{"ok":false,"code":"dex_patch_failed","message":"Semua rule dilewati","detail":"rule_1: class_not_found"}"""
            },
            signFn = fakeSigner(),
        )
        val f = injector.injectDexPatch(sourceApk("dexp-fail.apk"), "X", SelfDemoPreset.rules()) as InjectOutcome.Failure
        assertEquals("dex_patch_failed", f.code)
        assertEquals("Semua rule dilewati", f.message)
        assertEquals("rule_1: class_not_found", f.detail)
        assertEquals(InjectOutcome.STAGE_INJECT, f.stage)

        // Sign gagal (mis. exception BC di HP lama) → sign_failed tahap sign.
        val unsigned = unsignedFile("unsigned-dexp-sign.apk")
        val injector2 = ModbridgeInjector(
            env = env,
            injectDexPatchFn = { _, _, _, _ ->
                """{"ok":true,"mode":"dex_patch","unsigned_path":"$unsigned","package":"com.example.demo","authority":"com.example.demo.tinker.modbridge","rules_total":1,"rules_patched":1,"rules_skipped":0,"skipped_reasons":[],"patched_methods":1,"dex_patched":["classes.dex"],"dex_entry":"classes2.dex","schema_json":"{}","toggles":1,"input_bytes":1,"output_bytes":1,"warnings":[]}"""
            },
            signFn = { _, _ -> SignResult.Error("Signing APK gagal: exception unwrapping private key", "NoSuchAlgorithmException") },
        )
        val sf = injector2.injectDexPatch(sourceApk("dexp-sign.apk"), "X", SelfDemoPreset.rules()) as InjectOutcome.Failure
        assertEquals("sign_failed", sf.code)
        assertEquals(InjectOutcome.STAGE_SIGN, sf.stage)
        assertFalse(File(unsigned).exists())
    }
}
