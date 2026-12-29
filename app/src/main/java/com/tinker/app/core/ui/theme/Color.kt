package com.tinker.app.core.ui.theme

import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color

// ── Token warna (single source of truth) ────────────────────────────────────
val Paper = Color(0xFFFBF8F3)       // background
val Paper2 = Color(0xFFF4EEE4)      // cards, secondary surface
val Ink = Color(0xFF1F2933)         // primary text
val Accent = Color(0xFFE76F51)      // coral, primary CTA
val AccentSoft = Color(0xFFF4A261)  // peach, gradient partner
val Mint = Color(0xFF2A9D8F)        // teal, "machine/native" indicator
val Muted = Color(0xFF8C99A6)       // secondary text, captions
val Line = Color(0xFFE7E1D8)        // dividers, borders

/** Accent tint untuk kartu Rustify (coral lembut di atas paper). */
val AccentTint = Color(0xFFFBE7DF)

val TinkerColorScheme = lightColorScheme(
    primary = Accent,
    onPrimary = Color.White,
    primaryContainer = AccentTint,
    onPrimaryContainer = Ink,
    secondary = Mint,
    onSecondary = Color.White,
    secondaryContainer = Paper2,
    onSecondaryContainer = Ink,
    tertiary = AccentSoft,
    onTertiary = Ink,
    background = Paper,
    onBackground = Ink,
    surface = Paper,
    onSurface = Ink,
    surfaceVariant = Paper2,
    onSurfaceVariant = Muted,
    outline = Line,
    outlineVariant = Line,
    error = Color(0xFFB3261E),
    onError = Color.White,
)
