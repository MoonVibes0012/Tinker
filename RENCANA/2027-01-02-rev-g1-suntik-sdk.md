# RENCANA — Rev G.1: Suntik SDK (paksa) dua mode + fix chip status — 2027-01-02

## Basis
Rev G head `e1fe874` (fork `prehutao1-wq/Tinker`, PR #2 ke `MoonVibes0012/Tinker`).
Rekomendasi teknis: LSPatch sebagai engine hook non-root (paling fleksibel & seimbang vs
smali patch / Frida Gadget).

## Scope
- Fix layout chip status kartu Target (bug HP "App/ly/ters/edi/a").
- "Suntik SDK (paksa)" untuk target tanpa Modbridge SDK:
  - **Mode A — Stub Provider** (cepat; API 26+): provider Modbridge stub + dex + schema.
  - **Mode B — LSPatch Hook** (eksperimental; **Android 9+ / API 28+**): loader LSPatch v0.6
    + modul `TinkerHookModule` + rules editor per-target + preset Self-demo + real-time.
- Docs (README, THIRD_PARTY_NOTICES, AGENTS_GUIDE, RENCANA ini).

Tidak menyentuh: Rustify T1/T2, FastLog core, Submodul inserter/signer, design token,
minSdk 26 aplikasi. Tidak ada permission berbahaya baru; tetap tanpa `QUERY_ALL_PACKAGES`.

## Batas jujur (UI + README)
- Re-sign mengubah signature → uninstall app asli dulu (data hilang), tidak bisa update
  Play, signature check bisa menolak; hanya app milik sendiri / uji pribadi.
- Mode A = stub: toggle tersimpan, tidak mengubah perilaku app.
- Mode B: hanya method/field yang didefinisikan rule-nya yang berefek; tanpa rule = stub;
  app dengan anti-tamper/proteksi bisa menolak/mendeteksi LSPatch; hanya base.apk.
- Bukan bypass IAP/DRM/lisensi, bukan memory scan/ptrace/root, bukan network/telemetry,
  bukan auto-detect variabel hook.

## Keputusan teknis
1. **LSPatch v0.6 release 398** (`jar-v0.6-398-release.jar`, sha256 `c179d884…c3540`,
   GPL-3.0) diambil dari GitHub release resmi saat CI (`tools/build-inject-assets.sh`,
   sha256 dipin). Tidak ada API Android-side untuk patch APK → injector ditulis sendiri di
   Rust (`inject_lspatch`), mereplikasi format outer APK CLI resmi (diverifikasi terhadap
   output CLI v0.6-398): metaloader `classes.dex`, `assets/lspatch/{config.json,loader.dex,
   so/<abi>/liblspatch.so,modules/<pkg>.apk,origin.apk}`, manifest `appComponentFactory`
   stub + minSdk 28 + meta-data `lspatch` base64.
2. **Modul** `TinkerHookModule` (`native/inject-module/`, `IXposedHookLoadPackage`):
   baca `assets/tinker_modbridge/rules.json`, hook `method_return` via
   `XposedBridge.hookAllMethods` + `setResult`, `field_set` via `XposedHelpers` (+ tulis
   ulang sebelum tiap method). Provider Modbridge nyata = `InjectedModbridgeProvider` yang
   sama dengan Mode A (SharedPreferences `tinker_hook_config`).
3. **Real-time (Opsi A)**: config rules di-embed statis; nilai toggle dibaca modul dari
   prefs provider **tiap invocation** → overlay PUT langsung berefek.
4. **Self-demo preset**: `rule_1` `ModbridgeSelf.resolveFastLogMonoDp` → `16` (font mono
   FastLog Own terlihat berubah), `rule_2` `TinkerLog.verboseEnabled` → `true` (verbose log
   muncul di FastLog Own live). Keduanya simbol nyata di Rev G.1.
5. **Chip fix**: `TChip` 1 baris (maxLines=1, softWrap=false, ellipsis) + `StatusRow`
   (SubcomposeLayout: teks `weight(1f)` + chip; tidak muat → chip turun baris) + FlowRow
   untuk baris chip-saja. Tanpa `@Preview` (tak ada `ui-tooling-preview`); logika layout
   diuji JVM (`ModMenuChipLayoutTest`).

## Commit sequence (parse → edit → serialize → commit → push → verify CI)
1. `dd1a982` `[inject]` provider Modbridge suntikan + TinkerHookModule (LSPatch) + script
   build aset injeksi (javac+d8+aapt2, LSPatch v0.6).
2. `b49dafc` `[ci]` job `build-inject` + artifact `tinker-inject-assets`; `build-apk`
   wiring; artifact `tinker-revG1-debug-apk`.
3. `f3fbf03` `[rust]` `axml.rs` parser/editor/serializer + 7 tes roundtrip.
4. `3553566` `[rust]` `modbridge_injector.rs` Mode A + Mode B + JNI + `inject_cli` + 28 tes.
5. `c98647b` `[data]` `HookRule`/`HookRules`/`SelfDemoPreset`, `HookRuleStore`,
   `ModbridgeInjectBridge`, `ModbridgeInjector`, schema `injected/stubs/hooks_active` + 30 tes.
6. `9e085d2` `[fix]` chip status 1 baris: `TChip` + `StatusRow` + audit label + 9 tes.
7. `f1faa28` `[data]` `ModbridgeInjector` stage APK sumber ke cache kerja + tes `io_error`.
8. `c0970db` `[modmenu]` state inject + VM (dialog mode, gate API 28, rules editor, Mode
   A/B, retry) + kartu inject + 23 tes.
9. `af130d9` `[modmenu]` UI layar: tombol utama + editor rules + Simpan APK SAF + chip
   status injected + FileProvider `modmenu-inject/`.
10. `[ci]` `unit-test` tanpa unduh aset injeksi (tak dibutuhkan) + langkah validasi
    end-to-end injector di `build-apk` (dummy target `aapt2 link` → Mode A/B `inject_cli` →
    cek manifest/entri → `apksigner` sign/verify → `authority_conflict` APK Tinker).
11. `[docs]` README §Suntik SDK / §LSPatch / §Rules / §Chip status, THIRD_PARTY_NOTICES
    (LSPatch GPL-3.0), AGENTS_GUIDE, RENCANA ini.

## Gate lokal
- `cargo test` (native/rust): **123** tes lulus (96 lib + 2 + 13 + 12; naik dari 95, +28).
- `cargo clippy --all-targets -- -D warnings`: bersih.
- `./gradlew --no-daemon testDebugUnitTest`: **285** tes lulus (naik dari 222, +63), 0 gagal.
- Simulasi lokal `inject_cli` pada target dummy `aapt2 link`: Mode A `classes.dex` +
  provider + meta-data schema; Mode B 12 entri (metaloader, loader, so 4 ABI, module apk,
  origin.apk, config.json, rules.json), manifest `appComponentFactory` stub + minSdk 28 +
  provider + meta-data `lspatch`; `apksigner sign` + `verify` v3 OK; `zipalign -c -P 16` OK.
- Token GitHub tidak ditulis di file/commit/log (credential helper `/tmp/.ghcred`).

## Perbaikan setelah run CI pertama (8a720c3, build-apk gagal)
- `[ci]` build-apk ternyata belum mengunduh `tinker-inject-assets` → langkah download +
  pasang ke `app/src/main/assets/{lspatch,modbridge/inject}` ditambahkan sebelum
  `assembleDebug`.
- `[ci]` validasi salah mengharapkan `assets/lspatch/metaloader.dex`; metaloader LSPatch
  adalah `classes.dex` root (diverifikasi dengan `grep -a LSPAppComponentFactoryStub`).
- `[rust]` celah DoD self-demo: Tinker sendiri sudah punya provider + meta-data schema
  sehingga injector menolak (`already_injected`/`authority_conflict`) dan UI tidak
  menampilkan tombol. Fix: target terintegrasi → Mode B mengganti provider in-place
  (`replace_provider_and_schema`, `axml::Document::remove_attr`), Mode A tetap
  `authority_conflict`; UI `isSelfTarget` + blok Self-demo + Mode A nonaktif di dialog.
- `[rust]` apksig memotong extra field padding `0xa11e` milik zip-rs saat re-sign (extra
  field rusak → `unzip -t` gagal). Fix: `normalize_alignment_extra` mengonversi header
  padding ke `0xD935` (format zipalign) in-place; teruji 16 KB aligned + TLV konsisten.
- `[ci]` validasi ditambah: Mode B pada APK Tinker asli (self-demo) → provider diganti di
  tempat (jumlah provider sama), schema rules, sign/verify/zipalign/unzip OK.

## Gate lokal akhir
- `cargo test`: **127** (100 lib + 2 + 13 + 12), clippy `-D warnings` bersih.
- `./gradlew --no-daemon testDebugUnitTest`: **289** tes, 0 gagal.
- Validasi end-to-end CI dijalankan lokal terhadap `app-debug.apk` hasil `assembleDebug`:
  Mode A/B dummy, authority_conflict, self-demo Mode B Tinker asli, re-sign, verify,
  zipalign 16 KB, `unzip -t` — semua lulus.

## Hasil CI

Run **Rev G.1** (workflow `android.yml`, `workflow_dispatch` pada `main`):

- Commit: `2330784` — `[ci] buang APK unsigned hasil validasi self-demo dari folder artifact (artifact = app-debug.apk signed saja)`
- Run: [#53265971055](https://github.com/prehutao1-wq/Tinker/actions/runs/53265971055) — status `completed`, conclusion **success**, **5/5 job hijau** (2027-01-02 07:25–07:27 UTC)
- Job: `unit-test` (164955395772) · `build-module-opt` (164955395975) · `build-inject` (164955396032) · `build-native` (164955396059) · `build-apk` (164955646891)
- Artifact:
  - `tinker-revG1-debug-apk` — 12.433.013 byte (12,4 MB)
  - `tinker-inject-assets` — 928.685 byte
  - `tinker-module-opt` — 163.005 byte
- Gate lokal saat Rev G.1: `cargo test` 127 lulus (100 lib + 2 + 13 + 12), clippy `-D warnings` bersih; `./gradlew --no-daemon testDebugUnitTest` 289 tes, 0 gagal.
- PR upstream: tidak diverifikasi dari sesi ini — token hanya punya akses ke fork
  `prehutao1-wq/Tinker` (`gh pr list` di fork kosong; PR #2 ada di repo upstream).

Catatan: fork `prehutao1-wq/Tinker` tidak memicu workflow lewat `push`; run dipicu manual
via `workflow_dispatch` (lihat `gh api -X POST .../actions/workflows/android.yml/dispatches -d '{"ref":"main"}'`).
