# AGENTS_GUIDE — Workflow Protocol

Protokol wajib untuk setiap agent yang mengerjakan repo ini.

**Loop: parse → edit → serialize → commit realtime → repo → verify.**

## 1 · PARSE

- Iter 1: baca requirement + design token (`core/ui/theme`).
- Iter N: `git pull` → baca file relevan → pahami state.
- **Jangan edit buta** — selalu baca dulu.

## 2 · EDIT

- Rencanakan perubahan persis: file apa dibuat/diubah.
- Perubahan yang saling terkait (satu layar, satu modul, satu icon) = satu unit.

## 3 · SERIALIZE

- Tulis file ke disk.
- Verifikasi cepat: compile / lint / gradle check kalau mungkin **sebelum** commit.

## 4 · COMMIT REALTIME

```bash
git add <specific-files>       # JANGAN git add . atau git add -A
git commit -m "[scope] deskripsi singkat"
```

- 1 commit = 1 logical unit — jangan gabung 5 layar dalam 1 commit.
- Scope ∈ `{repo, ci, build, theme, icon, splash, home, settings, rustify, fastlog, submodule, rust, nav, docs, fix}`.
- Contoh: `[icon] add sparkle vector + adaptive icon XML`.
- Commit salah → commit baru `[fix] ...` — **JANGAN amend** commit yang sudah di-push.

## 5 · REPO (push)

```bash
git push origin main
```

- Push langsung setelah tiap commit — CI feedback dini, user bisa pantau progress.
- **JANGAN** batch beberapa commit sebelum push. **JANGAN** force-push.

## 6 · VERIFY

- Cek status CI (`gh run list` atau GitHub API).
- CI merah → fix dengan commit baru, jangan lanjut.
- CI hijau → lanjut unit berikutnya.

## 7 · NEXT → loop ke 1

Setelah tiap push, lapor 1–2 kalimat: `Pushed [scope] message — CI: X`.

## Aturan keras

- **Token tidak pernah** masuk file, commit message, log, atau chat. Pakai env var `GH_TOKEN` / credential helper.
- Jangan commit `local.properties`, `.env`, `app/src/main/jniLibs/`, `native/rust/target/`,
  `native/rust-modules/*/target/`, atau `.so` hasil build modul
  (`app/src/main/assets/modules/**/*.so`) — semuanya di `.gitignore` (rev F).
- Jangan hardcode warna/dp di layar — pakai token `TinkerTheme` (`colorScheme`, `Spacing`, `Radius`).
- Jangan tambah library tanpa alasan — jaga APK ramping.

## Catatan implementasi rev B (Rustify T1)

- JNI untuk Kotlin `object` adalah **static method** (`JClass`), bukan `JObject`.
- Pemanggilan native dibungkus `catch_unwind`; panic → JSON
  `{"ok":false,"error":{"code","message"}}` — UI tidak pernah crash.
- Gate lokal:
  - `cd native/rust && cargo test` lalu `cargo clippy --all-targets -- -D warnings`
  - `cargo ndk -t arm64-v8a build --release` (NDK `27.2.12479018`)
  - `JAVA_HOME=~/tools/jdk`; di jaringan dengan proxy TLS, tambahkan
    `-Djavax.net.ssl.trustStore=/etc/ssl/certs/java/cacerts` ke `JAVA_TOOL_OPTIONS`
    supaya Gradle tidak gagal PKIX.
- Token disimpan `~/.config/tinker/gh_token` (chmod 600); remote memakai
  credential helper yang membaca file itu — URL remote tidak mengandung token.
- Remote: `origin` = fork `prehutao1-wq/Tinker` (push); `upstream` =
  `MoonVibes0012/Tinker` (pull/PR). CI PR pada kontributor pertama menunggu
  approval maintainer; gate lokal tetap wajib hijau sebelum push.
- Error UI memakai kode machine-readable (`not_apk`, `no_dex`, `unreadable`,
  `empty_path`, `panic`) + pesan user-readable; tidak ada `catch {}` kosong.

## Catatan hotfix rev B.1 (pelajaran)

- Parser biner harus diuji terhadap **berkas nyata**, bukan hanya fixture
  buatan sendiri: fixture rev B memakai offset header DEX yang sama-sama salah
  sehingga bug lolos. Cek cepat: `analyze_apk` pada `app-debug.apk` harus
  `ok=true` (12 dex, ~13k class, 3 native lib saat rev B.1).
- Offset header DEX resmi: `file_size 0x20`, `header_size 0x24`,
  `endian_tag 0x28`, `string_ids 0x38/0x3c`, `type_ids 0x40/0x44`,
  `proto_ids 0x48/0x4c`, `field_ids 0x50/0x54`, `method_ids 0x58/0x5c`,
  `class_defs 0x60/0x64`, `data 0x68/0x6c`.
