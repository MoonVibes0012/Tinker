package com.tinker.app.feature.modmenu

import com.tinker.app.core.log.TinkerLog
import com.tinker.app.core.util.Result
import com.tinker.app.data.inject.HookRuleKind
import com.tinker.app.data.inject.HookRuleStore
import com.tinker.app.data.inject.HookValueType
import com.tinker.app.data.inject.InjectEnv
import com.tinker.app.data.inject.InjectMode
import com.tinker.app.data.inject.InjectOutcome
import com.tinker.app.data.inject.InjectSummary
import com.tinker.app.data.inject.ModbridgeInjector
import com.tinker.app.data.inject.SelfDemoPreset
import com.tinker.app.data.submodule.SignResult
import com.tinker.app.modbridge.ModbridgeSelf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Rev G.1 — tes JVM [ModMenuViewModel] untuk alur "Suntik SDK (paksa)":
 * dialog mode + gate API 28, Mode A stub, Mode B LSPatch (rules editor,
 * preset Self-demo, persist per-target), retry/error, dan reset saat ganti target.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ModMenuInjectViewModelTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val dispatcher = UnconfinedTestDispatcher()
    private val templates: List<ModTemplate> =
        ModTemplates.parse(File("src/main/assets/modbridge/templates.json").readText())

    private val tinkerApp = InstalledApp("com.tinker.app", "Tinker", "0.1.0", 1L)
    private val otherApp = InstalledApp("com.other.app", "Other", "1.2", 2L)

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        TinkerLog.resetForTest()
        TinkerLog.pidProvider = { 1 }
        TinkerLog.tidProvider = { 1L }
        TinkerLog.clockMs = { 1L }
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        TinkerLog.resetForTest()
    }

    // ── Fakes ───────────────────────────────────────────────────────────────

    private class FakeGate : ModPermissionGate {
        override fun canDrawOverlays(): Boolean = true
        override fun notificationsRequired(): Boolean = false
        override fun notificationsGranted(): Boolean = true
    }

    private class FakeOverlay : ModOverlayController {
        private val _running = MutableStateFlow<ModOverlayRun?>(null)
        override val running: StateFlow<ModOverlayRun?> = _running
        override fun start(config: ModOverlayConfig) = Unit
        override fun stop() = Unit
    }

    private class FakeEnv(override val workDir: File, val assets: MutableMap<String, ByteArray>) : InjectEnv {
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
        "signing/tinker-module-signer.p12" to "P12".toByteArray(),
    )

    /** Rekaman panggilan native + kontrol hasil. */
    private class Backend {
        val stubCalls = mutableListOf<Triple<String, String, String>>()
        val lspatchCalls = mutableListOf<String>() // isi rules.json saat dipanggil
        val dexPatchCalls = mutableListOf<String>() // isi rules-dexpatch.json saat dipanggil
        var failStub: String? = null
        var failLspatch: String? = null
        var failDexPatch: String? = null
        var signFails = false
        var counter = 0
    }

    private fun buildInjector(workDir: File, backend: Backend): ModbridgeInjector {
        val env = FakeEnv(workDir, fullAssets())
        return ModbridgeInjector(
            env = env,
            injectStubFn = { apk, label, dex ->
                backend.stubCalls.add(Triple(apk, label, dex))
                backend.failStub ?: run {
                    val u = File(workDir, "unsigned-stub-${backend.counter++}.apk").apply { writeBytes("U".toByteArray()) }
                    """{"ok":true,"mode":"stub","unsigned_path":"${u.absolutePath}","package":"com.other.app","authority":"com.other.app.tinker.modbridge","dex_entry":"classes2.dex","schema_json":"{\"v\":1}","toggles":1,"input_bytes":100,"output_bytes":200,"warnings":[]}"""
                }
            },
            injectLspatchFn = { apk, _, rules, _, _ ->
                val text = File(rules).readText()
                backend.lspatchCalls.add(text)
                backend.failLspatch ?: run {
                    val u = File(workDir, "unsigned-lsp-${backend.counter++}.apk").apply { writeBytes("U".toByteArray()) }
                    val n = JSONObject(text).getJSONArray("rules").length()
                    """{"ok":true,"mode":"lspatch","unsigned_path":"${u.absolutePath}","package":"com.other.app","authority":"com.other.app.tinker.modbridge","module":"TinkerHookModule","module_package":"com.tinker.modbridge.hook","rules_applied":$n,"hooks_active":$n,"provider_real":true,"android_min":28,"dex_entry":"classes3.dex","input_bytes":100,"output_bytes":200,"warnings":["minSdk dinaikkan ke 28"]}"""
                }
            },
            injectDexPatchFn = { _, label, rules, _ ->
                val text = File(rules).readText()
                backend.dexPatchCalls.add(text)
                backend.failDexPatch ?: run {
                    val u = File(workDir, "unsigned-dexp-${backend.counter++}.apk").apply { writeBytes("U".toByteArray()) }
                    val arr = JSONObject(text).getJSONArray("rules")
                    val n = arr.length()
                    val mr = (0 until n).count { arr.getJSONObject(it).optString("kind") == "method_return" }
                    val skipped = n - mr
                    val reasons = org.json.JSONArray()
                    for (i in 0 until n) {
                        val o = arr.getJSONObject(i)
                        if (o.optString("kind") == "field_set") reasons.put(o.getString("id") + ": field_set_unsupported")
                    }
                    val pkg = if (label == "Tinker") "com.tinker.app" else "com.other.app"
                    val schema = JSONObject()
                        .put("v", 1).put("name", "$label (Dex Patch)").put("injected", true).put("stubs", false)
                        .put("hooks_active", mr).put("mode", "dex_patch").put("toggles", org.json.JSONArray())
                    JSONObject()
                        .put("ok", true).put("mode", "dex_patch").put("unsigned_path", u.absolutePath)
                        .put("package", pkg).put("authority", "$pkg.tinker.modbridge")
                        .put("rules_total", n).put("rules_patched", mr).put("rules_skipped", skipped)
                        .put("skipped_reasons", reasons).put("patched_methods", mr)
                        .put("dex_patched", org.json.JSONArray().put("classes.dex")).put("dex_entry", "classes2.dex")
                        .put("schema_json", schema.toString()).put("toggles", n)
                        .put("input_bytes", 100).put("output_bytes", 200)
                        .put("warnings", org.json.JSONArray().put("$skipped field_set rule tidak didukung di Mode C (API 26–27) — akan dilewati; gunakan SDK manual atau LSPatch (API 28+) untuk field_set"))
                        .toString()
                }
            },
            signFn = { unsignedPath, _ ->
                val src = File(unsignedPath)
                if (backend.signFails) {
                    SignResult.Error("kunci gagal", "detail sign")
                } else if (!src.isFile) {
                    SignResult.Error("unsigned hilang")
                } else {
                    val out = File(src.parentFile, "signed-${src.name}")
                    out.writeBytes(src.readBytes() + "SIGNED".toByteArray())
                    SignResult.Success(out.absolutePath, out.length(), verifiedV1 = true, verifiedV2 = true)
                }
            },
        )
    }

    private class Harness(
        val vm: ModMenuViewModel,
        val backend: Backend,
        val store: HookRuleStore,
        val workDir: File,
        val sourceApk: File,
    )

    private fun newHarness(
        sdkInt: Int = 30,
        scanInstalled: ((String) -> InstalledScan)? = null,
        storeDir: File = File(tmp.root, "rules-${System.nanoTime()}"),
        withInjector: Boolean = true,
        withStore: Boolean = true,
        selfPackage: String = "",
    ): Harness {
        val workDir = File(tmp.root, "work-${System.nanoTime()}")
        val sourceApk = File(tmp.root, "base-${System.nanoTime()}.apk").apply { writeBytes("APK-SUMBER".toByteArray()) }
        val backend = Backend()
        val store = HookRuleStore(storeDir, dispatcher)
        val scan: (String) -> InstalledScan = scanInstalled ?: { pkg ->
            when (pkg) {
                "com.other.app" -> InstalledScan(schema = null, schemaError = null, sourceApkPath = sourceApk.absolutePath, splitApks = false)
                else -> InstalledScan(schema = ModbridgeSelf.schema, schemaError = null, sourceApkPath = sourceApk.absolutePath)
            }
        }
        val vm = ModMenuViewModel(
            listInstalled = { listOf(tinkerApp, otherApp) },
            scanInstalled = scan,
            scanApk = { Result.Error("tidak dipakai") },
            deleteApk = {},
            presetStore = ModPresetStore(File(tmp.root, "presets-${System.nanoTime()}"), ioDispatcher = dispatcher),
            templates = templates,
            permissionGate = FakeGate(),
            overlay = FakeOverlay(),
            sdkText = { "SDK-README" },
            ioDispatcher = dispatcher,
            nowMs = { 1_700_000_000_000L },
            hookRuleStore = if (withStore) store else null,
            injector = if (withInjector) buildInjector(workDir, backend) else null,
            sdkInt = sdkInt,
            selfPackage = selfPackage,
        )
        return Harness(vm, backend, store, workDir, sourceApk)
    }

    private fun Harness.pickOther() = vm.onInstalledSelected("com.other.app")

    private fun Harness.openRulesEditor() {
        pickOther()
        vm.openInjectDialog()
        vm.chooseInjectMode(InjectMode.LSPATCH)
    }

    // ── Tombol utama + dialog mode ──────────────────────────────────────────

    @Test fun target_without_sdk_shows_inject_action_and_dialog_opens() = runTest(dispatcher) {
        val h = newHarness()
        h.pickOther()
        val s = h.vm.uiState.value
        assertEquals(ModBridgeStatus.NOT_INTEGRATED, s.target?.bridgeStatus)
        assertTrue(s.showsInjectAction)
        assertTrue(s.canOpenInjectDialog)
        assertEquals(InjectUiState.Closed, s.inject)

        h.vm.openInjectDialog()
        assertEquals(InjectUiState.ChooseMode, h.vm.uiState.value.inject)
        // Target dengan SDK (Tinker) tidak menampilkan aksi suntik.
        h.vm.onInstalledSelected("com.tinker.app")
        assertFalse(h.vm.uiState.value.showsInjectAction)
        assertEquals(InjectUiState.Closed, h.vm.uiState.value.inject)
        h.vm.openInjectDialog()
        assertEquals(InjectUiState.Closed, h.vm.uiState.value.inject)
    }

    @Test fun close_inject_dialog_returns_to_closed() = runTest(dispatcher) {
        val h = newHarness()
        h.pickOther()
        h.vm.openInjectDialog()
        h.vm.closeInject()
        assertEquals(InjectUiState.Closed, h.vm.uiState.value.inject)
    }

    @Test fun gate_blocks_lspatch_below_api_28_with_clear_text() = runTest(dispatcher) {
        val h = newHarness(sdkInt = 26)
        h.pickOther()
        val s = h.vm.uiState.value
        assertFalse(s.lspatchSupported)
        assertEquals("LSPatch butuh Android 9+ (API 28) — perangkat ini API 26", s.lspatchGateText)
        h.vm.openInjectDialog()
        h.vm.chooseInjectMode(InjectMode.LSPATCH)
        // Tetap di dialog + notice gate; tidak ada injeksi yang jalan.
        assertEquals(InjectUiState.ChooseMode, h.vm.uiState.value.inject)
        assertEquals("LSPatch butuh Android 9+ (API 28) — perangkat ini API 26", h.vm.uiState.value.notice)
        assertTrue(h.backend.lspatchCalls.isEmpty())
        // Mode A tetap tersedia di API < 28.
        h.vm.chooseInjectMode(InjectMode.STUB)
        assertTrue(h.vm.uiState.value.inject is InjectUiState.InjectedReady)
    }

    @Test fun gate_allows_lspatch_at_api_28() = runTest(dispatcher) {
        val h = newHarness(sdkInt = 28)
        h.openRulesEditor()
        assertTrue(h.vm.uiState.value.lspatchSupported)
        assertEquals(InjectUiState.EditRules(InjectMode.LSPATCH), h.vm.uiState.value.inject)
    }

    // ── Mode A — Stub Provider ──────────────────────────────────────────────

    @Test fun mode_a_stub_runs_and_reaches_injected_ready() = runTest(dispatcher) {
        val h = newHarness()
        h.pickOther()
        h.vm.openInjectDialog()
        h.vm.chooseInjectMode(InjectMode.STUB)

        val ready = h.vm.uiState.value.inject as InjectUiState.InjectedReady
        assertEquals(InjectMode.STUB, ready.mode)
        val sum: InjectSummary = ready.summary
        assertEquals(InjectMode.STUB, sum.mode)
        assertEquals("com.other.app", sum.packageName)
        assertEquals("com.other.app.tinker.modbridge", sum.authority)
        assertEquals(1, sum.toggles)
        assertEquals(0, sum.rulesApplied)
        assertEquals(0, sum.hooksActive)
        assertFalse(sum.providerReal)
        assertNull(sum.module)
        assertEquals(26, sum.androidMin)
        assertEquals("classes2.dex", sum.dexEntry)
        assertTrue(sum.verifiedV1 && sum.verifiedV2)
        assertEquals(ready.signedPath, sum.signedPath)
        assertTrue(File(ready.signedPath).isFile)
        assertTrue(ready.signedPath.contains("signed-unsigned-stub-"))

        // Native dipanggil dengan APK sumber yang sudah di-stage + label target.
        assertEquals(1, h.backend.stubCalls.size)
        val (stagedApk, label, dexPath) = h.backend.stubCalls.single()
        assertTrue(File(stagedApk).name.startsWith("input-"))
        assertEquals("Other", label)
        assertEquals("dex\n035\u0000PROVIDER", File(dexPath).readText())
        // Berkas staged & unsigned sudah dibersihkan; sumber asli tetap ada.
        assertFalse(File(stagedApk).exists())
        assertTrue(h.sourceApk.isFile)
        // Tombol utama tidak bisa dibuka lagi saat hasil sudah siap.
        assertFalse(h.vm.uiState.value.canOpenInjectDialog)
    }

    @Test fun mode_a_failure_shows_error_then_retry_succeeds() = runTest(dispatcher) {
        val h = newHarness()
        h.pickOther()
        h.backend.failStub = """{"ok":false,"code":"authority_conflict","message":"Authority sudah ada.","detail":"com.other.app.tinker.modbridge"}"""
        h.vm.openInjectDialog()
        h.vm.chooseInjectMode(InjectMode.STUB)
        val failed = h.vm.uiState.value.inject as InjectUiState.Failed
        assertEquals(InjectMode.STUB, failed.mode)
        assertEquals("authority_conflict", failed.code)
        assertEquals("Authority sudah ada.", failed.message)
        assertEquals("com.other.app.tinker.modbridge", failed.detail)
        assertEquals(InjectOutcome.STAGE_INJECT, failed.stage)
        // Setelah gagal tombol utama bisa dibuka lagi (retry dari kartu error).
        assertTrue(h.vm.uiState.value.canOpenInjectDialog)

        h.backend.failStub = null
        h.vm.retryInject()
        assertTrue(h.vm.uiState.value.inject is InjectUiState.InjectedReady)
    }

    @Test fun sign_failure_reports_sign_failed_stage() = runTest(dispatcher) {
        val h = newHarness()
        h.pickOther()
        h.backend.signFails = true
        h.vm.openInjectDialog()
        h.vm.chooseInjectMode(InjectMode.STUB)
        val failed = h.vm.uiState.value.inject as InjectUiState.Failed
        assertEquals("sign_failed", failed.code)
        assertEquals(InjectOutcome.STAGE_SIGN, failed.stage)
        assertEquals("detail sign", failed.detail)
        // Signed tidak ada; tidak ada InjectedReady.
        assertNull(h.vm.uiState.value.injectReady)
    }

    @Test fun missing_source_apk_fails_before_native() = runTest(dispatcher) {
        val h = newHarness(scanInstalled = { InstalledScan(schema = null, schemaError = null, sourceApkPath = null) })
        h.pickOther()
        h.vm.openInjectDialog()
        h.vm.chooseInjectMode(InjectMode.STUB)
        val failed = h.vm.uiState.value.inject as InjectUiState.Failed
        assertEquals("io_error", failed.code)
        assertEquals(InjectOutcome.STAGE_PREPARE, failed.stage)
        assertTrue(h.backend.stubCalls.isEmpty())
    }

    @Test fun missing_injector_dependency_fails_gracefully() = runTest(dispatcher) {
        val h = newHarness(withInjector = false)
        h.pickOther()
        h.vm.openInjectDialog()
        h.vm.chooseInjectMode(InjectMode.STUB)
        val failed = h.vm.uiState.value.inject as InjectUiState.Failed
        assertEquals("asset_missing", failed.code)
        assertEquals(InjectOutcome.STAGE_PREPARE, failed.stage)
    }

    // ── Mode B — LSPatch + rules editor ─────────────────────────────────────

    @Test fun choosing_lspatch_opens_rules_editor_with_saved_rules_loaded() = runTest(dispatcher) {
        val h = newHarness()
        // Rules lama target tersimpan di store → dimuat saat target dipilih.
        h.store.save("com.other.app", SelfDemoPreset.rules())
        h.pickOther()
        assertEquals(2, h.vm.uiState.value.hookRules.size)
        h.vm.openInjectDialog()
        h.vm.chooseInjectMode(InjectMode.LSPATCH)
        val s = h.vm.uiState.value
        assertEquals(InjectUiState.EditRules(InjectMode.LSPATCH), s.inject)
        assertEquals(2, s.hookRules.size)
        assertEquals("2 rule didefinisikan → 2 toggle akan aktif di Modbridge provider hasil suntikan", s.rulePreview)
    }

    @Test fun add_rule_validates_updates_preview_and_persists() = runTest(dispatcher) {
        val h = newHarness()
        h.openRulesEditor()
        assertEquals("0 rule didefinisikan → 0 toggle akan aktif di Modbridge provider hasil suntikan", h.vm.uiState.value.rulePreview)

        val ok = h.vm.addHookRule(
            HookRuleKind.METHOD_RETURN,
            "com.tinker.app.modbridge.ModbridgeSelf",
            "resolveFastLogMonoDp",
            HookValueType.INT,
            "16",
        )
        assertTrue(ok)
        var s = h.vm.uiState.value
        assertEquals(1, s.hookRules.size)
        assertEquals("rule_1", s.hookRules[0].id)
        assertEquals("ModbridgeSelf.resolveFastLogMonoDp → 16", s.hookRules[0].label)
        assertEquals("1 rule didefinisikan → 1 toggle akan aktif di Modbridge provider hasil suntikan", s.rulePreview)
        assertEquals("Rule rule_1 ditambahkan", s.ruleNotice)
        // Tersimpan per-target.
        assertEquals(s.hookRules, h.store.load("com.other.app"))
        assertEquals(emptyList<Any>(), h.store.load("com.tinker.app"))

        // Rule invalid → pesan error, daftar tidak berubah.
        val bad = h.vm.addHookRule(HookRuleKind.METHOD_RETURN, "bukan class", "m", HookValueType.INT, "1")
        assertFalse(bad)
        s = h.vm.uiState.value
        assertEquals(1, s.hookRules.size)
        assertTrue(s.ruleNotice!!.contains("Nama class tidak valid"))

        val badValue = h.vm.addHookRule(HookRuleKind.METHOD_RETURN, "com.foo.Bar", "m", HookValueType.INT, "abc")
        assertFalse(badValue)
        assertTrue(h.vm.uiState.value.ruleNotice!!.contains("bilangan bulat"))
        assertEquals(1, h.vm.uiState.value.hookRules.size)
    }

    @Test fun remove_rule_and_clear_update_state_and_store() = runTest(dispatcher) {
        val h = newHarness()
        h.openRulesEditor()
        h.vm.applySelfDemoPreset()
        assertEquals(2, h.vm.uiState.value.hookRules.size)
        assertEquals("Preset Self-demo dimuat — 2 rule untuk Tinker sendiri", h.vm.uiState.value.ruleNotice)
        assertEquals(2, h.store.load("com.other.app").size)

        h.vm.removeHookRule("rule_1")
        assertEquals(listOf("rule_2"), h.vm.uiState.value.hookRules.map { it.id })
        assertEquals(listOf("rule_2"), h.store.load("com.other.app").map { it.id })
        // Id yang tidak ada → no-op.
        h.vm.removeHookRule("rule_99")
        assertEquals(1, h.vm.uiState.value.hookRules.size)

        h.vm.clearHookRules()
        assertEquals(emptyList<Any>(), h.vm.uiState.value.hookRules)
        assertEquals("Semua rule dihapus", h.vm.uiState.value.ruleNotice)
        assertEquals(emptyList<Any>(), h.store.load("com.other.app"))
    }

    @Test fun rules_ops_ignored_outside_rules_editor() = runTest(dispatcher) {
        val h = newHarness()
        h.pickOther()
        assertFalse(h.vm.addHookRule(HookRuleKind.METHOD_RETURN, "com.foo.Bar", "m", HookValueType.INT, "1"))
        h.vm.applySelfDemoPreset()
        h.vm.removeHookRule("rule_1")
        h.vm.clearHookRules()
        h.vm.startLspatchInject()
        h.vm.backToModeChoice()
        assertEquals(InjectUiState.Closed, h.vm.uiState.value.inject)
        assertEquals(emptyList<Any>(), h.vm.uiState.value.hookRules)
    }

    @Test fun start_lspatch_requires_at_least_one_rule() = runTest(dispatcher) {
        val h = newHarness()
        h.openRulesEditor()
        h.vm.startLspatchInject()
        assertEquals(InjectUiState.EditRules(InjectMode.LSPATCH), h.vm.uiState.value.inject)
        assertEquals("Minimal 1 rule hook — tambah rule atau pakai preset Self-demo.", h.vm.uiState.value.ruleNotice)
        assertTrue(h.backend.lspatchCalls.isEmpty())
    }

    @Test fun mode_b_self_demo_preset_injects_rules_and_reaches_injected_ready() = runTest(dispatcher) {
        val h = newHarness()
        h.openRulesEditor()
        h.vm.applySelfDemoPreset()
        h.vm.startLspatchInject()

        val ready = h.vm.uiState.value.inject as InjectUiState.InjectedReady
        assertEquals(InjectMode.LSPATCH, ready.mode)
        val sum = ready.summary
        assertEquals(InjectMode.LSPATCH, sum.mode)
        assertEquals("com.other.app", sum.packageName)
        assertEquals("TinkerHookModule", sum.module)
        assertEquals(2, sum.rulesApplied)
        assertEquals(2, sum.hooksActive)
        assertEquals(2, sum.toggles)
        assertTrue(sum.providerReal)
        assertEquals(28, sum.androidMin)
        assertEquals("classes3.dex", sum.dexEntry)
        assertEquals(listOf("minSdk dinaikkan ke 28"), sum.warnings)
        assertTrue(sum.verifiedV2)
        assertTrue(File(ready.signedPath).isFile)
        assertEquals(ready.signedPath, sum.signedPath)

        // rules.json yang dikirim ke native memuat 2 rule preset + schema hasil.
        assertEquals(1, h.backend.lspatchCalls.size)
        val root = JSONObject(h.backend.lspatchCalls.single())
        assertEquals(2, root.getJSONArray("rules").length())
        assertEquals("rule_1", root.getJSONArray("rules").getJSONObject(0).getString("id"))
        assertEquals("resolveFastLogMonoDp", root.getJSONArray("rules").getJSONObject(0).getString("member"))
        assertEquals(2, root.getJSONObject("schema").getInt("hooks_active"))
        // schemaJson di ringkasan = schema Modbridge hasil suntikan (2 toggle, injected).
        assertTrue(sum.schemaJson.contains("\"injected\":true"))
        assertTrue(sum.schemaJson.contains("rule_1"))
        assertTrue(sum.schemaJson.contains("rule_2"))
        assertTrue(JSONObject(sum.schemaJson).getBoolean("injected"))
        assertEquals(2, JSONObject(sum.schemaJson).getJSONArray("toggles").length())
    }

    @Test fun mode_b_failure_then_back_to_rules_editor_and_retry() = runTest(dispatcher) {
        val h = newHarness()
        h.openRulesEditor()
        h.vm.applySelfDemoPreset()
        h.backend.failLspatch = """{"ok":false,"code":"lspatch_assets_missing","message":"loader.dex tidak ada","detail":"assets/lspatch/loader.dex"}"""
        h.vm.startLspatchInject()
        var failed = h.vm.uiState.value.inject as InjectUiState.Failed
        assertEquals(InjectMode.LSPATCH, failed.mode)
        assertEquals("lspatch_assets_missing", failed.code)
        assertEquals("loader.dex tidak ada", failed.message)

        h.vm.backToRulesEditor()
        assertEquals(InjectUiState.EditRules(InjectMode.LSPATCH), h.vm.uiState.value.inject)
        assertEquals(2, h.vm.uiState.value.hookRules.size)

        h.vm.startLspatchInject()
        h.backend.failLspatch = null
        h.vm.retryInject()
        assertTrue(h.vm.uiState.value.inject is InjectUiState.InjectedReady)
        assertEquals(2, (h.vm.uiState.value.inject as InjectUiState.InjectedReady).summary.hooksActive)
    }

    @Test fun mode_b_with_empty_rules_on_retry_returns_to_editor() = runTest(dispatcher) {
        val h = newHarness()
        h.openRulesEditor()
        h.vm.applySelfDemoPreset()
        h.backend.failLspatch = """{"ok":false,"code":"dex_inject_failed","message":"gagal"}"""
        h.vm.startLspatchInject()
        assertTrue(h.vm.uiState.value.inject is InjectUiState.Failed)
        // User menghapus semua rule lewat state (mis. setelah reload) → retry mengembalikan ke editor.
        h.vm.backToRulesEditor()
        h.vm.clearHookRules()
        h.vm.startLspatchInject()
        assertEquals(InjectUiState.EditRules(InjectMode.LSPATCH), h.vm.uiState.value.inject)
        assertEquals("Minimal 1 rule hook — tambah rule atau pakai preset Self-demo.", h.vm.uiState.value.ruleNotice)
    }

    @Test fun new_rules_are_used_on_reinject() = runTest(dispatcher) {
        val h = newHarness()
        h.openRulesEditor()
        h.vm.applySelfDemoPreset()
        h.vm.startLspatchInject()
        assertEquals(2, (h.vm.uiState.value.inject as InjectUiState.InjectedReady).summary.hooksActive)

        // Kembali ke editor (via inject ulang): hapus 1 rule lalu suntik lagi → rules baru dipakai.
        h.vm.closeInject()
        h.vm.openInjectDialog()
        h.vm.chooseInjectMode(InjectMode.LSPATCH)
        h.vm.removeHookRule("rule_2")
        h.vm.startLspatchInject()
        val ready = h.vm.uiState.value.inject as InjectUiState.InjectedReady
        assertEquals(1, ready.summary.hooksActive)
        assertEquals(1, ready.summary.rulesApplied)
        val lastRules = JSONObject(h.backend.lspatchCalls.last())
        assertEquals(1, lastRules.getJSONArray("rules").length())
        assertEquals("rule_1", lastRules.getJSONArray("rules").getJSONObject(0).getString("id"))
    }

    // ── Persistensi per-target + reset ──────────────────────────────────────

    @Test fun rules_are_persisted_per_target_and_reloaded_on_repick() = runTest(dispatcher) {
        val storeDir = File(tmp.root, "shared-rules")
        val h = newHarness(storeDir = storeDir)
        h.openRulesEditor()
        h.vm.applySelfDemoPreset()
        assertEquals(2, h.store.load("com.other.app").size)

        // Ganti target → state rules target lama dibuang; pilih lagi → dimuat dari store.
        h.vm.onInstalledSelected("com.tinker.app")
        assertEquals(emptyList<Any>(), h.vm.uiState.value.hookRules)
        assertEquals(InjectUiState.Closed, h.vm.uiState.value.inject)
        h.vm.onInstalledSelected("com.other.app")
        assertEquals(2, h.vm.uiState.value.hookRules.size)
        assertEquals("rule_1", h.vm.uiState.value.hookRules[0].id)

        // Store baru (simulasi app restart) dengan dir sama → tetap ada.
        val reopened = HookRuleStore(storeDir, dispatcher)
        assertEquals(SelfDemoPreset.rules(), reopened.load("com.other.app"))
    }

    @Test fun changing_target_or_reset_clears_inject_result() = runTest(dispatcher) {
        val h = newHarness()
        h.pickOther()
        h.vm.openInjectDialog()
        h.vm.chooseInjectMode(InjectMode.STUB)
        assertTrue(h.vm.uiState.value.inject is InjectUiState.InjectedReady)

        h.vm.onInstalledSelected("com.tinker.app")
        assertEquals(InjectUiState.Closed, h.vm.uiState.value.inject)

        h.vm.onInstalledSelected("com.other.app")
        h.vm.openInjectDialog()
        h.vm.chooseInjectMode(InjectMode.STUB)
        assertTrue(h.vm.uiState.value.inject is InjectUiState.InjectedReady)
        h.vm.reset()
        assertEquals(ModMenuPhase.Idle, h.vm.uiState.value.phase)
        assertEquals(InjectUiState.Closed, h.vm.uiState.value.inject)
    }

    @Test fun close_inject_ignored_while_running_state_is_kept() = runTest(dispatcher) {
        // Running hanya transien di UnconfinedTestDispatcher; uji lewat state langsung.
        val h = newHarness()
        h.pickOther()
        h.vm.closeInject()
        assertEquals(InjectUiState.Closed, h.vm.uiState.value.inject)
    }

    @Test fun null_store_still_allows_editing_rules_in_memory() = runTest(dispatcher) {
        val h = newHarness(withStore = false)
        h.openRulesEditor()
        h.vm.applySelfDemoPreset()
        assertEquals(2, h.vm.uiState.value.hookRules.size)
        h.vm.startLspatchInject()
        assertTrue(h.vm.uiState.value.inject is InjectUiState.InjectedReady)
    }

    @Test fun back_to_mode_choice_from_editor() = runTest(dispatcher) {
        val h = newHarness()
        h.openRulesEditor()
        h.vm.applySelfDemoPreset()
        h.vm.backToModeChoice()
        assertEquals(InjectUiState.ChooseMode, h.vm.uiState.value.inject)
        assertNull(h.vm.uiState.value.ruleNotice)
        // Rules tetap tersimpan di state saat kembali ke dialog.
        assertEquals(2, h.vm.uiState.value.hookRules.size)
    }

    // ── Self-demo: Tinker sendiri sebagai target Mode B ─────────────────────

    @Test fun self_target_with_sdk_shows_inject_action_for_self_demo() = runTest(dispatcher) {
        val h = newHarness(selfPackage = "com.tinker.app")
        h.vm.onInstalledSelected("com.tinker.app")
        val s = h.vm.uiState.value
        assertEquals(ModBridgeStatus.DETECTED, s.target?.bridgeStatus)
        assertTrue(s.isSelfTarget)
        assertTrue("Tinker sendiri tetap menampilkan Suntik SDK (self-demo)", s.showsInjectAction)
        assertTrue(s.canOpenInjectDialog)
        assertFalse("Mode A tidak untuk Tinker sendiri", s.stubModeAvailable)
        assertEquals(ModMenuUiState.STUB_SELF_GATE_TEXT, s.stubModeGateText)

        // App lain tetap perilaku lama: tanpa SDK → aksi muncul; dengan SDK → tidak.
        h.vm.onInstalledSelected("com.other.app")
        assertFalse(h.vm.uiState.value.isSelfTarget)
        assertTrue(h.vm.uiState.value.showsInjectAction)
        assertTrue(h.vm.uiState.value.stubModeAvailable)
    }

    @Test fun self_target_mode_a_is_rejected_with_gate_notice() = runTest(dispatcher) {
        val h = newHarness(selfPackage = "com.tinker.app")
        h.vm.onInstalledSelected("com.tinker.app")
        h.vm.openInjectDialog()
        assertEquals(InjectUiState.ChooseMode, h.vm.uiState.value.inject)
        h.vm.chooseInjectMode(InjectMode.STUB)
        // Tetap di dialog, notice menjelaskan kenapa, tidak ada panggilan native.
        assertEquals(InjectUiState.ChooseMode, h.vm.uiState.value.inject)
        assertEquals(ModMenuUiState.STUB_SELF_GATE_TEXT, h.vm.uiState.value.modeNotice)
        assertTrue(h.backend.stubCalls.isEmpty())
        // Tutup dialog membersihkan notice.
        h.vm.closeInject()
        assertNull(h.vm.uiState.value.modeNotice)
    }

    @Test fun self_target_mode_b_with_preset_reaches_injected_ready() = runTest(dispatcher) {
        val h = newHarness(selfPackage = "com.tinker.app")
        h.vm.onInstalledSelected("com.tinker.app")
        h.vm.openInjectDialog()
        h.vm.chooseInjectMode(InjectMode.LSPATCH)
        assertEquals(InjectUiState.EditRules(InjectMode.LSPATCH), h.vm.uiState.value.inject)
        h.vm.applySelfDemoPreset()
        assertEquals(2, h.vm.uiState.value.hookRules.size)
        assertEquals("2 rule didefinisikan → 2 toggle akan aktif di Modbridge provider hasil suntikan", h.vm.uiState.value.rulePreview)
        h.vm.startLspatchInject()

        val ready = h.vm.uiState.value.inject as InjectUiState.InjectedReady
        assertEquals(InjectMode.LSPATCH, ready.mode)
        assertEquals(2, ready.summary.rulesApplied)
        assertEquals(2, ready.summary.hooksActive)
        assertEquals(1, h.backend.lspatchCalls.size)
        val sent = JSONObject(h.backend.lspatchCalls.single())
        val ids = (0 until sent.getJSONArray("rules").length()).map { sent.getJSONArray("rules").getJSONObject(it).getString("id") }
        assertEquals(listOf("rule_1", "rule_2"), ids)
        assertEquals(2, sent.getJSONObject("schema").getInt("hooks_active"))
        assertTrue(ready.summary.warnings.isNotEmpty())
        // Self-demo tidak bisa kembali membuka dialog saat hasil sudah siap.
        assertFalse(h.vm.uiState.value.canOpenInjectDialog)
    }

    @Test fun self_target_rules_persist_under_tinker_package_and_clear_on_close() = runTest(dispatcher) {
        val storeDir = File(tmp.root, "rules-self-${System.nanoTime()}")
        val h = newHarness(selfPackage = "com.tinker.app", storeDir = storeDir)
        h.vm.onInstalledSelected("com.tinker.app")
        h.vm.openInjectDialog()
        h.vm.chooseInjectMode(InjectMode.LSPATCH)
        h.vm.applySelfDemoPreset()
        h.vm.removeHookRule("rule_2")
        assertEquals(1, h.vm.uiState.value.hookRules.size)
        assertTrue(File(storeDir, "modmenu_hookrules_com.tinker.app.json").isFile)

        // Ganti target → state injeksi + rules Tinker direset dari memori.
        h.vm.onInstalledSelected("com.other.app")
        assertEquals(InjectUiState.Closed, h.vm.uiState.value.inject)
        assertTrue(h.vm.uiState.value.hookRules.isEmpty())
    }

    // ── Rev G.2 — Mode C (Dex Patch) + dialog 3 mode ────────────────────────

    private fun Harness.openRulesEditor(mode: InjectMode) {
        pickOther()
        vm.openInjectDialog()
        vm.chooseInjectMode(mode)
    }

    @Test fun dialog_three_modes_on_api_27_mode_c_enabled_mode_b_disabled() = runTest(dispatcher) {
        val h = newHarness(sdkInt = 27)
        h.pickOther()
        val s = h.vm.uiState.value
        assertTrue("Mode C aktif di API 27", s.dexPatchSupported)
        assertFalse("Mode C belum eksperimental di API 27", s.dexPatchExperimental)
        assertFalse("Mode B tetap disabled di API 27", s.lspatchSupported)
        assertEquals("LSPatch butuh Android 9+ (API 28) — perangkat ini API 27", s.lspatchGateText)
        assertEquals("Dex Patch butuh Android 8+ (API 26) — perangkat ini API 27", s.dexPatchGateText)

        h.vm.openInjectDialog()
        assertEquals(InjectUiState.ChooseMode, h.vm.uiState.value.inject)
        // Mode B ditolak di API 27 (gate dipertahankan, tidak di-hack).
        h.vm.chooseInjectMode(InjectMode.LSPATCH)
        assertEquals(InjectUiState.ChooseMode, h.vm.uiState.value.inject)
        assertEquals("LSPatch butuh Android 9+ (API 28) — perangkat ini API 27", h.vm.uiState.value.modeNotice)
        // Mode C membuka editor rules dengan mode DEX_PATCH.
        h.vm.chooseInjectMode(InjectMode.DEX_PATCH)
        assertEquals(InjectUiState.EditRules(InjectMode.DEX_PATCH), h.vm.uiState.value.inject)
        assertEquals(InjectMode.DEX_PATCH, h.vm.uiState.value.rulesEditorMode)
        assertNull(h.vm.uiState.value.modeNotice)
    }

    @Test fun gate_blocks_dex_patch_below_api_26() = runTest(dispatcher) {
        val h = newHarness(sdkInt = 25)
        h.pickOther()
        assertFalse(h.vm.uiState.value.dexPatchSupported)
        assertEquals("Dex Patch butuh Android 8+ (API 26) — perangkat ini API 25", h.vm.uiState.value.dexPatchGateText)
        h.vm.openInjectDialog()
        h.vm.chooseInjectMode(InjectMode.DEX_PATCH)
        assertEquals(InjectUiState.ChooseMode, h.vm.uiState.value.inject)
        assertEquals("Dex Patch butuh Android 8+ (API 26) — perangkat ini API 25", h.vm.uiState.value.notice)
        assertTrue(h.backend.dexPatchCalls.isEmpty())
    }

    @Test fun mode_c_available_as_experimental_alternative_at_api_28_plus() = runTest(dispatcher) {
        val h = newHarness(sdkInt = 30)
        h.pickOther()
        val s = h.vm.uiState.value
        assertTrue(s.lspatchSupported)
        assertTrue(s.dexPatchSupported)
        assertTrue("Di API 28+ Mode C ditandai eksperimental", s.dexPatchExperimental)
        h.vm.openInjectDialog()
        h.vm.chooseInjectMode(InjectMode.DEX_PATCH)
        assertEquals(InjectUiState.EditRules(InjectMode.DEX_PATCH), h.vm.uiState.value.inject)
    }

    @Test fun mode_c_self_demo_api_27_patches_method_return_skips_field_set_with_warning() = runTest(dispatcher) {
        val h = newHarness(sdkInt = 27, selfPackage = "com.tinker.app")
        h.vm.onInstalledSelected("com.tinker.app")
        h.vm.openInjectDialog()
        h.vm.chooseInjectMode(InjectMode.DEX_PATCH)
        assertEquals(InjectUiState.EditRules(InjectMode.DEX_PATCH), h.vm.uiState.value.inject)
        assertNull("Belum ada rule → tidak ada warning field_set", h.vm.uiState.value.dexPatchFieldSetWarning)
        assertFalse(h.vm.uiState.value.showDexPatchFieldSetWarning)

        h.vm.applySelfDemoPreset()
        val s = h.vm.uiState.value
        assertEquals(2, s.hookRules.size)
        assertEquals(1, s.dexPatchFieldSetCount)
        assertEquals(
            "1 field_set rule tidak didukung di Mode C (API 26–27) — akan dilewati; gunakan SDK manual atau LSPatch (API 28+) untuk field_set",
            s.dexPatchFieldSetWarning,
        )
        assertTrue(s.showDexPatchFieldSetWarning)
        assertEquals(
            "2 rule didefinisikan → 1 method_return akan dipatch di dex · 1 field_set dilewati (butuh API 28+/SDK manual)",
            s.dexPatchPreview,
        )
        h.vm.startRulesInject()

        val ready = h.vm.uiState.value.inject as InjectUiState.InjectedReady
        assertEquals(InjectMode.DEX_PATCH, ready.mode)
        val sum = ready.summary
        assertEquals(InjectMode.DEX_PATCH, sum.mode)
        assertEquals("com.tinker.app", sum.packageName)
        assertEquals(2, sum.rulesTotal)
        assertEquals(1, sum.rulesPatched)
        assertEquals(1, sum.rulesSkipped)
        assertEquals(listOf("rule_2: field_set_unsupported"), sum.skippedReasons)
        assertEquals(1, sum.patchedMethods)
        assertEquals(listOf("classes.dex"), sum.dexPatched)
        assertEquals("classes2.dex", sum.dexEntry)
        assertEquals(1, sum.rulesApplied)
        assertEquals(1, sum.hooksActive)
        assertEquals(2, sum.toggles)
        assertTrue(sum.providerReal)
        assertEquals(26, sum.androidMin)
        assertNull(sum.module)
        assertTrue(sum.warnings.any { it.contains("1 field_set rule tidak didukung di Mode C") })
        assertTrue(File(ready.signedPath).isFile)
        assertEquals(1, h.backend.dexPatchCalls.size)
        val sent = JSONObject(h.backend.dexPatchCalls.single())
        val ids = (0 until sent.getJSONArray("rules").length()).map { sent.getJSONArray("rules").getJSONObject(it).getString("id") }
        assertEquals(listOf("rule_1", "rule_2"), ids)
        assertEquals("Tinker (Dex Patch)", sent.getJSONObject("schema").getString("name"))
        assertTrue(sum.schemaJson.contains("\"mode\":\"dex_patch\""))
    }

    @Test fun mode_c_editor_warning_only_for_dex_patch_and_null_without_field_set() = runTest(dispatcher) {
        // Mode B: field_set bukan masalah → warning Mode C tidak muncul.
        val h = newHarness(sdkInt = 30)
        h.openRulesEditor()
        h.vm.applySelfDemoPreset()
        assertEquals(1, h.vm.uiState.value.dexPatchFieldSetCount)
        assertFalse("Mode B tidak pernah menampilkan warning field_set Mode C", h.vm.uiState.value.showDexPatchFieldSetWarning)
        h.vm.backToModeChoice()

        // Mode C: hanya rule method_return → tanpa warning.
        h.vm.chooseInjectMode(InjectMode.DEX_PATCH)
        h.vm.clearHookRules()
        assertTrue(h.vm.addHookRule(HookRuleKind.METHOD_RETURN, "com.other.app.Main", "answer", HookValueType.INT, "16"))
        val s = h.vm.uiState.value
        assertEquals(0, s.dexPatchFieldSetCount)
        assertNull(s.dexPatchFieldSetWarning)
        assertFalse(s.showDexPatchFieldSetWarning)
        assertEquals("1 rule didefinisikan → 1 method_return akan dipatch di dex", s.dexPatchPreview)
        h.vm.startRulesInject()
        val ready = h.vm.uiState.value.inject as InjectUiState.InjectedReady
        assertEquals(InjectMode.DEX_PATCH, ready.mode)
        assertEquals(1, ready.summary.rulesPatched)
        assertEquals(0, ready.summary.rulesSkipped)
    }

    @Test fun mode_c_failure_back_to_rules_editor_and_retry_keeps_mode() = runTest(dispatcher) {
        val h = newHarness(sdkInt = 27)
        h.openRulesEditor(InjectMode.DEX_PATCH)
        h.vm.applySelfDemoPreset()
        h.backend.failDexPatch = """{"ok":false,"code":"dex_patch_failed","message":"Semua rule dilewati (0 dipatch).","detail":"rule_1: method_not_found"}"""
        h.vm.startRulesInject()
        val failed = h.vm.uiState.value.inject as InjectUiState.Failed
        assertEquals(InjectMode.DEX_PATCH, failed.mode)
        assertEquals("dex_patch_failed", failed.code)
        assertEquals("Gagal patch dex (Mode C)", injectErrorTitle(failed.code))
        assertEquals("Checksum dex gagal dihitung ulang", injectErrorTitle("dex_checksum_recompute_failed"))
        assertEquals("Dex patch", ModMenuChips.DEX_PATCH)
        assertEquals("1 method dipatch", ModMenuChips.methodsPatchedChip(1))

        h.vm.backToRulesEditor()
        assertEquals(InjectUiState.EditRules(InjectMode.DEX_PATCH), h.vm.uiState.value.inject)
        assertEquals(2, h.vm.uiState.value.hookRules.size)
        h.vm.startRulesInject()
        assertTrue(h.vm.uiState.value.inject is InjectUiState.Failed)
        h.backend.failDexPatch = null
        h.vm.retryInject()
        val ready = h.vm.uiState.value.inject as InjectUiState.InjectedReady
        assertEquals(InjectMode.DEX_PATCH, ready.mode)
        assertEquals(1, ready.summary.rulesPatched)
        assertEquals(1, ready.summary.rulesSkipped)
    }

    @Test fun mode_c_retry_with_empty_rules_returns_to_dex_patch_editor() = runTest(dispatcher) {
        val h = newHarness(sdkInt = 27)
        h.openRulesEditor(InjectMode.DEX_PATCH)
        h.vm.applySelfDemoPreset()
        h.backend.failDexPatch = """{"ok":false,"code":"dex_patch_failed","message":"gagal"}"""
        h.vm.startRulesInject()
        assertTrue(h.vm.uiState.value.inject is InjectUiState.Failed)
        h.vm.backToRulesEditor()
        h.vm.clearHookRules()
        h.vm.startRulesInject()
        assertEquals(InjectUiState.EditRules(InjectMode.DEX_PATCH), h.vm.uiState.value.inject)
        assertEquals("Minimal 1 rule hook — tambah rule atau pakai preset Self-demo.", h.vm.uiState.value.ruleNotice)
    }

    @Test fun mode_c_self_target_stub_still_rejected_with_updated_gate_text() = runTest(dispatcher) {
        val h = newHarness(sdkInt = 27, selfPackage = "com.tinker.app")
        h.vm.onInstalledSelected("com.tinker.app")
        h.vm.openInjectDialog()
        h.vm.chooseInjectMode(InjectMode.STUB)
        assertEquals(InjectUiState.ChooseMode, h.vm.uiState.value.inject)
        assertEquals(ModMenuUiState.STUB_SELF_GATE_TEXT, h.vm.uiState.value.modeNotice)
        assertTrue(ModMenuUiState.STUB_SELF_GATE_TEXT.contains("Mode C"))
    }

    @Test fun signature_label_is_honest_about_verified_schemes() {
        val key = "Tinker Module Debug"
        assertEquals("signed ✓ (v1+v2) · $key", signatureLabel(true, true, key))
        assertEquals("signed ✓ (v1) · $key", signatureLabel(true, false, key))
        assertEquals("signed ✓ (v2) · $key", signatureLabel(false, true, key))
        assertEquals("signed ✗ (tidak terverifikasi) · $key", signatureLabel(false, false, key))
        // Tidak pernah mengklaim skema yang tidak diverifikasi.
        assertFalse(signatureLabel(true, false, key).contains("v2"))
        assertFalse(signatureLabel(false, false, key).contains("v1"))
        assertFalse(signatureLabel(false, false, key).contains("v2"))
    }
}
