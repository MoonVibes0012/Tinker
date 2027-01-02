package com.tinker.app.feature.submodule

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.tinker.app.R
import com.tinker.app.core.ui.primitives.TButton
import com.tinker.app.core.ui.primitives.TButtonVariant
import com.tinker.app.core.ui.primitives.TCard
import com.tinker.app.core.ui.primitives.TChip
import com.tinker.app.core.ui.theme.Spacing
import com.tinker.app.core.ui.theme.TinkerMonoStyle
import com.tinker.app.data.apk.ApkPicker
import com.tinker.app.data.submodule.AbiScan
import com.tinker.app.data.submodule.ModuleInfo
import java.util.Locale

/**
 * Submodul Rust (rev F): pilih APK target → pilih modul Rust prebuilt (`opt`,
 * arm64-v8a) → sisipkan `.so` + metadata ke salinan APK di cache → re-sign
 * dengan kunci personal Tinker (v1 + v2) → simpan APK hasil via SAF.
 *
 * Batas jujur fitur ini ditampilkan di kartu peringatan (lihat juga README
 * §Submodul Rust): re-sign mengubah signature (app asli harus di-uninstall,
 * data hilang, tidak bisa update dari Play, signature check bisa menolak);
 * modul hanya aktif bila app target memuat `tinker_opt` lewat JNI; hanya
 * arm64-v8a; `opt` = Optimization helper, bukan klaim speedup.
 */
@Composable
fun SubmoduleScreen(
    onBack: () -> Unit,
    viewModel: SubmoduleViewModel = viewModel(
        factory = SubmoduleViewModel.factory(LocalContext.current.applicationContext),
    ),
) {
    val context = LocalContext.current
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val apkState by viewModel.apkState.collectAsStateWithLifecycle()
    val modules by viewModel.modules.collectAsStateWithLifecycle()
    val selectedModuleId by viewModel.selectedModuleId.collectAsStateWithLifecycle()

    val pickApkLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) viewModel.onApkPicked(uri.toString())
    }
    val saveApkLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument(ApkPicker.MIME_APK),
    ) { uri ->
        if (uri != null) viewModel.saveResult(uri.toString())
    }

    val busy = state is SubmoduleUiState.Inserting
    // Back (sistem / tombol header): Done/Failed → reset ke Idle; Idle → Home;
    // Inserting → ditahan supaya kerja native + signing tidak terputus.
    val onBackAction: () -> Unit = {
        when (state) {
            is SubmoduleUiState.Done, is SubmoduleUiState.Failed -> viewModel.reset()
            SubmoduleUiState.Inserting -> Unit
            SubmoduleUiState.Idle -> onBack()
        }
    }
    // enabled hanya saat Done/Failed/Inserting; Idle diteruskan ke BackHandler
    // MainActivity → kembali ke Home.
    BackHandler(enabled = state !is SubmoduleUiState.Idle) { onBackAction() }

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
            IconButton(onClick = onBackAction) {
                Icon(
                    painter = painterResource(R.drawable.ic_arrow_back),
                    contentDescription = "Back",
                    tint = MaterialTheme.colorScheme.onBackground,
                )
            }
            Spacer(Modifier.width(Spacing.xxs))
            Text(
                text = "Submodul Rust",
                style = MaterialTheme.typography.headlineLarge,
                color = MaterialTheme.colorScheme.onBackground,
            )
            Spacer(Modifier.weight(1f))
            TChip(text = "arm64-v8a", selected = true)
        }

        Spacer(Modifier.height(Spacing.md))

        ApkTargetCard(
            apkState = apkState,
            enabled = !busy,
            onPick = { pickApkLauncher.launch(arrayOf(ApkPicker.MIME_APK)) },
        )

        Spacer(Modifier.height(Spacing.md))

        ModuleCard(
            modules = modules,
            selectedModuleId = selectedModuleId,
            enabled = state is SubmoduleUiState.Idle,
            onSelect = { id -> viewModel.selectModule(id) },
        )

        Spacer(Modifier.height(Spacing.md))

        ReSignWarningCard()

        Spacer(Modifier.height(Spacing.lg))

        when (val current = state) {
            SubmoduleUiState.Idle -> IdleAction(
                apkState = apkState,
                selectedModuleId = selectedModuleId,
                modules = modules,
                canInsert = canInsert(apkState, selectedModuleId, modules, current),
                onInsert = viewModel::insert,
            )

            SubmoduleUiState.Inserting -> InsertingContent()

            is SubmoduleUiState.Done -> ResultCard(
                state = current,
                onSave = { saveApkLauncher.launch(viewModel.suggestedSaveName()) },
                onReset = { viewModel.reset() },
            )

            is SubmoduleUiState.Failed -> ErrorCard(
                code = current.code,
                message = current.message,
                detailJson = current.detailJson,
                onReset = { viewModel.reset() },
                context = context,
            )
        }
    }
}

