package com.tinker.app.core.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Shapes
import androidx.compose.ui.unit.dp

// ── Radius ──────────────────────────────────────────────────────────────────
val RadiusCard = 20.dp
val RadiusButton = 14.dp
val RadiusChip = 999.dp

val TinkerShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(RadiusButton),
    medium = RoundedCornerShape(RadiusCard),
    large = RoundedCornerShape(RadiusCard),
    extraLarge = RoundedCornerShape(28.dp),
)