- Tabel `*_ids` = array yang **mulai di offset** `*_ids_off`; elemen ke-i ada
  di `off + i * ukuran_entri`. Jangan pernah memperlakukan nilai elemen
  pertama sebagai base.
- Semua baca byte lewat helper checked (`u32_at`/`u16_at`), ukuran entry DEX
  dibatasi (`read_bounded`, 128 MiB), dan panic hook global menyimpan
  payload + lokasi untuk ditampilkan di kartu error (tanpa adb).


## Catatan rev C (FastLog)

- **CI fork hanya via `workflow_dispatch`**: push ke `main` fork tidak memicu
  workflow (semua run rev B juga `event=workflow_dispatch`). Setelah push:
  ```bash
  curl -s -X POST -H "Authorization: Bearer $TOKEN" \
    -H "Accept: application/vnd.github+json" \
    https://api.github.com/repos/prehutao1-wq/Tinker/actions/workflows/android.yml/dispatches \
    -d '{"ref":"main"}'
  ```
  lalu pantau `actions/runs` sampai `unit-test`, `build-native`, `build-apk`
  hijau. Jangan menunggu push memicu run — itu tidak akan terjadi di fork ini.
- **Gate lokal di VM**: JDK 17 & Android SDK tidak preinstalled.
  `sdkmanager` gagal karena env proxy kosong (`HTTP_PROXY=""`) — unduh zip
  `platform-35_r02.zip`, `build-tools_r35_linux.zip` + `build-tools_r34_linux.zip`
  langsung dari `dl.google.com/android/repository/…`, taruh di
  `$ANDROID_HOME/{platforms,build-tools}`, dan tulis hash lisensi di
  `$ANDROID_HOME/licenses/android-sdk-license`. Gradle butuh
  `JAVA_TOOL_OPTIONS=-Djavax.net.ssl.trustStore=/etc/ssl/certs/java/cacerts`
  (PKIX) dan `local.properties` berisi `sdk.dir`.
- **Kontrak JNI FastLog** (semua return String JSON, lihat `jni_bridge.rs`
  `guarded`): `logStartOwn`, `logStartExternal(pid)`, `logStop`,
  `logIngest(chunk)`, `logImport(path)`, `logPollBatch(sinceSeq, maxLines)`,
  `logSetFilter(mask, pid, query)`, `logClear`, `logStats`,
  `logBenchmarkImport(path, kotlinMs: Double)`.
  - Dua tambahan dari daftar misi: `logIngest(chunk)` (jalur stream stdout →
    parser Rust; proses `logcat` tetap dijalankan Kotlin `ProcessBuilder`) dan
    argumen `kotlinMs` bertipe `jdouble` di `logBenchmarkImport` (presisi
    sub-milidetik; `Long` memotong hasil baseline kecil jadi 0).
- **Kontrak numerik**: `levels_mask = 0` berarti **semua** level (bukan
  kosong). `pid <= 0` berarti tanpa filter pid. `seq` mulai dari 1 dan
  monoton; `logPollBatch` mengembalikan `seq > sinceSeq` urut naik, `maxLines`
  di-clamp 1..=5000.
- **Ring buffer**: 100k baris **dan** budget 64 MiB (evict oldest) — tanpa
  budget, 100k baris × 64 KiB bisa 6,4 GiB. Baris > 64 KiB dipotong + flag
  `truncated`; pembaca impor streaming membatasi alokasi (`read_next_line`).
- **Import**: `parse_dump_file` membaca streaming (BufReader 64 KiB), menolak
  NUL di 8 KiB pertama (`not_text`), file 0 byte (`empty_file`), > 256 MiB
  (`file_too_large`), path kosong (`empty_path`), dan tidak menyentuh buffer
  lama kalau gagal. Buffer baru di-swap setelah parse sukses.
- **UI window**: Rust 100k, state UI 5.000 baris terbaru (`FastLogWindow`),
  "Muat lebih lama" menambah ≤5.000 per tap (maks 20k). `pollBatch` untuk
  window memakai `sinceSeq = lastSeq - 5000`.
- **Level toggle UI**: chip D/I/W/E mulai dari mask ALL; kalau semua chip
  utama dicabut → kembali ALL (mask 0 akan berarti semua di Rust).
- **Benchmark**: `rust_ms` diukur Rust (buka+baca+parse+ring), `kotlin_ms`
  diukur Kotlin (`LogcatReader.measureNaiveKotlin`: readText + regex split +
  bangun `LogEntry`). Hasil kecil jujur: Rust 2,32 ms vs Kotlin 2,88–3,72 ms
  (409 baris); 100k baris: 80 ms vs 299–383 ms (VM 2 vCPU). Jangan membulatkan
  "Rust selalu menang".
