package com.tinker.app.core.ui.primitives

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.tinker.app.core.ui.theme.RadiusChip
import com.tinker.app.core.ui.theme.Spacing

/**
 * Chip pill (radius 999). `selected = true` → accent fill.
 *
 * Rev G.1 (fix layout HP): teks chip SELALU satu baris — `maxLines = 1`,
 * `softWrap = false`, `overflow = Ellipsis`. Sebelumnya chip di baris status
 * kartu Target terhimpit sisa lebar Row → teks pecah vertikal ("App/ly/ters/…").
 * Pemanggil tetap wajib memberi ruang: di baris dengan teks fleksibel pakai
 * [com.tinker.app.feature.modmenu.StatusRow] (teks `weight(1f)`, chip pindah
 * baris bila tidak muat), dan baris yang isinya chip semua pakai FlowRow.
 */
@Composable
fun TChip(
    text: String,
    modifier: Modifier = Modifier,
    selected: Boolean = false,
    leadingIcon: (@Composable () -> Unit)? = null,
) {
    val shape = RoundedCornerShape(RadiusChip)
    val container = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant
    val contentColor = if (selected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant
    val borderColor = if (selected) Color.Transparent else MaterialTheme.colorScheme.outline

    Row(
        modifier = modifier
            .clip(shape)
            .background(container)
            .border(1.dp, borderColor, shape)
            .padding(horizontal = Spacing.sm, vertical = Spacing.xxs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (leadingIcon != null) {
            leadingIcon()
            Spacer(Modifier.width(Spacing.xxs))
        }
        Text(
            text = text,
            style = MaterialTheme.typography.labelMedium,
            color = contentColor,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
