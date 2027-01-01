package com.tinker.app.feature.fastlog

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.tinker.app.R
import com.tinker.app.core.ui.primitives.TButton
import com.tinker.app.core.ui.primitives.TButtonVariant
import com.tinker.app.core.ui.primitives.TCard
import com.tinker.app.core.ui.primitives.TChip
import com.tinker.app.core.ui.theme.Spacing
import com.tinker.app.core.ui.theme.TinkerMonoStyle
import com.tinker.app.core.di.AppModule
import com.tinker.app.data.prefs.TinkerPrefs
import com.tinker.app.modbridge.ModValue
import com.tinker.app.modbridge.ModbridgeSelf
import com.tinker.app.data.logcat.BenchmarkOutcome
import com.tinker.app.data.logcat.LogLevels
import com.tinker.app.domain.model.LogEntry
import java.util.Locale

/** Padding vertikal baris log — token 4dp dibagi 4 = 1dp (rapat, mono 13). */
private val LogRowPadding = Spacing.xxs / 4

/**
 * FastLog (rev C) — viewer logcat Rust-accelerated, 100% offline.
 *
 * 3 mode: Own (live pid sendiri, tanpa izin) · Import (dump `.txt` via SAF) ·
 * External (PID app lain; butuh READ_LOGS di-grant via adb — kalau belum,
 * banner jujur, tanpa data palsu).
 */
@Composable
fun FastLogScreen(
    onBack: () -> Unit,
    viewModel: FastLogViewModel = viewModel(factory = FastLogViewModel.factory()),
) {
    val context = LocalContext.current
    val state by viewModel.uiState.collectAsStateWithLifecycle()

    // Rev G self-demo: ukuran font mono daftar log mengikuti toggle Modbridge
    // `fastlog_mono_dp` (real-time via StateFlow); fallback ke Settings/DataStore.
    val modOverrides by ModbridgeSelf.overrides.collectAsStateWithLifecycle()
    val prefs by remember(context) { AppModule.prefsStore(context).prefs }
        .collectAsStateWithLifecycle(initialValue = TinkerPrefs())
    val monoDp = ModbridgeSelf.resolveFastLogMonoDp(modOverrides, prefs.monoFontSizeSp)

    val pickDumpLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) viewModel.onDumpPicked(uri, context)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .statusBarsPadding()
            .navigationBarsPadding()
            .padding(horizontal = Spacing.lg),
    ) {
        Spacer(Modifier.height(Spacing.xs))
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) {
                Icon(
                    painter = painterResource(R.drawable.ic_arrow_back),
                    contentDescription = "Back",
                    tint = MaterialTheme.colorScheme.onBackground,
                )
            }
            Spacer(Modifier.width(Spacing.xxs))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "FastLog",
                    style = MaterialTheme.typography.headlineLarge,
                    color = MaterialTheme.colorScheme.onBackground,
                )
                Text(
                    text = state.subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        Spacer(Modifier.height(Spacing.sm))
        ModeSelector(mode = state.mode, onSelect = viewModel::selectMode)

        if (state.mode == FastLogMode.External && state.readLogsGranted == true) {
            Spacer(Modifier.height(Spacing.xs))
            ExternalPanel(
                state = state,
                onPidChange = viewModel::onExternalPidChanged,
                onPickProcess = viewModel::selectProcess,
                onRefresh = viewModel::refreshPermission,
            )
        }

        state.notice?.let { notice ->
            Spacer(Modifier.height(Spacing.xs))
            NoticeBanner(
                text = notice,
                showActions = state.mode == FastLogMode.External,
                onImport = { viewModel.selectMode(FastLogMode.Import) },
                onRefresh = viewModel::refreshPermission,
            )
        }

        Spacer(Modifier.height(Spacing.sm))
        FilterRow(
            state = state,
            onQueryChange = viewModel::onQueryChanged,
            onToggleLevel = viewModel::toggleLevel,
            onSelectAll = viewModel::selectAllLevels,
        )

        state.error?.let { error ->
            Spacer(Modifier.height(Spacing.sm))
            ErrorCard(error = error, onDismiss = viewModel::dismissError)
        }

        state.benchmark?.let { bench ->
            Spacer(Modifier.height(Spacing.sm))
            BenchmarkStrip(bench)
        }

        Spacer(Modifier.height(Spacing.sm))
        Controls(
            state = state,
            onStart = viewModel::start,
            onStop = viewModel::stop,
            onImport = { pickDumpLauncher.launch(arrayOf("text/plain")) },
            onClear = viewModel::clear,
        )
        if (state.busy) {
            Spacer(Modifier.height(Spacing.xxs))
            LinearProgressIndicator(
                modifier = Modifier.fillMaxWidth(),
                color = MaterialTheme.colorScheme.primary,
                trackColor = MaterialTheme.colorScheme.outline,
            )
        }

        Spacer(Modifier.height(Spacing.xs))
        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            if (state.entries.isEmpty()) {
                EmptyState(state)
            } else {
                LogList(state = state, onLoadOlder = viewModel::loadOlder, monoDp = monoDp)
            }
        }

        Footer(state)
        Spacer(Modifier.height(Spacing.xs))
    }
}

