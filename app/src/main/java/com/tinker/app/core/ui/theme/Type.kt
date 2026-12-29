package com.tinker.app.core.ui.theme

import androidx.compose.material3.Typography
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import com.tinker.app.R

/**
 * Variable fonts di-bundle di `res/font` (offline-first — tanpa Google Fonts provider).
 * Tiap weight dipetakan ke instance variabel yang sesuai lewat [FontVariation.Settings].
 */
@OptIn(ExperimentalTextApi::class)
private fun tinkerFont(resId: Int, weight: FontWeight): Font = Font(
    resId = resId,
    weight = weight,
    style = FontStyle.Normal,
    variationSettings = FontVariation.Settings(FontVariation.weight(weight.weight)),
)

object TinkerFonts {
    val Fraunces = FontFamily(
        tinkerFont(R.font.fraunces, FontWeight.Normal),
        tinkerFont(R.font.fraunces, FontWeight.Medium),
        tinkerFont(R.font.fraunces, FontWeight.SemiBold),
        tinkerFont(R.font.fraunces, FontWeight.Bold),
    )

    val Inter = FontFamily(
        tinkerFont(R.font.inter, FontWeight.Normal),
        tinkerFont(R.font.inter, FontWeight.Medium),
        tinkerFont(R.font.inter, FontWeight.SemiBold),
    )

    val JetBrainsMono = FontFamily(
        tinkerFont(R.font.jetbrains_mono, FontWeight.Normal),
        tinkerFont(R.font.jetbrains_mono, FontWeight.Medium),
    )
}

// ── Skala: h1 28 · h2 22 · body 15 (line-height 1.5×) · caption 12 · mono 13 ─

val TinkerTypography = Typography(
    // Wordmark "Tinker" — Fraunces 32, 600
    displayLarge = TextStyle(
        fontFamily = TinkerFonts.Fraunces,
        fontWeight = FontWeight.SemiBold,
        fontSize = 32.sp,
        lineHeight = 38.sp,
    ),
    // h1
    headlineLarge = TextStyle(
        fontFamily = TinkerFonts.Fraunces,
        fontWeight = FontWeight.SemiBold,
        fontSize = 28.sp,
        lineHeight = 34.sp,
    ),
    // h2
    headlineMedium = TextStyle(
        fontFamily = TinkerFonts.Fraunces,
        fontWeight = FontWeight.Medium,
        fontSize = 22.sp,
        lineHeight = 28.sp,
    ),
    // body 15 / 22.5 (1.5×)
    bodyLarge = TextStyle(
        fontFamily = TinkerFonts.Inter,
        fontWeight = FontWeight.Normal,
        fontSize = 15.sp,
        lineHeight = 22.5.sp,
    ),
    bodyMedium = TextStyle(
        fontFamily = TinkerFonts.Inter,
        fontWeight = FontWeight.Normal,
        fontSize = 15.sp,
        lineHeight = 22.5.sp,
    ),
    // caption 12
    bodySmall = TextStyle(
        fontFamily = TinkerFonts.Inter,
        fontWeight = FontWeight.Normal,
        fontSize = 12.sp,
        lineHeight = 16.sp,
    ),
    labelLarge = TextStyle(
        fontFamily = TinkerFonts.Inter,
        fontWeight = FontWeight.Medium,
        fontSize = 15.sp,
        lineHeight = 20.sp,
    ),
    labelMedium = TextStyle(
        fontFamily = TinkerFonts.Inter,
        fontWeight = FontWeight.Medium,
        fontSize = 12.sp,
        lineHeight = 16.sp,
    ),
    labelSmall = TextStyle(
        fontFamily = TinkerFonts.Inter,
        fontWeight = FontWeight.Medium,
        fontSize = 12.sp,
        lineHeight = 16.sp,
        letterSpacing = 0.4.sp,
    ),
)

/** Gaya mono untuk log viewer (dipakai rev C, sudah tersedia sebagai token). */
val TinkerMonoStyle = TextStyle(
    fontFamily = TinkerFonts.JetBrainsMono,
    fontWeight = FontWeight.Normal,
    fontSize = 13.sp,
    lineHeight = 19.sp,
)
