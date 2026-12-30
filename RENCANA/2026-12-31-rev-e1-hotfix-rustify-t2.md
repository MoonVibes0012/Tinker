# RENCANA — Rev E.1: Hotfix Rustify T2 (selection & reset flow) — 2026-12-31

## Basis
Rev E head `1e3953a` (fork `prehutao1-wq/Tinker`, PR #1 ke `MoonVibes0012/Tinker`).

## Gejala (tes HP user, APK ExeStart)
- "Semua kandidat app (200)" tampil; checkbox class dicentang → tombol
  **Scaffold Rust** tetap disabled.
- Tidak ada tombol membatalkan pilihan.
- Tidak ada cara mengganti/membatalkan APK setelah laporan T1 tampil.

## Root cause
1. `RustifyScreen` memanggil `restoreCachedReport(context)` di `LaunchedEffect(Unit)`
   setiap kali layar masuk komposisi. Fungsi itu menimpa `_uiState` dengan
   `RustifyUiState.Result(report.cachedApkPath = null)` (baik menimpa laporan
   live maupun memulihkan `files/rustify-last-report.json` tanpa memeriksa
   salinan APK). Tombol Scaffold mensyaratkan `cachedApkPath != null` → tidak
   pernah aktif; teks petunjuk juga hanya tampil saat `selectedClasses` kosong.
2. Key seleksi top-5 diturunkan lokal di UI (`descriptorKey()` dari `fullName`),
   bukan descriptor kanonik Rust → risiko mismatch dengan CSV `generateBlueprint`.
3. `selectAllAppClasses` mengambil descriptor apa adanya (bisa kosong untuk
   laporan lama), tanpa filter framework/duplikat.
4. `generateBlueprint` tidak punya `finally`/token anti-stale → state bisa
   nyangkut di `Generating` atau hasil lama menimpa pilihan baru.
5. Tidak ada reset pilihan/APK; cache zip dihapus juga saat simpan gagal.

## Perubahan (commit sequence)
1. `[rust]` `descriptor` kanonik di `CandidateJson` + `PortabilityJson`
   (`AppClassJson` sudah punya sejak rev E) + normalisasi descriptor
   default-package di `scaffold_gen` + tes.
2. `[data]` parse `descriptor` di `HotCandidate`/`PortabilityEntry`; properti
   `selectionKey`/`selectable` di model; fallback JSON lama; tes.
3. `[rustify]` ViewModel: `onAnalysisSuccess` satu jalur `cachedApkPath`,
   restore hanya saat Idle + APK cache ada, `canScaffold`, generate token +
   `finally`, zip cache dihapus hanya saat simpan sukses.
4. `[rustify]` UI: chip "N dipilih" + tombol "Batalkan pilihan"; "Pilih semua
   (maks 50)" memakai `AppClassCandidate` (filter non-framework).
5. `[rustify]` UI: tombol "Ganti APK" di header laporan + BackHandler saat
   Result/Error → `reset(context)`; state awal "Pilih APK".
6. `[test]` Kotlin unit test selection/toggle/select-all/generate CSV/error/
   exception/clear/reset + `ApkPicker.findLatestApk`.
7. `[docs]` README §T2 hotfix E.1, AGENTS_GUIDE, file ini.
8. `[ci]` nama artefak `tinker-revE1-debug-apk`.

## Keputusan UX (didokumentasikan)
- **Ganti APK** → reset penuh ke `Idle` (tombol "Pilih APK" tampil), TIDAK
  langsung membuka SAF picker: user melihat state ter-reset dan memilih APK
  lain dengan sengaja.
- **Back sistem** saat laporan/error Rustify tampil → `reset()` (tutup laporan,
  kembali ke Idle). Back saat Idle/Loading tetap ke Home seperti sebelumnya.
  Panah back di header tetap langsung ke Home.
- **Batalkan pilihan** hanya mengosongkan `selectedClasses` + `blueprintState`;
  APK, laporan T1, dan `app_classes` tetap.
- **Tutup** kartu blueprint (Ready/Error) mempertahankan pilihan user.

## Non-goal
T3/Rev F, FastLog, Home, Settings, design tokens, minSdk 26, struktur ZIP
blueprint, Export JSON T1. Uji HP tetap dilakukan user.

## Gate
- `cargo test` + `cargo clippy --all-targets -- -D warnings`
- `./gradlew --no-daemon testDebugUnitTest`
- CI fork (`workflow_dispatch`) 3/3 hijau; artefak `tinker-revE1-debug-apk`.
