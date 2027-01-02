package com.tinker.app.data.inject

import android.content.Context
import com.tinker.app.TinkerNative
import com.tinker.app.data.submodule.ModuleSigner
import com.tinker.app.data.submodule.SignResult
import java.io.File

/** Akses sumber daya perangkat untuk alur Suntik SDK (abstraksi uji JVM). */
interface InjectEnv {
    /** `cacheDir/modmenu-inject` — semua berkas kerja injeksi. */
    val workDir: File

    /** Baca asset mentah; `null` bila tidak ada. Path relatif terhadap `assets/`. */
    fun readAsset(path: String): ByteArray?

    /** Nama entri di folder asset [dir] (mis. `"lspatch/so"` → `["arm64-v8a", ...]`). */
    fun listAssets(dir: String): List<String>
}

/** Implementasi Android: aset dari `AssetManager`, cache dari `cacheDir`. */
class AndroidInjectEnv(context: Context) : InjectEnv {
    private val appContext = context.applicationContext

    override val workDir: File
        get() = File(appContext.cacheDir, WORK_SUBDIR)

    override fun readAsset(path: String): ByteArray? = runCatching {
        appContext.assets.open(path).use { it.readBytes() }
    }.getOrNull()

    override fun listAssets(dir: String): List<String> = runCatching {
        appContext.assets.list(dir)?.toList().orEmpty()
    }.getOrDefault(emptyList())

    companion object {
        const val WORK_SUBDIR = "modmenu-inject"
    }
}

/** Ringkasan hasil "Suntik SDK" yang sudah ditandatangani ulang (siap disimpan/di-install). */
data class InjectSummary(
    val mode: InjectMode,
    val signedPath: String,
    val packageName: String,
    val authority: String,
    val label: String,
    /** Jumlah toggle di schema Modbridge hasil suntikan. */
    val toggles: Int,
    val rulesApplied: Int,
    val hooksActive: Int,
    /** true = provider nyata (Mode B, dibaca modul hook); false = stub (Mode A). */
    val providerReal: Boolean,
    val androidMin: Int,
    val inputBytes: Long,
    /** Ukuran APK final (sudah di-re-sign). */
    val outputBytes: Long,
    val verifiedV1: Boolean,
    val verifiedV2: Boolean,
    val warnings: List<String>,
    /** Schema JSON yang ditanam di meta-data (stub: dari Rust; LSPatch: dari HookRules). */
    val schemaJson: String,
    val dexEntry: String,
    /** Nama modul hook (Mode B) atau null. */
    val module: String?,
    /** Rev G.2 (Mode C): total rule yang dikirim ke dex patcher. */
    val rulesTotal: Int = 0,
    /** Rev G.2 (Mode C): rule method_return yang berhasil dipatch ke bytecode. */
    val rulesPatched: Int = 0,
    /** Rev G.2 (Mode C): rule yang di-skip (mis. field_set di API 26–27). */
    val rulesSkipped: Int = 0,
    /** Rev G.2 (Mode C): alasan skip per rule (`rule_2: field_set_unsupported`). */
    val skippedReasons: List<String> = emptyList(),
    /** Rev G.2 (Mode C): jumlah method yang bytecode-nya ditulis ulang. */
    val patchedMethods: Int = 0,
    /** Rev G.2 (Mode C): entri dex yang berubah (mis. `["classes.dex"]`). */
    val dexPatched: List<String> = emptyList(),
)

sealed interface InjectOutcome {
    data class Success(val summary: InjectSummary) : InjectOutcome
    data class Failure(
        val code: String,
        val message: String,
        val detail: String? = null,
        val stage: String = STAGE_INJECT,
    ) : InjectOutcome

    companion object {
        const val STAGE_PREPARE = "prepare"
        const val STAGE_INJECT = "inject"
        const val STAGE_SIGN = "sign"
    }
}

/**
 * Rev G.1 — orkestrator "Suntik SDK (paksa)" (sinkron; dipanggil di
 * `Dispatchers.IO` oleh ViewModel):
 *
 *   aset (assets/) → berkas kerja (cache) → JNI injector Rust (unsigned) →
 *   [ModuleSigner] re-sign p12 Tinker (v1+v2) → [InjectSummary] → hapus unsigned.
 *
 * Semua dependensi perangkat bisa diganti lewat konstruktor supaya bisa
 * diuji di JVM (fake env + fake JNI + fake signer).
 */
