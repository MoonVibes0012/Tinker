@file:OptIn(ExperimentalLayoutApi::class)

package com.tinker.app.feature.modmenu

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.tinker.app.R
import com.tinker.app.core.ui.primitives.TButton
import com.tinker.app.core.ui.primitives.TButtonVariant
import com.tinker.app.core.ui.primitives.TCard
import com.tinker.app.core.ui.primitives.TChip
import com.tinker.app.core.ui.theme.Spacing
import com.tinker.app.data.apk.ApkPicker
import com.tinker.app.data.inject.InjectMode
import com.tinker.app.modbridge.ModToggle
import com.tinker.app.modbridge.ModToggleType
import com.tinker.app.modbridge.ModValue
import com.tinker.app.modbridge.ModbridgeSchema
import java.io.File
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Mod Menu (Rev G) — overlay debug untuk app MILIK SENDIRI yang sudah
 * mengintegrasikan Modbridge SDK (ContentProvider + permission signature).
 * Bukan untuk app pihak ketiga; tanpa bypass IAP/DRM; 100% offline.
 */
@Composable
fun ModMenuScreen(
    onBack: () -> Unit,
    viewModel: ModMenuViewModel = viewModel(
        factory = ModMenuViewModelFactory.create(LocalContext.current.applicationContext),
    ),
) {
    val context = LocalContext.current
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    var showStopDialog by remember { mutableStateOf(false) }

    val pickApkLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) viewModel.onApkPicked(uri.toString())
    }
    val notifLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        viewModel.onNotificationPermissionResult(granted)
    }
    // Rev G.1: "Simpan APK (.apk)" via SAF (CreateDocument) — salin APK hasil suntik.
    var pendingSavePath by remember { mutableStateOf<String?>(null) }
    val saveApkLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument(ApkPicker.MIME_APK),
    ) { uri ->
        val path = pendingSavePath
        pendingSavePath = null
        if (uri != null && path != null) {
            val ok = copyApkToUri(context, path, uri)
            toast(context, if (ok) "APK hasil suntik tersimpan" else "Gagal menyimpan APK")
        }
    }

    // Segarkan flag izin saat kembali dari Settings / dialog izin.
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) viewModel.onResume()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // Efek satu kali: izin, buka app target, installer APK, clipboard.
    LaunchedEffect(Unit) {
        viewModel.effects.collect { effect ->
            when (effect) {
                ModMenuEffect.OpenOverlaySettings -> {
                    val intent = Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:${context.packageName}"),
                    )
                    runCatching { context.startActivity(intent) }
                        .onFailure { toast(context, "Tidak bisa membuka pengaturan izin overlay") }
                }

                ModMenuEffect.RequestNotifications -> {
                    if (Build.VERSION.SDK_INT >= 33) {
                        notifLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
                    } else {
                        viewModel.onNotificationPermissionResult(true)
                    }
                }

                is ModMenuEffect.LaunchTarget -> {
                    val launch = context.packageManager.getLaunchIntentForPackage(effect.packageName)
                    if (launch != null) {
                        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        runCatching { context.startActivity(launch) }
                            .onFailure { toast(context, "Tidak bisa membuka ${effect.packageName}") }
                    } else {
                        toast(context, "App target tidak punya launcher intent")
                    }
                }

                is ModMenuEffect.InstallApk -> openInstaller(context, effect.apkPath)

                is ModMenuEffect.CopyText -> {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("Tinker Modbridge SDK", effect.text))
                    toast(context, "SDK Modbridge disalin ke clipboard")
                }

                is ModMenuEffect.Message -> toast(context, effect.text)
            }
        }
    }

    val onBackAction: () -> Unit = {
        when (state.phase) {
            is ModMenuPhase.OverlayRunning -> showStopDialog = true
            is ModMenuPhase.Picked, is ModMenuPhase.Error -> {
                viewModel.reset()
                onBack()
            }
            ModMenuPhase.Idle -> onBack()
        }
    }
    BackHandler(enabled = state.phase !is ModMenuPhase.Idle) { onBackAction() }

    if (showStopDialog) {
        AlertDialog(
            onDismissRequest = { showStopDialog = false },
            title = { Text("Hentikan overlay?", style = MaterialTheme.typography.headlineMedium) },
            text = {
                Text(
                    "Overlay Mod Menu akan dihentikan dan layar kembali ke awal.",
                    style = MaterialTheme.typography.bodyMedium,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    showStopDialog = false
                    viewModel.stopOverlay()
                }) { Text("Hentikan", color = MaterialTheme.colorScheme.primary) }
            },
            dismissButton = {
                TextButton(onClick = { showStopDialog = false }) { Text("Batal") }
            },
            containerColor = MaterialTheme.colorScheme.surface,
        )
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
            IconButton(onClick = onBackAction) {
                Icon(
                    painter = painterResource(R.drawable.ic_arrow_back),
                    contentDescription = "Back",
                    tint = MaterialTheme.colorScheme.onBackground,
                )
            }
            Spacer(Modifier.width(Spacing.xxs))
            Text(
                text = "Mod Menu",
                style = MaterialTheme.typography.headlineLarge,
                color = MaterialTheme.colorScheme.onBackground,
            )
            Spacer(Modifier.weight(1f))
            TChip(text = "arm64-v8a", selected = true)
        }

        Spacer(Modifier.height(Spacing.sm))

        state.notice?.let { notice ->
            NoticeCard(notice)
            Spacer(Modifier.height(Spacing.sm))
        }

        TargetCard(
            state = state,
            onSelectTab = viewModel::selectTab,
            onInstalledSelected = viewModel::onInstalledSelected,
            onRefreshInstalled = viewModel::refreshInstalled,
            onPickApk = { pickApkLauncher.launch(arrayOf(ApkPicker.MIME_APK)) },
            onCopySdk = viewModel::copySdk,
            onInstall = viewModel::requestInstall,
            onOpenInject = viewModel::openInjectDialog,
        )

        when (val phase = state.phase) {
            ModMenuPhase.Idle -> {
                Spacer(Modifier.height(Spacing.md))
                TCard(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = "Pilih target di atas untuk memindai schema Modbridge.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            is ModMenuPhase.Error -> {
                Spacer(Modifier.height(Spacing.md))
                TCard(modifier = Modifier.fillMaxWidth(), borderColor = MaterialTheme.colorScheme.error) {
                    Text(
                        text = "GAGAL",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.error,
                    )
                    Spacer(Modifier.height(Spacing.xxs))
                    Text(
                        text = phase.message,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Spacer(Modifier.height(Spacing.sm))
                    TButton(text = "Kembali", onClick = viewModel::dismissError, variant = TButtonVariant.Ghost)
                }
            }

            is ModMenuPhase.Picked -> {
                // Rev G.1: alur Suntik SDK (paksa) — dialog mode / editor rules / hasil.
                when (val inj = state.inject) {
                    InjectUiState.Closed -> Unit
                    InjectUiState.ChooseMode -> {
                        Spacer(Modifier.height(Spacing.md))
                        InjectModeDialog(
                            lspatchSupported = state.lspatchSupported,
                            gateText = state.lspatchGateText,
                            onChoose = viewModel::chooseInjectMode,
                            onDismiss = viewModel::closeInject,
                            stubAvailable = state.stubModeAvailable,
                            stubGateText = state.stubModeGateText,
                            modeNotice = state.modeNotice,
                            dexPatchSupported = state.dexPatchSupported,
                            dexPatchExperimental = state.dexPatchExperimental,
                            dexPatchGateText = state.dexPatchGateText,
                        )
                    }

                    is InjectUiState.EditRules -> {
                        Spacer(Modifier.height(Spacing.md))
                        RulesEditorCard(
                            state = state,
                            onAddRule = viewModel::addHookRule,
                            onRemoveRule = viewModel::removeHookRule,
                            onApplyPreset = viewModel::applySelfDemoPreset,
                            onClear = viewModel::clearHookRules,
                            onStart = viewModel::startRulesInject,
                            onBack = viewModel::backToModeChoice,
                        )
                    }

                    is InjectUiState.Running -> {
                        Spacer(Modifier.height(Spacing.md))
                        InjectRunningCard(inj.mode)
                    }

                    is InjectUiState.InjectedReady -> {
                        Spacer(Modifier.height(Spacing.md))
                        InjectReadyCard(
                            ready = inj,
                            onSaveApk = {
                                pendingSavePath = inj.signedPath
                                val suggested = "${inj.summary.packageName}-${inj.mode.wire}-tinker.apk"
                                runCatching { saveApkLauncher.launch(suggested) }
                                    .onFailure {
                                        pendingSavePath = null
                                        toast(context, "Tidak bisa membuka dialog simpan")
                                    }
                            },
                            onInstallApk = { openInstaller(context, inj.signedPath) },
                            onClose = viewModel::closeInject,
                        )
                    }

                    is InjectUiState.Failed -> {
                        Spacer(Modifier.height(Spacing.md))
                        InjectErrorCard(
                            failed = inj,
                            onRetry = viewModel::retryInject,
                            onBackToRules = if (inj.mode == InjectMode.LSPATCH || inj.mode == InjectMode.DEX_PATCH) viewModel::backToRulesEditor else null,
                            onClose = viewModel::closeInject,
                        )
                    }
                }
                val schema = phase.target.schema
                if (schema != null) {
                    Spacer(Modifier.height(Spacing.md))
                    ModeCard(
                        state = state,
                        schema = schema,
                        onSelectMode = viewModel::selectMode,
                        onSelectPreset = viewModel::selectPreset,
                        onDeletePreset = viewModel::deletePreset,
                        onSelectTemplate = viewModel::selectTemplate,
                        onSetCustomValue = viewModel::setCustomValue,
                        onSavePreset = viewModel::savePreset,
                    )
                }
                Spacer(Modifier.height(Spacing.md))
                WarningCard()
                Spacer(Modifier.height(Spacing.md))
                TButton(
                    text = if (state.starting) "Memulai…" else "Mulai Overlay",
                    onClick = viewModel::startOverlay,
                    enabled = state.canStartOverlay,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            is ModMenuPhase.OverlayRunning -> {
                Spacer(Modifier.height(Spacing.md))
                RunningCard(
                    target = phase.target,
                    values = state.computedValues,
                    onStop = { showStopDialog = true },
                )
                Spacer(Modifier.height(Spacing.md))
                WarningCard()
            }
        }

        Spacer(Modifier.height(Spacing.lg))
        Text(
            text = "Modbridge = ContentProvider + permission signature Tinker. " +
                "Overlay hanya mengirim nilai baru; app target yang mengamati perubahan.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

// ── Kartu target ─────────────────────────────────────────────────────────────

@Composable
private fun TargetCard(
    state: ModMenuUiState,
    onSelectTab: (ModTargetTab) -> Unit,
    onInstalledSelected: (String) -> Unit,
    onRefreshInstalled: () -> Unit,
    onPickApk: () -> Unit,
    onCopySdk: () -> Unit,
    onInstall: () -> Unit,
    onOpenInject: () -> Unit,
) {
    TCard(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = "TARGET",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(Spacing.xs))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(Spacing.xs),
            verticalArrangement = Arrangement.spacedBy(Spacing.xxs),
        ) {
            ModTargetTab.entries.forEach { tab ->
                TChip(
                    text = tab.label,
                    selected = state.tab == tab,
                    modifier = Modifier.clickable { onSelectTab(tab) },
                )
            }
        }
        Spacer(Modifier.height(Spacing.sm))

        if (state.tab == ModTargetTab.INSTALLED) {
            if (state.installed.isEmpty() && state.installedLoading) {
                Text(
                    text = "Memuat app terpasang…",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else if (state.installed.isEmpty()) {
                Text(
                    text = "Tidak ada app launcher yang terbaca.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                val selectedPkg = state.target?.takeIf { state.tab == ModTargetTab.INSTALLED }?.packageName
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 232.dp),
                    verticalArrangement = Arrangement.spacedBy(Spacing.xxs),
                ) {
                    items(items = state.installed, key = { it.packageName }) { app ->
                        InstalledRow(
                            app = app,
                            selected = app.packageName == selectedPkg,
                            onClick = { onInstalledSelected(app.packageName) },
                        )
                    }
                }
            }
            Spacer(Modifier.height(Spacing.xs))
            TextButton(onClick = onRefreshInstalled) {
                Text("Muat ulang daftar", style = MaterialTheme.typography.labelMedium)
            }
        } else {
            TButton(
                text = if (state.pickingApk) "Memindai APK…" else "Pilih APK",
                onClick = onPickApk,
                enabled = !state.pickingApk,
                variant = TButtonVariant.Ghost,
                modifier = Modifier.fillMaxWidth(),
            )
        }

        val target = state.target
        if (target != null) {
            Spacer(Modifier.height(Spacing.sm))
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(MaterialTheme.colorScheme.background)
                    .padding(Spacing.sm),
            ) {
                Column {
                    Text(
                        text = target.label,
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = "${target.packageName} · ${target.versionName.ifBlank { "—" }} (${target.versionCode})",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(Spacing.xs))
                    BridgeStatus(target = target)
                    val sig = target.signatureMatches
                    if (sig != null) {
                        Spacer(Modifier.height(Spacing.xxs))
                        StatusRow(
                            text = if (sig) "Signature cocok dengan Tinker" else "APK ditandatangani kunci lain — apply bisa ditolak",
                            textStyle = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Medium),
                            textColor = if (sig) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.error,
                            chipText = if (sig) ModMenuChips.SIGNATURE_MATCH else ModMenuChips.SIGNATURE_MISMATCH,
                            chipSelected = sig,
                        )
                    }
                    if (target.bridgeStatus == ModBridgeStatus.NOT_INTEGRATED) {
                        target.schemaError?.let { err ->
                            Spacer(Modifier.height(Spacing.xxs))
                            Text(
                                text = "Schema error: $err",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                    }
                    if (target.hasSplitApks && state.showsInjectAction) {
                        Spacer(Modifier.height(Spacing.xxs))
                        Text(
                            text = "App bundle multi-APK: hanya base.apk yang disuntik — split APK lain tidak ikut.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.tertiary,
                        )
                    }
                    val noSdk = target.bridgeStatus == ModBridgeStatus.NOT_INTEGRATED ||
                        target.bridgeStatus == ModBridgeStatus.APK_NO_SCHEMA
                    if (noSdk) {
                        // Rev G.1: tombol utama "Suntik SDK (paksa)" + sekunder kecil "Salin SDK (manual)".
                        val running = state.inject is InjectUiState.Running
                        if (state.canOpenInjectDialog || running) {
                            Spacer(Modifier.height(Spacing.sm))
                            TButton(
                                text = if (running) "Menyuntik SDK…" else "Suntik SDK (paksa)",
                                onClick = onOpenInject,
                                enabled = !running && state.canOpenInjectDialog,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        Spacer(Modifier.height(Spacing.xxs))
                        TextButton(onClick = onCopySdk) {
                            Text(
                                text = "Salin SDK (manual)",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    if (!noSdk && state.isSelfTarget) {
                        // Rev G.1/G.2 self-demo: Tinker sendiri sudah punya Modbridge SDK asli →
                        // Mode B (LSPatch, API 28+) atau Mode C (Dex Patch, API 26–27) mengganti
                        // provider + schema dengan versi suntikan.
                        Spacer(Modifier.height(Spacing.xs))
                        Text(
                            text = "Self-demo: suntik ulang Tinker ini dengan Mode B (LSPatch, API 28+) atau Mode C (Dex Patch, Android 8–8.1). Provider Modbridge asli diganti provider suntikan; toggle rule berefek nyata setelah install ulang.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        val selfRunning = state.inject is InjectUiState.Running
                        if (state.canOpenInjectDialog || selfRunning) {
                            Spacer(Modifier.height(Spacing.sm))
                            TButton(
                                text = if (selfRunning) "Menyuntik SDK…" else "Suntik SDK (paksa)",
                                onClick = onOpenInject,
                                enabled = !selfRunning && state.canOpenInjectDialog,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                    if (target.bridgeStatus == ModBridgeStatus.PREVIEW_ONLY) {
                        Spacer(Modifier.height(Spacing.xs))
                        TButton(text = "Install dulu", onClick = onInstall, variant = TButtonVariant.Ghost)
                    }
                }
            }
        }
    }
}

@Composable
private fun InstalledRow(app: InstalledApp, selected: Boolean, onClick: () -> Unit) {
    val shape = RoundedCornerShape(12.dp)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(
                if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.background,
            )
            .border(
                1.dp,
                if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
                shape,
            )
            .clickable(onClick = onClick)
            .padding(horizontal = Spacing.sm, vertical = Spacing.xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = app.label,
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = "${app.packageName} · ${app.versionName.ifBlank { "—" }}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (app.packageName == "com.tinker.app") {
            Spacer(Modifier.width(Spacing.xs))
            TChip(text = ModMenuChips.DEMO, selected = selected)
        }
    }
}

/**
 * Baris status bridge di kartu Target (Rev G.1). Semua chip lewat [StatusRow]:
 * teks `weight(1f)`, chip 1 baris utuh; ruang sempit → chip turun ke baris
 * baru di bawah teks (fix "App/ly/ters/edi/a").
 */
@Composable
private fun BridgeStatus(target: ModTarget) {
    when (target.bridgeStatus) {
        ModBridgeStatus.DETECTED -> {
            val n = target.schema?.toggles?.size ?: 0
            StatusRow(
                text = "Modbridge terdeteksi — $n toggle",
                textStyle = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                textColor = MaterialTheme.colorScheme.secondary,
                chipText = ModMenuChips.detectedChip(target.schema),
            )
        }

        ModBridgeStatus.NOT_INTEGRATED -> Text(
            text = "App belum pakai Modbridge SDK",
            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        ModBridgeStatus.PREVIEW_ONLY -> StatusRow(
            text = "Preview: ${target.schema?.toggles?.size ?: 0} toggle (schema only — install dulu untuk apply)",
            textStyle = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
            textColor = MaterialTheme.colorScheme.onSurface,
            chipText = ModMenuChips.PREVIEW_ONLY,
            chipSelected = false,
        )

        ModBridgeStatus.APK_NO_SCHEMA -> Text(
            text = "APK belum punya Modbridge SDK",
            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

// ── Kartu mode ───────────────────────────────────────────────────────────────

@Composable
private fun ModeCard(
    state: ModMenuUiState,
    schema: ModbridgeSchema,
    onSelectMode: (ModMode) -> Unit,
    onSelectPreset: (String?) -> Unit,
    onDeletePreset: (String) -> Unit,
    onSelectTemplate: (String) -> Unit,
    onSetCustomValue: (String, ModValue) -> Unit,
    onSavePreset: (String) -> Unit,
) {
    TCard(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = "MODE",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(Spacing.xs))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(Spacing.xs),
            verticalArrangement = Arrangement.spacedBy(Spacing.xxs),
        ) {
            ModMode.entries.forEach { mode ->
                TChip(
                    text = mode.label,
                    selected = state.mode == mode,
                    modifier = Modifier.clickable { onSelectMode(mode) },
                )
            }
        }
        Spacer(Modifier.height(Spacing.sm))

        when (state.mode) {
            ModMode.AUTO -> {
                Text(
                    text = "Nilai default dari schema target:",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(Spacing.xs))
                ValueSummary(schema, state.computedValues)
            }

            ModMode.PRESET -> {
                if (state.presets.isEmpty()) {
                    Text(
                        text = "Belum ada preset — buat di mode Custom",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(Spacing.xs))
                    TButton(
                        text = "Buat preset baru",
                        onClick = { onSelectMode(ModMode.CUSTOM) },
                        variant = TButtonVariant.Ghost,
                    )
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                        state.presets.forEach { preset ->
                            PresetRow(
                                preset = preset,
                                selected = preset.name == state.selectedPresetName,
                                onClick = { onSelectPreset(preset.name) },
                                onDelete = { onDeletePreset(preset.name) },
                            )
                        }
                    }
                    state.activePreset?.let { preset ->
                        Spacer(Modifier.height(Spacing.sm))
                        Text(
                            text = "Nilai preset '${preset.name}':",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.height(Spacing.xxs))
                        ValueSummary(schema, state.computedValues)
                    }
                }
            }

            ModMode.CUSTOM -> {
                Text(
                    text = "TEMPLATE",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(Spacing.xs))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(Spacing.xs),
                    verticalArrangement = Arrangement.spacedBy(Spacing.xxs),
                ) {
                    state.templates.forEach { template ->
                        TChip(
                            text = template.name,
                            selected = state.selectedTemplateName == template.name,
                            modifier = Modifier.clickable { onSelectTemplate(template.name) },
                        )
                    }
                }
                state.templateNote?.let { note ->
                    Spacer(Modifier.height(Spacing.xs))
                    Text(
                        text = note,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.tertiary,
                    )
                }
                Spacer(Modifier.height(Spacing.sm))
                Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                    schema.toggles.forEach { toggle ->
                        val current = state.computedValues[toggle.id] ?: toggle.defaultValue
                        ToggleEditor(toggle = toggle, value = current, onChange = { onSetCustomValue(toggle.id, it) })
                    }
                }
                Spacer(Modifier.height(Spacing.sm))
                SavePresetRow(onSave = onSavePreset)
            }
        }
    }
}

@Composable
private fun PresetRow(
    preset: ModPreset,
    selected: Boolean,
    onClick: () -> Unit,
    onDelete: () -> Unit,
) {
    val shape = RoundedCornerShape(12.dp)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.background)
            .border(1.dp, if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline, shape)
            .clickable(onClick = onClick)
            .padding(horizontal = Spacing.sm, vertical = Spacing.xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = preset.name,
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = "${preset.toggles.size} toggle",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        TextButton(onClick = onDelete) {
            Text("Hapus", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.error)
        }
    }
}

@Composable
private fun SavePresetRow(onSave: (String) -> Unit) {
    var dialogOpen by remember { mutableStateOf(false) }
    var name by remember { mutableStateOf("") }
    TButton(
        text = "Simpan sebagai preset",
        onClick = { dialogOpen = true },
        variant = TButtonVariant.Ghost,
        modifier = Modifier.fillMaxWidth(),
    )
    if (dialogOpen) {
        AlertDialog(
            onDismissRequest = { dialogOpen = false },
            title = { Text("Simpan preset", style = MaterialTheme.typography.headlineMedium) },
            text = {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it.take(ModPresetStore.MAX_NAME_LENGTH) },
                    label = { Text("Nama preset") },
                    singleLine = true,
                )
            },
            confirmButton = {
                TextButton(
                    enabled = name.isNotBlank(),
                    onClick = {
                        onSave(name)
                        dialogOpen = false
                        name = ""
                    },
                ) { Text("Simpan") }
            },
            dismissButton = {
                TextButton(onClick = { dialogOpen = false }) { Text("Batal") }
            },
            containerColor = MaterialTheme.colorScheme.surface,
        )
    }
}

@Composable
private fun ValueSummary(schema: ModbridgeSchema, values: Map<String, ModValue>) {
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.xxs)) {
        schema.toggles.forEach { toggle ->
            val value = values[toggle.id] ?: toggle.defaultValue
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = toggle.label,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = formatValue(value),
                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        }
    }
}

@Composable
private fun ToggleEditor(toggle: ModToggle, value: ModValue, onChange: (ModValue) -> Unit) {
    Column(modifier = Modifier.fillMaxWidth()) {
        when (toggle.type) {
            ModToggleType.BOOL -> {
                val checked = (value as? ModValue.BoolValue)?.value ?: false
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = toggle.label,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = toggle.id,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = checked,
                        onCheckedChange = { onChange(ModValue.BoolValue(it)) },
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = MaterialTheme.colorScheme.background,
                            checkedTrackColor = MaterialTheme.colorScheme.primary,
                            uncheckedThumbColor = MaterialTheme.colorScheme.onSurfaceVariant,
                            uncheckedTrackColor = MaterialTheme.colorScheme.surfaceVariant,
                            uncheckedBorderColor = MaterialTheme.colorScheme.outline,
                        ),
                    )
                }
            }

            ModToggleType.INT -> {
                val min = (toggle.min ?: 0.0).toInt()
                val max = (toggle.max ?: 100.0).toInt()
                val current = (value as? ModValue.IntValue)?.value ?: (toggle.defaultValue as ModValue.IntValue).value
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = "${toggle.label} · ${toggle.id}",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = current.toString(),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                Slider(
                    value = current.toFloat(),
                    onValueChange = { raw ->
                        val next = raw.roundToInt().coerceIn(min, max)
                        if (next != current) onChange(ModValue.IntValue(next))
                    },
                    valueRange = min.toFloat()..max.toFloat(),
                    steps = if (max - min - 1 in 1..40) max - min - 1 else 0,
                )
            }

            ModToggleType.FLOAT -> {
                val min = toggle.min ?: 0.0
                val max = toggle.max ?: 10.0
                val current = (value as? ModValue.FloatValue)?.value ?: (toggle.defaultValue as ModValue.FloatValue).value
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = "${toggle.label} · ${toggle.id}",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = String.format(Locale.US, "%.1f", current),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                Slider(
                    value = current.toFloat(),
                    onValueChange = { raw ->
                        val next = ((raw * 10.0).roundToInt() / 10.0).coerceIn(min, max)
                        if (next != current) onChange(ModValue.FloatValue(next))
                    },
                    valueRange = min.toFloat()..max.toFloat(),
                )
            }

            ModToggleType.ENUM -> {
                val current = (value as? ModValue.EnumValue)?.value ?: (toggle.defaultValue as ModValue.EnumValue).value
                Text(
                    text = "${toggle.label} · ${toggle.id}",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(Modifier.height(Spacing.xxs))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(Spacing.xxs),
                    verticalArrangement = Arrangement.spacedBy(Spacing.xxs),
                ) {
                    toggle.values.forEach { option ->
                        TChip(
                            text = option,
                            selected = option == current,
                            modifier = Modifier.clickable { onChange(ModValue.EnumValue(option)) },
                        )
                    }
                }
            }
        }
    }
}

// ── Kartu status + peringatan ────────────────────────────────────────────────

@Composable
private fun RunningCard(target: ModTarget, values: Map<String, ModValue>, onStop: () -> Unit) {
    TCard(modifier = Modifier.fillMaxWidth(), borderColor = MaterialTheme.colorScheme.secondary) {
        Text(
            text = "OVERLAY AKTIF",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.secondary,
        )
        Spacer(Modifier.height(Spacing.xxs))
        Text(
            text = target.label,
            style = MaterialTheme.typography.headlineMedium,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Text(
            text = "${target.packageName} · ${values.size} toggle dikirim",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(Spacing.xs))
        Text(
            text = "Floating button ada di layar. Tap untuk buka panel; Hide menyembunyikan tombol; " +
                "Close menggulung panel; Stop dari notifikasi atau tombol di bawah.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Spacer(Modifier.height(Spacing.sm))
        TButton(text = "Stop overlay", onClick = onStop, variant = TButtonVariant.Ghost)
    }
}

@Composable
private fun WarningCard() {
    TCard(
        modifier = Modifier.fillMaxWidth(),
        borderColor = MaterialTheme.colorScheme.tertiary,
        contentPadding = PaddingValues(Spacing.sm),
    ) {
        Text(
            text = "Overlay untuk testing/debug app milik sendiri; tidak untuk app pihak ketiga.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}

@Composable
private fun NoticeCard(text: String) {
    TCard(
        modifier = Modifier.fillMaxWidth(),
        borderColor = MaterialTheme.colorScheme.tertiary,
        contentPadding = PaddingValues(Spacing.sm),
    ) {
        Text(text = text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurface)
    }
}

// ── Util ─────────────────────────────────────────────────────────────────────

private fun formatValue(value: ModValue): String = when (value) {
    is ModValue.BoolValue -> if (value.value) "true" else "false"
    is ModValue.IntValue -> value.value.toString()
    is ModValue.FloatValue -> String.format(Locale.US, "%.1f", value.value)
    is ModValue.EnumValue -> value.value
}

/** Salin APK hasil suntik ke URI dari SAF CreateDocument. true = berhasil. */
private fun copyApkToUri(context: Context, sourcePath: String, uri: Uri): Boolean {
    return try {
        val source = File(sourcePath)
        if (!source.isFile) return false
        val out = context.contentResolver.openOutputStream(uri) ?: return false
        out.use { dst -> source.inputStream().use { src -> src.copyTo(dst) } }
        true
    } catch (e: Exception) {
        false
    }
}

private fun toast(context: Context, text: String) {
    Toast.makeText(context, text, Toast.LENGTH_SHORT).show()
}

private fun openInstaller(context: Context, apkPath: String) {
    try {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.modmenu.files", File(apkPath))
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, ApkPicker.MIME_APK)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
    } catch (e: ActivityNotFoundException) {
        toast(context, "Tidak ada installer APK di perangkat ini")
    } catch (e: Exception) {
        toast(context, "Gagal membuka installer: ${e.message ?: "error"}")
    }
}