- **READ_LOGS**: manifest memakai `tools:ignore="ProtectedPermissions"`;
  deteksi = jalankan `logcat -d -v threadtime -t 1` (exit 0 + output non-kosong
  + tanpa pesan penolakan). Gagal → banner + tombol Import Dump, tidak ada
  proses logcat yang dijalankan.
- **Warna level** adalah palet lokal `feature/fastlog/FastLogColors.kt`
  (I = biru lembut `#4A7FB5`) — `core/ui/theme` tidak diubah.

## Catatan rev D (FastLog fixes + Rustify T1 polish)

- **Own = Opsi 1 (logger internal)**: `core/log/TinkerLog.kt` memformat baris
  threadtime → ring 400 baris + sink; `data/logcat/TinkerLogPump.kt` mem-batch
  (≤32 baris / 40 ms, `ScheduledExecutorService` 1 thread daemon) → `logIngest`.
  Own **tidak pernah** menjalankan `logcat`. Jangan tambahkan `logcat` ke Own.
- **Event TinkerLog**: lifecycle (TinkerApp/MainActivity), navigasi
  (`TinkerNav` LaunchedEffect), Rustify (pilih APK, mulai, sukses/gagal +
  durasi), FastLog (start/stop, import, benchmark, error, clear). Jangan log
  isi log/teks user atau data sensitif.
- **stderr ≠ log**: `LogcatReader.startLogcat` tidak lagi `redirectErrorStream`;
  `pump()` membaca stderr ke `StderrBuffer` (≤8 KiB) dan diagnostik stdout ke
  `onProcessMessage`; keduanya hanya untuk `LogcatProcessErrors.classify`.
  Baris batas buffer (`--------- beginning of ...`) dilewati di live pump
  (bukan di parser impor — fixture test menghitungnya sebagai malformed).
- **Kode error proses**: `read_logs_required` (penanda izin, atau External
  exit≠0 + `unexpected EOF`), `logcat_exit` (exit≠0 lain), `logcat_spawn_failed`
  (spawn gagal). Judul kartu di `FastLogErrorTitles.title(code)`.
- **Probe izin ketat**: `LogcatReader.hasThreadtimeLine()` — output
  `--------- beginning of main` saja BUKAN granted (false positive rev C).
- **Isolasi mode**: `FastLogTransitions.selectMode()` (murni) me-reset entries,
  hasOlder, stats, error, notice, benchmark, lastMs, filter, subtitle;
  ViewModel juga menghentikan sesi + `bridge.clear()` + `setFilter(ALL)` dan
  memakai `epoch` untuk membuang hasil import yang telat. Footer memakai
  `FastLogTransitions.footerSource(state)` → own/external/import/idle.
- **External permission-first**: `startExternal` probe izin dulu → banner bila
  belum grant (tanpa `invalid_pid`) → baru validasi PID. Tombol Mulai tidak
  lagi di-disable karena izin. `parsePsOutput` membuang `ps`, `sh`, `logcat`,
  `logcatd`.
- **Import bersih**: `onDumpPicked` reset layar + `bridge.clear()` sebelum
  `importDump`; gagal import tidak menyisakan log mode lain. "Muat lebih lama"
  tetap `pollBatch(max(0, firstSeq-1-5000), 5000)` lalu `prependOlder` menyaring
  `seq < firstSeq` (diuji 6000 baris → 1000 lama).
- **Rustify rev D**: `FRAMEWORK_PREFIXES` (15 prefix) di `apk_analyzer.rs`;
  portabilitas framework = skor 0 + `category=framework` + note
  "framework/library — bukan kode app"; kandidat framework ditahan ≤30.
  Tie-break: skor ↓ → non-framework dulu → jumlah method class ↓ → nama
  method/nama lengkap ↑. JSON menambah `package`, `full_name`, `is_framework`
  (+ `category` untuk portability); Kotlin fallback aman untuk JSON lama.
- **Tes rev D**: `LogcatProcessErrorsTest`, `TinkerLogTest`, `TinkerLogPumpTest`,
  `FastLogUiStateTest` (transisi/footer), `LogcatReaderTest` (filter ps,
  hasThreadtimeLine), `LogcatBridgeTest` (envelope not_text/empty_file),
  `ApkAnalyzerBridgeTest` (JSON rev D + backward-compat), Rust
  `apk_analyzer::tests` (framework/tie-break/JSON) & `log_parser::tests`
  (TinkerLog roundtrip, paging 6000 baris, import gagal tidak merusak buffer).


## Catatan rev E (Rustify T2 — Scaffold Generator)

- **Crate baru `scaffold_gen.rs`**: metadata class/method dari id-table DEX
  yang SAMA dengan T1 (`dex.rs` + `apk_analyzer.rs` — parser tidak ditulis
  ulang); generator blueprint ZIP (Rust crate `scaffold_native` + kotlin-shell
  + docs + `blueprint_meta.json`). Stub saja — T3 transpile belum ada.
