package com.tinker.app.feature.modmenu

import com.tinker.app.modbridge.ModbridgeSchema

import com.tinker.app.modbridge.ModToggle
import com.tinker.app.modbridge.ModToggleType
import com.tinker.app.modbridge.ModValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rev G.1 — tes JVM fix layout chip status (bug HP "App/ly/ters/edi/a"):
 * keputusan layout [StatusRowLayout] + label chip [ModMenuChips].
 */
class ModMenuChipLayoutTest {

    // ── StatusRowLayout.chipFitsBesideText ──────────────────────────────────

    @Test fun chip_fits_when_text_plus_gap_plus_chip_within_width() {
        // 360dp phone ≈ 1080px @3x: teks 520px + gap 24 + chip 300 = 844 ≤ 1000.
        assertTrue(StatusRowLayout.chipFitsBesideText(520, 300, 24, 1000))
        // Pas di batas (<=) masih muat.
        assertTrue(StatusRowLayout.chipFitsBesideText(676, 300, 24, 1000))
    }

    @Test fun chip_moves_below_when_row_is_too_narrow() {
        // Lebar kartu sempit (320dp @2x = 640px): 520 + 24 + 300 = 844 > 640 → turun baris.
        assertFalse(StatusRowLayout.chipFitsBesideText(520, 300, 24, 640))
        // Font besar: teks & chip membesar → tidak muat.
        assertFalse(StatusRowLayout.chipFitsBesideText(780, 450, 24, 1000))
        // Lebih 1px dari batas → tidak muat.
        assertFalse(StatusRowLayout.chipFitsBesideText(677, 300, 24, 1000))
    }

    @Test fun chip_never_shares_line_with_zero_or_negative_space() {
        assertFalse(StatusRowLayout.chipFitsBesideText(0, 300, 24, 1000))
        assertFalse(StatusRowLayout.chipFitsBesideText(520, 0, 24, 1000))
        assertFalse(StatusRowLayout.chipFitsBesideText(520, 300, 24, 0))
        assertFalse(StatusRowLayout.chipFitsBesideText(520, 300, -1, 1000))
        assertFalse(StatusRowLayout.chipFitsBesideText(10, 10, 24, -5))
    }

    @Test fun huge_widths_do_not_overflow_int() {
        // Penjumlahan pakai Long — tidak overflow jadi negatif (yang salah-salah dianggap muat).
        assertFalse(StatusRowLayout.chipFitsBesideText(Int.MAX_VALUE, 10, 0, Int.MAX_VALUE))
        assertFalse(StatusRowLayout.chipFitsBesideText(Int.MAX_VALUE, Int.MAX_VALUE, Int.MAX_VALUE, Int.MAX_VALUE))
    }

    // ── Label chip (audit Rev G.1) ──────────────────────────────────────────

    private val plainSchema = ModbridgeSchema(
        name = "App",
        toggles = listOf(ModToggle("debug_log", ModToggleType.BOOL, "Verbose log", ModValue.BoolValue(false))),
    )

    private val stubSchema = ModbridgeSchema(
        name = "Demo",
        toggles = listOf(ModToggle("injected_flag", ModToggleType.BOOL, "Injected flag (stub)", ModValue.BoolValue(false))),
        injected = true,
        stubs = true,
    )

    private val lspatchSchema = ModbridgeSchema(
        name = "Tinker (LSPatch)",
        toggles = listOf(
            ModToggle("rule_1", ModToggleType.INT, "FastLog mono → 16dp", ModValue.IntValue(16), 0.0, 32.0),
            ModToggle("rule_2", ModToggleType.BOOL, "TinkerLog verbose → true", ModValue.BoolValue(true)),
        ),
        injected = true,
        stubs = false,
        hooksActive = 2,
    )

    @Test fun detected_chip_uses_apply_when_plain_sdk() {
        assertEquals("Apply tersedia", ModMenuChips.detectedChip(plainSchema))
        assertEquals("Apply tersedia", ModMenuChips.detectedChip(null))
    }

    @Test fun detected_chip_reflects_injected_mode() {
        assertEquals("Injected stub — 1 toggle (stub)", ModMenuChips.detectedChip(stubSchema))
        assertEquals("LSPatch hook — 2 hook aktif", ModMenuChips.detectedChip(lspatchSchema))
    }

    @Test fun hooks_active_chip_text() {
        assertEquals("2 hook aktif", ModMenuChips.hooksActiveChip(2))
        assertEquals("0 hook aktif", ModMenuChips.hooksActiveChip(0))
    }

    @Test fun all_status_chip_labels_are_single_line_and_short() {
        val labels = listOf(
            ModMenuChips.APPLY,
            ModMenuChips.PREVIEW_ONLY,
            ModMenuChips.NO_SDK,
            ModMenuChips.SIGNATURE_MISMATCH,
            ModMenuChips.SIGNATURE_MATCH,
            ModMenuChips.DEMO,
            ModMenuChips.INJECTED_STUB,
            ModMenuChips.LSPATCH_HOOK,
            ModMenuChips.HOOKS_ACTIVE,
            ModMenuChips.HOOK_RULES,
            ModMenuChips.detectedChip(stubSchema),
            ModMenuChips.detectedChip(lspatchSchema),
            ModMenuChips.hooksActiveChip(16),
            injectErrorTitle("authority_conflict"),
        )
        for (label in labels) {
            assertTrue("label kosong", label.isNotBlank())
            assertFalse("label multi-baris: $label", label.contains('\n'))
            assertTrue("label terlalu panjang untuk chip 1 baris ($label)", label.length <= 40)
        }
    }

    @Test fun inject_error_titles_cover_known_codes() {
        assertEquals("Bukan APK valid", injectErrorTitle("not_apk"))
        assertEquals("Authority Modbridge bentrok", injectErrorTitle("authority_conflict"))
        assertEquals("Re-sign gagal", injectErrorTitle("sign_failed"))
        assertNotNull(injectErrorTitle("kode_baru_tak_dikenal"))
        assertNull(null as String?)
    }
}
