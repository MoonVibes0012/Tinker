package com.tinker.app.feature.modmenu

import com.tinker.app.core.log.TinkerLog
import com.tinker.app.core.util.Result
import com.tinker.app.modbridge.ModToggle
import com.tinker.app.modbridge.ModToggleType
import com.tinker.app.modbridge.ModValue
import com.tinker.app.modbridge.ModbridgeSchema
import com.tinker.app.modbridge.ModbridgeSelf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Tes JVM Rev G — [ModMenuViewModel]: pilih target (terpasang/APK), scan
 * schema + signature, 3 mode → computed values, preset, gate izin
 * (overlay + POST_NOTIFICATIONS fallback edge handle), mulai/stop overlay,
 * reset/ganti target.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ModMenuViewModelTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val dispatcher = UnconfinedTestDispatcher()
    private val templates: List<ModTemplate> =
        ModTemplates.parse(File("src/main/assets/modbridge/templates.json").readText())

    private val tinkerApp = InstalledApp("com.tinker.app", "Tinker", "0.1.0", 1L)
    private val otherApp = InstalledApp("com.other.app", "Other", "1.2", 2L)

    private val fullSchema = ModbridgeSchema(
        name = "MyApp",
        toggles = listOf(
            ModToggle("debug_log", ModToggleType.BOOL, "Verbose log", ModValue.BoolValue(false)),
            ModToggle("fps_cap", ModToggleType.INT, "FPS cap", ModValue.IntValue(60), 30.0, 120.0),
            ModToggle("speed", ModToggleType.FLOAT, "Speed x", ModValue.FloatValue(1.0), 0.5, 3.0),
            ModToggle("mode", ModToggleType.ENUM, "Mode", ModValue.EnumValue("normal"), values = listOf("normal", "debug", "bench")),
        ),
    )

    private class FakeGate(
        var canDraw: Boolean = true,
        var required: Boolean = false,
        var granted: Boolean = true,
    ) : ModPermissionGate {
        override fun canDrawOverlays(): Boolean = canDraw
        override fun notificationsRequired(): Boolean = required
        override fun notificationsGranted(): Boolean = granted
    }

    private class FakeOverlay : ModOverlayController {
        private val _running = MutableStateFlow<ModOverlayRun?>(null)
        override val running: StateFlow<ModOverlayRun?> = _running
        val started = mutableListOf<ModOverlayConfig>()
        var stopCalls = 0
        var failStart: Exception? = null

        override fun start(config: ModOverlayConfig) {
            failStart?.let { throw it }
            started.add(config)
            _running.value = ModOverlayRun(config.targetPackage, config.targetLabel, config.edgeFallback)
        }

        override fun stop() {
            stopCalls++
            _running.value = null
        }

        fun externalStop() {
            _running.value = null
        }
    }

    private class Harness(
        val vm: ModMenuViewModel,
        val gate: FakeGate,
        val overlay: FakeOverlay,
        val effects: MutableList<ModMenuEffect>,
        val deleted: MutableList<String>,
        val store: ModPresetStore,
    )

    private lateinit var schemas: MutableMap<String, InstalledScan>
    private var apkResult: Result<ApkScan>? = null
    private var now = 1_700_000_000_000L
    private var scanApkCalls = 0

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        TinkerLog.resetForTest()
        TinkerLog.pidProvider = { 1 }
        TinkerLog.tidProvider = { 1L }
        TinkerLog.clockMs = { 1L }
        schemas = mutableMapOf(
            "com.tinker.app" to InstalledScan(ModbridgeSelf.schema),
            "com.other.app" to InstalledScan(null),
        )
        apkResult = null
        now = 1_700_000_000_000L
        scanApkCalls = 0
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        TinkerLog.resetForTest()
    }

    private fun newHarness(
        gate: FakeGate = FakeGate(),
        configure: (ModMenuViewModel) -> Unit = {},
    ): Harness {
        val overlay = FakeOverlay()
        val store = ModPresetStore(tmp.newFolder(), clockMs = { now }, ioDispatcher = dispatcher)
        val deleted = mutableListOf<String>()
        lateinit var vm: ModMenuViewModel
        vm = ModMenuViewModel(
            listInstalled = { listOf(tinkerApp, otherApp) },
            scanInstalled = { pkg -> schemas[pkg] ?: InstalledScan(null) },
            scanApk = {
                scanApkCalls++
                apkResult ?: Result.Error("tidak ada fixture APK")
            },
            deleteApk = { deleted.add(it) },
            presetStore = store,
            templates = templates,
            permissionGate = gate,
            overlay = overlay,
            sdkText = { "SDK-README" },
            ioDispatcher = dispatcher,
            nowMs = { now },
        )
        configure(vm)
        return Harness(vm, gate, overlay, mutableListOf(), deleted, store)
    }

    private fun kotlinx.coroutines.test.TestScope.collectEffects(h: Harness) {
        backgroundScope.launch { h.vm.effects.collect { h.effects.add(it) } }
    }

    private fun apkScan(
        schema: ModbridgeSchema? = fullSchema,
        schemaError: String? = null,
        signatureMatches: Boolean = true,
        pkg: String = "com.example.game",
        path: String = "/cache/modmenu/picked-1.apk",
    ) = ApkScan(pkg, "Game", "2.0", 42L, schema, schemaError, signatureMatches, path)

    // ── Target ─────────────────────────────────────────────────────────────

    @Test fun initLoadsInstalledAppsTemplatesAndPermissionFlags() = runTest(dispatcher) {
        val gate = FakeGate(canDraw = false, required = true, granted = false)
        val h = newHarness(gate)
        val s = h.vm.uiState.value
        assertEquals(ModMenuPhase.Idle, s.phase)
        assertEquals(listOf("com.tinker.app", "com.other.app"), s.installed.map { it.packageName })
        assertEquals(3, s.templates.size)
        assertFalse(s.overlayPermissionGranted)
        assertTrue(s.notificationsRequired)
        assertFalse(s.notificationsGranted)
        assertFalse(s.canStartOverlay)
        assertFalse(s.isOverlayRunning)
    }

    @Test fun pickInstalledWithBridgeShowsDetectedAndDefaults() = runTest(dispatcher) {
        val h = newHarness()
        h.vm.onInstalledSelected("com.tinker.app")
        val s = h.vm.uiState.value
        assertTrue(s.phase is ModMenuPhase.Picked)
        val t = s.target as InstalledTarget
        assertEquals("com.tinker.app", t.packageName)
        assertEquals("Tinker", t.label)
        assertEquals(1L, t.versionCode)
        assertEquals(ModBridgeStatus.DETECTED, t.bridgeStatus)
        assertEquals(2, s.schema!!.toggles.size)
        assertTrue(s.canStartOverlay)
        assertEquals(ModMode.AUTO, s.mode)
        assertEquals(ModbridgeSelf.schema.defaults(), s.computedValues)
        assertFalse(s.canInstallApk)
        assertNull(t.signatureMatches)
    }

    @Test fun pickInstalledWithoutBridgeCannotStart() = runTest(dispatcher) {
        val h = newHarness()
        h.vm.onInstalledSelected("com.other.app")
        val s = h.vm.uiState.value
        val t = s.target as InstalledTarget
        assertEquals(ModBridgeStatus.NOT_INTEGRATED, t.bridgeStatus)
        assertNull(s.schema)
        assertNull(t.schemaError)
        assertFalse(s.canStartOverlay)
        assertTrue(s.computedValues.isEmpty())

        h.vm.startOverlay()
        assertTrue(h.overlay.started.isEmpty())
        assertTrue(h.effects.isEmpty())
    }

    @Test fun pickInstalledWithInvalidSchemaKeepsError() = runTest(dispatcher) {
        schemas["com.other.app"] = InstalledScan(null, "versi schema tidak didukung: 9")
        val h = newHarness()
        h.vm.onInstalledSelected("com.other.app")
        val t = h.vm.uiState.value.target as InstalledTarget
        assertEquals(ModBridgeStatus.NOT_INTEGRATED, t.bridgeStatus)
        assertEquals("versi schema tidak didukung: 9", t.schemaError)
        assertFalse(h.vm.uiState.value.canStartOverlay)
    }

    @Test fun pickApkWithSchemaIsPreviewOnlyAndCanInstall() = runTest(dispatcher) {
        apkResult = Result.Success(apkScan())
        val h = newHarness()
        collectEffects(h)
        h.vm.onApkPicked("content://saf/apk")
        assertEquals(1, scanApkCalls)
        val s = h.vm.uiState.value
        val t = s.target as ApkTarget
        assertEquals("com.example.game", t.packageName)
        assertEquals("Game", t.label)
        assertEquals("2.0", t.versionName)
        assertEquals(42L, t.versionCode)
        assertEquals(ModBridgeStatus.PREVIEW_ONLY, t.bridgeStatus)
        assertTrue(t.signatureMatches)
        assertEquals("/cache/modmenu/picked-1.apk", t.apkPath)
        assertFalse(s.canStartOverlay)
        assertTrue(s.canInstallApk)
        assertEquals(fullSchema.defaults(), s.computedValues)
        assertFalse(s.pickingApk)

        h.vm.requestInstall()
        assertEquals(ModMenuEffect.InstallApk("/cache/modmenu/picked-1.apk"), h.effects.last())

        h.vm.startOverlay()
        assertTrue(h.overlay.started.isEmpty())
    }

    @Test fun pickApkSignatureMismatchIsFlagged() = runTest(dispatcher) {
        apkResult = Result.Success(apkScan(signatureMatches = false))
        val h = newHarness()
        h.vm.onApkPicked("content://saf/apk")
        val t = h.vm.uiState.value.target as ApkTarget
        assertFalse(t.signatureMatches)
        assertEquals(ModBridgeStatus.PREVIEW_ONLY, t.bridgeStatus)
    }

    @Test fun pickApkWithoutSchemaShowsNoSdk() = runTest(dispatcher) {
        apkResult = Result.Success(apkScan(schema = null))
        val h = newHarness()
        h.vm.onApkPicked("content://saf/apk")
        val s = h.vm.uiState.value
        val t = s.target as ApkTarget
        assertEquals(ModBridgeStatus.APK_NO_SCHEMA, t.bridgeStatus)
        assertNull(s.schema)
        assertTrue(s.computedValues.isEmpty())
        assertTrue(s.canInstallApk)
        assertFalse(s.canStartOverlay)
    }

    @Test fun pickApkFailureGoesToErrorAndDismissResetsIdle() = runTest(dispatcher) {
        apkResult = Result.Error("Gagal menyalin APK: berkas kosong (0 byte)")
        val h = newHarness()
        h.vm.onApkPicked("content://saf/apk")
        val s = h.vm.uiState.value
        assertTrue(s.phase is ModMenuPhase.Error)
        assertEquals("Gagal menyalin APK: berkas kosong (0 byte)", (s.phase as ModMenuPhase.Error).message)
        assertFalse(s.pickingApk)
        assertTrue(s.isError)

        h.vm.dismissError()
        assertEquals(ModMenuPhase.Idle, h.vm.uiState.value.phase)
        assertNull(h.vm.uiState.value.target)
    }

    @Test fun changingTargetStopsOverlayCleansApkAndResetsSelections() = runTest(dispatcher) {
        apkResult = Result.Success(apkScan(path = "/cache/modmenu/picked-A.apk"))
        val h = newHarness()
        h.vm.onApkPicked("content://saf/a")
        h.vm.selectTemplate("Performance")
        assertEquals(ModMode.CUSTOM, h.vm.uiState.value.mode)

        // Ganti ke target terpasang → APK cache lama dihapus + state bersih.
        h.vm.onInstalledSelected("com.tinker.app")
        assertTrue(h.deleted.contains("/cache/modmenu/picked-A.apk"))
        var s = h.vm.uiState.value
        assertEquals("com.tinker.app", s.target!!.packageName)
        assertEquals(ModMode.AUTO, s.mode)
        assertNull(s.selectedTemplateName)
        assertNull(s.templateNote)
        assertTrue(s.customValues.isEmpty())
        assertEquals(ModbridgeSelf.schema.defaults(), s.computedValues)

        // Mulai overlay lalu ganti target → overlay lama dihentikan, state bersih.
        h.vm.startOverlay()
        assertTrue(h.vm.uiState.value.isOverlayRunning)
        assertEquals(1, h.overlay.started.size)
        h.vm.selectMode(ModMode.CUSTOM)
        h.vm.onInstalledSelected("com.other.app")
        assertEquals(1, h.overlay.stopCalls)
        s = h.vm.uiState.value
        assertTrue(s.phase is ModMenuPhase.Picked)
        assertEquals("com.other.app", s.target!!.packageName)
        assertEquals(ModMode.AUTO, s.mode)
        assertFalse(s.isOverlayRunning)
        assertTrue(s.customValues.isEmpty())
    }

    // ── Mode → computed values ─────────────────────────────────────────────

    @Test fun autoPresetCustomComputeValues() = runTest(dispatcher) {
        apkResult = Result.Success(apkScan())
        val h = newHarness()
        h.vm.onApkPicked("content://saf/apk") // fullSchema (bisa dipakai walau preview)

        // Auto = defaults.
        assertEquals(fullSchema.defaults(), h.vm.uiState.value.computedValues)

        // Preset = nilai preset (yang valid), sisanya default.
        h.vm.savePreset("Speedrun")
        assertEquals(listOf("Speedrun"), h.vm.uiState.value.presets.map { it.name })
        h.vm.selectMode(ModMode.PRESET)
        h.vm.selectPreset("Speedrun")
        assertEquals(ModMode.PRESET, h.vm.uiState.value.mode)
        assertEquals("Speedrun", h.vm.uiState.value.selectedPresetName)
        assertEquals(fullSchema.defaults(), h.vm.uiState.value.computedValues)

        // Custom: template Performance → debug_log=false, fps_cap=120, speed=2.0; mode default.
        h.vm.selectTemplate("Performance")
        var s = h.vm.uiState.value
        assertEquals(ModMode.CUSTOM, s.mode)
        assertEquals("Performance", s.selectedTemplateName)
        assertNull(s.templateNote)
        assertEquals(ModValue.BoolValue(false), s.computedValues["debug_log"])
        assertEquals(ModValue.IntValue(120), s.computedValues["fps_cap"])
        assertEquals(ModValue.FloatValue(2.0), s.computedValues["speed"])
        assertEquals(ModValue.EnumValue("normal"), s.computedValues["mode"])

        // Override manual satu toggle → computed ikut berubah.
        h.vm.setCustomValue("mode", ModValue.EnumValue("bench"))
        h.vm.setCustomValue("speed", ModValue.FloatValue(2.5))
        s = h.vm.uiState.value
        assertEquals(ModValue.EnumValue("bench"), s.computedValues["mode"])
        assertEquals(ModValue.FloatValue(2.5), s.computedValues["speed"])
        assertEquals(ModValue.IntValue(120), s.computedValues["fps_cap"])

        // Nilai invalid ditolak + notice; computed tidak berubah.
        h.vm.setCustomValue("fps_cap", ModValue.IntValue(999))
        s = h.vm.uiState.value
        assertEquals("Nilai fps_cap tidak valid", s.notice)
        assertEquals(ModValue.IntValue(120), s.computedValues["fps_cap"])
    }

    @Test fun templateSkipsMissingIdsAndShowsNote() = runTest(dispatcher) {
        val limited = ModbridgeSchema(
            name = "Limited",
            toggles = listOf(
                ModToggle("debug_log", ModToggleType.BOOL, "Verbose log", ModValue.BoolValue(false)),
                ModToggle("fps_cap", ModToggleType.INT, "FPS cap", ModValue.IntValue(60), 30.0, 90.0),
                ModToggle("speed", ModToggleType.FLOAT, "Speed x", ModValue.FloatValue(1.0), 0.5, 3.0),
            ),
        )
        apkResult = Result.Success(apkScan(schema = limited))
        val h = newHarness()
        h.vm.onApkPicked("content://saf/apk")
        h.vm.selectTemplate("Performance") // fps_cap 120 > max 90 → skip; mode tidak ada di map
        val s = h.vm.uiState.value
        assertEquals("Template akan set 2 dari 3 toggle; 1 tidak tersedia", s.templateNote)
        assertEquals(ModValue.BoolValue(false), s.computedValues["debug_log"])
        assertEquals(ModValue.IntValue(60), s.computedValues["fps_cap"])
        assertEquals(ModValue.FloatValue(2.0), s.computedValues["speed"])
    }

    @Test fun savePresetPersistsAndDeleteRemovesIt() = runTest(dispatcher) {
        apkResult = Result.Success(apkScan())
        val h = newHarness()
        h.vm.onApkPicked("content://saf/apk")
        h.vm.selectTemplate("Verbose")
        h.vm.setCustomValue("speed", ModValue.FloatValue(2.5))

        h.vm.savePreset("  Speedrun  ")
        var s = h.vm.uiState.value
        assertEquals(listOf("Speedrun"), s.presets.map { it.name })
        assertEquals("Speedrun", s.selectedPresetName)
        assertEquals("Preset 'Speedrun' disimpan", s.notice)
        val stored = s.presets[0]
        assertEquals(now, stored.createdAt)
        assertEquals(ModValue.BoolValue(true), stored.toggles["debug_log"])
        assertEquals(ModValue.EnumValue("debug"), stored.toggles["mode"])
        assertEquals(ModValue.FloatValue(2.5), stored.toggles["speed"])
        assertEquals(42L, org.json.JSONObject(h.store.fileFor("com.example.game").readText()).getLong("targetVersionCode"))

        // Preset terpilih dipakai saat mode Preset.
        h.vm.selectMode(ModMode.PRESET)
        s = h.vm.uiState.value
        assertEquals(ModValue.BoolValue(true), s.computedValues["debug_log"])
        assertEquals(ModValue.FloatValue(2.5), s.computedValues["speed"])

        // Nama kosong ditolak.
        h.vm.savePreset("   ")
        assertEquals("Nama preset kosong", h.vm.uiState.value.notice)
        assertEquals(1, h.vm.uiState.value.presets.size)

        h.vm.deletePreset("Speedrun")
        s = h.vm.uiState.value
        assertTrue(s.presets.isEmpty())
        assertNull(s.selectedPresetName)
        assertEquals("Preset 'Speedrun' dihapus", s.notice)
        assertEquals(fullSchema.defaults(), s.computedValues)
    }

    @Test fun presetsLoadForPickedTarget() = runTest(dispatcher) {
        val dir = tmp.newFolder()
        val store = ModPresetStore(dir, clockMs = { 111L }, ioDispatcher = dispatcher)
        store.save("com.tinker.app", 1L, "Hemat", mapOf("verbose_log" to ModValue.BoolValue(false), "fastlog_mono_dp" to ModValue.IntValue(11)))
        val overlay = FakeOverlay()
        val vm = ModMenuViewModel(
            listInstalled = { listOf(tinkerApp, otherApp) },
            scanInstalled = { pkg -> schemas[pkg] ?: InstalledScan(null) },
            scanApk = { Result.Error("x") },
            deleteApk = {},
            presetStore = store,
            templates = templates,
            permissionGate = FakeGate(),
            overlay = overlay,
            ioDispatcher = dispatcher,
        )
        vm.onInstalledSelected("com.tinker.app")
        val s = vm.uiState.value
        assertEquals(listOf("Hemat"), s.presets.map { it.name })
        vm.selectMode(ModMode.PRESET)
        vm.selectPreset("Hemat")
        assertEquals(ModValue.IntValue(11), vm.uiState.value.computedValues["fastlog_mono_dp"])
        // Target lain tidak membawa preset target sebelumnya.
        vm.onInstalledSelected("com.other.app")
        assertTrue(vm.uiState.value.presets.isEmpty())
    }

    // ── Gate izin + overlay ────────────────────────────────────────────────

    @Test fun startGateOpensSettingsWhenOverlayPermissionMissing() = runTest(dispatcher) {
        val gate = FakeGate(canDraw = false)
        val h = newHarness(gate)
        collectEffects(h)
        h.vm.onInstalledSelected("com.tinker.app")
        h.vm.startOverlay()

        assertEquals(listOf(ModMenuEffect.OpenOverlaySettings), h.effects)
        assertTrue(h.overlay.started.isEmpty())
        assertTrue(h.vm.uiState.value.phase is ModMenuPhase.Picked)
        assertFalse(h.vm.uiState.value.overlayPermissionGranted)

        // User grant di Settings lalu kembali → onResume menyegarkan flag; tap lagi → mulai.
        gate.canDraw = true
        h.vm.onResume()
        assertTrue(h.vm.uiState.value.overlayPermissionGranted)
        h.vm.startOverlay()
        assertEquals(1, h.overlay.started.size)
        assertTrue(h.vm.uiState.value.isOverlayRunning)
    }

    @Test fun postNotificationsRequestedThenDeniedStartsWithEdgeFallback() = runTest(dispatcher) {
        val gate = FakeGate(canDraw = true, required = true, granted = false)
        val h = newHarness(gate)
        collectEffects(h)
        h.vm.onInstalledSelected("com.tinker.app")
        h.vm.startOverlay()

        assertEquals(listOf(ModMenuEffect.RequestNotifications), h.effects)
        assertTrue(h.overlay.started.isEmpty())
        assertFalse(h.vm.uiState.value.notificationsAsked)

        // User menolak → tetap start, edge handle aktif, notice jujur, app target dibuka.
        h.vm.onNotificationPermissionResult(granted = false)
        assertEquals(1, h.overlay.started.size)
        assertTrue(h.overlay.started[0].edgeFallback)
        assertEquals(ModMenuUiState.NOTIF_DENIED_NOTICE, h.vm.uiState.value.notice)
        assertTrue(h.vm.uiState.value.notificationsAsked)
        assertFalse(h.vm.uiState.value.notificationsGranted)
        assertTrue(h.vm.uiState.value.isOverlayRunning)
        assertTrue(h.effects.contains(ModMenuEffect.LaunchTarget("com.tinker.app")))
    }

    @Test fun notificationsAlreadyDeniedBeforeSkipsPromptAndUsesFallback() = runTest(dispatcher) {
        val gate = FakeGate(canDraw = true, required = true, granted = false)
        val h = newHarness(gate)
        collectEffects(h)
        h.vm.onInstalledSelected("com.tinker.app")
        h.vm.startOverlay()
        h.vm.onNotificationPermissionResult(granted = false)
        h.vm.stopOverlay()
        assertEquals(ModMenuPhase.Idle, h.vm.uiState.value.phase)

        // Putaran kedua: sudah pernah ditanya → langsung start dengan fallback, tanpa prompt lagi.
        h.effects.clear()
        h.vm.onInstalledSelected("com.tinker.app")
        h.vm.startOverlay()
        assertEquals(2, h.overlay.started.size)
        assertTrue(h.overlay.started[1].edgeFallback)
        assertFalse(h.effects.contains(ModMenuEffect.RequestNotifications))
        assertTrue(h.vm.uiState.value.notificationsAsked)
    }

    @Test fun notificationsGrantedStartsNormallyWithoutFallback() = runTest(dispatcher) {
        val gate = FakeGate(canDraw = true, required = true, granted = false)
        val h = newHarness(gate)
        collectEffects(h)
        h.vm.onInstalledSelected("com.tinker.app")
        h.vm.startOverlay()
        gate.granted = true
        h.vm.onNotificationPermissionResult(granted = true)
        assertEquals(1, h.overlay.started.size)
        assertFalse(h.overlay.started[0].edgeFallback)
        assertTrue(h.vm.uiState.value.isOverlayRunning)
        assertNull(h.vm.uiState.value.notice)
        assertTrue(h.effects.contains(ModMenuEffect.LaunchTarget("com.tinker.app")))
    }

    @Test fun startPassesComputedValuesAndStopResetsToIdle() = runTest(dispatcher) {
        val h = newHarness()
        collectEffects(h)
        h.vm.onInstalledSelected("com.tinker.app")
        h.vm.selectMode(ModMode.CUSTOM)
        h.vm.setCustomValue("verbose_log", ModValue.BoolValue(true))
        h.vm.setCustomValue("fastlog_mono_dp", ModValue.IntValue(17))
        h.vm.startOverlay()

        assertEquals(1, h.overlay.started.size)
        val cfg = h.overlay.started[0]
        assertEquals("com.tinker.app", cfg.targetPackage)
        assertEquals("Tinker", cfg.targetLabel)
        assertEquals(mapOf("verbose_log" to ModValue.BoolValue(true), "fastlog_mono_dp" to ModValue.IntValue(17)), cfg.values)
        assertFalse(cfg.edgeFallback)
        assertTrue(h.vm.uiState.value.isOverlayRunning)
        assertEquals(ModMenuPhase.OverlayRunning(h.vm.uiState.value.target!!), h.vm.uiState.value.phase)
        assertTrue(h.effects.contains(ModMenuEffect.LaunchTarget("com.tinker.app")))

        h.vm.stopOverlay()
        assertEquals(1, h.overlay.stopCalls)
        val s = h.vm.uiState.value
        assertEquals(ModMenuPhase.Idle, s.phase)
        assertNull(s.target)
        assertNull(s.schema)
        assertEquals(ModMode.AUTO, s.mode)
        assertTrue(s.presets.isEmpty())
        assertTrue(s.customValues.isEmpty())
        assertTrue(s.computedValues.isEmpty())
    }

    @Test fun externalStopFromNotificationResetsToIdle() = runTest(dispatcher) {
        val h = newHarness()
        h.vm.onInstalledSelected("com.tinker.app")
        h.vm.startOverlay()
        assertTrue(h.vm.uiState.value.isOverlayRunning)

        h.overlay.externalStop()
        val s = h.vm.uiState.value
        assertEquals(ModMenuPhase.Idle, s.phase)
        assertEquals("Overlay dihentikan", s.notice)
        assertNull(s.target)
    }

    @Test fun startFailureGoesToErrorPhase() = runTest(dispatcher) {
        val h = newHarness()
        h.overlay.failStart = IllegalStateException("FGS ditolak")
        h.vm.onInstalledSelected("com.tinker.app")
        h.vm.startOverlay()
        val s = h.vm.uiState.value
        assertTrue(s.phase is ModMenuPhase.Error)
        assertEquals("Gagal memulai overlay: FGS ditolak", (s.phase as ModMenuPhase.Error).message)
        assertFalse(s.starting)
        assertFalse(s.isOverlayRunning)
    }

    @Test fun backResetStopsOverlayWhenRunningOtherwiseIdle() = runTest(dispatcher) {
        apkResult = Result.Success(apkScan(path = "/cache/modmenu/picked-B.apk"))
        val h = newHarness()
        h.vm.onApkPicked("content://saf/b")
        h.vm.reset()
        assertEquals(ModMenuPhase.Idle, h.vm.uiState.value.phase)
        assertTrue(h.deleted.contains("/cache/modmenu/picked-B.apk"))

        h.vm.onInstalledSelected("com.tinker.app")
        h.vm.startOverlay()
        h.vm.reset()
        assertEquals(1, h.overlay.stopCalls)
        assertEquals(ModMenuPhase.Idle, h.vm.uiState.value.phase)
    }

    @Test fun copySdkEmitsReadmeText() = runTest(dispatcher) {
        val h = newHarness()
        collectEffects(h)
        h.vm.copySdk()
        assertEquals(listOf(ModMenuEffect.CopyText("SDK-README")), h.effects)
    }

    @Test fun errorWhilePickingApkDeletesPreviousCachedApk() = runTest(dispatcher) {
        apkResult = Result.Success(apkScan(path = "/cache/modmenu/picked-OLD.apk"))
        val h = newHarness()
        h.vm.onApkPicked("content://saf/old")
        apkResult = Result.Error("APK tidak bisa dibaca (bukan APK valid)")
        h.vm.onApkPicked("content://saf/new")
        assertTrue(h.deleted.contains("/cache/modmenu/picked-OLD.apk"))
        assertTrue(h.vm.uiState.value.phase is ModMenuPhase.Error)
        assertNull(h.vm.uiState.value.target)
    }

    // ── Logika murni ───────────────────────────────────────────────────────

    @Test fun signatureCheckMatchAndMismatch() {
        assertTrue(ModSignatureCheck.matches(listOf("aa", "bb"), listOf("bb")))
        assertFalse(ModSignatureCheck.matches(listOf("aa"), listOf("bb")))
        assertFalse(ModSignatureCheck.matches(emptyList(), listOf("bb")))
        assertFalse(ModSignatureCheck.matches(listOf("aa"), emptyList()))
    }

    @Test fun startGateMatrix() {
        assertEquals(
            ModStartAction.OpenOverlaySettings,
            ModStartGate.evaluate(canDrawOverlays = false, notificationsRequired = true, notificationsGranted = false, notificationsAsked = false),
        )
        assertEquals(
            ModStartAction.RequestNotifications,
            ModStartGate.evaluate(canDrawOverlays = true, notificationsRequired = true, notificationsGranted = false, notificationsAsked = false),
        )
        assertEquals(
            ModStartAction.Start(edgeFallback = true),
            ModStartGate.evaluate(canDrawOverlays = true, notificationsRequired = true, notificationsGranted = false, notificationsAsked = true),
        )
        assertEquals(
            ModStartAction.Start(edgeFallback = false),
            ModStartGate.evaluate(canDrawOverlays = true, notificationsRequired = true, notificationsGranted = true, notificationsAsked = true),
        )
        assertEquals(
            ModStartAction.Start(edgeFallback = false),
            ModStartGate.evaluate(canDrawOverlays = true, notificationsRequired = false, notificationsGranted = false, notificationsAsked = false),
        )
    }

    @Test fun valueResolverAutoPresetCustom() {
        assertEquals(fullSchema.defaults(), ModValueResolver.auto(fullSchema))
        assertEquals(
            ModValue.IntValue(90),
            ModValueResolver.preset(fullSchema, ModPreset("p", 1L, mapOf("fps_cap" to ModValue.IntValue(90), "speed" to ModValue.FloatValue(99.0))))["fps_cap"],
        )
        assertEquals(
            ModValue.FloatValue(1.0),
            ModValueResolver.preset(fullSchema, ModPreset("p", 1L, mapOf("speed" to ModValue.FloatValue(99.0))))["speed"],
        )
        assertEquals(fullSchema.defaults(), ModValueResolver.preset(fullSchema, null))
        assertEquals(
            ModValue.EnumValue("bench"),
            ModValueResolver.custom(fullSchema, mapOf("mode" to ModValue.EnumValue("bench"), "asing" to ModValue.BoolValue(true)))["mode"],
        )
        assertFalse(ModValueResolver.custom(fullSchema, mapOf("asing" to ModValue.BoolValue(true))).containsKey("asing"))
    }

    @Test fun overlayConfigJsonRoundTrip() {
        val cfg = ModOverlayConfig(
            targetPackage = "com.tinker.app",
            targetLabel = "Tinker",
            values = mapOf(
                "verbose_log" to ModValue.BoolValue(true),
                "fastlog_mono_dp" to ModValue.IntValue(16),
                "speed" to ModValue.FloatValue(2.5),
                "mode" to ModValue.EnumValue("bench"),
            ),
            edgeFallback = true,
            schemaJson = ModbridgeSelf.schemaJson,
        )
        val parsed = ModOverlayConfig.parse(cfg.toJson())
        assertEquals(cfg, parsed)
        assertNotNull(parsed.values["fastlog_mono_dp"])
        assertEquals(com.tinker.app.core.util.Result.Success(ModbridgeSelf.schema), com.tinker.app.modbridge.ModbridgeJson.parseSchema(parsed.schemaJson!!))
    }
}