- **Kontrak JNI T2**: `generateBlueprint(apkPath, classesCsv)` → JSON sukses
  `{"ok":true,"zip_path","files",...}` / error
  `{"ok":false,"code","message","detail","location"}` (envelope BEDA dari T1).
  CSV = descriptor dipisah **newline** (bukan `;`). Semua dibungkus
  `catch_unwind` + panic hook Rev B.1.
- **Sanitasi wajib**: nama class → snake_case identifier; teks DEX untuk
  komentar di-sanitasi (control char dihapus); anti path traversal di ZIP.
- **Batas**: 50 class/generate, 64 MiB ZIP, 64 method/class; framework ditolak
  dua lapis (UI disabled + Rust skip+warning); unknown class → warning, bila
  semua unknown → error `unknown_class`.
- **Kotlin**: `BlueprintBridge` (parse JSON T2), `BlueprintState`
  (Idle/Generating/Ready/Error) terpisah dari `RustifyUiState`, selection
  descriptor-keyed, reset saat ganti APK/layar, SAF export
  `CreateDocument("application/zip")` + hapus cache zip setelah export. APK
  cache TIDAK lagi dihapus setelah T1 — dipakai T2; dibersihkan saat APK baru
  dipilih / reset.
- **Tes rev E**: Rust `scaffold_gen::tests` (sanitasi, mapping tipe, resolve
  proto) + `tests/scaffold_gen.rs` (fixture DEX ber-proto, struktur ZIP,
  error path, cleanup, regresi T1); Kotlin `BlueprintBridgeTest`,
  `RustifyViewModelTest` (toggle, batas 50, select-all, reset, error mapping).

## Catatan hotfix rev E.1 (Rustify T2 — selection & reset)

- **Root cause tombol "Scaffold Rust" mati**: `restoreCachedReport()` dijalankan
  `LaunchedEffect(Unit)` setiap layar Rustify masuk komposisi (termasuk rotasi)
  dan menimpa `_uiState` dengan `Result(report, cachedApkPath = null)`; laporan
  cache juga dipulihkan tanpa APK. Syarat `cachedApkPath != null` tidak pernah
  terpenuhi → checkbox tidak mengaktifkan tombol, dan notice "Pilih ulang APK"
  hilang saat `selectedClasses.isNotEmpty()`.
- **Aturan baru**: `cachedApkPath` hanya diisi lewat `onAnalysisSuccess`
  (satu jalur dengan `Result`); `restoreCachedReport` hanya jalan bila
  `shouldRestoreReport()` (state Idle, tanpa APK, tanpa pick berjalan) dan
  `ApkPicker.findLatestCachedApk` menemukan `picked-*.apk` valid.
- **Key seleksi kanonik**: `descriptor` DEX `L...;` ada di `candidates`,
  `portability`, `app_classes` (Rust) → `selectionKey` di model Kotlin
  (fallback `fullName` untuk JSON lama). UI tidak lagi menurunkan descriptor
  sendiri. `scaffold_gen::normalize_to_descriptor` menerima descriptor tanpa
  slash (`LLoader;`) agar class default-package tidak di-mangle.
- **Tombol**: `canScaffold(selectedCount, cachedApkPath, blueprintState)` di
  `RustifyUiState.kt` — dipakai UI + tes. `generateBlueprint` pakai token
  anti-stale, batalkan job saat pilihan berubah, `finally` tidak membiarkan
  state nyangkut di `Generating`. Cache zip dihapus hanya setelah simpan sukses.
- **Reset**: `RustifyViewModel.reset(context)` (tombol "Ganti APK" + BackHandler
  saat Result/Error) menghapus `cacheDir/rustify/*` + `rustify-last-report.json`,
  mengosongkan pilihan/blueprint, kembali `Idle`. "Batalkan pilihan"
  (`clearSelection`) hanya mengosongkan pilihan + blueprint, APK tetap.
  "Tutup" kartu hasil (`dismissBlueprint`) mempertahankan pilihan.
- **Gate lokal**: `cargo test` (80 tes) + `cargo clippy --all-targets -- -D
  warnings`; `./gradlew --no-daemon testDebugUnitTest` (93 tes). CI fork tetap
  dipicu manual via `workflow_dispatch` (push ke fork tidak memicu workflow).
- **Artefak CI baru**: `tinker-revE1-debug-apk`.

## Catatan rev F (Submodul Rust — sisipkan modul .so + re-sign)

- **Lingkup**: fitur baru saja. Tidak menyentuh FastLog, Rustify, Settings, design token,
  atau minSdk 26. Home hanya menambah kartu ke-3 + navigasi `TinkerScreen.Submodule`.
