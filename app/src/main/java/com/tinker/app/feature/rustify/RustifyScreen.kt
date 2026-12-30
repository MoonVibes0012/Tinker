package com.tinker.app.feature.rustify

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.tinker.app.R
import com.tinker.app.data.apk.ApkPicker
import com.tinker.app.data.apk.BlueprintSummary
import com.tinker.app.domain.model.ApkReport
import com.tinker.app.domain.model.HotCandidate
import com.tinker.app.domain.model.PortabilityEntry
import com.tinker.app.core.ui.primitives.TButton
import com.tinker.app.core.ui.primitives.TButtonVariant
import com.tinker.app.core.ui.primitives.TCard
import com.tinker.app.core.ui.primitives.TChip
import com.tinker.app.core.ui.theme.Spacing
import com.tinker.app.core.ui.theme.TinkerMonoStyle
import java.util.Locale

/**
 * Rustify T1 (rev B): pilih APK via SAF → analisis offline di Rust → laporan
 * stat + kandidat hot-path + skor portabilitas heuristik. Lihat README §Rustify T1.
 */
@Composable
fun RustifyScreen(
    onBack: () -> Unit,
    viewModel: RustifyViewModel = viewModel(factory = RustifyViewModel.factory()),
) {
    val context = LocalContext.current
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val selectedClasses by viewModel.selectedClasses.collectAsStateWithLifecycle()
    val blueprintState by viewModel.blueprintState.collectAsStateWithLifecycle()
    var exportMessage by remember { mutableStateOf<String?>(null) }
    var selectionNotice by remember { mutableStateOf<String?>(null) }

    val pickApkLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) viewModel.onApkPicked(uri, context)
    }
    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json"),
    ) { uri ->
        val report = (state as? RustifyUiState.Result)?.report ?: return@rememberLauncherForActivityResult
        if (uri != null) {
            viewModel.exportJson(uri, context, report.rawJson) { ok ->
                exportMessage = if (ok) "JSON tersimpan." else "Gagal menyimpan JSON — coba lagi."
            }
        }
    }

    val blueprintLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip"),
    ) { uri ->
        if (uri != null) {
            viewModel.saveBlueprintZip(uri, context) { ok ->
                exportMessage = if (ok) "Blueprint .zip tersimpan." else "Gagal menyimpan blueprint — coba lagi."
            }
        }
    }

    androidx.compose.runtime.LaunchedEffect(Unit) { viewModel.restoreCachedReport(context) }

    // Rev E.1: back sistem saat laporan/error tampil = tutup laporan (reset penuh
    // ke Idle: cache APK + laporan dihapus). Back saat Idle/Loading tetap
    // diteruskan ke MainActivity → kembali ke Home.
    BackHandler(
        enabled = state is RustifyUiState.Result || state is RustifyUiState.Error,
    ) {
        exportMessage = null
        selectionNotice = null
        viewModel.reset(context)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .statusBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = Spacing.lg)
            .padding(bottom = Spacing.xl),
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
            Text(
                text = "Rustify",
                style = MaterialTheme.typography.headlineLarge,
                color = MaterialTheme.colorScheme.onBackground,
            )
            Spacer(Modifier.weight(1f))
            TChip(text = "T1 · analysis", selected = true)
        }

        Spacer(Modifier.height(Spacing.md))

        val current = state
        when (current) {
            RustifyUiState.Idle -> IdleContent(
                onPick = {
                    exportMessage = null
                    pickApkLauncher.launch(arrayOf(ApkPicker.MIME_APK))
                },
            )

            RustifyUiState.Loading -> LoadingContent()

            is RustifyUiState.Error -> ErrorContent(
                code = current.code,
                message = current.message,
                detailJson = current.detailJson,
                onRetry = {
                    exportMessage = null
                    pickApkLauncher.launch(arrayOf(ApkPicker.MIME_APK))
                },
            )

            is RustifyUiState.Result -> ResultContent(
                report = current.report,
                exportMessage = exportMessage,
                cachedApkPath = current.cachedApkPath,
                selectedClasses = selectedClasses,
                blueprintState = blueprintState,
                selectionNotice = selectionNotice,
                onExport = { exportLauncher.launch("tinker-apk-report.json") },
                onChangeApk = {
                    exportMessage = null
                    selectionNotice = null
                    viewModel.reset(context)
                },
                onToggle = { key ->
                    selectionNotice =
                        if (viewModel.toggleClass(key)) null else "Maksimal 50 class per generate."
                },
                onClearSelection = {
                    selectionNotice = null
                    viewModel.clearSelection()
                },
                onSelectAllApp = {
                    viewModel.selectAllAppClasses(current.report.appClasses)
                    selectionNotice = null
                },
                onGenerate = viewModel::generateBlueprint,
                onSaveZip = {
                    val report = (state as? RustifyUiState.Result)?.report
                    val base = (report?.fileName ?: "apk").removeSuffix(".apk")
                        .replace(Regex("[^A-Za-z0-9._-]"), "_")
                    blueprintLauncher.launch("tinker-blueprint-$base-${System.currentTimeMillis()}.zip")
                },
                onDismissBlueprint = viewModel::dismissBlueprint,
            )
        }
    }
}

