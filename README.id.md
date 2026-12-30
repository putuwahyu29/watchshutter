# WatchShutter

<p align="center">
  <img src="branding/watchshutter-logo.png" width="128" height="128" alt="Logo WatchShutter">
</p>

<p align="center">
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-MIT-yellow.svg?style=flat-square" alt="Lisensi MIT"></a>
  <img src="https://img.shields.io/badge/Platform-Android-green?style=flat-square&logo=android" alt="Platform">
  <img src="https://img.shields.io/badge/Language-Kotlin-purple?style=flat-square&logo=kotlin" alt="Kotlin">
  <img src="https://img.shields.io/badge/UI-Jetpack%20Compose-blue?style=flat-square&logo=jetpackcompose" alt="Jetpack Compose">
  <img src="https://img.shields.io/badge/Versi-v1.0.6-0ea5e9?style=flat-square" alt="Versi">
</p>

**WatchShutter** adalah aplikasi Android open-source yang menghubungkan tombol **Remote Shutter** smartwatch langsung ke **aplikasi kamera bawaan HP**, sehingga kualitas HDR, mode malam, pemrosesan warna, dan perpindahan lensa pabrikan tetap utuh.

---

## Language / Bahasa
* [English (Main)](README.md)
* [Bahasa Indonesia](README.id.md)

---

