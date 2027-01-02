package com.tinker.app.feature.modmenu

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.tinker.app.core.ui.primitives.TButton
import com.tinker.app.core.ui.primitives.TButtonVariant
import com.tinker.app.core.ui.primitives.TCard
import com.tinker.app.core.ui.primitives.TChip
import com.tinker.app.core.ui.theme.Spacing
import com.tinker.app.core.ui.theme.TinkerMonoStyle
import com.tinker.app.data.inject.HookRule
import com.tinker.app.data.inject.HookRuleKind
import com.tinker.app.data.inject.HookValueType
import com.tinker.app.data.inject.InjectMode
import com.tinker.app.data.submodule.ModuleSigner
import java.util.Locale

/**
 * UI alur "Suntik SDK (paksa)" (Rev G.1 / G.2):
 * dialog 3 mode (A Stub / B LSPatch / C Dex Patch) → editor rules (Mode B/C) →
 * kartu Running / InjectedReady / Failed. Semua logika ada di
 * [ModMenuViewModel]; file ini hanya render.
 */

// ── Dialog pilih mode ────────────────────────────────────────────────────────

@Composable
fun InjectModeDialog(
    lspatchSupported: Boolean,
    gateText: String,
    onChoose: (InjectMode) -> Unit,
    onDismiss: () -> Unit,
    stubAvailable: Boolean = true,
    stubGateText: String = "",
    modeNotice: String? = null,
    dexPatchSupported: Boolean = true,
    dexPatchExperimental: Boolean = false,
    dexPatchGateText: String = "",
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Suntik SDK (paksa)", style = MaterialTheme.typography.headlineMedium) },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                Text(
                    text = "Re-sign mengubah signature APK → uninstall app asli dulu (data hilang), tidak bisa update dari Play, signature check bisa menolak. Hanya untuk app milik sendiri / uji coba pribadi.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
                Spacer(Modifier.height(Spacing.sm))
                InjectModeOption(
                    title = "Stub Provider (cepat)",
                    subtitle = if (stubAvailable) {
                        "Provider Modbridge stub 1 toggle. Nilai toggle tersimpan, tapi tidak mengubah perilaku app (mode stub)."
                    } else {
                        stubGateText
                    },
                    badge = "Mode A",
                    enabled = stubAvailable,
                    onClick = { onChoose(InjectMode.STUB) },
                )
                Spacer(Modifier.height(Spacing.xs))
                InjectModeOption(
                    title = "LSPatch Hook (eksperimental, Android 9+)",
                    subtitle = if (lspatchSupported) {
                        "Loader LSPatch + modul TinkerHookModule berjalan di proses target. Toggle yang punya rule benar-benar mengubah method/field."
                    } else {
                        "LSPatch butuh Android 9+"
                    },
                    badge = "Mode B",
                    enabled = lspatchSupported,
                    onClick = { onChoose(InjectMode.LSPATCH) },
                )
                if (!lspatchSupported) {
                    Spacer(Modifier.height(Spacing.xxs))
                    Text(
                        text = gateText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                Spacer(Modifier.height(Spacing.xs))
                InjectModeOption(
                    title = if (dexPatchExperimental) "Dex Patch (eksperimental)" else "Dex Patch (Android 8–8.1)",
                    subtitle = if (dexPatchSupported) {
                        "Patch bytecode method target agar membaca nilai toggle dari Modbridge provider secara real-time. Tanpa LSPatch. Hanya method_return yang didukung; field_set butuh API 28+ (LSPatch) atau SDK manual."
                    } else {
                        dexPatchGateText
                    },
                    badge = "Mode C",
                    enabled = dexPatchSupported,
                    onClick = { onChoose(InjectMode.DEX_PATCH) },
                )
                if (!dexPatchSupported) {
                    Spacer(Modifier.height(Spacing.xxs))
                    Text(
                        text = dexPatchGateText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                modeNotice?.let { msg ->
                    Spacer(Modifier.height(Spacing.xs))
                    Text(
                        text = msg,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Batal") }
        },
        containerColor = MaterialTheme.colorScheme.surface,
    )
}

@Composable
private fun InjectModeOption(
    title: String,
    subtitle: String,
    badge: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    TCard(
        modifier = Modifier
            .fillMaxWidth()
            .alpha(if (enabled) 1f else 0.55f),
        borderColor = if (enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
        onClick = if (enabled) onClick else null,
        contentPadding = PaddingValues(Spacing.sm),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = title,
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(Spacing.xs))
            TChip(text = badge, selected = enabled)
        }
        Spacer(Modifier.height(Spacing.xxs))
        Text(
            text = subtitle,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

// ── Editor rules Mode B / Mode C ─────────────────────────────────────────────

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun RulesEditorCard(
    state: ModMenuUiState,
    onAddRule: (HookRuleKind, String, String, HookValueType, String) -> Boolean,
    onRemoveRule: (String) -> Unit,
    onApplyPreset: () -> Unit,
    onClear: () -> Unit,
    onStart: () -> Unit,
    onBack: () -> Unit,
) {
    var kind by remember { mutableStateOf(HookRuleKind.METHOD_RETURN) }
    var className by remember { mutableStateOf("") }
    var member by remember { mutableStateOf("") }
    var valueType by remember { mutableStateOf(HookValueType.INT) }
    var valueRaw by remember { mutableStateOf("") }
    val editorMode = state.rulesEditorMode ?: InjectMode.LSPATCH
    val isDexPatch = editorMode == InjectMode.DEX_PATCH

    TCard(modifier = Modifier.fillMaxWidth(), borderColor = MaterialTheme.colorScheme.secondary) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = if (isDexPatch) "DEX PATCH — RULES" else "LSPATCH HOOK — RULES",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.secondary,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(Spacing.xs))
            TChip(text = ModMenuChips.HOOK_RULES, selected = true)
        }
        Spacer(Modifier.height(Spacing.xs))
        Text(
            text = if (isDexPatch) {
                "Bytecode method_return di classes*.dex target ditulis ulang agar memanggil TinkerHookRuntime.get<Type>(\"rule_N\", default) — membaca SharedPreferences tinker_hook_config tiap invocation (real-time), tanpa LSPatch. field_set tidak didukung di Mode C (API 26–27) → dilewati dengan warning."
            } else {
                "Modul TinkerHookModule berjalan di proses target. Tiap rule = 1 toggle di Modbridge provider hasil suntikan; nilai toggle dibaca ulang tiap method dipanggil (real-time). Method/field yang mau di-hook kamu tentukan sendiri — bukan auto-detect."
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(Spacing.sm))

        if (state.hookRules.isEmpty()) {
            Text(
                text = "Belum ada rule — tambah manual di bawah atau pakai preset Self-demo.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                state.hookRules.forEach { rule ->
                    HookRuleRow(rule = rule, onRemove = { onRemoveRule(rule.id) })
                }
            }
        }

        Spacer(Modifier.height(Spacing.xs))
        Text(
            text = if (isDexPatch) state.dexPatchPreview else state.rulePreview,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.primary,
        )
        if (isDexPatch) {
            state.dexPatchFieldSetWarning?.let { warn ->
                Spacer(Modifier.height(Spacing.xs))
                Text(
                    text = "⚠ $warn",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.tertiary,
                )
            }
        }
        Spacer(Modifier.height(Spacing.xs))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(Spacing.xs),
            verticalArrangement = Arrangement.spacedBy(Spacing.xxs),
        ) {
            TButton(text = "Preset Self-demo", onClick = onApplyPreset, variant = TButtonVariant.Ghost)
            if (state.hookRules.isNotEmpty()) {
                TButton(text = "Hapus semua", onClick = onClear, variant = TButtonVariant.Ghost)
            }
        }

        Spacer(Modifier.height(Spacing.sm))
        Text(
            text = "TAMBAH RULE",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(Spacing.xs))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(Spacing.xs),
            verticalArrangement = Arrangement.spacedBy(Spacing.xxs),
        ) {
            HookRuleKind.entries.forEach { option ->
                TChip(
                    text = option.label,
                    selected = kind == option,
                    modifier = Modifier.clickable { kind = option },
                )
            }
        }
        Spacer(Modifier.height(Spacing.xs))
        OutlinedTextField(
            value = className,
            onValueChange = { className = it.take(240) },
            label = { Text("Class (mis. com.tinker.app.modbridge.ModbridgeSelf)") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(Spacing.xs))
        OutlinedTextField(
            value = member,
            onValueChange = { member = it.take(120) },
            label = { Text(if (kind == HookRuleKind.METHOD_RETURN) "Nama method" else "Nama field") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(Spacing.xs))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(Spacing.xs),
            verticalArrangement = Arrangement.spacedBy(Spacing.xxs),
        ) {
            HookValueType.entries.forEach { option ->
                TChip(
                    text = option.wire,
                    selected = valueType == option,
                    modifier = Modifier.clickable { valueType = option },
                )
            }
        }
        Spacer(Modifier.height(Spacing.xs))
        OutlinedTextField(
            value = valueRaw,
            onValueChange = { valueRaw = it.take(120) },
            label = { Text("Nilai (mis. 16 / true / teks)") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        state.ruleNotice?.let { note ->
            Spacer(Modifier.height(Spacing.xxs))
            val info = note.startsWith("Rule ") || note.startsWith("Preset ") || note.startsWith("Semua ")
            Text(
                text = note,
                style = MaterialTheme.typography.bodySmall,
                color = if (info) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.error,
            )
        }
        Spacer(Modifier.height(Spacing.xs))
        TButton(
            text = "Tambah rule",
            onClick = {
                if (onAddRule(kind, className, member, valueType, valueRaw)) {
                    member = ""
                    valueRaw = ""
                }
            },
            variant = TButtonVariant.Ghost,
            modifier = Modifier.fillMaxWidth(),
        )

        Spacer(Modifier.height(Spacing.sm))
        TButton(
            text = if (state.hookRules.isEmpty()) "Suntik dengan rule" else "Suntik dengan ${state.hookRules.size} rule",
            onClick = onStart,
            enabled = state.hookRules.isNotEmpty(),
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(Spacing.xs))
        TextButton(onClick = onBack) {
            Text(
                text = "Kembali ke pilih mode",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun HookRuleRow(rule: HookRule, onRemove: () -> Unit) {
    val shape = RoundedCornerShape(12.dp)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(MaterialTheme.colorScheme.background)
            .border(1.dp, MaterialTheme.colorScheme.outline, shape)
            .padding(horizontal = Spacing.sm, vertical = Spacing.xs),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = rule.id,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(Spacing.xs))
            TChip(
                text = if (rule.kind == HookRuleKind.METHOD_RETURN) "method return" else "field set",
                selected = false,
            )
        }
        Spacer(Modifier.height(Spacing.xxs))
        Text(
            text = rule.className,
            style = TinkerMonoStyle,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Text(
            text = if (rule.kind == HookRuleKind.METHOD_RETURN) {
                "${rule.member} → ${rule.value.display()}"
            } else {
                "${rule.member} = ${rule.value.display()}"
            },
            style = TinkerMonoStyle,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            Spacer(Modifier.weight(1f))
            TextButton(onClick = onRemove) {
                Text("Hapus", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.error)
            }
        }
    }
}

// ── Kartu Running ────────────────────────────────────────────────────────────

@Composable
fun InjectRunningCard(mode: InjectMode) {
    TCard(modifier = Modifier.fillMaxWidth(), borderColor = MaterialTheme.colorScheme.secondary) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(
                modifier = Modifier.size(18.dp),
                strokeWidth = 2.dp,
                color = MaterialTheme.colorScheme.secondary,
            )
            Spacer(Modifier.width(Spacing.xs))
            Text(
                text = when (mode) {
                    InjectMode.STUB -> "Menyuntik Stub Provider…"
                    InjectMode.LSPATCH -> "Menyuntik LSPatch Hook…"
                    InjectMode.DEX_PATCH -> "Menyuntik Dex Patch…"
                },
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurface,
            )
        }
        Spacer(Modifier.height(Spacing.xs))
        Text(
            text = if (mode == InjectMode.DEX_PATCH) {
                "Bytecode method dipatch, dex provider + helper disuntik, checksum dex dihitung ulang, manifest diedit, lalu di-re-sign dengan kunci Tinker (p12). Jangan tutup layar."
            } else {
                "APK di-parse, dex disuntik, manifest diedit, lalu di-re-sign dengan kunci Tinker (p12). Jangan tutup layar."
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

// ── Kartu InjectedReady ──────────────────────────────────────────────────────

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun InjectReadyCard(
    ready: InjectUiState.InjectedReady,
    onSaveApk: () -> Unit,
    onInstallApk: () -> Unit,
    onClose: () -> Unit,
) {
    val s = ready.summary
    val isStub = ready.mode == InjectMode.STUB
    val isDexPatch = ready.mode == InjectMode.DEX_PATCH
    TCard(modifier = Modifier.fillMaxWidth(), borderColor = MaterialTheme.colorScheme.secondary) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = "APK HASIL SUNTIK",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.secondary,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(Spacing.xs))
            TChip(
                text = when (ready.mode) {
                    InjectMode.STUB -> ModMenuChips.INJECTED_STUB
                    InjectMode.LSPATCH -> ModMenuChips.LSPATCH_HOOK
                    InjectMode.DEX_PATCH -> ModMenuChips.DEX_PATCH
                },
                selected = true,
            )
        }
        Spacer(Modifier.height(Spacing.xs))

        if (isDexPatch) {
            Text(
                text = "${s.patchedMethods} method dipatch — ${s.rulesPatched} dari ${s.rulesTotal} rule aktif" +
                    if (s.rulesSkipped > 0) " (${s.rulesSkipped} dilewati)" else "",
                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                color = MaterialTheme.colorScheme.onSurface,
            )
            Spacer(Modifier.height(Spacing.xs))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(Spacing.xs),
                verticalArrangement = Arrangement.spacedBy(Spacing.xxs),
            ) {
                TChip(text = ModMenuChips.methodsPatchedChip(s.patchedMethods), selected = true)
                TChip(text = "${s.rulesPatched} rule aktif", selected = false)
                TChip(text = "provider nyata", selected = false)
                TChip(text = "Android 26+", selected = false)
            }
            Spacer(Modifier.height(Spacing.xs))
            Text(
                text = "Bytecode method_return di dex target memanggil TinkerHookRuntime.get<Type>(\"rule_N\", default) yang membaca SharedPreferences tinker_hook_config tiap invocation → perubahan toggle di overlay langsung berefek (real-time). field_set tidak didukung di Mode C (API 26–27) dan dilewati.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else if (isStub) {
            Text(
                text = "Stub terpasang — toggle tidak mengubah perilaku app (mode stub).",
                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                color = MaterialTheme.colorScheme.onSurface,
            )
            Spacer(Modifier.height(Spacing.xxs))
            Text(
                text = "Provider stub menyediakan ${s.toggles} toggle (injected_flag, default false). Nilai toggle tersimpan di SharedPreferences provider; app target tidak membacanya.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            Text(
                text = "${s.hooksActive} hook aktif — tiap rule jadi 1 toggle di Modbridge provider hasil suntikan.",
                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                color = MaterialTheme.colorScheme.onSurface,
            )
            Spacer(Modifier.height(Spacing.xs))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(Spacing.xs),
                verticalArrangement = Arrangement.spacedBy(Spacing.xxs),
            ) {
                TChip(text = ModMenuChips.hooksActiveChip(s.hooksActive), selected = true)
                TChip(text = "${s.rulesApplied} rule", selected = false)
                TChip(text = "provider nyata", selected = false)
                TChip(text = "Android ${s.androidMin}+", selected = false)
            }
            Spacer(Modifier.height(Spacing.xs))
            Text(
                text = "Nilai toggle dibaca modul dari provider tiap kali method target dipanggil → perubahan di overlay langsung berefek (real-time).",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        Spacer(Modifier.height(Spacing.sm))
        InfoLine("Paket", s.packageName)
        InfoLine("Authority", s.authority)
        InfoLine(
            "Dex",
            if (isDexPatch) "${s.dexPatched.joinToString(", ").ifEmpty { "?" }} + ${s.dexEntry}" else s.dexEntry,
        )
        if (isDexPatch) {
            InfoLine("Rules", "${s.rulesPatched} dipatch · ${s.rulesSkipped} dilewati")
            if (s.skippedReasons.isNotEmpty()) InfoLine("Skip", s.skippedReasons.joinToString("; "))
        }
        s.module?.let { InfoLine("Modul", it) }
        InfoLine("Ukuran", "${formatBytes(s.inputBytes)} → ${formatBytes(s.outputBytes)}")
        InfoLine("Tanda tangan", signatureLabel(s.verifiedV1, s.verifiedV2, ModuleSigner.SIGNING_KEY_LABEL))
        if (s.warnings.isNotEmpty()) {
            Spacer(Modifier.height(Spacing.xs))
            s.warnings.forEach { w ->
                Text(
                    text = "⚠ $w",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.tertiary,
                )
            }
        }

        Spacer(Modifier.height(Spacing.sm))
        Text(
            text = "Install ulang app asli: uninstall dulu lalu install APK hasil (data app lama hilang).",
            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
            color = MaterialTheme.colorScheme.onSurface,
        )
        Spacer(Modifier.height(Spacing.sm))
        TButton(text = "Simpan APK (.apk)", onClick = onSaveApk, modifier = Modifier.fillMaxWidth())
        Spacer(Modifier.height(Spacing.xs))
        TButton(
            text = "Install APK hasil",
            onClick = onInstallApk,
            variant = TButtonVariant.Ghost,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(Spacing.xs))
        TextButton(onClick = onClose) {
            Text("Tutup", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/**
 * Label tanda tangan yang jujur dari hasil verifikasi apksig — hanya skema
 * yang benar-benar terverifikasi yang diklaim (tidak pernah mengklaim v2/v3
 * yang tidak dicek).
 */
internal fun signatureLabel(verifiedV1: Boolean, verifiedV2: Boolean, keyLabel: String): String {
    val schemes = buildList {
        if (verifiedV1) add("v1")
        if (verifiedV2) add("v2")
    }
    return if (schemes.isEmpty()) {
        "signed ✗ (tidak terverifikasi) · $keyLabel"
    } else {
        "signed ✓ (${schemes.joinToString("+")}) · $keyLabel"
    }
}

@Composable
private fun InfoLine(label: String, value: String) {
    Row(modifier = Modifier.fillMaxWidth().padding(vertical = 1.dp)) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(88.dp),
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f),
        )
    }
}

// ── Kartu error (pola Rev E.1: Lihat/Salin detail) ───────────────────────────

@Composable
fun InjectErrorCard(
    failed: InjectUiState.Failed,
    onRetry: () -> Unit,
    onBackToRules: (() -> Unit)?,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    var showDetail by remember(failed) { mutableStateOf(false) }
    var copied by remember(failed) { mutableStateOf(false) }
    val detailText = buildString {
        append("kode=").append(failed.code).append(" · tahap=").append(failed.stage).append(" · mode=").append(failed.mode.wire)
        if (!failed.detail.isNullOrBlank()) append('\n').append(failed.detail)
    }
    TCard(modifier = Modifier.fillMaxWidth(), borderColor = MaterialTheme.colorScheme.error) {
        Text(
            text = injectErrorTitle(failed.code),
            style = MaterialTheme.typography.headlineMedium,
            color = MaterialTheme.colorScheme.error,
        )
        Spacer(Modifier.height(Spacing.xs))
        Text(
            text = failed.message,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Spacer(Modifier.height(Spacing.xs))
        Text(
            text = "Kode: ${failed.code} · tahap: ${failed.stage} · mode: ${failed.mode.wire}",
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
                    clipboard.setPrimaryClip(ClipData.newPlainText("tinker-inject-error", detailText))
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
                text = detailText,
                style = TinkerMonoStyle,
                color = MaterialTheme.colorScheme.onSurface,
            )
        }
        Spacer(Modifier.height(Spacing.md))
        TButton(text = "Coba lagi", onClick = onRetry, modifier = Modifier.fillMaxWidth())
        if (onBackToRules != null) {
            Spacer(Modifier.height(Spacing.xs))
            TButton(
                text = "Kembali ke editor rules",
                onClick = onBackToRules,
                variant = TButtonVariant.Ghost,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        Spacer(Modifier.height(Spacing.xs))
        TextButton(onClick = onClose) {
            Text("Tutup", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

private fun formatBytes(bytes: Long): String = when {
    bytes >= 1_048_576L -> String.format(Locale.US, "%.1f MB", bytes / 1_048_576.0)
    bytes >= 1_024L -> String.format(Locale.US, "%.0f KB", bytes / 1_024.0)
    else -> "$bytes B"
}
