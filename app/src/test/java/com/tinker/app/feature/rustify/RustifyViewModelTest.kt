package com.tinker.app.feature.rustify

import com.tinker.app.data.apk.BlueprintResult
import com.tinker.app.data.apk.BlueprintSummary
import com.tinker.app.domain.model.ApkReport
import com.tinker.app.domain.model.AppClassCandidate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/**
 * Tes state selection + blueprint T2 (rev E.1) di [RustifyViewModel]:
 * toggle → selectedClasses → canScaffold; pilih semua ≤50 app class;
 * generate menerima CSV descriptor yang sama; error/exception tidak
 * nyangkut di Generating; Batalkan pilihan & reset APK.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RustifyViewModelTest {

    private lateinit var viewModel: RustifyViewModel
    private val dispatcher = UnconfinedTestDispatcher()

    private val appClasses = listOf(
        AppClassCandidate(descriptor = "Lcom/foo/ControlSpec;", fullName = "com.foo.ControlSpec", methodCount = 35, category = "plain"),
        AppClassCandidate(descriptor = "Lcom/foo/CheatModeScreen;", fullName = "com.foo.CheatModeScreen", methodCount = 34, category = "android"),
        AppClassCandidate(descriptor = "Lcom/foo/TouchRouter;", fullName = "com.foo.TouchRouter", methodCount = 28, category = "plain"),
    )

    private fun successSummary(zip: String = "/cache/rustify/blueprint-1.zip") = BlueprintSummary(
        zipPath = zip,
        files = listOf("blueprint/README.md"),
        classesIncluded = 1,
        methodsStubbed = 35,
        warnings = emptyList(),
        unknownTypes = emptyList(),
    )

    private fun tempApk(name: String = "picked-test.apk"): File {
        val dir = File(System.getProperty("java.io.tmpdir"), "tinker-vm-test-" + System.nanoTime())
        dir.mkdirs()
        return File(dir, name).apply { writeText("apk") }
    }

    private fun newViewModel(
        generator: ((String, String) -> BlueprintResult)? = null,
    ): RustifyViewModel = if (generator == null) {
        RustifyViewModel(ioDispatcher = dispatcher, defaultDispatcher = dispatcher)
    } else {
        RustifyViewModel(
            ioDispatcher = dispatcher,
            defaultDispatcher = dispatcher,
            generateBlueprintFn = generator,
        )
    }

    /** Pasang state Result + APK cache tanpa Android Context (jalur yang sama dengan onApkPicked). */
    private fun withReport(vm: RustifyViewModel = viewModel, path: String = "/cache/rustify/picked-1.apk") {
        val report = ApkReport(fileName = "exestart.apk", appClasses = appClasses)
        vm.onAnalysisSuccess(report, path)
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        viewModel = newViewModel()
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    // ── Toggle → selectedClasses → tombol enabled ────────────────────────────

    @Test
    fun toggle_checkbox_adds_selection_and_enables_scaffold_button() {
        withReport()
        val state = viewModel.uiState.value as RustifyUiState.Result
        assertFalse(canScaffold(viewModel.selectedClasses.value.size, state.cachedApkPath, viewModel.blueprintState.value))

        assertTrue(viewModel.toggleClass("Lcom/foo/ControlSpec;"))
        assertEquals(setOf("Lcom/foo/ControlSpec;"), viewModel.selectedClasses.value)
        assertTrue(canScaffold(viewModel.selectedClasses.value.size, state.cachedApkPath, viewModel.blueprintState.value))

        // Toggle lagi → selection kosong → tombol disabled.
        assertTrue(viewModel.toggleClass("Lcom/foo/ControlSpec;"))
        assertTrue(viewModel.selectedClasses.value.isEmpty())
        assertFalse(canScaffold(viewModel.selectedClasses.value.size, state.cachedApkPath, viewModel.blueprintState.value))
    }

    @Test
    fun toggle_rejects_invalid_keys_and_blank() {
        withReport()
        assertFalse(viewModel.toggleClass(""))
        assertFalse(viewModel.toggleClass("   "))
        assertFalse(viewModel.toggleClass("com.foo.Bar"))
        assertFalse(viewModel.toggleClass("Lcom/foo/Bar"))
        assertTrue(viewModel.selectedClasses.value.isEmpty())
        assertFalse(canScaffold(0, "/cache/rustify/picked-1.apk", BlueprintState.Idle))
    }

    @Test
    fun button_disabled_without_cached_apk_even_if_class_selected() {
        withReport(path = "") // simulasi laporan tanpa APK cache
        assertTrue(viewModel.toggleClass("Lcom/foo/ControlSpec;"))
        val state = viewModel.uiState.value as RustifyUiState.Result
        assertFalse(canScaffold(viewModel.selectedClasses.value.size, state.cachedApkPath, viewModel.blueprintState.value))
    }

    @Test
    fun button_disabled_while_generating() {
        assertFalse(canScaffold(1, "/cache/rustify/picked-1.apk", BlueprintState.Generating))
        assertTrue(canScaffold(1, "/cache/rustify/picked-1.apk", BlueprintState.Idle))
        assertTrue(canScaffold(1, "/cache/rustify/picked-1.apk", BlueprintState.Ready(successSummary())))
    }

    @Test
    fun toggle_rejects_beyond_limit_50() {
        val descriptors = (0 until 50).map { "Lcom/foo/C$it;" }
        descriptors.forEach { assertTrue(viewModel.toggleClass(it)) }
        // ke-51 ditolak
        assertFalse(viewModel.toggleClass("Lcom/foo/Overflow;"))
        assertEquals(50, viewModel.selectedClasses.value.size)
        // toggle-off tetap boleh
        assertTrue(viewModel.toggleClass("Lcom/foo/C0;"))
        assertEquals(49, viewModel.selectedClasses.value.size)
        assertTrue(viewModel.toggleClass("Lcom/foo/Overflow;"))
        assertEquals(50, viewModel.selectedClasses.value.size)
    }

    // ── Pilih semua (maks 50) ────────────────────────────────────────────────

    @Test
    fun select_all_app_classes_caps_at_50() {
        val classes = (0 until 80).map { i ->
            AppClassCandidate(descriptor = "Lcom/foo/C$i;", fullName = "com.foo.C$i", category = "plain")
        }
        viewModel.selectAllAppClasses(classes)
        assertEquals(50, viewModel.selectedClasses.value.size)
        assertEquals(classes.take(50).map { it.descriptor }.toSet(), viewModel.selectedClasses.value)
    }

    @Test
    fun select_all_filters_framework_invalid_and_duplicates_deterministically() {
        val classes = listOf(
            AppClassCandidate(descriptor = "Lcom/foo/A;", fullName = "com.foo.A", category = "plain"),
            AppClassCandidate(descriptor = "Landroidx/foo/Fw;", fullName = "androidx.foo.Fw", category = "framework"),
            AppClassCandidate(descriptor = "", fullName = "", category = "plain"),
            AppClassCandidate(descriptor = "Lcom/foo/A;", fullName = "com.foo.A", category = "plain"),
            AppClassCandidate(descriptor = "Lcom/foo/B;", fullName = "com.foo.B", category = "android"),
        )
        viewModel.selectAllAppClasses(classes)
        assertEquals(listOf("Lcom/foo/A;", "Lcom/foo/B;"), viewModel.selectedClasses.value.toList())
        // Deterministik: panggilan ulang menghasilkan set yang sama.
        viewModel.selectAllAppClasses(classes)
        assertEquals(listOf("Lcom/foo/A;", "Lcom/foo/B;"), viewModel.selectedClasses.value.toList())
    }

    @Test
    fun select_all_legacy_candidates_without_descriptor_use_full_name() {
        viewModel.selectAllAppClasses(
            listOf(
                AppClassCandidate(fullName = "com.foo.Legacy", category = "plain"),
                AppClassCandidate(fullName = "com.foo.Other", category = "android"),
            ),
        )
        assertEquals(setOf("Lcom/foo/Legacy;", "Lcom/foo/Other;"), viewModel.selectedClasses.value)
    }

    @Test
    fun select_all_enables_button_and_resets_previous_blueprint() {
        withReport()
        viewModel.toggleClass("Lcom/foo/Custom;")
        viewModel.selectAllAppClasses(appClasses)
        assertEquals(setOf("Lcom/foo/ControlSpec;", "Lcom/foo/CheatModeScreen;", "Lcom/foo/TouchRouter;"), viewModel.selectedClasses.value)
        val state = viewModel.uiState.value as RustifyUiState.Result
        assertTrue(canScaffold(viewModel.selectedClasses.value.size, state.cachedApkPath, viewModel.blueprintState.value))
        assertEquals(BlueprintState.Idle, viewModel.blueprintState.value)
    }

    @Test
    fun select_all_leaves_selection_empty_when_no_selectable_candidate() {
        viewModel.selectAllAppClasses(
            listOf(AppClassCandidate(descriptor = "Landroidx/Fw;", fullName = "androidx.Fw", category = "framework")),
        )
        assertTrue(viewModel.selectedClasses.value.isEmpty())
        assertFalse(canScaffold(viewModel.selectedClasses.value.size, "/cache/rustify/picked-1.apk", BlueprintState.Idle))
    }

    // ── Generate wiring ──────────────────────────────────────────────────────

    @Test
    fun generate_passes_exact_descriptor_csv_and_reaches_ready() {
        var capturedPath: String? = null
        var capturedCsv: String? = null
        val vm = newViewModel(generator = { path, csv ->
            capturedPath = path
            capturedCsv = csv
            BlueprintResult.Success(successSummary())
        })
        withReport(vm, path = "/cache/rustify/picked-42.apk")
        vm.toggleClass("Lcom/foo/ControlSpec;")
        vm.toggleClass("Lcom/foo/TouchRouter;")

        vm.generateBlueprint()

        assertEquals("/cache/rustify/picked-42.apk", capturedPath)
        val lines = capturedCsv!!.lines()
        assertEquals(2, lines.size)
        assertEquals(vm.selectedClasses.value, lines.toSet())
        assertTrue(lines.all { it.startsWith("L") && it.endsWith(";") })
        val state = vm.blueprintState.value
        assertTrue(state is BlueprintState.Ready)
        assertEquals(1, (state as BlueprintState.Ready).summary.classesIncluded)
    }

    @Test
    fun generate_reports_generating_while_native_runs() {
        var sawGenerating = false
        var enabledWhileGenerating = true
        lateinit var vm: RustifyViewModel
        vm = newViewModel(generator = { _, _ ->
            sawGenerating = vm.blueprintState.value == BlueprintState.Generating
            val resultState = vm.uiState.value as RustifyUiState.Result
            enabledWhileGenerating = canScaffold(
                vm.selectedClasses.value.size,
                resultState.cachedApkPath,
                vm.blueprintState.value,
            )
            BlueprintResult.Success(successSummary())
        })
        withReport(vm)
        vm.toggleClass("Lcom/foo/ControlSpec;")

        vm.generateBlueprint()

        assertTrue(sawGenerating)
        assertFalse(enabledWhileGenerating)
        assertTrue(vm.blueprintState.value is BlueprintState.Ready)
    }

    @Test
    fun generate_error_maps_to_error_state_with_detail_json() {
        val vm = newViewModel(generator = { _, _ ->
            BlueprintResult.Error(
                code = "unknown_class",
                message = "Class tidak ditemukan.",
                detail = "Lcom/foo/Ghost;",
                location = "src/scaffold_gen.rs:1",
            )
        })
        withReport(vm)
        vm.toggleClass("Lcom/foo/Ghost;")

        vm.generateBlueprint()

        val state = vm.blueprintState.value
        assertTrue(state is BlueprintState.Error)
        assertEquals("unknown_class", (state as BlueprintState.Error).code)
        assertNotNull(state.detailJson)
        assertTrue(state.detailJson!!.contains("unknown_class"))
    }

    @Test
    fun generate_exception_does_not_stick_in_generating() {
        val vm = newViewModel(generator = { _, _ -> throw IllegalStateException("boom") })
        withReport(vm)
        vm.toggleClass("Lcom/foo/ControlSpec;")

        vm.generateBlueprint()

        val state = vm.blueprintState.value
        assertTrue("state harus Error, bukan Generating: $state", state is BlueprintState.Error)
        assertEquals("panic", (state as BlueprintState.Error).code)
        assertTrue(state.detailJson?.contains("boom") == true)
    }

    @Test
    fun generate_without_selection_sets_no_selection_error_without_calling_native() {
        var called = false
        val vm = newViewModel(generator = { _, _ ->
            called = true
            BlueprintResult.Success(successSummary())
        })
        withReport(vm)

        vm.generateBlueprint()

        assertFalse(called)
        assertEquals("no_selection", (vm.blueprintState.value as BlueprintState.Error).code)
    }

    @Test
    fun generate_without_cached_apk_maps_to_invalid_apk_error() {
        viewModel.toggleClass("Lcom/foo/Bar;")
        viewModel.generateBlueprint()
        val state = viewModel.blueprintState.value
        assertTrue(state is BlueprintState.Error)
        assertEquals("invalid_apk", (state as BlueprintState.Error).code)
    }

    @Test
    fun changing_selection_while_generating_discards_stale_result() {
        lateinit var vm: RustifyViewModel
        vm = newViewModel(generator = { _, _ ->
            // User mencentang class lain saat native masih bekerja.
            vm.toggleClass("Lcom/foo/Other;")
            BlueprintResult.Success(successSummary())
        })
        withReport(vm)
        vm.toggleClass("Lcom/foo/ControlSpec;")

        vm.generateBlueprint()

        // Hasil lama tidak boleh menimpa: state kembali Idle, centang baru tetap.
        assertEquals(BlueprintState.Idle, vm.blueprintState.value)
        assertEquals(setOf("Lcom/foo/ControlSpec;", "Lcom/foo/Other;"), vm.selectedClasses.value)
    }

    // ── Batalkan pilihan / Tutup / Ganti APK (reset) ─────────────────────────

    @Test
    fun clear_selection_empties_state_and_disables_button_but_keeps_apk() {
        withReport()
        viewModel.toggleClass("Lcom/foo/ControlSpec;")
        val before = viewModel.uiState.value as RustifyUiState.Result

        viewModel.clearSelection()

        assertTrue(viewModel.selectedClasses.value.isEmpty())
        assertEquals(BlueprintState.Idle, viewModel.blueprintState.value)
        val after = viewModel.uiState.value as RustifyUiState.Result
        assertEquals(before.cachedApkPath, after.cachedApkPath)
        assertFalse(canScaffold(viewModel.selectedClasses.value.size, after.cachedApkPath, viewModel.blueprintState.value))
    }

    @Test
    fun clear_and_reset_blueprint_clears_selection_and_state() {
        viewModel.toggleClass("Lcom/foo/Bar;")
        viewModel.clearSelection()
        assertEquals(emptySet<String>(), viewModel.selectedClasses.value)

        viewModel.toggleClass("Lcom/foo/Bar;")
        viewModel.resetBlueprint()
        assertEquals(emptySet<String>(), viewModel.selectedClasses.value)
        assertEquals(BlueprintState.Idle, viewModel.blueprintState.value)
    }

    @Test
    fun dismiss_blueprint_keeps_selection() {
        val vm = newViewModel(generator = { _, _ -> BlueprintResult.Success(successSummary()) })
        withReport(vm)
        vm.toggleClass("Lcom/foo/ControlSpec;")
        vm.generateBlueprint()
        assertTrue(vm.blueprintState.value is BlueprintState.Ready)

        vm.dismissBlueprint()

        assertEquals(BlueprintState.Idle, vm.blueprintState.value)
        assertEquals(setOf("Lcom/foo/ControlSpec;"), vm.selectedClasses.value)
    }

    @Test
    fun reset_clears_report_selection_blueprint_and_deletes_cached_apk() {
        val apk = tempApk()
        withReport(path = apk.absolutePath)
        viewModel.toggleClass("Lcom/foo/ControlSpec;")
        assertTrue(apk.exists())

        viewModel.reset(context = null)

        assertEquals(RustifyUiState.Idle, viewModel.uiState.value)
        assertTrue(viewModel.selectedClasses.value.isEmpty())
        assertEquals(BlueprintState.Idle, viewModel.blueprintState.value)
        assertFalse("APK cache harus terhapus", apk.exists())
        assertFalse(canScaffold(viewModel.selectedClasses.value.size, null, viewModel.blueprintState.value))
        apk.parentFile?.deleteRecursively()
    }

    @Test
    fun restore_guard_only_true_when_state_is_pristine_idle() {
        assertTrue(viewModel.shouldRestoreReport())

        withReport()
        // Laporan live + APK cache terpasang → restore TIDAK boleh menimpa.
        assertFalse(viewModel.shouldRestoreReport())

        viewModel.reset(context = null)
        assertTrue(viewModel.shouldRestoreReport())
    }

    @Test
    fun generate_with_empty_selection_maps_to_no_selection_error_from_bridge_mapping() {
        // Mapping error native → BlueprintState.Error diuji lewat parse():
        // simulasikan hasil bridge error no_selection (tanpa JNI).
        val result = com.tinker.app.data.apk.BlueprintBridge.parse(
            """{"ok":false,"code":"no_selection","message":"Belum ada class yang dipilih."}""",
        )
        assertTrue(result is com.tinker.app.data.apk.BlueprintResult.Error)
        assertEquals("no_selection", (result as com.tinker.app.data.apk.BlueprintResult.Error).code)
    }

    @Test
    fun app_class_candidate_display_falls_back_to_descriptor() {
        val candidate = AppClassCandidate(descriptor = "Lcom/foo/Bar;")
        assertEquals("Lcom/foo/Bar;", candidate.displayName)
        assertNull(candidate.fullName.ifEmpty { null })
    }
}
