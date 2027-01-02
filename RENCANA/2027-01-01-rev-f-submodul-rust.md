# RENCANA — Rev F: Submodul Rust (sisipkan modul .so + re-sign) — 2027-01-01

## Basis
Rev E.1 head `f54f486` (fork `prehutao1-wq/Tinker`, PR #1 ke `MoonVibes0012/Tinker`).
PR #1 berstatus merged/closed (2026-12-30) pada head tersebut; rev F dikerjakan langsung
di fork `main`.

## Scope (fitur baru saja)
Pilih APK target → pilih modul Rust prebuilt (`opt`) → sisipkan `.so` + metadata ke APK →
re-sign dengan kunci personal → simpan APK hasil via SAF.

Tidak menyentuh: FastLog, Rustify, Settings, design token, minSdk 26.
Home hanya: kartu ke-3 "Submodul Rust" + navigasi `TinkerScreen.Submodule`.

## Batas jujur (UI + README)
- Re-sign mengubah signature → app asli harus di-uninstall (data hilang), tidak bisa update
  dari Play, app dengan signature check bisa menolak.
- Modul hanya aktif jika app target memanggil `System.loadLibrary("tinker_opt")` / punya
  kode JNI; APK arbitrary tetap dapat `.so` tetapi inert bila tidak di-load.
- Rev F hanya arm64-v8a. APK dengan native lib tetapi tanpa `lib/arm64-v8a/` → ditolak
  `abi_unsupported`. APK tanpa native lib sama sekali → boleh (arm64-v8a ditambahkan).
- Modul `opt` = Optimization helper (version, ping, checksum/fast-compare); BUKAN klaim
  speedup.

## Commit sequence (parse → edit → serialize → commit → push → verify CI)
1. `[rust]` crate `native/rust-modules/opt` (cdylib `libtinker_opt.so`) + `tools/build-modules.sh`
   + `module.json` statis + `.gitignore` + job CI `build-module-opt` (artifact
   `tinker-module-opt`). **b7f8143** — CI run 53146274000 hijau.
2. `[rust]` `module_inserter.rs` + JNI `insertModuleUnsigned(apkPath, moduleId,
   moduleSoPath, moduleJsonPath)` + `TinkerNative` declaration + `tests/module_inserter.rs`
   (13 tes). **ebd3a37** — CI run 53146666514 hijau.
3. `[ci]` `build-apk`: needs `build-module-opt`, download artifact, salin `.so` ke
   `assets/modules/arm64-v8a/`, `./tools/build-modules.sh --meta`, verifikasi aset terkemas,
   artifact `tinker-revF-debug-apk`. **3e24ab4** — CI run 53146941602 hijau.
4. `[submodule]` re-sign: `apksig:8.5.2`, keystore PKCS12 personal
   `assets/signing/tinker-module-signer.p12` (alias `tinker-module`, password
   `tinker-module-debug` — bukan secret), `ModuleSigner.kt` (v1+v2, minSdk 26, align
   16384, verifikasi `ApkVerifier`), `ModuleSignerTest.kt`. **24f98fb**.
5. `[submodule]` data layer Kotlin: `SubmoduleBridge.kt`, `ModuleCatalog.kt`,
   `SubmoduleEnv.kt`, `SubmoduleApk.kt` + tes JVM (`SubmoduleBridgeTest`,
   `ModuleCatalogTest`, `SubmoduleApkTest`) + `TinkerNative.insertModuleUnsigned`.
6. `[submodule]` `SubmoduleUiState.kt`, `SubmoduleErrorDetail.kt`, `SubmoduleViewModel.kt`
   + `SubmoduleViewModelTest.kt`.
7. `[home]`/`[submodule]` `ic_module.xml`, kartu ke-3 Home (paper-2, tile ink), navigasi
   `TinkerScreen.Submodule`, `SubmoduleScreen.kt`.
8. `[docs]` README §Submodul Rust, AGENTS_GUIDE, file ini.

## Keputusan desain
- **Bentuk JNI**: `insertModuleUnsigned` menerima 4 string (APK + id modul + path absolut
  `.so` + path absolut `module.json`). Kotlin yang menyalin aset modul ke cache; Rust tidak
  membaca AssetManager. Output `unsigned-<ts>.apk` ditulis di folder APK input
  (`cacheDir/submodule`), lalu `ModuleSigner` menulis `signed-<ts>.apk` di folder yang sama.
- **ABI**: Kotlin scan ringan (`java.util.zip`) hanya untuk info kartu APK; keputusan
  otoritatif tetap di Rust (`abi_unsupported`). UI menonaktifkan tombol lebih awal untuk
  APK yang jelas hanya ABI lain.
- **Signature lama**: semua entri `META-INF/*.SF`, `*.RSA`, `*.DSA`, `*.EC`, `MANIFEST.MF`
  dibuang; apksig membuat signature v1 + v2 baru. Entri `.so` STORED di-align 16384 byte
  (halaman 16 KB) — termasuk entri STORED lain yang disalin.
- **Verifikasi signing**: `ApkVerifier` di platform 21 (v1 + v2) dan 26 (v2); cert penanda
  tangan harus sama dengan cert keystore. Semua kegagalan → `sign_failed`.
- **State**: phase `Idle / Inserting / Done(result, save) / Failed(code, message,
  detailJson)` + `TargetApkState` + daftar modul + `selectedModuleId`. `canInsert` =
  Idle + APK Ready & ABI didukung + modul dipilih. `canSave` = Done & SaveState.Idle.
- **Simpan**: SAF `CreateDocument` mime `application/vnd.android.package-archive`; salin dari
  cache lalu hapus berkas signed di `finally` (berhasil maupun gagal); hasil
  `SaveState.Saved` / `Failed(message)`.
- **Back**: Done/Failed → `reset()` ke Idle; Inserting → ditahan; Idle → Home (handler
  MainActivity). "Ganti APK" = `reset()` penuh (state + cache). Pilih APK baru me-reset
  hasil/error lama + mengosongkan pilihan modul. Pilihan modul hanya bisa diubah saat
  phase Idle (dikunci saat Inserting/Done/Failed).
- **Keystore**: publik & terdokumentasi (bukan secret) untuk debug/signing personal; label
  UI "Tinker personal (debug)"; tidak untuk produksi.

## Tes
- `native/rust`: 95 tes (68 unit + 2 analyzer + 13 module_inserter + 12 scaffold_gen),
  clippy bersih.
- `native/rust-modules/opt`: 5 tes, clippy bersih.
- Kotlin JVM: 146 tes, 0 gagal (baru 53: ModuleSigner 5, SubmoduleBridge 8, ModuleCatalog 5,
  SubmoduleApk 10, SubmoduleViewModel 25).

## Hasil akhir
- Head fork (kode rev F): `1275aaf89230bc0c3f71e43c742f80578a360ba4` — 7 commit di atas
  `f54f486` (commit dokumen rev F menyusul tepat di atasnya).
- CI fork untuk head kode tsb:
  https://github.com/prehutao1-wq/Tinker/actions/runs/53148976337 — `unit-test`,
  `build-native`, `build-module-opt`, `build-apk` semua hijau.
- PR #1 upstream (`MoonVibes0012/Tinker`): merged/closed 2026-12-30T19:23:04Z, head
  `prehutao1-wq:main` @ `f54f486`. Token hanya punya izin `pull` di upstream (read-only) —
  rev F dikerjakan di fork; PR baru dari fork dilaporkan di jawaban akhir.