// ── Kartu APK target ─────────────────────────────────────────────────────────

@Composable
private fun ApkTargetCard(
    apkState: TargetApkState,
    enabled: Boolean,
    onPick: () -> Unit,
) {
    TCard(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = "APK TARGET",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(Spacing.xs))
        when (apkState) {
            TargetApkState.None -> Text(
                text = "Belum ada APK dipilih.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            TargetApkState.Copying -> Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(
                    modifier = Modifier.size(16.dp),
                    strokeWidth = 2.dp,
                    color = MaterialTheme.colorScheme.primary,
                )
                Spacer(Modifier.width(Spacing.xs))
                Text(
                    text = "Menyalin APK ke cache…",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            is TargetApkState.CopyFailed -> Text(
                text = "Gagal menyalin APK: ${apkState.message}",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error,
            )

            is TargetApkState.Ready -> {
                Text(
                    text = apkState.apk.displayName,
                    style = TinkerMonoStyle,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(Spacing.xxs))
                Text(
                    text = "${formatBytes(apkState.apk.sizeBytes)} · ${apkState.apk.sizeBytes} byte",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(Spacing.xs))
                when (val scan = apkState.scan) {
                    is AbiScan.Ok -> {
                        Text(
                            text = "ABI terdeteksi: ${if (scan.abis.isEmpty()) "tidak ada native lib" else scan.abis.joinToString(", ")}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Spacer(Modifier.height(Spacing.xxs))
                        Text(
                            text = scan.summary,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (scan.supported) {
                                MaterialTheme.colorScheme.secondary
                            } else {
                                MaterialTheme.colorScheme.error
                            },
                        )
                    }

                    is AbiScan.Invalid -> Text(
                        text = "ZIP APK tidak bisa dibaca: ${scan.detail}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        }
        Spacer(Modifier.height(Spacing.sm))
        TButton(
            text = "Pilih APK",
            onClick = onPick,
            enabled = enabled && apkState != TargetApkState.Copying,
            variant = TButtonVariant.Ghost,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

// ── Kartu Modul ──────────────────────────────────────────────────────────────

@Composable
private fun ModuleCard(
    modules: List<ModuleInfo>,
    selectedModuleId: String?,
    enabled: Boolean,
    onSelect: (String) -> Unit,
) {
    TCard(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = "MODUL RUST",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(Spacing.xs))
        if (modules.isEmpty()) {
            Text(
                text = "Tidak ada modul Rust prebuilt di aplikasi (assets/modules kosong).",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else for (module in modules) {
            val selected = module.id == selectedModuleId
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(Spacing.sm))
                    .clickable(enabled = enabled) { onSelect(module.id) }
                    .padding(vertical = Spacing.xs),
                verticalAlignment = Alignment.Top,
            ) {
                RadioButton(
                    selected = selected,
                    onClick = { onSelect(module.id) },
                    enabled = enabled,
                    colors = RadioButtonDefaults.colors(
                        selectedColor = MaterialTheme.colorScheme.primary,
                        unselectedColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    ),
                )
                Spacer(Modifier.width(Spacing.xxs))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = module.name,
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Spacer(Modifier.height(Spacing.xxs))
                    Text(
                        text = "id: ${module.id} · v${module.version} · ${module.abi} · ${formatBytes(module.sizeBytes)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (module.exports.isNotEmpty()) {
                        Spacer(Modifier.height(Spacing.xxs))
                        Text(
                            text = "Exports: ${module.exportsSummary}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (module.sha256.isNotEmpty()) {
                        Spacer(Modifier.height(Spacing.xxs))
                        Text(
                            text = "sha256: ${module.sha256.take(16)}…",
                            style = TinkerMonoStyle,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

// ── Kartu peringatan jujur (accent-soft tint) ───────────────────────────────

@Composable
private fun ReSignWarningCard() {
    TCard(
        modifier = Modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.primaryContainer,
        borderColor = MaterialTheme.colorScheme.tertiary,
    ) {
        Text(
            text = "Baca dulu — batas & risiko",
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Spacer(Modifier.height(Spacing.xs))
        Text(
            text = "• Re-sign mengubah signature APK. App asli harus di-uninstall dulu " +
                "(data app asli hilang), tidak bisa update dari Play, dan app dengan " +
                "signature check bisa menolak APK hasil re-sign.\n" +
                "• Modul hanya aktif jika app target memanggil System.loadLibrary(\"tinker_opt\") " +
                "atau punya kode JNI yang memuatnya. APK arbitrary tetap mendapat .so, " +
                "tapi inert jika tidak di-load.\n" +
                "• Rev F hanya arm64-v8a. APK yang punya native lib tetapi tanpa lib/arm64-v8a " +
                "ditolak (abi_unsupported); APK tanpa native lib tetap boleh (arm64-v8a ditambahkan).\n" +
                "• Modul opt = Optimization helper (version, ping, checksum/fast-compare) — " +
                "bukan klaim speedup.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}

// ── Aksi Idle / Inserting ────────────────────────────────────────────────────

@Composable
private fun IdleAction(
    apkState: TargetApkState,
    selectedModuleId: String?,
    modules: List<ModuleInfo>,
    canInsert: Boolean,
    onInsert: () -> Unit,
) {
    TButton(
        text = "Sisipkan Modul",
        onClick = onInsert,
        enabled = canInsert,
        modifier = Modifier.fillMaxWidth(),
    )
    val hint = when {
        apkState is TargetApkState.None || apkState is TargetApkState.CopyFailed ->
            "Pilih APK target dulu."
        apkState is TargetApkState.Copying -> "Menunggu APK selesai disalin…"
        apkState is TargetApkState.Ready && !apkState.insertable ->
            if (apkState.scan is AbiScan.Invalid) {
                "Berkas bukan ZIP/APK yang bisa dibaca."
            } else {
                "ABI APK tidak didukung — Rev F butuh arm64-v8a."
            }
        selectedModuleId == null || modules.none { it.id == selectedModuleId } ->
            "Pilih modul Rust dulu."
        else -> null
    }
    if (hint != null) {
        Spacer(Modifier.height(Spacing.xs))
        Text(
            text = hint,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun InsertingContent() {
    Spacer(Modifier.height(Spacing.xs))
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
        Spacer(Modifier.height(Spacing.md))
        Text(
            text = "Menyisipkan…",
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(Spacing.xxs))
        Text(
            text = "Modul .so → re-sign v1 + v2 → verifikasi",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

// ── Kartu hasil ──────────────────────────────────────────────────────────────

@Composable
private fun ResultCard(
    state: SubmoduleUiState.Done,
    onSave: () -> Unit,
    onReset: () -> Unit,
) {
    val result = state.result
    TCard(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = "APK hasil siap disimpan",
            style = MaterialTheme.typography.headlineMedium,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Spacer(Modifier.height(Spacing.xs))
        ResultRow("APK", result.sourceName)
        ResultRow("Modul", "${result.moduleName} (${result.moduleId}) v${result.moduleVersion}")
        ResultRow("ABI", result.abi)
        ResultRow(
            "Ukuran",
            "${formatBytes(result.inputBytes)} → ${formatBytes(result.outputBytes)} " +
                "(${result.inputBytes} → ${result.outputBytes} byte)",
        )
        ResultRow("Signing key", result.signingKeyLabel)
        ResultRow(
            "Skema",
            if (result.verifiedV1 && result.verifiedV2) "v1 + v2 terverifikasi (minSdk 26)" else "v1/v2",
        )
        if (result.warnings.isNotEmpty()) {
            Spacer(Modifier.height(Spacing.xs))
            Text(
                text = "Peringatan:",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.tertiary,
            )
            for (warning in result.warnings) {
                Text(
                    text = "• ${warningLabel(warning)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
        }
        Spacer(Modifier.height(Spacing.md))
        val saving = state.save is SaveState.Saving
        TButton(
            text = if (saving) "Menyimpan…" else "Simpan APK (.apk)",
            onClick = onSave,
            enabled = canSave(state),
            modifier = Modifier.fillMaxWidth(),
        )
        when (val save = state.save) {
            SaveState.Saved -> {
                Spacer(Modifier.height(Spacing.xs))
                Text(
                    text = "APK tersimpan. Salinan cache sudah dihapus.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.secondary,
                )
            }

            is SaveState.Failed -> {
                Spacer(Modifier.height(Spacing.xs))
                Text(
                    text = "Gagal menyimpan: ${save.message}. Salinan cache sudah dihapus — ulangi dari Ganti APK.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }

            else -> Unit
        }
        Spacer(Modifier.height(Spacing.sm))
        TButton(
            text = "Ganti APK",
            onClick = onReset,
            enabled = !saving,
            variant = TButtonVariant.Ghost,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun ResultRow(label: String, value: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = Spacing.xxs),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(96.dp),
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f),
        )
    }
}

private fun warningLabel(code: String): String = when (code) {
    "replaced_existing" -> "replaced_existing — entri yang sama sudah ada di APK dan diganti dengan aman."
    "replaced_existing_so" -> "replaced_existing — libtinker_opt.so lama diganti."
    else -> code
}

// ── Kartu error (Lihat/Salin detail) ─────────────────────────────────────────

@Composable
private fun ErrorCard(
    code: String,
    message: String,
    detailJson: String?,
    onReset: () -> Unit,
    context: Context,
) {
    var showDetail by remember(code, detailJson) { mutableStateOf(false) }
    var copied by remember(code, detailJson) { mutableStateOf(false) }
    val title = when (code) {
        "not_apk" -> "Bukan APK valid"
        "invalid_archive" -> "Arsip APK rusak"
        "abi_unsupported" -> "ABI tidak didukung"
        "module_missing" -> "Modul tidak lengkap"
        "zip_write_failed" -> "Gagal menulis APK"
        "io_error" -> "Masalah berkas"
        "sign_failed" -> "Re-sign gagal"
        "panic" -> "Gagal di native"
        else -> "Sisip modul gagal"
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
        Spacer(Modifier.height(Spacing.xs))
        Text(
            text = "Kode: $code",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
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
                        clipboard.setPrimaryClip(ClipData.newPlainText("tinker-submodule-error", detailJson))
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
        TButton(text = "Ganti APK", onClick = onReset, modifier = Modifier.fillMaxWidth())
    }
}

private fun formatBytes(bytes: Long): String = when {
    bytes >= 1_048_576L -> String.format(Locale.US, "%.1f MB", bytes / 1_048_576.0)
    bytes >= 1_024L -> String.format(Locale.US, "%.0f KB", bytes / 1_024.0)
    else -> "$bytes B"
}