- **Modul `opt`** (`native/rust-modules/opt`, cdylib → `libtinker_opt.so`): Rust murni,
  `tinker_opt_version()` (C ABI) + `OptBridge.ping`/`checksum`/`fastEquals` (JNI opsional) +
  `JNI_OnLoad` minimal (JNI_VERSION_1_6). `tools/build-modules.sh` membangun via
  `cargo ndk -t arm64-v8a build --release`, menyalin `.so` ke
  `app/src/main/assets/modules/arm64-v8a/` (gitignored), dan menulis `module.json`
  (`--meta` = hitung ulang dari `.so` yang ada). Job CI `build-module-opt` → artifact
  `tinker-module-opt`; job `build-apk` men-download artifact, menyalin `.so`, `--meta`,
  lalu memverifikasi `assets/modules/arm64-v8a/libtinker_opt.so` +
  `assets/modules/opt/module.json` terkemas di APK. Artifact APK: `tinker-revF-debug-apk`.
- **Rust `module_inserter.rs`**: JNI `insertModuleUnsigned(apkPath, moduleId,
  moduleSoPath, moduleJsonPath)`. JSON flat sukses/gagal; code `not_apk`,
  `invalid_archive`, `abi_unsupported`, `module_missing`, `zip_write_failed`, `io_error`,
  `panic`. Aturan ABI: ada lib selain arm64-v8a dan tidak ada arm64-v8a → ditolak; tanpa
  native lib → boleh. ZIP baru `unsigned-<ts>.apk` di folder APK input; entri asli disalin
  dengan method kompresi sama; signature lama (`META-INF/*.SF`, `*.RSA`, `*.DSA`, `*.EC`,
  `MANIFEST.MF`) dibuang; `.so` STORED dengan offset data align 16384 byte (extra field);
  `assets/tinker_modules/opt/module.json` deflate; duplikat → `replaced_existing`; cap
  input + 64 MiB; file `.part` dibersihkan saat error. `catch_unwind` + panic hook; tanpa
  `unwrap`/`expect` di jalur data.
- **Signing** (`ModuleSigner.kt`, apksig 8.5.2 pure Java): keystore PKCS12
  `assets/signing/tinker-module-signer.p12` (alias `tinker-module`, password
  `tinker-module-debug` — **bukan secret**, hanya debug/personal, terdokumentasi di kode +
  README). v1 + v2 aktif (v3/v4 off), `minSdkVersion 26`, `libraryPageAlignmentBytes`
  16384. Verifikasi ganda `ApkVerifier`: platform 21 (v1 + v2) dan 26 (v2), plus cert
  signer harus sama dengan cert keystore. Gagal → `sign_failed`; unsigned antara dihapus.
- **Kotlin data** (`data/submodule/`): `SubmoduleBridge` (parse JSON flat + fallback
  envelope `error` T1), `ModuleCatalog` (baca `module.json` via `SubmoduleEnv`),
  `SubmoduleEnv`/`AndroidSubmoduleEnv` (cacheDir + assets), `SubmoduleApk` (scan ABI
  `java.util.zip`, salin SAF ke `cacheDir/submodule/picked-<ts>.apk`, simpan, cleanup).
  Path & URI di VM memakai String supaya bisa diuji JVM tanpa Android.
- **UI** (`feature/submodule/`): `SubmoduleUiState` (Idle/Inserting/Done/Failed + `canInsert`
  + `canSave`), `SubmoduleErrorDetail`, `SubmoduleViewModel`, `SubmoduleScreen`. Alur:
  pilih APK → scan ABI → pilih modul → "Sisipkan Modul" (insert → sign → Done) → "Simpan
  APK (.apk)" via SAF CreateDocument (cache signed dihapus di `finally`) / "Ganti APK".
  Back sistem: Done/Failed → reset ke Idle; Inserting ditahan; Idle → Home (BackHandler
  MainActivity). Pilih APK baru me-reset hasil/error + pilihan modul; pilihan modul hanya
  bisa diubah saat phase Idle. Kartu peringatan memuat batas jujur (re-sign → uninstall + data hilang,
  tidak bisa update Play, signature check bisa menolak; modul hanya aktif jika app target
  `System.loadLibrary("tinker_opt")`/JNI; APK arbitrary dapat `.so` inert; hanya
  arm64-v8a; `opt` = Optimization helper, bukan klaim speedup).