## Daftar Isi
- [Fitur Utama](#fitur-utama)
- [Perangkat yang Didukung](#perangkat-yang-didukung)
- [Cara Memasang (APK Signed)](#cara-memasang-apk-signed)
- [Pengaturan Awal](#pengaturan-awal)
- [Cek Pembaruan Aplikasi](#cek-pembaruan-aplikasi)
- [Struktur Proyek](#struktur-proyek)
- [Build & Uji Lokal](#build--uji-lokal)
- [Standar CI/CD & Rilis](#standar-cicd--rilis)
- [Keamanan & Privasi](#keamanan--privasi)
- [Kontribusi & Lisensi](#kontribusi--lisensi)

---

## Fitur Utama
- **Pemicu Kamera Bawaan Langsung** — Menekan tombol shutter kamera bawaan HP lewat Layanan Aksesibilitas agar pemrosesan foto asli tetap terjaga.
- **Koneksi Jam Langsung** — Terhubung langsung melalui Bluetooth (RFCOMM & BLE) lengkap dengan diagnostik protokol di Pengaturan.
- **Penyimpanan Kredensial Terenkripsi** — Account ID, token autentikasi, dan kunci pairing dilindungi Android Keystore (`AES-256-GCM`).
- **Timer, Burst & Kalibrasi** — Mendukung kalibrasi koordinat cadangan, timer, dan burst.
- **Dwi Bahasa** — Mendukung Bahasa Indonesia dan English.
- **Cek Pembaruan Bawaan** — Memeriksa GitHub Releases tanpa pemasangan diam-diam.

## Perangkat yang Didukung
| Kategori | Dukungan |
| --- | --- |
| **Smartwatch** | Jam Huawei dengan dukungan Remote Shutter. Terverifikasi di unit asli: Watch GT 5 dan Band 10. GT 6/GT 7 dan Band 11/11 Pro memakai jalur koneksi gerbang v1.0.6, belum terverifikasi di unit asli. Honor eksperimental dan belum teruji. |
| **HP Android** | Android 8.0+ (API 26), target API 35 |

## Cara Memasang (APK Signed)
1. Buka halaman **[GitHub Releases](https://github.com/putuwahyu29/watchshutter/releases)**.
2. Unduh **`watchshutter-v<versi>-universal-release.apk`**.
3. Izinkan instalasi dari browser/pengelola file jika diminta (`minSdk 26` / Android 8.0+).

> Hanya **APK release bertanda tangan (signed)** yang diterbitkan di GitHub Releases. Build debug tidak pernah dipublikasikan sebagai rilis GitHub.

## Pengaturan Awal
1. **Account ID (Langkah 1):** Ketuk **Ambil otomatis** untuk mengambil angka Account ID secara aman (kata sandi tidak disimpan; sesi WebView langsung dibersihkan saat ditutup) atau isi manual.
2. **Lepaskan Koneksi Jam Sementara (Langkah 2):** Jam hanya menerima satu koneksi aktif dalam satu waktu. **Paksa Berhenti** aplikasi pendamping resmi jam di Pengaturan HP (**jangan unpair**), lalu ketuk **Hubungkan Jam** di WatchShutter. **Pengecualian — Watch GT 6/GT 7 dan Band 11/11 Pro:** lepas pasangan (unpair/unbind) jam di Huawei Health dulu (jam hanya bisa terikat ke satu aplikasi; jangan setujui peringatan hapus data), hubungkan di WatchShutter, lalu pasangkan lagi ke Huawei Health sesudahnya.
3. **Aktifkan Layanan Aksesibilitas (Langkah 3):** Dipakai khusus untuk membuka kamera bawaan dan menekan tombol shutter saat ada event dari jam.

## Cek Pembaruan Aplikasi
Buka **Pengaturan → Cek Pembaruan dari GitHub**. WatchShutter memeriksa `https://api.github.com/repos/putuwahyu29/watchshutter/releases/latest`, membandingkan Semantic Versioning terhadap `BuildConfig.VERSION_NAME`, dan menautkan langsung ke APK bertanda tangan terbaru.

## Struktur Proyek
```text
watchshutter/
├── app/                     # Aplikasi Android (Kotlin + Compose + Material 3)
│   └── src/main/java/id/wahyu/huaweishutter/
│       ├── MainActivity.kt              # UI 3 tab (Jam, Bantuan, Pengaturan)
│       ├── Core.kt                      # Preferensi, bahasa, log event & profil kamera
│       ├── ShutterAccessibilityService.kt # Pemicu tombol shutter kamera bawaan & kalibrasi
│       ├── AccountIdHelper.kt           # Parser cookie & masking helper
│       ├── RemoteEntry.kt               # Entry internal (exported=false, fail-closed)
│       └── watch/                       # Protokol, transport RFCOMM/BLE, klien, kripto & UpdateChecker
├── branding/                # Aset logo (PNG)
├── CHANGELOG.md
├── LICENSE                  # Lisensi MIT
└── .github/workflows/       # Workflow CI Android & rilis APK signed
```

> **Catatan package:** `namespace` dan `applicationId` di `app/build.gradle.kts` adalah `com.awd.watchshutter`; kode sumber Kotlin berada di `id.wahyu.huaweishutter`.

## Build & Uji Lokal
**Prasyarat:** JDK 17+, Android SDK 35 (`platforms;android-35`, `build-tools;35.0.0`).

```bash
./gradlew lintDebug testDebugUnitTest assembleDebug --no-daemon
```

## Standar CI/CD & Rilis
- **Workflow:** [`.github/workflows/android.yml`](.github/workflows/android.yml)
  - Pada push/PR ke `main`: menjalankan Lint, unit test, dan memverifikasi kompilasi debug.
  - Pada tag versi (`v*`): **wajib** mengisi keempat secret signing di bawah ini (`apksigner verify` dijalankan sebelum upload; tanpa fallback debug):
    - `ANDROID_KEYSTORE_BASE64`
    - `ANDROID_KEYSTORE_PASSWORD`
    - `ANDROID_KEY_ALIAS`
    - `ANDROID_KEY_PASSWORD`
  - **Judul Rilis:** `WatchShutter vX.Y.Z`
  - **Asset Rilis:** `watchshutter-vX.Y.Z-universal-release.apk`
- **Versi:** Semantic Versioning (`MAJOR.MINOR.PATCH`). Perbarui `versionCode` dan `versionName` di `app/build.gradle.kts`.

## Keamanan & Privasi
- `RemoteActivity` dan `RemoteReceiver` bersifat `exported="false"` dengan verifikasi token acak 32 byte constant-time (fail-closed).
- Backup cloud/perangkat dimatikan (`allowBackup="false"`, `backup_rules.xml`, `data_extraction_rules.xml`).
- Data sensitif (Account ID, token autentikasi, kunci pairing) dienkripsi dengan **Android Keystore (`AES-256-GCM`)**.
- WebView login membatasi navigasi ketat ke `https://` pada host tepercaya, menolak error SSL, menonaktifkan akses file/konten, dan membersihkan cookie/cache saat ditutup.
- Tanpa pelacakan atau telemetri; satu-satunya permintaan jaringan latar belakang adalah pemeriksaan opsional pembaruan GitHub Releases.

## Kontribusi & Lisensi
- **Pembuat & Pengelola:** Agus Wahyu Dupayana ([@putuwahyu29](https://github.com/putuwahyu29))
- **Lisensi:** [Lisensi MIT](LICENSE)
- Kontribusi, laporan bug, dan pull request sangat dipersilakan. Pastikan tidak pernah melakukan commit keystore, secret, atau APK hasil build ke Git.
