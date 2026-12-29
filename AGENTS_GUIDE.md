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

## Dokumen pendamping

- `KNOWLEDGE_GRAPH.md` — peta komponen, edge, ADR, dan batas (snapshot 29 Des 2026).
- `RENCANA.md` — protokol eksekusi: Definition of Ready/Done, matriks tes, error handling, register bug.
- `HEMAT_TOKEN.md` — aturan output agent yang hemat token tanpa mengorbankan kualitas.
- `DESAIN_UI.md` — token, hierarki, state, dan checklist tampilan layar.
