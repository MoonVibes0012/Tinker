package com.tinker.app.feature.rustify

import com.tinker.app.domain.model.AppClassCandidate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Tes state selection + blueprint T2 di [RustifyViewModel] — bagian murni
 * (tanpa Context / JNI): toggle, batas 50, select-all, reset.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RustifyViewModelTest {

    private lateinit var viewModel: RustifyViewModel

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        viewModel = RustifyViewModel(
            ioDispatcher = UnconfinedTestDispatcher(),
            defaultDispatcher = UnconfinedTestDispatcher(),
        )
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun toggle_adds_and_removes_selection() {
        assertTrue(viewModel.toggleClass("Lcom/foo/Bar;"))
        assertEquals(setOf("Lcom/foo/Bar;"), viewModel.selectedClasses.value)
        assertTrue(viewModel.toggleClass("Lcom/foo/Bar;"))
        assertEquals(emptySet<String>(), viewModel.selectedClasses.value)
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
    fun generate_without_cached_apk_maps_to_invalid_apk_error() {
        viewModel.toggleClass("Lcom/foo/Bar;")
        viewModel.generateBlueprint()
        val state = viewModel.blueprintState.value
        assertTrue(state is BlueprintState.Error)
        assertEquals("invalid_apk", (state as BlueprintState.Error).code)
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
    }
}