// ── Mode selector ──────────────────────────────────────────────────────────

@Composable
private fun ModeSelector(mode: FastLogMode, onSelect: (FastLogMode) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(Spacing.xs),
    ) {
        FastLogMode.entries.forEach { m ->
            TChip(
                text = m.label,
                selected = m == mode,
                modifier = Modifier.clickable { onSelect(m) },
            )
        }
    }
}

// ── External panel (hanya saat READ_LOGS granted) ──────────────────────────

@Composable
private fun ExternalPanel(
    state: FastLogUiState,
    onPidChange: (String) -> Unit,
    onPickProcess: (Int) -> Unit,
    onRefresh: () -> Unit,
) {
    TCard(
        modifier = Modifier.fillMaxWidth(),
        contentPadding = PaddingValues(Spacing.sm),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .padding(end = Spacing.xs),
            ) {
                if (state.externalPid.isEmpty()) {
                    Text(
                        text = "PID app lain (ketik angka)",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                BasicTextField(
                    value = state.externalPid,
                    onValueChange = onPidChange,
                    singleLine = true,
                    enabled = state.phase != FastLogPhase.Streaming,
                    textStyle = MaterialTheme.typography.bodyMedium.copy(
                        color = MaterialTheme.colorScheme.onSurface,
                        fontFamily = TinkerMonoStyle.fontFamily,
                    ),
                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Number,
                        imeAction = ImeAction.Done,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            TButton(text = "Cek izin", onClick = onRefresh, variant = TButtonVariant.Ghost)
        }
        if (state.processes.isNotEmpty()) {
            Spacer(Modifier.height(Spacing.xs))
            Text(
                text = "Proses terbaca (ketuk untuk pilih PID)",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(Spacing.xxs))
            LazyRow(horizontalArrangement = Arrangement.spacedBy(Spacing.xxs)) {
                items(items = state.processes, key = { it.pid }) { proc ->
                    TChip(
                        text = "${proc.pid} ${proc.name.take(22)}",
                        selected = state.externalPid == proc.pid.toString(),
                        modifier = Modifier.clickable { onPickProcess(proc.pid) },
                    )
                }
            }
        }
    }
}

// ── Banner informatif ──────────────────────────────────────────────────────

@Composable
private fun NoticeBanner(
    text: String,
    showActions: Boolean,
    onImport: () -> Unit,
    onRefresh: () -> Unit,
) {
    TCard(
        modifier = Modifier.fillMaxWidth(),
        borderColor = MaterialTheme.colorScheme.tertiary,
        contentPadding = PaddingValues(Spacing.sm),
    ) {
        Text(
            text = text,
            style = TinkerMonoStyle,
            color = MaterialTheme.colorScheme.onSurface,
        )
        if (showActions) {
            Spacer(Modifier.height(Spacing.xs))
            Row(horizontalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                TButton(text = "Import Dump", onClick = onImport, variant = TButtonVariant.Ghost)
                TButton(text = "Cek ulang izin", onClick = onRefresh, variant = TButtonVariant.Ghost)
            }
        }
    }
}

// ── Filter row ─────────────────────────────────────────────────────────────

@Composable
private fun FilterRow(
    state: FastLogUiState,
    onQueryChange: (String) -> Unit,
    onToggleLevel: (Int) -> Unit,
    onSelectAll: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(Spacing.xxs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TChip(
            text = "Semua",
            selected = state.levelsMask == LogLevels.ALL,
            modifier = Modifier.clickable { onSelectAll() },
        )
        LevelChip("D", LogLevels.D, state.levelsMask, onToggleLevel)
        LevelChip("I", LogLevels.I, state.levelsMask, onToggleLevel)
        LevelChip("W", LogLevels.W, state.levelsMask, onToggleLevel)
        LevelChip("E", LogLevels.E, state.levelsMask, onToggleLevel)
    }
    Spacer(Modifier.height(Spacing.xs))
    TCard(
        modifier = Modifier.fillMaxWidth(),
        contentPadding = PaddingValues(horizontal = Spacing.sm, vertical = Spacing.xs),
    ) {
        Box {
            if (state.query.isEmpty()) {
                Text(
                    text = "Cari tag atau pesan…",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            BasicTextField(
                value = state.query,
                onValueChange = onQueryChange,
                singleLine = true,
                textStyle = MaterialTheme.typography.bodyMedium.copy(color = MaterialTheme.colorScheme.onSurface),
                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun LevelChip(label: String, bit: Int, mask: Int, onToggle: (Int) -> Unit) {
    TChip(
        text = label,
        selected = (mask and bit) != 0,
        modifier = Modifier.clickable { onToggle(bit) },
    )
}

// ── Error card ─────────────────────────────────────────────────────────────

@Composable
private fun ErrorCard(error: FastLogError, onDismiss: () -> Unit) {
    val context = LocalContext.current
    var showDetail by remember(error.detailJson) { mutableStateOf(false) }
    var copied by remember(error.detailJson) { mutableStateOf(false) }
    val title = FastLogErrorTitles.title(error.code)
    TCard(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = title,
            style = MaterialTheme.typography.headlineMedium,
            color = MaterialTheme.colorScheme.error,
        )
        Spacer(Modifier.height(Spacing.xs))
        Text(
            text = error.message,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Spacer(Modifier.height(Spacing.xs))
        Text(
            text = "Kode: ${error.code}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(Spacing.sm))
        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
            TButton(
                text = if (showDetail) "Sembunyikan detail" else "Lihat detail",
                onClick = { showDetail = !showDetail },
                variant = TButtonVariant.Ghost,
                modifier = Modifier.weight(1f),
            )
            TButton(
                text = if (copied) "Tersalin" else "Salin detail",
                onClick = {
                    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    clipboard.setPrimaryClip(ClipData.newPlainText("tinker-fastlog-error", error.detailJson))
                    copied = true
                    Toast.makeText(context, "Detail error disalin ke clipboard", Toast.LENGTH_SHORT).show()
                },
                variant = TButtonVariant.Ghost,
                modifier = Modifier.weight(1f),
            )
        }
        if (showDetail) {
            Spacer(Modifier.height(Spacing.sm))
            Text(
                text = error.detailJson,
                style = TinkerMonoStyle,
                color = MaterialTheme.colorScheme.onSurface,
            )
        }
        Spacer(Modifier.height(Spacing.sm))
        TButton(text = "Tutup", onClick = onDismiss, modifier = Modifier.fillMaxWidth())
    }
}

// ── Benchmark strip ────────────────────────────────────────────────────────

@Composable
private fun BenchmarkStrip(bench: BenchmarkOutcome) {
    TCard(
        modifier = Modifier.fillMaxWidth(),
        contentPadding = PaddingValues(Spacing.sm),
    ) {
        Text(
            text = "Benchmark impor (satu run, tanpa pemanasan)",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(Spacing.xxs))
        Text(
            text = "Rust ${formatMs(bench.rustMs)} ms  vs  Kotlin naive ${formatMs(bench.kotlinMs)} ms\n" +
                "${bench.lines} lines · ${formatBytes(bench.fileBytes)} · pemenang: ${bench.winner}",
            style = TinkerMonoStyle,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}

// ── Controls ───────────────────────────────────────────────────────────────

@Composable
private fun Controls(
    state: FastLogUiState,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onImport: () -> Unit,
    onClear: () -> Unit,
) {
    val streaming = state.phase == FastLogPhase.Streaming
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(Spacing.xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        when (state.mode) {
            FastLogMode.Own, FastLogMode.External -> {
                if (streaming) {
                    TButton(text = "Stop", onClick = onStop, modifier = Modifier.weight(1f))
                } else {
                    // Mulai selalu bisa ditekan: External akan cek izin dulu lalu
                    // menampilkan banner izin (bukan invalid_pid) bila belum grant.
                    val canStart = !state.busy
                    TButton(
                        text = "Mulai",
                        onClick = onStart,
                        enabled = canStart,
                        modifier = Modifier.weight(1f),
                    )
                }
                TButton(
                    text = "Clear",
                    onClick = onClear,
                    variant = TButtonVariant.Ghost,
                    enabled = !state.busy,
                    modifier = Modifier.weight(1f),
                )
            }

            FastLogMode.Import -> {
                TButton(
                    text = "Pilih dump .txt",
                    onClick = onImport,
                    enabled = !state.busy,
                    modifier = Modifier.weight(1f),
                )
                TButton(
                    text = "Clear",
                    onClick = onClear,
                    variant = TButtonVariant.Ghost,
                    enabled = !state.busy,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

// ── Log list ───────────────────────────────────────────────────────────────

@Composable
private fun LogList(state: FastLogUiState, onLoadOlder: () -> Unit, monoDp: Int) {
    val listState = rememberLazyListState()
    val lastSeq = state.entries.lastOrNull()?.seq

    LaunchedEffect(lastSeq, state.phase) {
        if (state.phase == FastLogPhase.Streaming && state.entries.isNotEmpty()) {
            listState.scrollToItem(state.entries.size - 1 + if (state.hasOlder) 1 else 0)
        }
    }

    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = Spacing.xs),
    ) {
        if (state.hasOlder) {
            item(key = "load-older") {
                TButton(
                    text = "Muat lebih lama",
                    onClick = onLoadOlder,
                    variant = TButtonVariant.Ghost,
                    modifier = Modifier.fillMaxWidth().padding(bottom = Spacing.xxs),
                )
            }
        }
        items(items = state.entries, key = { it.seq }) { entry ->
            LogRow(entry, monoDp)
        }
    }
}

@Composable
private fun LogRow(entry: LogEntry, monoDp: Int) {
    val levelColor = FastLogColors.of(entry.level)
    val levelWeight = FastLogColors.weightOf(entry.level)
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val ink = MaterialTheme.colorScheme.onSurface
    val text = remember(entry, levelColor, levelWeight, muted, ink) {
        buildAnnotatedString {
            if (entry.isRaw) {
                withStyle(SpanStyle(color = muted, fontWeight = FontWeight.Medium)) {
                    append("raw ")
                }
                withStyle(SpanStyle(color = ink)) {
                    append(entry.raw ?: "")
                }
                if (entry.truncated) {
                    withStyle(SpanStyle(color = levelColor, fontWeight = FontWeight.Bold)) {
                        append(" …[dipotong >64 KiB]")
                    }
                }
            } else {
                withStyle(SpanStyle(color = muted)) {
                    append(entry.timestamp)
                    append(" ")
                    append(entry.pid.toString())
                }
                append(" ")
                withStyle(SpanStyle(color = levelColor, fontWeight = levelWeight)) {
                    append(entry.level)
                    append(" ")
                    append(entry.tag)
                }
                withStyle(SpanStyle(color = muted)) {
                    append(": ")
                }
                withStyle(SpanStyle(color = ink)) {
                    append(entry.message)
                }
            }
        }
    }
    val rowStyle = remember(monoDp) {
        TinkerMonoStyle.copy(fontSize = monoDp.sp, lineHeight = (monoDp * 1.46f).sp)
    }
    Text(
        text = text,
        style = rowStyle,
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = LogRowPadding),
    )
}

// ── Empty state ────────────────────────────────────────────────────────────

@Composable
private fun EmptyState(state: FastLogUiState) {
    val hint = when (state.mode) {
        FastLogMode.Own -> "Tekan Mulai untuk live log proses Tinker sendiri (tanpa izin apa pun)."
        FastLogMode.Import -> "Pilih dump .txt hasil `adb logcat -v threadtime > dump.txt`."
        FastLogMode.External -> if (state.readLogsGranted == true) {
            "Isi PID app lain lalu tekan Mulai."
        } else {
            "Tekan Mulai untuk cek izin READ_LOGS — belum grant? banner izin muncul, atau pakai Import Dump."
        }
    }
    TCard(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = if (state.busy) "Memproses dump…" else "Belum ada log",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(Spacing.xxs))
        Text(
            text = hint,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}

// ── Footer strip ───────────────────────────────────────────────────────────

@Composable
private fun Footer(state: FastLogUiState) {
    val stats = state.stats
    val msText = state.lastMs?.let { "${formatMs(it)} ms ${state.lastMsLabel}" } ?: "— ms"
    Column(modifier = Modifier.fillMaxWidth().padding(top = Spacing.xs)) {
        Text(
            text = "${stats.bufferLen} lines · $msText · Rust",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = "total ${stats.totalSeen} · evict ${stats.droppedEvicted} · raw ${stats.malformed} · " +
                "buffer ${stats.bufferLen}/${stats.capacity} · ${FastLogTransitions.footerSource(state)}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

// ── Format util ────────────────────────────────────────────────────────────

private fun formatMs(ms: Double): String = String.format(Locale.US, "%.2f", ms)

private fun formatBytes(bytes: Long): String = when {
    bytes >= 1024L * 1024L -> String.format(Locale.US, "%.1f MiB", bytes / (1024.0 * 1024.0))
    bytes >= 1024L -> String.format(Locale.US, "%.1f KiB", bytes / 1024.0)
    else -> "$bytes B"
}
