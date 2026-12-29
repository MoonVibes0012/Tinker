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
- Scope ∈ `{repo, ci, build, theme, icon, splash, home, settings, rustify, fastlog, rust, nav, docs, fix}`.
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
- Jangan commit `local.properties`, `.env`, `app/src/main/jniLibs/`, `native/rust/target/`.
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

## Dokumen pendamping

- `KNOWLEDGE_GRAPH.md` — peta komponen, edge, ADR, dan batas (snapshot 29 Des 2026).
- `RENCANA.md` — protokol eksekusi: Definition of Ready/Done, matriks tes, error handling, register bug.
- `HEMAT_TOKEN.md` — aturan output agent yang hemat token tanpa mengorbankan kualitas.
- `DESAIN_UI.md` — token, hierarki, state, dan checklist tampilan layar.
