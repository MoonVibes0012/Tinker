# RENCANA — Rev E: Rustify T2 Scaffold Generator (2026-12-30)

## Tujuan
Melengkapi tombol "Scaffold Rust" (sebelumnya disabled "rev C"): dari hasil
T1 + pilihan class user, generate blueprint ZIP (Cargo crate stub + Kotlin
shell + JNI bridge + README) siap build manual dengan cargo-ndk + Gradle.

## Jujur sejak awal
T2 = **stub/SCAFFOLD**, bukan transpile. Body method kosong (nilai default);
T3 belum ada.

## Urutan kerja (commit sequence)
1. `[rust]` apk_analyzer: proto_ids + type_list + app_classes (fondasi T2)
2. `[rust]` apk_analyzer: portability_eval reusable
3. `[rust]` scaffold_gen: metadata + sanitasi + generator + zip + error
4. `[rust]` tests integrasi (fixture DEX ber-proto, zip valid, error paths)
5. `[rust]` JNI generateBlueprint + catch_unwind
6. `[data]` BlueprintBridge + model appClasses + ApkPicker.writeFile
7. `[rustify]` selection state + tombol aktif + loading/error/ready + SAF .zip
8. `[docs]` README §T2 + AGENTS_GUIDE rev E + file ini

## Gate
- `cargo test` + `clippy --all-targets -- -D warnings`
- `./gradlew testDebugUnitTest`
- CI fork 3/3 hijau; PR #1 diperbarui otomatis dari fork main.

## Non-goal (dilarang)
Transpile body (T3) · build penuh kotlin-shell di CI · Room/network/cloud ·
FastLog/Home/Settings/design tokens/minSdk.

## Batas T2
50 class/generate · 64 MiB ZIP · 64 method/class · framework ditolak 2 lapis ·
CSV descriptor per baris newline.

## Yang belum bisa diverifikasi di VM
Build penuh kotlin-shell (perlu Android SDK + cargo-ndk di CI rev E tidak
diwajibkan) dan uji sentuh di HP — tersedia APK debug untuk uji manual.