- **Ikon** `res/drawable/ic_module.xml` persis spesifikasi (Socket + Module): path stroke
  `#F4A261` 1.8, body fill `#FBF8F3`, socket `#E76F51`. Kartu Home ke-3: paper-2
  (`surfaceVariant`), tile ikon ink (`onBackground` = #1F2933), ikon `ic_module` tanpa tint.
- **Gate lokal**: `cargo test` di `native/rust` (95 tes) + `native/rust-modules/opt`
  (5 tes); clippy bersih; `./gradlew --no-daemon testDebugUnitTest` (146 tes, 0 gagal).
- **CI fork** dipicu manual via `workflow_dispatch` setiap push. Laporan akhir memuat head,
  link run CI fork, status PR #1.

## Catatan rev G.1 (Suntik SDK — stub + LSPatch hook)

Basis: Rev G head `e1fe874` (fork `prehutao1-wq/Tinker`, PR #2). Commit kecil scoped di atas
basis — daftar lengkap + hash lihat `RENCANA/2027-01-02-rev-g1-suntik-sdk.md`.

- **Aset injeksi** (`tools/build-inject-assets.sh`, job CI `build-inject` → artifact
  `tinker-inject-assets`): ekstrak `metaloader.dex`, `loader.dex`, `so/<abi>/liblspatch.so`
  dari jar LSPatch v0.6-398 resmi (sha256 dipin); `javac -source 8 -target 8` + `d8
  --min-api 26` provider Java → `assets/modbridge/inject/modbridge_provider.dex`; modul
  `TinkerHookModule` (javac vs stub Xposed compile-only + d8 + `aapt2 link`) →
  `tinker_hook_module.apk` + `.dex`. Output gitignored; `unit-test` TIDAK butuh aset ini,
  `build-apk` menyalinnya sebelum `assembleDebug`.
- **Rust `axml.rs`**: parser/editor/serializer AXML biner (string pool UTF-8, resource map,
  attr android/plain, helper `find_start`/`set_attr`/`add_child`, `inspect` → `ManifestInfo`)
  + 7 tes roundtrip. **`modbridge_injector.rs`**: `inject_stub`, `inject_lspatch`,
  `*_json`, `stub_schema_json`, `lspatch_config_json`, `base64_encode`; JNI
  `injectStubProvider` / `injectLspatch`; `examples/inject_cli.rs` untuk validasi CI. 21 tes.
- **Mode A**: manifest + `<provider>` `com.tinker.modbridge.inject.InjectedModbridgeProvider`
  (authority `<pkg>.tinker.modbridge`, exported, tanpa permission — caller check UID di
  provider) + `<meta-data>` schema stub (`injected:true, stubs:true`, toggle
  `injected_flag`), dex `classes<N+1>.dex`/`classes.dex`, buang signature lama, tulis
  `unsigned-<ts>.apk` di folder input → Kotlin re-sign p12 (ModuleSigner).
- **Mode B**: outer APK = manifest (appComponentFactory `LSPAppComponentFactoryStub`,
  debuggable=false, minSdk 28, meta-data `lspatch` base64 config, provider + schema dari
  rules) + `classes.dex` metaloader + `assets/lspatch/{config.json,loader.dex,so/<abi>/
  liblspatch.so STORED align 16K,modules/com.tinker.modbridge.hook.apk,origin.apk STORED}`
  + `assets/tinker_modbridge/rules.json`. Dex/signature asli hanya di dalam `origin.apk`.
- **Modul** `native/inject-module/.../TinkerHookModule.java`: `IXposedHookLoadPackage`,
  baca rules dari `ZipFile(appInfo.sourceDir)`, `method_return` via
  `XposedBridge.hookAllMethods` + `setResult`, `field_set` via `XposedHelpers` (+ tulis ulang
  dari prefs sebelum tiap method), nilai dibaca dari SharedPreferences `tinker_hook_config`
  tiap invocation (real-time, Opsi A).
- **Kotlin `data/inject/`**: `HookRule`/`HookRules`/`SelfDemoPreset` (validasi, schema per
  rule, `rules.json` = `{v,module,rules,schema}`, store `{v,rules}`), `HookRuleStore`
  (`filesDir/modmenu/modmenu_hookrules_<pkg>.json`, Mutex, atomic tmp+rename),
  `ModbridgeInjectBridge` (parse JSON native), `ModbridgeInjector` (stage APK sumber ke
  `cacheDir/modmenu-inject/` → JNI → `ModuleSigner` → hapus unsigned; `InjectEnv` untuk
  fake di JVM). `ModbridgeSchema` + `injected/stubs/hooksActive` + `injectedStatusLabel()`.
- **UI**: `InjectUiState` (Closed/ChooseMode/EditRules/Running/InjectedReady/Failed) di
  `ModMenuUiState`; `ModMenuInjectUi.kt` (dialog mode + gate API 28, `RulesEditorCard`,
  `InjectRunningCard`, `InjectReadyCard`, `InjectErrorCard` pola Rev E.1);
  `ModMenuScreen` wiring + SAF `CreateDocument` "Simpan APK (.apk)" + `modmenu-inject/` di
  FileProvider. Tombol utama target tanpa SDK = "Suntik SDK (paksa)", sekunder = "Salin SDK
  (manual)". `InstalledScan.sourceApkPath/splitApks` dari `ApplicationInfo.sourceDir`.
- **Fix chip**: `TChip` maxLines=1/softWrap=false/ellipsis; `ModMenuStatusRow.kt` —
  `StatusRow` (SubcomposeLayout: teks `weight(1f)` + chip, atau chip turun baris bila tidak
  muat) + `StatusRowLayout.chipFitsBesideText` (murni, diuji) + `ModMenuChips` label.
  FlowRow untuk baris chip-saja. Tidak ada `@Preview` (tak ada `ui-tooling-preview` di
  cache/CI); keputusan layout diuji JVM.
- **Self-demo Tinker (target terintegrasi)**: Tinker sendiri sudah punya provider Modbridge
  asli (`com.tinker.app.tinker.modbridge`) + meta-data schema. `prepare_manifest` mendeteksi
  itu → `IntegratedProvider`; Mode B **mengganti provider di tempat** (`replace_provider_and_schema`:
  `android:name` → `InjectedModbridgeProvider`, `exported=true`, `permission` dilepas via
  `Document::remove_attr`, meta-data schema → schema rules; jumlah provider tetap) dan memberi
  warning "provider diganti"; Mode A pada target terintegrasi → `authority_conflict`. UI:
  `isSelfTarget`/`selfPackage` (dari `app.packageName`) → `showsInjectAction` true walau
  schema ada, `stubModeAvailable=false` (dialog Mode A nonaktif + `modeNotice`), blok
  "Self-demo LSPatch" di TargetCard.
- **Padding 16 KB ala zipalign**: entry STORED ter-align memakai extra field `0xD935`;
  setelah ZIP selesai, `normalize_alignment_extra` menormalkan header `0xa11e` (zip-rs) →
  `0xD935` in-place (local + central directory) karena apksig memotong extra `0xa11e` saat
  re-sign. Tanpa ini `unzip -t` APK signed gagal (extra field rusak).
- **Gate lokal**: `cargo test` 127 (100 lib + 2 + 13 + 12; naik dari 95), clippy bersih;
  `./gradlew --no-daemon testDebugUnitTest` 289 (naik dari 222; +67). CI 5 job; `build-apk`
  menyalin artifact `tinker-inject-assets` ke `app/src/main/assets/` sebelum assemble, lalu
  validasi end-to-end `inject_cli`: target dummy Mode A/B (metaloader = `classes.dex` root,
  bukan `assets/lspatch/metaloader.dex`) → cek manifest via aapt2 → `apksigner` sign/verify
  → `authority_conflict` di APK Tinker → **self-demo Mode B di APK Tinker asli** (provider
  diganti di tempat, schema rules, sign + verify + zipalign + unzip). Artifact
  `tinker-revG1-debug-apk`.

## Catatan rev G.2.1 (Mode C Dex Patch + hotfix keystore PKCS12/BC)

Basis: Rev G.1 head `2330784` (CI run 53265971055, 5/5 hijau). Rev G.2 + G.2.1 digabung di
iterasi ini; daftar commit + hasil CI lihat `RENCANA/2027-01-02-rev-g2.1-dex-patch.md`.

- **[sign] Keystore PKCS12**: `app/src/main/assets/signing/tinker-module-signer.p12`
  di-regenerasi dengan PBE legacy 3DES (`openssl pkcs12 -certpbe PBE-SHA1-3DES -keypbe
  PBE-SHA1-3DES -macalg sha1`) — tanpa OID PBES2 `1.2.840.113549.1.5.13`
  (`2a864886f70d01050d`) maupun PBKDF2 `1.2.840.113549.1.5.12` (`2a864886f70d01050c`) —
  karena provider "BC" Android 8.1 tidak punya SecretKeyFactory untuk OID itu (error HP:
  `no such algorithm: 1.2.840.113549.1.5.12 for provider BC`). Kunci/sertifikat/alias/
  password sama.
  `ModuleSignerTest` +2 tes (`keystore_uses_legacy_pbe_without_pbes2_or_pbkdf2_oid`,
  `keystore_loads_alias_and_private_key_with_default_pkcs12_provider`); CI `unit-test`:
  cek OID ASN.1 + `keytool -list` + `tools/KeystoreCompatCheck.java` dengan bcprov 1.78.1.
- **[rust] `dex_patch.rs`**: patch `method_return` (bool/int/long/float/String) di
  `classes*.dex` → bytecode memanggil `TinkerHookRuntime.get<Type>("rule_N", default)`;
  skip `no_code`/`has_try`/`unsupported_return_type`/`field_set_unsupported`/
  `class_not_found`/`method_not_found`; rewrite DEX penuh (remap string/type/proto/field/
  method id + operand instruksi + debug_info/annotation/encoded value/call site/method
  handle; section data mengikuti map_list asli + alignment ART; SHA-1 + Adler32 dihitung
  ulang). Fixture: `native/rust/tests/fixtures/dex_patch_{target,other,provider}.dex`.
- **[rust] `modbridge_injector.rs`**: `inject_dex_patch`/`inject_dex_patch_json` +
  `DexPatchSuccess` + `parse_dex_patch_rules` + `dex_patch_schema_json` (schema `mode:
  "dex_patch"`, `hooks_active` = jumlah dipatch, toggle skip bertanda `stub:true` +
  `skip_reason`); provider dex wajib memuat helper (`has_helper_class`); error
  `dex_patch_failed`, `dex_checksum_recompute_failed`; target terintegrasi → ganti provider
  di tempat; JNI `injectDexPatch`; `inject_cli dexpatch <apk> <label> <rules.json> <dex>`.
- **[helper]** `native/inject-provider/.../TinkerHookRuntime.java` (getBoolean/getInt/
  getLong/getFloat/getString → SharedPreferences `tinker_hook_config`, real-time; konteks via
  `ActivityThread.currentApplication()`), ikut ke `modbridge_provider.dex`;
  `tools/build-inject-assets.sh` memverifikasi kedua kelas ada di dex provider.
- **[modmenu]** `InjectMode.DEX_PATCH("dex_patch")`; `InjectBridgeResult.DexPatchSuccess`;
  `ModbridgeInjector.injectDexPatch`; `InjectSummary` + `rulesTotal/rulesPatched/
  rulesSkipped/skippedReasons/patchedMethods/dexPatched`; `ModbridgeSchema.mode` +
  label "Dex patch — N method aktif"; `InjectUiState.EditRules(mode)`; gate
  `dexPatchSupported` (API 26+), `dexPatchExperimental` (28+), `dexPatchGateText`;
  `dexPatchFieldSetWarning` + `dexPatchPreview`; dialog 3 opsi (A/B/C); `RulesEditorCard`
  mode-aware; `InjectReadyCard` chip `Dex patch` + ringkasan method/rule/skip; label
  signature jujur `signatureLabel(verifiedV1, verifiedV2, keyLabel)` → `signed ✓ (v1+v2)`
  dst.; judul error `dex_patch_failed`/`dex_checksum_recompute_failed`.
- **[ci]** `build-inject` cek helper di dex provider; `build-apk` langkah "Validasi Mode C —
  Dex Patch end-to-end" (self-demo Tinker asli: rule_1 dipatch → dexdump -c + bytecode
  `TinkerHookRuntime;.getInt`; rule_2 field_set skip + warning; provider diganti di tempat;
  schema `dex_patch`; minSdk 26; apksigner/zipalign/unzip); artifact diganti nama
  `tinker-revG2_1-debug-apk`.
- **Gate lokal**: `cargo test` 145 (118 lib + 2 + 13 + 12; naik dari 127), clippy
  `--all-targets -D warnings` bersih; `./gradlew --no-daemon testDebugUnitTest` 307
  (naik dari 289), 0 gagal.
- **Fix APK nyata (setelah run 53290361020 merah)**: `dex_patch` — lebar opcode move
  (`0x02/0x05/0x08` 22x = 2 unit, `0x03/0x06/0x09` 32x = 3 unit) + reset akumulator diff
  field `class_data` di batas static→instance (`34cfc20`); injector `MAX_DEX_ENTRY`
  128 MiB untuk `classes*.dex` (`0c664f9`); CI baca nama dex dari JSON + cetak JSON saat
  CLI gagal (`28d2f4a`), hapus `unsigned-*.apk` dari artifact (`bd5d2df`). CI akhir
  53292071642 5/5 hijau di `bd5d2df`; artifact `tinker-revG2_1-debug-apk` → `app-debug.apk`
  14,282,478 B, sha256 `bcefb3d0e28038670e50ce5158c83085355e6c6d42134520256dd3d912ff221e`.
- **Limitasi jujur**: Mode C tidak mendukung `field_set` (skip + warning di API 26–27;
  self-demo `TinkerLog.verboseEnabled` dilewati — tidak ada method boolean setara), method
  ber-try-catch/abstract/native dilewati, `double` tidak didukung, tidak ada LSPatch di
  API < 28 (gate AppComponentFactory dipertahankan).

## Dokumen pendamping

- `KNOWLEDGE_GRAPH.md` — peta komponen, edge, ADR, dan batas (snapshot 29 Des 2026).
- `RENCANA.md` — protokol eksekusi: Definition of Ready/Done, matriks tes, error handling, register bug.
- `HEMAT_TOKEN.md` — aturan output agent yang hemat token tanpa mengorbankan kualitas.
- `DESAIN_UI.md` — token, hierarki, state, dan checklist tampilan layar.
