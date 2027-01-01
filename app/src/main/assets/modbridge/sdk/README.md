# Modbridge SDK v1 — integrasi di app MILIK SENDIRI

Modbridge adalah **channel jujur** antara Mod Menu Tinker dan app target yang
Anda kembangkan sendiri. Provider-nya ContentProvider kecil dengan permission
`signature` Tinker: hanya app yang ditandatangani dengan kunci yang sama
(termasuk Tinker sendiri) yang bisa membaca/menulis toggle.

- Tidak ada memory access, `/proc/<pid>/mem`, ptrace, atau hooking lintas-UID.
- Tidak ada bypass IAP/DRM/lisensi. 100% offline.
- Hanya untuk app milik sendiri yang sudah mengintegrasikan SDK ini. Mod Menu
  Tinker **tidak** memodifikasi app pihak ketiga.

## 1. Manifest (2 baris + provider)

```xml
<uses-permission android:name="com.tinker.permission.MODBRIDGE"/>

<provider
    android:name=".modbridge.MyModbridgeProvider"
    android:authorities="${applicationId}.tinker.modbridge"
    android:exported="true"
    android:permission="com.tinker.permission.MODBRIDGE"/>

<meta-data
    android:name="com.tinker.modbridge.schema"
    android:value='{"v":1,"name":"MyApp","toggles":[
      {"id":"debug_log","type":"bool","label":"Verbose log","default":false},
      {"id":"fps_cap","type":"int","label":"FPS cap","min":30,"max":120,"default":60},
      {"id":"speed","type":"float","label":"Speed x","min":0.5,"max":3.0,"default":1.0},
      {"id":"mode","type":"enum","label":"Mode","values":["normal","debug","bench"],"default":"normal"}
    ]}'/>
```

Tipe toggle: `bool` (default true/false), `int` (min/max/default bilangan
bulat), `float` (min/max/default angka), `enum` (values array string + default
salah satu values). Id: lowercase, angka, underscore (`^[a-z][a-z0-9_]{0,39}$`),
maks 64 toggle.

## 2. Class provider (1 class)

Salin `TinkerModBridge.kt` (folder ini) ke app target, lalu:

```kotlin
package com.example.myapp.modbridge

import com.tinker.modbridge.sdk.TinkerModBridgeProvider

class MyModbridgeProvider : TinkerModBridgeProvider()
```

Base class membaca schema dari meta-data, menyimpan nilai di
SharedPreferences (`tinker_modbridge_target`, `commit()` sinkron), memvalidasi
tipe/batas, dan memanggil `notifyChange` tiap nilai berubah. Semua operasi
nilai diserialkan lewat `synchronized(lock)`.

## 3. Deklarasi toggle + observe (WAJIB untuk reaksi real-time)

Provider hanya menulis nilai baru. **App target harus mengamati perubahan**
supaya toggle langsung berefek. Dua cara:

```kotlin
// A. Flow dari SDK (ContentObserver di atas content://<pkg>.tinker.modbridge/toggles)
lifecycleScope.launch {
    TinkerModBridge.observe(contentResolver, BuildConfig.APPLICATION_ID)
        .collect { values ->
            val debug = values["debug_log"] as? Boolean ?: false
            val fpsCap = (values["fps_cap"] as? Number)?.toInt() ?: 60
            applyDebug(debug); applyFpsCap(fpsCap)
        }
}

// B. SharedPreferences listener (prefs yang sama: tinker_modbridge_target)
prefs.registerOnSharedPreferenceChangeListener { sp, key -> /* baca ulang + apply */ }
```

Nilai tersimpan sebagai `{"value": ...}` per id; `values` StateFlow di
provider juga bisa dibaca langsung bila kode Anda berada di proses yang sama.

## 4. Kontrak URI

Authority: `<applicationId>.tinker.modbridge` (contoh
`content://com.example.myapp.tinker.modbridge/...`).

| Operasi | URI | Hasil |
|---|---|---|
| GET | `/ping` | `{"ok":true,"v":1,"name":"MyApp"}` |
| GET | `/schema` | schema JSON lengkap (mirror meta-data) |
| GET | `/toggles` | `{id: value, ...}` semua toggle (default + override) |
| GET | `/toggles/<id>` | `{"value": ...}` |
| PUT | `/toggles/<id>` | body `{"value": ...}` → `1` (sukses) atau `IllegalArgumentException` |

PUT lewat `ContentResolver`:

```kotlin
val values = ContentValues().apply { put("json", """{"value":90}""") }
contentResolver.update(
    Uri.parse("content://com.example.myapp.tinker.modbridge/toggles/fps_cap"),
    values, null, null,
)
```

Alternatif dengan envelope JSON (tidak melempar):

```kotlin
val out = contentResolver.call(
    Uri.parse("content://com.example.myapp.tinker.modbridge"),
    "put", "fps_cap", Bundle().apply { putString("json", """{"value":90}""") },
)
val response = out?.getString("json") // {"ok":true} atau {"ok":false,"error":"..."}
```

Semua query mengembalikan satu kolom `json`. Nilai invalid (tipe salah, di
luar min/max, enum tidak ada di values) ditolak dan nilai lama tidak berubah.

## 5. Batas jujur

- Permission `com.tinker.permission.MODBRIDGE` level `signature`: app target
  **harus** ditandatangani dengan kunci Tinker yang sama. App lain akan
  mendapat `SecurityException` saat mengakses provider.
- Mod Menu Tinker hanya mengirim nilai baru; overlay tidak memaksa state app.
  Tanpa observe di sisi target, nilai tersimpan tapi tidak berefek.
- APK non-installed hanya bisa di-preview schema-nya; apply & reaksi butuh
  target terpasang dan berjalan.
- Tidak ada jaringan/telemetry.
