package com.tinker.app.feature.submodule

import com.tinker.app.data.submodule.AbiScan
import com.tinker.app.data.submodule.CachedApk
import com.tinker.app.data.submodule.InsertResult
import com.tinker.app.data.submodule.InsertSummary
import com.tinker.app.data.submodule.ModuleSigner
import com.tinker.app.data.submodule.SignResult
import com.tinker.app.data.submodule.SubmoduleEnv
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.IOException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Tes JVM Rev F — [SubmoduleViewModel]: katalog modul dari assets, pilih APK
 * (scan ABI → canInsert), pipeline insert → sign → Done, semua jalur error
 * (insert gagal, keystore/modul hilang, sign gagal, exception), simpan via
 * SAF (cache dihapus di finally), reset & state saat Inserting.
 *
 * Tanpa Android: [SubmoduleEnv] palsu + fungsi copy/save/insert/sign palsu;
 * `SubmoduleApk.scanAbis` asli dijalankan pada berkas ZIP nyata.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SubmoduleViewModelTest {

    private val dispatcher = UnconfinedTestDispatcher()
    private lateinit var root: File
    private lateinit var cacheDir: File
    private lateinit var sourceDir: File

    private val soBytes = byteArrayOf(0x7f, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte(), 9, 8, 7)
    private val keystoreBytes = byteArrayOf(1, 2, 3, 4)
    private val moduleJson = """
        {"id":"opt","name":"Optimization helper","version":"0.1.0","abi":"arm64-v8a",
         "size":${soBytes.size},"sha256":"${"ab".repeat(32)}",
         "exports":["tinker_opt_version (C ABI)","OptBridge.ping","OptBridge.checksum"]}
    """.trimIndent()

    private class FakeEnv(
        override val cacheDir: File,
        private val assets: Map<String, ByteArray>,
    ) : SubmoduleEnv {
        override fun readAsset(path: String): ByteArray? = assets[path]
        override fun listAssets(dir: String): List<String> =
            assets.keys.filter { it.startsWith("$dir/") }
                .map { it.removePrefix("$dir/").substringBefore('/') }
                .filter { it.isNotEmpty() }
                .distinct()
    }

    private fun assets(
        withKeystore: Boolean = true,
        withSo: Boolean = true,
    ): Map<String, ByteArray> = buildMap {
        if (withKeystore) put(ModuleSigner.KEYSTORE_ASSET, keystoreBytes)
        put("modules/opt/module.json", moduleJson.toByteArray())
        if (withSo) put("modules/arm64-v8a/libtinker_opt.so", soBytes)
    }

    private fun writeZip(name: String, entries: List<String>): File {
        val file = File(sourceDir, name)
        ZipOutputStream(file.outputStream().buffered()).use { out ->
            for (e in entries) {
                out.putNextEntry(ZipEntry(e))
                out.write(byteArrayOf(1, 2, 3))
                out.closeEntry()
            }
        }
        return file
    }

    /** Meniru SAF copy: sumber file + uri yang diterima + override hasil (gagal/sukses). */
    private class CopyRecorder {
        val uris = mutableListOf<String>()
        var source: File? = null
        var preset: Result<CachedApk>? = null
    }

    private data class SignCall(val unsignedPath: String, val keystore: ByteArray)

    private class Harness(
        val vm: SubmoduleViewModel,
        val env: FakeEnv,
        val inserted: MutableList<List<String>>,
        val signed: MutableList<SignCall>,
        val saved: MutableList<Pair<String, String>>,
    )

    private lateinit var recorder: CopyRecorder

    private fun newHarness(
        envAssets: Map<String, ByteArray>,
        rec: CopyRecorder,
        insertBehavior: ((String, String, String, String) -> InsertResult)?,
        signBehavior: ((String, ByteArray) -> SignResult)?,
        saveBehavior: (suspend (File, String) -> Result<Unit>)?,
        ioDispatcher: CoroutineDispatcher,
    ): Harness {
        val env = FakeEnv(cacheDir, envAssets)
        val inserted = mutableListOf<List<String>>()
        val signed = mutableListOf<SignCall>()
        val saved = mutableListOf<Pair<String, String>>()
        val target = File(cacheDir, "picked-1.apk")
        val vm = SubmoduleViewModel(
            env = env,
            copyFn = { uri ->
                rec.uris += uri
                val preset = rec.preset
                if (preset != null) {
                    preset
                } else {
                    val src = rec.source ?: error("source belum diatur")
                    cacheDir.mkdirs()
                    src.copyTo(target, overwrite = true)
                    Result.success(CachedApk(src.name, target.absolutePath, target.length()))
                }
            },
            saveFn = { file, uri ->
                val behavior = saveBehavior
                if (behavior != null) {
                    behavior(file, uri)
                } else {
                    saved += file.absolutePath to uri
                    Result.success(Unit)
                }
            },
            insertFn = { apkPath, moduleId, soPath, jsonPath ->
                inserted += listOf(apkPath, moduleId, soPath, jsonPath)
                val behavior = insertBehavior
                if (behavior != null) {
                    behavior(apkPath, moduleId, soPath, jsonPath)
                } else {
                    val unsigned = File(File(apkPath).parentFile, "unsigned-1.apk")
                    unsigned.writeBytes(byteArrayOf(5, 6, 7, 8, 9, 10))
                    InsertResult.Success(
                        InsertSummary(
                            unsignedPath = unsigned.absolutePath,
                            module = moduleId,
                            abi = "arm64-v8a",
                            inputBytes = File(apkPath).length(),
                            outputBytes = unsigned.length(),
                            warnings = emptyList(),
                        ),
                    )
                }
            },
            signFn = { unsignedPath, keystore ->
                signed += SignCall(unsignedPath, keystore)
                val behavior = signBehavior
                if (behavior != null) {
                    behavior(unsignedPath, keystore)
                } else {
                    val input = File(unsignedPath)
                    val out = File(input.parentFile, "signed-1.apk")
                    out.writeBytes(input.readBytes() + byteArrayOf(0x51, 0x52))
                    SignResult.Success(out.absolutePath, out.length(), verifiedV1 = true, verifiedV2 = true)
                }
            },
            ioDispatcher = ioDispatcher,
        )
        return Harness(vm, env, inserted, signed, saved)
    }

    private fun harness(
        envAssets: Map<String, ByteArray> = assets(),
        insertBehavior: ((String, String, String, String) -> InsertResult)? = null,
        signBehavior: ((String, ByteArray) -> SignResult)? = null,
        saveBehavior: (suspend (File, String) -> Result<Unit>)? = null,
        ioDispatcher: CoroutineDispatcher = dispatcher,
    ): Harness {
        recorder = CopyRecorder()
        return newHarness(envAssets, recorder, insertBehavior, signBehavior, saveBehavior, ioDispatcher)
    }

    private fun Harness.pickApk(
        name: String = "target.apk",
        entries: List<String> = listOf("AndroidManifest.xml", "lib/arm64-v8a/libfoo.so"),
    ) {
        recorder.source = writeZip(name, entries)
        vm.onApkPicked("content://test/$name")
    }

    /** State Done lewat pipeline sukses penuh (APK + modul opt dipilih + insert). */
    private fun Harness.done(): SubmoduleUiState.Done {
        pickApk()
        assertTrue(vm.selectModule("opt"))
        vm.insert()
        val state = vm.uiState.value
        assertTrue("state harus Done, tapi $state", state is SubmoduleUiState.Done)
        return state as SubmoduleUiState.Done
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        root = File(System.getProperty("java.io.tmpdir"), "tinker-subvm-test-" + System.nanoTime())
        cacheDir = File(root, "cache/submodule").apply { mkdirs() }
        sourceDir = File(root, "source").apply { mkdirs() }
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        root.deleteRecursively()
    }

    // ── Katalog & tombol ────────────────────────────────────────────────────

    @Test
    fun init_memuat_modul_dari_assets_dan_state_awal() {
        val h = harness()
        assertEquals(listOf("opt"), h.vm.modules.value.map { it.id })
        val opt = h.vm.modules.value.single()
        assertEquals("Optimization helper", opt.name)
        assertEquals("0.1.0", opt.version)
        assertEquals("arm64-v8a", opt.abi)
        assertEquals(soBytes.size.toLong(), opt.sizeBytes)
        assertEquals("modules/arm64-v8a/libtinker_opt.so", opt.soAssetPath)
        assertNull(h.vm.selectedModuleId.value)
        assertEquals(TargetApkState.None, h.vm.apkState.value)
        assertEquals(SubmoduleUiState.Idle, h.vm.uiState.value)
        assertFalse(
            canInsert(h.vm.apkState.value, h.vm.selectedModuleId.value, h.vm.modules.value, h.vm.uiState.value),
        )
    }

    @Test
    fun select_module_menolak_id_tak_dikenal() {
        val h = harness()
        assertTrue(h.vm.selectModule("opt"))
        assertEquals("opt", h.vm.selectedModuleId.value)
        assertFalse(h.vm.selectModule("tidak-ada"))
        assertEquals("opt", h.vm.selectedModuleId.value)
    }

    @Test
    fun katalog_kosong_tidak_crash_dan_tidak_bisa_insert() {
        val h = harness(envAssets = emptyMap())
        assertTrue(h.vm.modules.value.isEmpty())
        assertFalse(h.vm.selectModule("opt"))
        assertFalse(canInsert(h.vm.apkState.value, "opt", h.vm.modules.value, h.vm.uiState.value))
    }

    // ── Pilih APK target ────────────────────────────────────────────────────

    @Test
    fun pilih_apk_arm64_menjadi_ready_dan_bisa_insert_setelah_modul_dipilih() {
        val h = harness()
        h.pickApk("arm64.apk")
        val apk = h.vm.apkState.value
        assertTrue("state: $apk", apk is TargetApkState.Ready)
        apk as TargetApkState.Ready
        assertEquals("arm64.apk", apk.apk.displayName)
        assertEquals(File(cacheDir, "picked-1.apk").absolutePath, apk.apk.cachePath)
        assertEquals(listOf("content://test/arm64.apk"), recorder.uris)
        val scan = apk.scan as AbiScan.Ok
        assertEquals(listOf("arm64-v8a"), scan.abis)
        assertTrue(apk.insertable)
        assertFalse("belum pilih modul", canInsert(apk, h.vm.selectedModuleId.value, h.vm.modules.value, h.vm.uiState.value))
        h.vm.selectModule("opt")
        assertTrue(canInsert(apk, h.vm.selectedModuleId.value, h.vm.modules.value, h.vm.uiState.value))
    }

    @Test
    fun pilih_apk_tanpa_native_lib_tetap_bisa_insert() {
        val h = harness()
        h.pickApk("nolib.apk", listOf("AndroidManifest.xml", "classes.dex"))
        val apk = h.vm.apkState.value as TargetApkState.Ready
        assertTrue((apk.scan as AbiScan.Ok).abis.isEmpty())
        assertTrue(apk.insertable)
        assertTrue(h.vm.selectModule("opt"))
        assertTrue(canInsert(apk, "opt", h.vm.modules.value, h.vm.uiState.value))
    }

    @Test
    fun pilih_apk_hanya_armeabi_v7a_ditolak_abi_unsupported() {
        val h = harness()
        h.pickApk("v7a.apk", listOf("AndroidManifest.xml", "lib/armeabi-v7a/libfoo.so"))
        val apk = h.vm.apkState.value as TargetApkState.Ready
        val scan = apk.scan as AbiScan.Ok
        assertEquals(listOf("armeabi-v7a"), scan.abis)
        assertFalse(scan.supported)
        assertFalse(apk.insertable)
        assertTrue(h.vm.selectModule("opt"))
        assertFalse(canInsert(apk, "opt", h.vm.modules.value, h.vm.uiState.value))
        // insert() tidak boleh berjalan saat canInsert false.
        h.vm.insert()
        assertEquals(SubmoduleUiState.Idle, h.vm.uiState.value)
        assertTrue(h.inserted.isEmpty())
    }

    @Test
    fun pilih_berkas_bukan_zip_menjadi_scan_invalid() {
        val h = harness()
        recorder.preset = Result.success(
            CachedApk("teks.apk", File(sourceDir, "teks.apk").apply { writeText("bukan zip") }.absolutePath, 9),
        )
        h.vm.onApkPicked("content://test/teks.apk")
        val apk = h.vm.apkState.value as TargetApkState.Ready
        assertTrue(apk.scan is AbiScan.Invalid)
        assertFalse(apk.insertable)
        assertFalse(canInsert(apk, "opt", h.vm.modules.value, h.vm.uiState.value))
    }

    @Test
    fun salin_apk_gagal_menjadi_CopyFailed() {
        val h = harness()
        recorder.preset = Result.failure(IOException("stream tidak bisa dibuka"))
        h.vm.onApkPicked("content://test/rusak.apk")
        val state = h.vm.apkState.value
        assertTrue("state: $state", state is TargetApkState.CopyFailed)
        assertEquals("stream tidak bisa dibuka", (state as TargetApkState.CopyFailed).message)
        assertEquals(SubmoduleUiState.Idle, h.vm.uiState.value)
    }

    // ── Pipeline insert → sign ──────────────────────────────────────────────

    @Test
    fun insert_sukses_menghasilkan_Done_dengan_metadata_lengkap() {
        val h = harness()
        h.pickApk("arm64.apk")
        assertTrue(h.vm.selectModule("opt"))
        val apkPath = (h.vm.apkState.value as TargetApkState.Ready).apk.cachePath

        h.vm.insert()

        val done = h.vm.uiState.value as SubmoduleUiState.Done
        val r = done.result
        assertEquals(SaveState.Idle, done.save)
        assertEquals(File(cacheDir, "signed-1.apk").absolutePath, r.signedPath)
        assertTrue(File(r.signedPath).isFile)
        assertFalse("unsigned antara dihapus", File(cacheDir, "unsigned-1.apk").exists())
        assertEquals("arm64.apk", r.sourceName)
        assertEquals("opt", r.moduleId)
        assertEquals("Optimization helper", r.moduleName)
        assertEquals("0.1.0", r.moduleVersion)
        assertEquals("arm64-v8a", r.abi)
        assertEquals(File(apkPath).length(), r.inputBytes)
        assertEquals(File(r.signedPath).length(), r.outputBytes)
        assertEquals(8L, r.outputBytes) // 6 byte unsigned + 2 byte "signature" palsu
        assertEquals(ModuleSigner.SIGNING_KEY_LABEL, r.signingKeyLabel)
        assertEquals("Tinker personal (debug)", r.signingKeyLabel)
        assertTrue(r.verifiedV1 && r.verifiedV2)
        assertTrue(r.warnings.isEmpty())

        // Argumen JNI: apk cache asli, id modul, path absolut .so + json di cache.
        assertEquals(1, h.inserted.size)
        val call = h.inserted.single()
        assertEquals(apkPath, call[0])
        assertEquals("opt", call[1])
        assertEquals(File(cacheDir, "module-opt.so").absolutePath, call[2])
        assertEquals(File(cacheDir, "module-opt.json").absolutePath, call[3])
        assertArrayEquals(soBytes, File(call[2]).readBytes())
        assertEquals(moduleJson, File(call[3]).readText())

        // Signer menerima APK unsigned + byte keystore dari asset.
        assertEquals(1, h.signed.size)
        assertEquals(File(cacheDir, "unsigned-1.apk").absolutePath, h.signed.single().unsignedPath)
        assertArrayEquals(keystoreBytes, h.signed.single().keystore)
    }

    @Test
    fun insert_warning_replaced_existing_diteruskan_ke_hasil() {
        val h = harness(
            insertBehavior = { apkPath, moduleId, _, _ ->
                val unsigned = File(File(apkPath).parentFile, "unsigned-9.apk")
                unsigned.writeBytes(byteArrayOf(1, 2, 3))
                InsertResult.Success(
                    InsertSummary(
                        unsignedPath = unsigned.absolutePath,
                        module = moduleId,
                        abi = "arm64-v8a",
                        inputBytes = File(apkPath).length(),
                        outputBytes = 3,
                        warnings = listOf("replaced_existing"),
                    ),
                )
            },
        )
        val done = h.done()
        assertEquals(listOf("replaced_existing"), done.result.warnings)
        assertFalse(File(cacheDir, "unsigned-9.apk").exists())
        assertTrue(File(done.result.signedPath).isFile)
    }

    @Test
    fun insert_error_native_menjadi_Failed_dan_tidak_memanggil_signer() {
        val h = harness(
            insertBehavior = { _, _, _, _ ->
                InsertResult.Error(
                    code = "abi_unsupported",
                    message = "APK hanya punya armeabi-v7a.",
                    detail = "abis=[armeabi-v7a]",
                    location = "module_inserter.rs:210",
                )
            },
        )
        h.pickApk()
        h.vm.selectModule("opt")
        h.vm.insert()
        val failed = h.vm.uiState.value as SubmoduleUiState.Failed
        assertEquals("abi_unsupported", failed.code)
        assertEquals("APK hanya punya armeabi-v7a.", failed.message)
        assertTrue(h.signed.isEmpty())
        val detail = JSONObject(failed.detailJson!!)
        assertEquals("abi_unsupported", detail.getString("code"))
        assertEquals("abis=[armeabi-v7a]", detail.getString("detail"))
        assertEquals("module_inserter.rs:210", detail.getString("location"))
        assertEquals("insert", detail.getString("stage"))
        assertEquals("target.apk", detail.getString("file_name"))
        assertEquals("opt", detail.getString("module_id"))
        assertTrue(detail.getLong("input_bytes") > 0)
    }

    @Test
    fun sign_gagal_menjadi_sign_failed_dan_unsigned_dihapus() {
        val h = harness(
            signBehavior = { _, _ ->
                SignResult.Error("Verifikasi APK hasil sign gagal.", "v1=false, v2=true")
            },
        )
        h.pickApk()
        h.vm.selectModule("opt")
        h.vm.insert()
        val failed = h.vm.uiState.value as SubmoduleUiState.Failed
        assertEquals("sign_failed", failed.code)
        assertEquals("Verifikasi APK hasil sign gagal.", failed.message)
        assertFalse(File(cacheDir, "unsigned-1.apk").exists())
        assertFalse(File(cacheDir, "signed-1.apk").exists())
        val detail = JSONObject(failed.detailJson!!)
        assertEquals("sign_failed", detail.getString("code"))
        assertEquals("sign", detail.getString("stage"))
        assertEquals("v1=false, v2=true", detail.getString("detail"))
        assertEquals("opt", detail.getString("module_id"))
    }

    @Test
    fun signer_melempar_exception_menjadi_sign_failed() {
        val h = harness(signBehavior = { _, _ -> throw IllegalStateException("apksig meledak") })
        h.pickApk()
        h.vm.selectModule("opt")
        h.vm.insert()
        val failed = h.vm.uiState.value as SubmoduleUiState.Failed
        assertEquals("sign_failed", failed.code)
        assertTrue(failed.message.contains("apksig meledak"))
        assertFalse(File(cacheDir, "unsigned-1.apk").exists())
    }

    @Test
    fun insertFn_melempar_exception_menjadi_panic() {
        val h = harness(insertBehavior = { _, _, _, _ -> throw RuntimeException("JNI error") })
        h.pickApk()
        h.vm.selectModule("opt")
        h.vm.insert()
        val failed = h.vm.uiState.value as SubmoduleUiState.Failed
        assertEquals("panic", failed.code)
        assertTrue(failed.message.contains("JNI error"))
        assertEquals("insert", JSONObject(failed.detailJson!!).getString("stage"))
    }

    @Test
    fun keystore_asset_hilang_menjadi_sign_failed_tanpa_insert() {
        val h = harness(envAssets = assets(withKeystore = false))
        h.pickApk()
        h.vm.selectModule("opt")
        h.vm.insert()
        val failed = h.vm.uiState.value as SubmoduleUiState.Failed
        assertEquals("sign_failed", failed.code)
        assertTrue(failed.message.contains("Keystore"))
        assertEquals("sign", JSONObject(failed.detailJson!!).getString("stage"))
        assertTrue(h.inserted.isEmpty())
        assertTrue(h.signed.isEmpty())
    }

    @Test
    fun so_modul_hilang_menjadi_module_missing_tanpa_insert() {
        val h = harness(envAssets = assets(withSo = false))
        h.pickApk()
        h.vm.selectModule("opt")
        h.vm.insert()
        val failed = h.vm.uiState.value as SubmoduleUiState.Failed
        assertEquals("module_missing", failed.code)
        assertTrue(failed.message.contains("libtinker_opt.so"))
        assertTrue(h.inserted.isEmpty())
    }

    @Test
    fun json_modul_hilang_saat_materialisasi_menjadi_module_missing() {
        val env = FakeEnv(cacheDir, assets())
        var jsonReads = 0
        val inserted = mutableListOf<List<String>>()
        val vm = SubmoduleViewModel(
            env = object : SubmoduleEnv {
                override val cacheDir: File get() = env.cacheDir
                override fun readAsset(path: String): ByteArray? {
                    if (path == "modules/opt/module.json") {
                        jsonReads += 1
                        // panggilan pertama = katalog (init), kedua = materialisasi insert → hilang
                        return if (jsonReads == 1) moduleJson.toByteArray() else null
                    }
                    return env.readAsset(path)
                }
                override fun listAssets(dir: String): List<String> = env.listAssets(dir)
            },
            copyFn = { _ ->
                val src = writeZip("json-hilang.apk", listOf("lib/arm64-v8a/liba.so"))
                cacheDir.mkdirs()
                val target = File(cacheDir, "picked-1.apk")
                src.copyTo(target, overwrite = true)
                Result.success(CachedApk("json-hilang.apk", target.absolutePath, target.length()))
            },
            saveFn = { _, _ -> Result.success(Unit) },
            insertFn = { a, b, c, d -> inserted += listOf(a, b, c, d); InsertResult.Error("x", "x") },
            signFn = { _, _ -> SignResult.Error("x") },
            ioDispatcher = dispatcher,
        )
        vm.onApkPicked("content://test/json-hilang.apk")
        assertTrue(vm.selectModule("opt"))
        vm.insert()
        val failed = vm.uiState.value as SubmoduleUiState.Failed
        assertEquals("module_missing", failed.code)
        assertTrue(failed.message.contains("module.json"))
        assertTrue(inserted.isEmpty())
        assertEquals(2, jsonReads)
    }

    @Test
    fun insert_kedua_diabaikan_saat_bukan_idle() {
        val h = harness()
        h.pickApk()
        h.vm.selectModule("opt")
        h.vm.insert()
        assertTrue(h.vm.uiState.value is SubmoduleUiState.Done)
        // insert kedua saat Done tidak melakukan apa-apa.
        h.vm.insert()
        assertEquals(1, h.inserted.size)
        assertEquals(1, h.signed.size)
        // Pilihan modul dikunci saat bukan Idle.
        assertFalse(h.vm.selectModule("opt"))
    }

    @Test
    fun reset_menghapus_cache_dan_mengosongkan_state() {
        val h = harness()
        val done = h.done()
        assertTrue(File(done.result.signedPath).isFile)
        h.vm.reset()
        assertEquals(SubmoduleUiState.Idle, h.vm.uiState.value)
        assertEquals(TargetApkState.None, h.vm.apkState.value)
        assertNull(h.vm.selectedModuleId.value)
        assertTrue(cacheDir.listFiles().orEmpty().isEmpty())
        assertEquals(listOf("opt"), h.vm.modules.value.map { it.id })
    }

    @Test
    fun reset_diabaikan_saat_Inserting() {
        val io = StandardTestDispatcher()
        val h = harness(ioDispatcher = io)
        io.scheduler.advanceUntilIdle() // modul termuat dari assets
        recorder.source = writeZip("target.apk", listOf("AndroidManifest.xml", "lib/arm64-v8a/libfoo.so"))
        h.vm.onApkPicked("content://test/target.apk")
        io.scheduler.advanceUntilIdle() // scan ABI selesai → Ready
        assertTrue(h.vm.apkState.value is TargetApkState.Ready)
        assertTrue(h.vm.selectModule("opt"))

        h.vm.insert()
        assertEquals("state harus Inserting selama kerja native", SubmoduleUiState.Inserting, h.vm.uiState.value)
        h.vm.reset() // diabaikan saat Inserting
        assertEquals(SubmoduleUiState.Inserting, h.vm.uiState.value)
        assertTrue(h.vm.apkState.value is TargetApkState.Ready)

        io.scheduler.advanceUntilIdle()
        assertTrue(h.vm.uiState.value is SubmoduleUiState.Done)
        assertEquals(1, h.inserted.size)
    }

    @Test
    fun pilih_apk_baru_reset_hasil_lama_dan_pilihan_modul() {
        val h = harness()
        h.done()
        assertEquals("opt", h.vm.selectedModuleId.value)
        // APK baru: onApkPicked → hasil lama + pilihan modul langsung di-reset.
        recorder.source = writeZip("baru.apk", listOf("AndroidManifest.xml"))
        h.vm.onApkPicked("content://test/baru.apk")
        assertEquals(SubmoduleUiState.Idle, h.vm.uiState.value)
        val apk = h.vm.apkState.value as TargetApkState.Ready
        assertEquals("baru.apk", apk.apk.displayName)
        assertNull(h.vm.selectedModuleId.value)
        assertFalse(canInsert(apk, null, h.vm.modules.value, h.vm.uiState.value))
        // Pilih ulang modul → tombol aktif kembali.
        assertTrue(h.vm.selectModule("opt"))
        assertTrue(canInsert(apk, "opt", h.vm.modules.value, h.vm.uiState.value))
    }

    // ── Simpan APK (SAF) ────────────────────────────────────────────────────

    @Test
    fun saveResult_sukses_menyalin_berkas_lalu_menghapus_cache_di_finally() {
        val h = harness()
        val done = h.done()
        val signedFile = File(done.result.signedPath)
        val expectedBytes = signedFile.readBytes()

        h.vm.saveResult("content://test/simpan.apk")

        val after = h.vm.uiState.value as SubmoduleUiState.Done
        assertEquals(SaveState.Saved, after.save)
        assertFalse("cache signed dihapus setelah simpan", signedFile.exists())
        assertEquals(1, h.saved.size)
        assertEquals(signedFile.absolutePath, h.saved.single().first)
        assertEquals("content://test/simpan.apk", h.saved.single().second)
        assertEquals(8, expectedBytes.size)
        assertFalse(canSave(after))
        // Simpan kedua diabaikan.
        h.vm.saveResult("content://test/simpan2.apk")
        assertEquals(1, h.saved.size)
    }

    @Test
    fun saveResult_gagal_tetap_menghapus_cache_dan_menampilkan_pesan() {
        val h = harness(saveBehavior = { _, _ -> Result.failure(IOException("penyimpanan penuh")) })
        val done = h.done()
        val signedFile = File(done.result.signedPath)
        h.vm.saveResult("content://test/simpan.apk")
        val after = h.vm.uiState.value as SubmoduleUiState.Done
        val save = after.save
        assertTrue("save: $save", save is SaveState.Failed)
        assertEquals("penyimpanan penuh", (save as SaveState.Failed).message)
        assertFalse(signedFile.exists())
        assertFalse(canSave(after))
    }

    @Test
    fun saveResult_diabaikan_bila_bukan_Done() {
        val h = harness()
        h.vm.saveResult("content://test/x.apk")
        assertTrue(h.saved.isEmpty())
        assertEquals(SubmoduleUiState.Idle, h.vm.uiState.value)
    }

    @Test
    fun suggestedSaveName_memakai_nama_apk_target() {
        val h = harness()
        h.pickApk("Game Boost!.apk")
        h.vm.selectModule("opt")
        h.vm.insert()
        val name = h.vm.suggestedSaveName()
        assertTrue("nama: $name", name.startsWith("tinker-Game_Boost-"))
        assertTrue(name.endsWith(".apk"))
        // Saat bukan Done tetap nama aman.
        h.vm.reset()
        assertTrue(h.vm.suggestedSaveName().matches(Regex("tinker-app-\\d+\\.apk")))
    }
}
