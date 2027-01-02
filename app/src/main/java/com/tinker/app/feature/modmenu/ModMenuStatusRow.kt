package com.tinker.app.feature.modmenu

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Constraints
import com.tinker.app.core.ui.primitives.TChip
import com.tinker.app.core.ui.theme.Spacing
import com.tinker.app.modbridge.ModbridgeSchema

/**
 * Logika murni layout baris status (Rev G.1, fix chip terhimpit) — diuji JVM
 * lewat `ModMenuChipLayoutTest`.
 */
object StatusRowLayout {
    /**
     * Apakah teks + chip muat sebaris? [textWidthPx] = lebar natural teks satu
     * baris, [chipWidthPx] = lebar chip (teks chip 1 baris), [gapPx] = jarak.
     *
     * - `true` → satu baris: teks `weight(1f)` (boleh wrap), chip di kanan.
     * - `false` → ruang sempit: chip pindah ke baris baru DI BAWAH teks.
     */
    fun chipFitsBesideText(textWidthPx: Int, chipWidthPx: Int, gapPx: Int, availablePx: Int): Boolean {
        if (textWidthPx <= 0 || chipWidthPx <= 0 || availablePx <= 0 || gapPx < 0) return false
        return textWidthPx.toLong() + gapPx.toLong() + chipWidthPx.toLong() <= availablePx.toLong()
    }
}

/**
 * Baris status kartu Target: teks utama + chip status opsional.
 *
 * Fix bug HP Rev G ("App/ly/ters/edi/a"): dulu `Row { Text; TChip }` — teks
 * non-weight diukur dulu dengan lebar penuh, chip dapat sisa 0 → huruf chip
 * pecah vertikal. Sekarang:
 *
 * 1. ukur lebar natural teks (1 baris) & chip;
 * 2. muat → teks `weight(1f)` (lebar = sisa) + chip 1 baris di kanan;
 * 3. tidak muat (layar sempit / font besar) → chip turun ke baris baru di
 *    bawah teks, tetap 1 baris utuh.
 *
 * Chip selalu [TChip] (maxLines=1, softWrap=false, ellipsis).
 */
@Composable
fun StatusRow(
    text: String,
    textStyle: TextStyle,
    textColor: Color,
    modifier: Modifier = Modifier,
    chipText: String? = null,
    chipSelected: Boolean = true,
) {
    if (chipText == null) {
        Text(text = text, style = textStyle, color = textColor, modifier = modifier)
        return
    }
    val density = LocalDensity.current
    val gapPx = with(density) { Spacing.xs.roundToPx() }
    val subGapPx = with(density) { Spacing.xxs.roundToPx() }

    SubcomposeLayout(modifier.fillMaxWidth()) { constraints ->
        val maxW = constraints.maxWidth
        if (maxW <= 0 || maxW == Constraints.Infinity) {
            val textP = subcompose("text") { Text(text = text, style = textStyle, color = textColor) }
                .first().measure(Constraints())
            val chipP = subcompose("chip") { TChip(text = chipText, selected = chipSelected) }
                .first().measure(Constraints())
            val h = textP.height + subGapPx + chipP.height
            layout(maxOf(maxW, textP.width, chipP.width), h) {
                textP.placeRelative(0, 0)
                chipP.placeRelative(0, textP.height + subGapPx)
            }
        } else {
            val textMeasurable = subcompose("text") { Text(text = text, style = textStyle, color = textColor) }.first()
            val chipMeasurable = subcompose("chip") { TChip(text = chipText, selected = chipSelected) }.first()

            // Lebar natural teks satu baris (dibatasi lebar tersedia) + lebar chip.
            val naturalText = textMeasurable.measure(Constraints(maxWidth = maxW))
            val naturalChip = chipMeasurable.measure(Constraints())
            val beside = StatusRowLayout.chipFitsBesideText(naturalText.width, naturalChip.width, gapPx, maxW)

            if (beside) {
                // Satu baris: teks weight(1f) = sisa lebar setelah chip + gap.
                val textMaxW = (maxW - gapPx - naturalChip.width).coerceAtLeast(0)
                val textP = textMeasurable.measure(Constraints(maxWidth = textMaxW))
                val chipP = chipMeasurable.measure(Constraints(maxWidth = naturalChip.width))
                val h = maxOf(textP.height, chipP.height)
                layout(maxW, h) {
                    textP.placeRelative(x = 0, y = (h - textP.height) / 2)
                    chipP.placeRelative(x = maxW - chipP.width, y = (h - chipP.height) / 2)
                }
            } else {
                // Ruang sempit: chip pindah ke baris baru di bawah teks.
                val textP = textMeasurable.measure(Constraints(maxWidth = maxW))
                val chipP = chipMeasurable.measure(Constraints(maxWidth = maxW))
                val h = textP.height + subGapPx + chipP.height
                layout(maxW, h) {
                    textP.placeRelative(x = 0, y = 0)
                    chipP.placeRelative(x = 0, y = textP.height + subGapPx)
                }
            }
        }
    }
}