class ModbridgeInjector(
    private val env: InjectEnv,
    private val injectStubFn: (apkPath: String, label: String, providerDexPath: String) -> String =
        { apk, label, dex -> TinkerNative.injectStubProvider(apk, label, dex) },
    private val injectLspatchFn: (
        apkPath: String,
        moduleApkPath: String,
        rulesJsonPath: String,
        lspatchDir: String,
        providerDexPath: String,
    ) -> String = { apk, module, rules, dir, dex -> TinkerNative.injectLspatch(apk, module, rules, dir, dex) },
    private val injectDexPatchFn: (
        apkPath: String,
        label: String,
        rulesJsonPath: String,
        providerDexPath: String,
    ) -> String = { apk, label, rules, dex -> TinkerNative.injectDexPatch(apk, label, rules, dex) },
    private val signFn: (unsignedPath: String, keystoreBytes: ByteArray) -> SignResult =
        { path, keystore -> ModuleSigner.sign(path, keystore) },
) {

    fun injectStub(apkPath: String, label: String): InjectOutcome {
        val providerDex = prepareProviderDex() ?: return missingAsset(PROVIDER_DEX_ASSET)
        val keystore = env.readAsset(ModuleSigner.KEYSTORE_ASSET) ?: return missingKeystore()
        val staged = stageInput(apkPath) ?: return inputUnreadable(apkPath)
        val raw = try {
            injectStubFn(staged.absolutePath, label, providerDex.absolutePath)
        } catch (t: Throwable) {
            return InjectOutcome.Failure("panic", "Injeksi gagal: ${t.message ?: t.javaClass.simpleName}", t.javaClass.name, InjectOutcome.STAGE_INJECT)
        } finally {
            runCatching { staged.delete() }
        }
        return when (val parsed = ModbridgeInjectBridge.parse(raw)) {
            is InjectBridgeResult.Error -> InjectOutcome.Failure(parsed.code, parsed.message, parsed.detail, InjectOutcome.STAGE_INJECT)
            is InjectBridgeResult.StubSuccess -> {
                val signed = when (val outcome = signAndCleanup(parsed.unsignedPath, keystore)) {
                    is SignOutcome.Failure -> return outcome.failure
                    is SignOutcome.Success -> outcome.signed
                }
                InjectOutcome.Success(
                    InjectSummary(
                        mode = InjectMode.STUB,
                        signedPath = signed.signedPath,
                        packageName = parsed.packageName,
                        authority = parsed.authority,
                        label = label,
                        toggles = parsed.toggles,
                        rulesApplied = 0,
                        hooksActive = 0,
                        providerReal = false,
                        androidMin = 26,
                        inputBytes = parsed.inputBytes,
                        outputBytes = signed.signedBytes,
                        verifiedV1 = signed.verifiedV1,
                        verifiedV2 = signed.verifiedV2,
                        warnings = parsed.warnings,
                        schemaJson = parsed.schemaJson,
                        dexEntry = parsed.dexEntry,
                        module = null,
                    ),
                )
            }
            is InjectBridgeResult.LspatchSuccess -> InjectOutcome.Failure(
                "invalid_json", "Native mengembalikan mode LSPatch untuk permintaan stub.", null, InjectOutcome.STAGE_INJECT,
            )
            is InjectBridgeResult.DexPatchSuccess -> InjectOutcome.Failure(
                "invalid_json", "Native mengembalikan mode dex_patch untuk permintaan stub.", null, InjectOutcome.STAGE_INJECT,
            )
        }
    }

    fun injectLspatch(apkPath: String, label: String, rules: List<HookRule>): InjectOutcome {
        if (rules.isEmpty()) {
            return InjectOutcome.Failure("rules_invalid", "Mode B butuh minimal 1 rule hook (atau pakai preset Self-demo).", null, InjectOutcome.STAGE_PREPARE)
        }
        if (rules.size > HookRules.MAX_RULES) {
            return InjectOutcome.Failure("rules_invalid", "Terlalu banyak rule (maks ${HookRules.MAX_RULES}).", null, InjectOutcome.STAGE_PREPARE)
        }
        val providerDex = prepareProviderDex() ?: return missingAsset(PROVIDER_DEX_ASSET)
        val moduleApk = prepareFile(MODULE_APK_ASSET, "tinker_hook_module.apk") ?: return missingAsset(MODULE_APK_ASSET)
        val lspatchDir = prepareLspatchDir() ?: return missingAsset(LSPATCH_LOADER_ASSET)
        val schema = HookRules.schema("$label (LSPatch)", rules)
        val rulesJson = HookRules.encodeRulesJson(rules, schema)
        val rulesFile = File(env.workDir, "rules.json")
        try {
            rulesFile.writeText(rulesJson)
        } catch (t: Throwable) {
            return InjectOutcome.Failure("io_error", "rules.json tidak bisa ditulis ke cache.", t.message, InjectOutcome.STAGE_PREPARE)
        }
        val keystore = env.readAsset(ModuleSigner.KEYSTORE_ASSET) ?: return missingKeystore()
        val staged = stageInput(apkPath) ?: return inputUnreadable(apkPath)

        val raw = try {
            injectLspatchFn(staged.absolutePath, moduleApk.absolutePath, rulesFile.absolutePath, lspatchDir.absolutePath, providerDex.absolutePath)
        } catch (t: Throwable) {
            return InjectOutcome.Failure("panic", "Injeksi gagal: ${t.message ?: t.javaClass.simpleName}", t.javaClass.name, InjectOutcome.STAGE_INJECT)
        } finally {
            runCatching { staged.delete() }
        }
        return when (val parsed = ModbridgeInjectBridge.parse(raw)) {
            is InjectBridgeResult.Error -> InjectOutcome.Failure(parsed.code, parsed.message, parsed.detail, InjectOutcome.STAGE_INJECT)
            is InjectBridgeResult.LspatchSuccess -> {
                val signed = when (val outcome = signAndCleanup(parsed.unsignedPath, keystore)) {
                    is SignOutcome.Failure -> return outcome.failure
                    is SignOutcome.Success -> outcome.signed
                }
                InjectOutcome.Success(
                    InjectSummary(
                        mode = InjectMode.LSPATCH,
                        signedPath = signed.signedPath,
                        packageName = parsed.packageName,
                        authority = parsed.authority,
                        label = label,
                        toggles = rules.size,
                        rulesApplied = parsed.rulesApplied,
                        hooksActive = parsed.hooksActive,
                        providerReal = parsed.providerReal,
                        androidMin = parsed.androidMin,
                        inputBytes = parsed.inputBytes,
                        outputBytes = signed.signedBytes,
                        verifiedV1 = signed.verifiedV1,
                        verifiedV2 = signed.verifiedV2,
                        warnings = parsed.warnings,
                        schemaJson = com.tinker.app.modbridge.ModbridgeJson.schemaToJson(schema),
                        dexEntry = parsed.dexEntry,
                        module = parsed.module,
                    ),
                )
            }
            is InjectBridgeResult.StubSuccess -> InjectOutcome.Failure(
                "invalid_json", "Native mengembalikan mode stub untuk permintaan LSPatch.", null, InjectOutcome.STAGE_INJECT,
            )
            is InjectBridgeResult.DexPatchSuccess -> InjectOutcome.Failure(
                "invalid_json", "Native mengembalikan mode dex_patch untuk permintaan LSPatch.", null, InjectOutcome.STAGE_INJECT,
            )
        }
    }

    /**
     * Rev G.2 — Mode C "Dex Patch" (Android 8–8.1, API 26–27): patch bytecode
     * `method_return` di `classes*.dex` target agar membaca toggle lewat
     * `TinkerHookRuntime` (helper di dex provider, disuntik sebagai
     * `classes(N+1).dex`). `field_set` di-skip + warning (butuh API 28+ /
     * SDK manual). Schema Modbridge (mode `dex_patch`, toggle skip bertanda
     * `stub:true`) dibuat injector Rust lalu ditanam di meta-data manifest.
     */
    fun injectDexPatch(apkPath: String, label: String, rules: List<HookRule>): InjectOutcome {
        if (rules.isEmpty()) {
            return InjectOutcome.Failure("rules_invalid", "Mode C butuh minimal 1 rule hook (atau pakai preset Self-demo).", null, InjectOutcome.STAGE_PREPARE)
        }
        if (rules.size > HookRules.MAX_RULES) {
            return InjectOutcome.Failure("rules_invalid", "Terlalu banyak rule (maks ${HookRules.MAX_RULES}).", null, InjectOutcome.STAGE_PREPARE)
        }
        val providerDex = prepareProviderDex() ?: return missingAsset(PROVIDER_DEX_ASSET)
        val schema = HookRules.schema("$label (Dex Patch)", rules)
        val rulesJson = HookRules.encodeRulesJson(rules, schema)
        val rulesFile = File(env.workDir, "rules-dexpatch.json")
        try {
            rulesFile.writeText(rulesJson)
        } catch (t: Throwable) {
            return InjectOutcome.Failure("io_error", "rules-dexpatch.json tidak bisa ditulis ke cache.", t.message, InjectOutcome.STAGE_PREPARE)
        }
        val keystore = env.readAsset(ModuleSigner.KEYSTORE_ASSET) ?: return missingKeystore()
        val staged = stageInput(apkPath) ?: return inputUnreadable(apkPath)

        val raw = try {
            injectDexPatchFn(staged.absolutePath, label, rulesFile.absolutePath, providerDex.absolutePath)
        } catch (t: Throwable) {
            return InjectOutcome.Failure("panic", "Injeksi gagal: ${t.message ?: t.javaClass.simpleName}", t.javaClass.name, InjectOutcome.STAGE_INJECT)
        } finally {
            runCatching { staged.delete() }
        }
        return when (val parsed = ModbridgeInjectBridge.parse(raw)) {
            is InjectBridgeResult.Error -> InjectOutcome.Failure(parsed.code, parsed.message, parsed.detail, InjectOutcome.STAGE_INJECT)
            is InjectBridgeResult.DexPatchSuccess -> {
                val signed = when (val outcome = signAndCleanup(parsed.unsignedPath, keystore)) {
                    is SignOutcome.Failure -> return outcome.failure
                    is SignOutcome.Success -> outcome.signed
                }
                InjectOutcome.Success(
                    InjectSummary(
                        mode = InjectMode.DEX_PATCH,
                        signedPath = signed.signedPath,
                        packageName = parsed.packageName,
                        authority = parsed.authority,
                        label = label,
                        toggles = parsed.toggles,
                        rulesApplied = parsed.rulesPatched,
                        hooksActive = parsed.rulesPatched,
                        providerReal = true,
                        androidMin = 26,
                        inputBytes = parsed.inputBytes,
                        outputBytes = signed.signedBytes,
                        verifiedV1 = signed.verifiedV1,
                        verifiedV2 = signed.verifiedV2,
                        warnings = parsed.warnings,
                        schemaJson = parsed.schemaJson,
                        dexEntry = parsed.dexEntry,
                        module = null,
                        rulesTotal = parsed.rulesTotal,
                        rulesPatched = parsed.rulesPatched,
                        rulesSkipped = parsed.rulesSkipped,
                        skippedReasons = parsed.skippedReasons,
                        patchedMethods = parsed.patchedMethods,
                        dexPatched = parsed.dexPatched,
                    ),
                )
            }
            is InjectBridgeResult.StubSuccess -> InjectOutcome.Failure(
                "invalid_json", "Native mengembalikan mode stub untuk permintaan Dex Patch.", null, InjectOutcome.STAGE_INJECT,
            )
            is InjectBridgeResult.LspatchSuccess -> InjectOutcome.Failure(
                "invalid_json", "Native mengembalikan mode LSPatch untuk permintaan Dex Patch.", null, InjectOutcome.STAGE_INJECT,
            )
        }
    }

    // ── Persiapan berkas kerja ──────────────────────────────────────────────

    /**
     * Salin APK sumber ke cache kerja. APK app terpasang ada di `/data/app/...`
     * (tidak bisa ditulis), sedangkan injector Rust menulis APK unsigned di
     * folder yang sama dengan input — jadi input selalu di-stage dulu.
     */
    private fun stageInput(apkPath: String): File? {
        val src = File(apkPath)
        if (!src.isFile) return null
        if (!ensureWorkDir()) return null
        val staged = File(env.workDir, "input-${System.nanoTime()}.apk")
        return try {
            src.inputStream().use { input -> staged.outputStream().use { out -> input.copyTo(out) } }
            staged
        } catch (t: Throwable) {
            runCatching { staged.delete() }
            null
        }
    }

    private fun inputUnreadable(apkPath: String): InjectOutcome.Failure = InjectOutcome.Failure(
        code = "io_error",
        message = "APK sumber tidak bisa dibaca atau disalin ke cache.",
        detail = apkPath,
        stage = InjectOutcome.STAGE_PREPARE,
    )

    private fun prepareProviderDex(): File? = prepareFile(PROVIDER_DEX_ASSET, "modbridge_provider.dex")

    private fun prepareFile(assetPath: String, workName: String): File? {
        val bytes = env.readAsset(assetPath) ?: return null
        if (!ensureWorkDir()) return null
        val out = File(env.workDir, workName)
        return try {
            out.writeBytes(bytes)
            out
        } catch (t: Throwable) {
            null
        }
    }

    /** Salin aset LSPatch (loader.dex, metaloader.dex, so/<abi>/liblspatch.so) ke cache. */
    private fun prepareLspatchDir(): File? {
        val loader = env.readAsset("$LSPATCH_ASSET_DIR/loader.dex") ?: return null
        val metaloader = env.readAsset("$LSPATCH_ASSET_DIR/metaloader.dex") ?: return null
        if (!ensureWorkDir()) return null
        val dir = File(env.workDir, "lspatch")
        return try {
            dir.mkdirs()
            File(dir, "loader.dex").writeBytes(loader)
            File(dir, "metaloader.dex").writeBytes(metaloader)
            var arm64 = false
            for (abi in env.listAssets("$LSPATCH_ASSET_DIR/so")) {
                if (abi.isBlank()) continue
                val so = env.readAsset("$LSPATCH_ASSET_DIR/so/$abi/liblspatch.so") ?: continue
                val soDir = File(dir, "so/$abi")
                soDir.mkdirs()
                File(soDir, "liblspatch.so").writeBytes(so)
                if (abi == "arm64-v8a") arm64 = true
            }
            if (!arm64) null else dir
        } catch (t: Throwable) {
            null
        }
    }

    private fun ensureWorkDir(): Boolean {
        val dir = env.workDir
        return dir.isDirectory || dir.mkdirs()
    }

    // ── Signing ─────────────────────────────────────────────────────────────

    private class Signed(val signedPath: String, val signedBytes: Long, val verifiedV1: Boolean, val verifiedV2: Boolean)

    private sealed interface SignOutcome {
        data class Success(val signed: Signed) : SignOutcome
        data class Failure(val failure: InjectOutcome.Failure) : SignOutcome
    }

    /** Sign APK unsigned lalu hapus berkas unsigned (berhasil maupun gagal). */
    private fun signAndCleanup(unsignedPath: String, keystore: ByteArray): SignOutcome {
        val unsigned = File(unsignedPath)
        val result = try {
            signFn(unsignedPath, keystore)
        } catch (t: Throwable) {
            SignResult.Error("Signing APK gagal: ${t.message ?: t.javaClass.simpleName}", t.javaClass.name)
        }
        runCatching { unsigned.delete() }
        return when (result) {
            is SignResult.Success -> SignOutcome.Success(Signed(result.signedPath, result.signedBytes, result.verifiedV1, result.verifiedV2))
            is SignResult.Error -> SignOutcome.Failure(
                InjectOutcome.Failure(
                    code = "sign_failed",
                    message = result.message,
                    detail = result.detail,
                    stage = InjectOutcome.STAGE_SIGN,
                ),
            )
        }
    }

    private fun missingAsset(asset: String): InjectOutcome.Failure = InjectOutcome.Failure(
        code = "asset_missing",
        message = "Aset injeksi tidak ada di aplikasi ($asset).",
        detail = "Jalankan tools/build-inject-assets.sh lalu build ulang APK.",
        stage = InjectOutcome.STAGE_PREPARE,
    )

    private fun missingKeystore(): InjectOutcome.Failure = InjectOutcome.Failure(
        code = "sign_failed",
        message = "Keystore penanda tangan tidak ada di aplikasi.",
        detail = "asset tidak ditemukan: ${ModuleSigner.KEYSTORE_ASSET}",
        stage = InjectOutcome.STAGE_SIGN,
    )

    companion object {
        const val PROVIDER_DEX_ASSET = "modbridge/inject/modbridge_provider.dex"
        const val MODULE_APK_ASSET = "modbridge/inject/tinker_hook_module.apk"
        const val LSPATCH_ASSET_DIR = "lspatch"
        const val LSPATCH_LOADER_ASSET = "lspatch/loader.dex"
        const val LSPATCH_ABIS = "arm64-v8a,armeabi-v7a,x86,x86_64"
    }
}
