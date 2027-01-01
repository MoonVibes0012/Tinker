package com.tinker.app.feature.home

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.tinker.app.R
import com.tinker.app.core.ui.primitives.TCard
import com.tinker.app.core.ui.theme.RadiusButton
import com.tinker.app.core.ui.theme.Spacing

/**
 * Home — wordmark "Tinker" + subtitle "oprek app-mu" + 3 kartu fitur
 * (Rustify, FastLog, Submodul Rust rev F) + gear bottom-right → Settings.
 */
@Composable
fun HomeScreen(
    onOpenRustify: () -> Unit,
    onOpenFastLog: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenSubmodule: () -> Unit,
    viewModel: HomeViewModel = viewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    HomeContent(
        state = state,
        onOpenRustify = onOpenRustify,
        onOpenFastLog = onOpenFastLog,
        onOpenSettings = onOpenSettings,
        onOpenSubmodule = onOpenSubmodule,
    )
}

/** Gaya visual kartu fitur di Home (ikon + warna tile). */
private enum class HomeCardStyle { Rustify, FastLog, Submodule }

@Composable
private fun HomeContent(
    state: HomeUiState,
    onOpenRustify: () -> Unit,
    onOpenFastLog: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenSubmodule: () -> Unit,
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = Spacing.lg)
                .padding(top = Spacing.xl, bottom = Spacing.xl),
        ) {
            Text(
                text = state.wordmark,
                style = MaterialTheme.typography.displayLarge,
                color = MaterialTheme.colorScheme.onBackground,
            )
            Spacer(Modifier.height(Spacing.xxs))
            Text(
                text = state.subtitle,
                style = MaterialTheme.typography.bodyLarge.copy(fontSize = 14.sp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(Spacing.xl))

            state.features.forEachIndexed { index, card ->
                val style = when (card.id) {
                    "rustify" -> HomeCardStyle.Rustify
                    "submodule" -> HomeCardStyle.Submodule
                    else -> HomeCardStyle.FastLog
                }
                FeatureCardItem(
                    card = card,
                    style = style,
                    container = if (style == HomeCardStyle.Rustify) {
                        MaterialTheme.colorScheme.primaryContainer
                    } else {
                        // paper-2 untuk FastLog & Submodul Rust (rev F).
                        MaterialTheme.colorScheme.surfaceVariant
                    },
                    onClick = when (style) {
                        HomeCardStyle.Rustify -> onOpenRustify
                        HomeCardStyle.FastLog -> onOpenFastLog
                        HomeCardStyle.Submodule -> onOpenSubmodule
                    },
                )
                if (index != state.features.lastIndex) {
                    Spacer(Modifier.height(Spacing.md))
                }
            }

            Spacer(Modifier.height(Spacing.xl))
        }

        IconButton(
            onClick = onOpenSettings,
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .navigationBarsPadding()
                .padding(Spacing.lg),
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_settings),
                contentDescription = "Settings",
                tint = MaterialTheme.colorScheme.onBackground,
            )
        }
    }
}

@Composable
private fun FeatureCardItem(
    card: FeatureCard,
    style: HomeCardStyle,
    container: Color,
    onClick: () -> Unit,
) {
    TCard(
        modifier = Modifier.fillMaxWidth(),
        color = container,
        onClick = onClick,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            val tileColor = when (style) {
                // Rev F: tile ikon modul = ink (#1F2933) di atas kartu paper-2.
                HomeCardStyle.Submodule -> MaterialTheme.colorScheme.onBackground
                else -> MaterialTheme.colorScheme.surface.copy(alpha = 0.75f)
            }
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clip(RoundedCornerShape(RadiusButton))
                    .background(tileColor),
                contentAlignment = Alignment.Center,
            ) {
                when (style) {
                    HomeCardStyle.Rustify -> Image(
                        painter = painterResource(R.drawable.ic_sparkle),
                        contentDescription = null,
                        modifier = Modifier.size(32.dp),
                    )
                    HomeCardStyle.FastLog -> Icon(
                        painter = painterResource(R.drawable.ic_log),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.secondary,
                        modifier = Modifier.size(26.dp),
                    )
                    HomeCardStyle.Submodule -> Image(
                        painter = painterResource(R.drawable.ic_module),
                        contentDescription = null,
                        modifier = Modifier.size(26.dp),
                    )
                }
            }
            Spacer(Modifier.width(Spacing.md))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = card.title,
                    style = MaterialTheme.typography.headlineMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(Modifier.height(Spacing.xxs))
                Text(
                    text = card.description,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.width(Spacing.xs))
            Icon(
                painter = painterResource(R.drawable.ic_arrow_forward),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurface,
            )
        }
    }
}
