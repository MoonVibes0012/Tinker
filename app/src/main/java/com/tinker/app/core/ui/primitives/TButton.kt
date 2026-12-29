package com.tinker.app.core.ui.primitives

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.tinker.app.core.ui.theme.Line
import com.tinker.app.core.ui.theme.RadiusButton
import com.tinker.app.core.ui.theme.Spacing

enum class TButtonVariant { Primary, Ghost }

/**
 * Tombol Tinker — membungkus Material supaya layar tidak mengulang radius/warna.
 * Primary: accent fill. Ghost: transparan + border `line`.
 */
@Composable
fun TButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    variant: TButtonVariant = TButtonVariant.Primary,
    enabled: Boolean = true,
    leadingIcon: (@Composable () -> Unit)? = null,
) {
    val shape = RoundedCornerShape(RadiusButton)
    val container = when (variant) {
        TButtonVariant.Primary -> if (enabled) MaterialTheme.colorScheme.primary else Line
        TButtonVariant.Ghost -> Color.Transparent
    }
    val contentColor = when (variant) {
        TButtonVariant.Primary -> MaterialTheme.colorScheme.onPrimary
        TButtonVariant.Ghost -> MaterialTheme.colorScheme.onSurface
    }
    val border = if (variant == TButtonVariant.Ghost) BorderStroke(1.dp, MaterialTheme.colorScheme.outline) else null

    Row(
        modifier = modifier
            .clip(shape)
            .background(container)
            .then(
                if (border != null) Modifier.border(border, shape) else Modifier,
            )
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .heightIn(min = 48.dp)
            .padding(horizontal = Spacing.lg, vertical = Spacing.sm),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        if (leadingIcon != null) {
            leadingIcon()
            Spacer(Modifier.width(Spacing.xs))
        }
        Text(text = text, style = MaterialTheme.typography.labelLarge, color = contentColor)
    }
}