@Composable
private fun IdleContent(onPick: () -> Unit) {
    Text(
        text = "Analisis APK → blueprint Rust (T1: statistik + kandidat).",
        style = MaterialTheme.typography.bodyLarge,
        color = MaterialTheme.colorScheme.onSurface,
    )
    Spacer(Modifier.height(Spacing.md))
    TCard(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = "Yang diukur T1 (header + id-table, bukan bytecode):",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(Spacing.xs))
        Text(
            text = "• Jumlah & ukuran DEX (classes*.dex)\n" +
                "• Native lib lib/<abi>/*.so\n" +
                "• Jumlah class (class_defs)\n" +
                "• Top-5 kandidat hot-path (heuristik nama; kandidat app diprioritaskan)\n" +
                "• Top-5 portabilitas Rust 0–100 (framework/library dilabeli, skor 0)",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
    Spacer(Modifier.height(Spacing.lg))
    TButton(
        text = "Pilih APK",
        onClick = onPick,
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun LoadingContent() {
    Spacer(Modifier.height(Spacing.xl))
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
        Spacer(Modifier.height(Spacing.md))
        Text(
            text = "Menganalisis…",
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun ErrorContent(
    code: String,
    message: String,
    detailJson: String?,
    onRetry: () -> Unit,
) {
    val context = LocalContext.current
    var showDetail by remember(code, detailJson) { mutableStateOf(false) }
    var copied by remember(code, detailJson) { mutableStateOf(false) }
    val title = when (code) {
        "not_apk" -> "Bukan APK valid"
        "no_dex" -> "Tidak ada DEX"
        "unreadable" -> "Tidak bisa baca file"
        "empty_path" -> "Path kosong"
        "copy_failed" -> "Gagal menyalin berkas"
        "invalid_archive" -> "Arsip APK rusak"
        "dex_parse_error" -> "DEX tidak bisa dibaca"
        "dex_too_large" -> "DEX terlalu besar"
        "panic" -> "Analisis gagal di native"
        else -> "Analisis gagal"
    }
    TCard(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = title,
            style = MaterialTheme.typography.headlineMedium,
            color = MaterialTheme.colorScheme.error,
        )
        Spacer(Modifier.height(Spacing.xs))
        Text(
            text = message,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
        )
        if (!detailJson.isNullOrBlank()) {
            Spacer(Modifier.height(Spacing.xs))
            Text(
                text = "Kode: $code",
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
                        clipboard.setPrimaryClip(ClipData.newPlainText("tinker-rustify-error", detailJson))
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
                    text = detailJson,
                    style = TinkerMonoStyle,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
        }
        Spacer(Modifier.height(Spacing.md))
        TButton(text = "Coba lagi", onClick = onRetry, modifier = Modifier.fillMaxWidth())
    }
}

@Composable
private fun ResultContent(
    report: ApkReport,
    exportMessage: String?,
    cachedApkPath: String?,
    selectedClasses: Set<String>,
    blueprintState: BlueprintState,
    selectionNotice: String?,
    onExport: () -> Unit,
    onChangeApk: () -> Unit,
    onToggle: (String) -> Unit,
    onClearSelection: () -> Unit,
    onSelectAllApp: () -> Unit,
    onGenerate: () -> Unit,
    onSaveZip: () -> Unit,
    onDismissBlueprint: () -> Unit,
) {
    // Header laporan + aksi "Ganti APK" (rev E.1): reset laporan, pilihan,
    // blueprint, dan cache APK → kembali ke state awal layar Rustify.
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
    ) {
        TCard(modifier = Modifier.weight(1f)) {
            Text(
                text = report.fileName.ifEmpty { "APK" },
                style = TinkerMonoStyle,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(Spacing.xs))
            Text(
                text = formatBytes(report.fileSizeBytes),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        TButton(
            text = "Ganti APK",
            onClick = onChangeApk,
            variant = TButtonVariant.Ghost,
        )
    }

    Spacer(Modifier.height(Spacing.md))
    StatGrid(report)

    Spacer(Modifier.height(Spacing.lg))
    SectionLabel("Kandidat hot-path (top 5)")
    Spacer(Modifier.height(Spacing.xs))
    if (report.candidates.isEmpty()) {
        TCard(modifier = Modifier.fillMaxWidth()) {
            Text(
                text = "Tidak ada kandidat yang lolos ambang heuristik pada berkas ini.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    } else {
        report.candidates.forEach { candidate ->
            CandidateRow(
                candidate,
                selected = selectedClasses.contains(candidate.selectionKey),
                enabled = !candidate.isFramework,
                onToggle = { onToggle(candidate.selectionKey) },
            )
        }
    }

    Spacer(Modifier.height(Spacing.lg))
    SectionLabel("Portabilitas Rust (top 5, 0–100) — app dulu, framework dilabeli")
    Spacer(Modifier.height(Spacing.xs))
    if (report.portability.isEmpty()) {
        TCard(modifier = Modifier.fillMaxWidth()) {
            Text(
                text = "Tidak ada class terbaca di id-table berkas ini.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    } else {
        report.portability.forEach { entry ->
            PortabilityRow(
                entry,
                selected = selectedClasses.contains(entry.selectionKey),
                enabled = !entry.isFramework,
                onToggle = { onToggle(entry.selectionKey) },
            )
        }
    }

    Spacer(Modifier.height(Spacing.lg))
    SectionLabel("Semua kandidat app (${report.appClasses.size}) — pilih untuk blueprint")
    Spacer(Modifier.height(Spacing.xs))
    // Toolbar seleksi (rev E.1): jumlah terpilih + batalkan pilihan.
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
    ) {
        TChip(
            text = "${selectedClasses.size} dipilih",
            selected = selectedClasses.isNotEmpty(),
        )
        Spacer(Modifier.weight(1f))
        TButton(
            text = "Batalkan pilihan",
            onClick = onClearSelection,
            variant = TButtonVariant.Ghost,
            enabled = selectedClasses.isNotEmpty(),
        )
    }
    Spacer(Modifier.height(Spacing.xs))
    if (report.appClasses.isEmpty()) {
        TCard(modifier = Modifier.fillMaxWidth()) {
            Text(
                text = "Tidak ada class app non-framework terbaca di APK ini.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    } else {
        TButton(
            text = "Pilih semua (maks 50)",
            onClick = onSelectAllApp,
            variant = TButtonVariant.Ghost,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(Spacing.xs))
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 320.dp)
                .verticalScroll(rememberScrollState()),
        ) {
            report.appClasses.forEach { appClass ->
                AppClassRow(
                    appClass = appClass,
                    selected = selectedClasses.contains(appClass.selectionKey),
                    onToggle = { onToggle(appClass.selectionKey) },
                )
            }
        }
    }

    Spacer(Modifier.height(Spacing.lg))
    when (blueprintState) {
        BlueprintState.Idle -> {}
        BlueprintState.Generating -> TCard(modifier = Modifier.fillMaxWidth()) {
            Text(
                text = "Menyusun blueprint…",
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        is BlueprintState.Ready -> BlueprintReadyCard(
            summary = blueprintState.summary,
            onSaveZip = onSaveZip,
            onDismiss = onDismissBlueprint,
        )
        is BlueprintState.Error -> BlueprintErrorCard(
            code = blueprintState.code,
            message = blueprintState.message,
            detailJson = blueprintState.detailJson,
            onDismiss = onDismissBlueprint,
        )
    }

    Spacer(Modifier.height(Spacing.lg))
    Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
        TButton(
            text = "Scaffold Rust",
            onClick = onGenerate,
            enabled = canScaffold(selectedClasses.size, cachedApkPath, blueprintState),
            modifier = Modifier.weight(1f),
        )
        TButton(
            text = "Export JSON",
            onClick = onExport,
            modifier = Modifier.weight(1f),
        )
    }
    if (!selectionNotice.isNullOrEmpty()) {
        Spacer(Modifier.height(Spacing.xs))
        Text(
            text = selectionNotice,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
        )
    }
    if (cachedApkPath == null) {
        Spacer(Modifier.height(Spacing.xs))
        Text(
            text = "Salinan APK tidak ada di cache — ketuk \"Ganti APK\" lalu pilih ulang APK untuk mengaktifkan Scaffold Rust.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    if (!exportMessage.isNullOrEmpty()) {
        Spacer(Modifier.height(Spacing.sm))
        Text(
            text = exportMessage,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun StatGrid(report: ApkReport) {
    Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
        StatCell(
            modifier = Modifier.weight(1f),
            label = "Dex",
            value = formatBytes(report.dexSizeBytes),
            sub = "${report.dexCount} berkas",
        )
        StatCell(
            modifier = Modifier.weight(1f),
            label = "Native",
            value = report.nativeLibCount.toString(),
            sub = "lib .so",
        )
    }
    Spacer(Modifier.height(Spacing.sm))
    Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
        StatCell(
            modifier = Modifier.weight(1f),
            label = "Classes",
            value = report.classCount.toString(),
            sub = "class_defs",
        )
        StatCell(
            modifier = Modifier.weight(1f),
            label = "Candidates",
            value = report.candidates.size.toString(),
            sub = "hot-path",
        )
    }
}

@Composable
private fun StatCell(modifier: Modifier = Modifier, label: String, value: String, sub: String) {
    TCard(modifier = modifier) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(Spacing.xxs))
        Text(
            text = value,
            style = MaterialTheme.typography.headlineMedium,
            color = MaterialTheme.colorScheme.onBackground,
        )
        Text(
            text = sub,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun SectionLabel(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.onBackground,
    )
}

@Composable
private fun CandidateRow(
    candidate: HotCandidate,
    selected: Boolean,
    enabled: Boolean,
    onToggle: () -> Unit,
) {
    TCard(modifier = Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(
                checked = selected && enabled,
                onCheckedChange = if (enabled) {
                    { _ -> onToggle() }
                } else {
                    null
                },
                enabled = enabled,
            )
            Column(Modifier.weight(1f)) {
                Text(
                    text = candidate.displayName,
                    style = TinkerMonoStyle,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (candidate.packageName.isNotEmpty()) {
                    Spacer(Modifier.height(Spacing.xxs))
                    Text(
                        text = candidate.packageName,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (candidate.reason.isNotEmpty()) {
                    Spacer(Modifier.height(Spacing.xxs))
                    Text(
                        text = candidate.reason,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Spacer(Modifier.width(Spacing.sm))
            Column(horizontalAlignment = Alignment.End) {
                TChip(text = "${candidate.score}", selected = true)
                if (candidate.isFramework) {
                    Spacer(Modifier.height(Spacing.xxs))
                    TChip(text = "framework/library", selected = false)
                }
            }
        }
    }
    Spacer(Modifier.height(Spacing.xs))
}

@Composable
private fun PortabilityRow(
    entry: PortabilityEntry,
    selected: Boolean,
    enabled: Boolean,
    onToggle: () -> Unit,
) {
    TCard(modifier = Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(
                checked = selected && enabled,
                onCheckedChange = if (enabled) {
                    { _ -> onToggle() }
                } else {
                    null
                },
                enabled = enabled,
            )
            Column(Modifier.weight(1f)) {
                Text(
                    text = entry.displayName,
                    style = TinkerMonoStyle,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (entry.packageName.isNotEmpty()) {
                    Spacer(Modifier.height(Spacing.xxs))
                    Text(
                        text = entry.packageName,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Spacer(Modifier.height(Spacing.xxs))
                Text(
                    text = entry.note,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(Spacing.xxs))
                TChip(text = entry.badge, selected = entry.isFramework)
            }
            Spacer(Modifier.width(Spacing.sm))
            Text(
                text = "${entry.score}/100",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.secondary,
            )
        }
        Spacer(Modifier.height(Spacing.xs))
        LinearProgressIndicator(
            progress = { entry.score / 100f },
            modifier = Modifier.fillMaxWidth(),
            color = MaterialTheme.colorScheme.secondary,
            trackColor = MaterialTheme.colorScheme.surfaceVariant,
        )
    }
    Spacer(Modifier.height(Spacing.xs))
}

@Composable
private fun AppClassRow(
    appClass: com.tinker.app.domain.model.AppClassCandidate,
    selected: Boolean,
    onToggle: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked = selected, onCheckedChange = { _ -> onToggle() })
        Column(Modifier.weight(1f)) {
            Text(
                text = appClass.displayName,
                style = TinkerMonoStyle,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = "${appClass.methodCount} method · ${appClass.category}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun BlueprintReadyCard(
    summary: BlueprintSummary,
    onSaveZip: () -> Unit,
    onDismiss: () -> Unit,
) {
    TCard(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = "Blueprint siap",
            style = MaterialTheme.typography.headlineMedium,
            color = MaterialTheme.colorScheme.primary,
        )
        Spacer(Modifier.height(Spacing.xs))
        Text(
            text = "${summary.classesIncluded} class · ${summary.methodsStubbed} method di-stub " +
                "· ${summary.files.size} file (stub, bukan transpile)",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
        )
        if (summary.warnings.isNotEmpty()) {
            Spacer(Modifier.height(Spacing.xs))
            Text(
                text = "Peringatan:\n" + summary.warnings.take(5)
                    .joinToString("\n") { "• $it" } +
                    if (summary.warnings.size > 5) "\n• +${summary.warnings.size - 5} lainnya" else "",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (summary.unknownTypes.isNotEmpty()) {
            Spacer(Modifier.height(Spacing.xs))
            Text(
                text = "Tipe tidak dikenal → jobject: " +
                    summary.unknownTypes.take(5).joinToString(", "),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(Modifier.height(Spacing.sm))
        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
            TButton(
                text = "Simpan Blueprint (.zip)",
                onClick = onSaveZip,
                modifier = Modifier.weight(1f),
            )
            TButton(
                text = "Tutup",
                onClick = onDismiss,
                variant = TButtonVariant.Ghost,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun BlueprintErrorCard(
    code: String,
    message: String,
    detailJson: String?,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    var showDetail by remember(code, detailJson) { mutableStateOf(false) }
    var copied by remember(code, detailJson) { mutableStateOf(false) }
    val title = when (code) {
        "no_selection" -> "Belum ada class dipilih"
        "too_many_classes" -> "Terlalu banyak class"
        "invalid_apk" -> "APK tidak valid"
        "unknown_class" -> "Class tidak ditemukan"
        "generate_failed" -> "Generate gagal"
        "zip_too_large" -> "Blueprint terlalu besar"
        "panic" -> "Generate gagal di native"
        else -> "Generate blueprint gagal"
    }
    TCard(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = title,
            style = MaterialTheme.typography.headlineMedium,
            color = MaterialTheme.colorScheme.error,
        )
        Spacer(Modifier.height(Spacing.xs))
        Text(
            text = message,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
        )
        if (!detailJson.isNullOrBlank()) {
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
                        clipboard.setPrimaryClip(ClipData.newPlainText("tinker-blueprint-error", detailJson))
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
                    text = detailJson,
                    style = TinkerMonoStyle,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
        }
        Spacer(Modifier.height(Spacing.md))
        TButton(text = "Tutup", onClick = onDismiss, modifier = Modifier.fillMaxWidth())
    }
}

private fun formatBytes(bytes: Long): String = when {
    bytes >= 1_048_576L -> String.format(Locale.US, "%.1f MB", bytes / 1_048_576.0)
    bytes >= 1_024L -> String.format(Locale.US, "%.0f KB", bytes / 1_024.0)
    else -> "$bytes B"
}
