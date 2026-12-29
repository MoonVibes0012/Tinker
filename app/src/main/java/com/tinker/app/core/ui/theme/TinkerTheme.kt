package com.tinker.app.core.ui.theme

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.EaseOut
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp

// ── Spacing grid 4dp: 4 / 8 / 12 / 16 / 24 / 32 ────────────────────────────
object Spacing {
    val xxs = 4.dp
    val xs = 8.dp
    val sm = 12.dp
    val md = 16.dp
    val lg = 24.dp
    val xl = 32.dp
}

// ── Motion: 180ms ease-out (standar) · 260ms cubic-bezier(0.22,1,0.36,1) ────
object Motion {
    const val StandardMs = 180
    const val EnterMs = 260
    val StandardEasing = EaseOut
    val EnterEasing = CubicBezierEasing(0.22f, 1f, 0.36f, 1f)
}

@Composable
fun TinkerTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = TinkerColorScheme,
        typography = TinkerTypography,
        shapes = TinkerShapes,
        content = content,
    )
}