/**
 * Label chip status Mod Menu (Rev G.1) — dipusatkan supaya UI & test memakai
 * teks yang sama (audit chip: Apply tersedia, Preview only, Belum pakai
 * Modbridge SDK, Signature berbeda, Demo, Injected stub, Hooks aktif, Hook rules).
 */
object ModMenuChips {
    const val APPLY = "Apply tersedia"
    const val PREVIEW_ONLY = "Preview only"
    const val NO_SDK = "Belum pakai Modbridge SDK"
    const val SIGNATURE_MISMATCH = "Signature berbeda"
    const val SIGNATURE_MATCH = "Signature cocok"
    const val DEMO = "Demo"
    const val INJECTED_STUB = "Injected stub"
    const val LSPATCH_HOOK = "LSPatch hook"
    const val DEX_PATCH = "Dex patch"
    const val HOOKS_ACTIVE = "Hooks aktif"
    const val HOOK_RULES = "Hook rules"

    /** Chip untuk target DETECTED: label hasil suntikan bila ada, kalau tidak "Apply tersedia". */
    fun detectedChip(schema: ModbridgeSchema?): String = schema?.injectedStatusLabel() ?: APPLY

    /** Chip "N hook aktif" untuk kartu hasil Mode B. */
    fun hooksActiveChip(count: Int): String = "$count hook aktif"

    /** Chip "N method dipatch" untuk kartu hasil Mode C (Dex Patch). */
    fun methodsPatchedChip(count: Int): String = "$count method dipatch"
}

/** Judul kartu error untuk kode error injector (pola Rev E.1). */
fun injectErrorTitle(code: String): String = when (code) {
    "not_apk" -> "Bukan APK valid"
    "invalid_archive" -> "Arsip APK rusak"
    "already_injected" -> "APK sudah disuntik"
    "authority_conflict" -> "Authority Modbridge bentrok"
    "manifest_parse_error" -> "Manifest tidak bisa dibaca"
    "dex_inject_failed" -> "Gagal menyuntik dex"
    "dex_patch_failed" -> "Gagal patch dex (Mode C)"
    "dex_checksum_recompute_failed" -> "Checksum dex gagal dihitung ulang"
    "rules_invalid" -> "Rules hook tidak valid"
    "module_missing" -> "Modul hook tidak ada"
    "lspatch_assets_missing" -> "Aset LSPatch tidak ada"
    "zip_write_failed" -> "Gagal menulis APK"
    "io_error" -> "Masalah berkas"
    "asset_missing" -> "Aset injeksi tidak ada"
    "sign_failed" -> "Re-sign gagal"
    "invalid_json" -> "Respons native tidak terbaca"
    "panic" -> "Gagal di native"
    else -> "Suntik SDK gagal"
}
