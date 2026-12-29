package com.tinker.app.feature.fastlog

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import com.tinker.app.core.ui.theme.Muted
import com.tinker.app.core.ui.theme.TinkerColorScheme

/**
 * Warna baris log per level — palet lokal FastLog (bukan design token global,
 * `core/ui/theme` tidak disentuh). D = muted, I = biru lembut, W = accent-soft,
 * E = accent bold; V/F/A/raw = fallback wajar.
 */
object FastLogColors {
    val Verbose: Color = Muted

    val Debug: Color = Muted

    /** Biru lembut khusus level Info. */
    val Info: Color = Color(0xFF4A7FB5)

    val Warn: Color = TinkerColorScheme.tertiary

    val Error: Color = TinkerColorScheme.primary

    val Fatal: Color = TinkerColorScheme.error

    val Assert: Color = TinkerColorScheme.error

    val Unknown: Color = Muted

    fun of(level: String): Color = when (level) {
        "V" -> Verbose
        "D" -> Debug
        "I" -> Info
        "W" -> Warn
        "E" -> Error
        "F" -> Fatal
        "A" -> Assert
        else -> Unknown
    }

    fun weightOf(level: String): FontWeight = when (level) {
        "E", "F", "A" -> FontWeight.Bold
        "W", "I" -> FontWeight.Medium
        else -> FontWeight.Normal
    }
}
