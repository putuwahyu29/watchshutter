# WatchShutter

<p align="center">
  <img src="branding/watchshutter-logo.png" width="128" height="128" alt="WatchShutter Logo">
</p>

<p align="center">
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-MIT-yellow.svg?style=flat-square" alt="MIT License"></a>
  <img src="https://img.shields.io/badge/Platform-Android-green?style=flat-square&logo=android" alt="Platform">
  <img src="https://img.shields.io/badge/Language-Kotlin-purple?style=flat-square&logo=kotlin" alt="Kotlin">
  <img src="https://img.shields.io/badge/UI-Jetpack%20Compose-blue?style=flat-square&logo=jetpackcompose" alt="Jetpack Compose">
  <img src="https://img.shields.io/badge/Version-v1.0.6-0ea5e9?style=flat-square" alt="Version">
</p>

**WatchShutter** is an open-source Android app that bridges your smartwatch's **Remote Shutter** button directly to your phone's **stock camera app**, preserving native HDR, night mode, color tuning, and lens switching.

---

## Language / Bahasa
* [English (Main)](README.md)
* [Bahasa Indonesia](README.id.md)

---

## Table of Contents
- [Features](#features)
- [Supported Devices](#supported-devices)
- [Installation (Signed APK)](#installation-signed-apk)
- [First-Time Setup](#first-time-setup)
- [In-App Update Checker](#in-app-update-checker)
- [Project Structure](#project-structure)
- [Build & Test Locally](#build--test-locally)
- [CI/CD & Release Standards](#cicd--release-standards)
- [Security & Privacy](#security--privacy)
- [Contributing & License](#contributing--license)

---

## Features
- **Direct Stock Camera Trigger** — Fires your phone's built-in camera shutter button via Accessibility Service so native camera processing stays intact.
- **Direct Watch Connection** — Connects directly over Bluetooth (RFCOMM & BLE) with protocol diagnostics built into Settings.
- **Encrypted Credential Storage** — Account ID, auth tokens, and pairing keys are protected using Android Keystore (`AES-256-GCM`).
- **Timer, Burst & Calibration** — Includes shutter calibration fallback, timer, and burst support.
- **Bilingual UI** — Full English and Indonesian localization.
- **Built-In Update Checker** — Checks GitHub Releases directly without silent installs.

## Supported Devices
| Category | Support |
| --- | --- |
| **Smartwatches** | Huawei watches with Remote Shutter support. Verified on physical units: Watch GT 5 and Band 10. GT 6/GT 7 and Band 11/11 Pro use the v1.0.6 gated connection path, not yet verified on physical units. Honor is experimental and unverified. |
| **Android Phones** | Android 8.0+ (API 26), target API 35 |

## Installation (Signed APK)
1. Open the **[GitHub Releases](https://github.com/putuwahyu29/watchshutter/releases)** page.
2. Download **`watchshutter-v<version>-universal-release.apk`**.
3. Allow installation from your browser/file manager if prompted (`minSdk 26` / Android 8.0+).

> Only **signed release APKs** are published on GitHub Releases. Debug builds are never published as releases.

## First-Time Setup
1. **Account ID (Step 1):** Tap **Auto-fetch** to retrieve your numeric Account ID securely (no password is stored; WebView session data is cleared immediately on close) or enter it manually.
2. **Release Watch Connection (Step 2):** Watches allow only one active companion connection at a time. Temporarily **Force Stop** your watch's official companion app in Android Settings (**do not unpair**), then tap **Connect Watch** in WatchShutter. **Exception — Watch GT 6/GT 7 and Band 11/11 Pro:** unpair/unbind the watch in Huawei Health first (it can only be bound to one app; do not accept data-erasure warnings), connect in WatchShutter, and pair it back to Huawei Health afterwards.
3. **Enable Accessibility Service (Step 3):** Used solely to open the stock camera app and press the shutter button on watch events.

## In-App Update Checker
Open **Settings → Check for Updates from GitHub**. WatchShutter queries `https://api.github.com/repos/putuwahyu29/watchshutter/releases/latest`, compares semantic versions against `BuildConfig.VERSION_NAME`, and provides a direct link to the latest signed APK.

## Project Structure
```text
watchshutter/
├── app/                     # Android app (Kotlin + Compose + Material 3)
│   └── src/main/java/id/wahyu/huaweishutter/
│       ├── MainActivity.kt              # 3-tab UI (Watch, Help, Settings)
│       ├── Core.kt                      # Preferences, locale, event log & camera profiles
│       ├── ShutterAccessibilityService.kt # Stock camera shutter trigger & calibration
│       ├── AccountIdHelper.kt           # Cookie parser & masking helper
│       ├── RemoteEntry.kt               # Internal entry (exported=false, fail-closed)
│       └── watch/                       # Protocol, RFCOMM/BLE transport, client, crypto & UpdateChecker
├── branding/                # Vector logo asset (SVG)
├── CHANGELOG.md
├── LICENSE                  # MIT License
└── .github/workflows/       # Android CI & signed release workflow
```

> **Package note:** `namespace` and `applicationId` in `app/build.gradle.kts` are `com.awd.watchshutter`; Kotlin sources live under `id.wahyu.huaweishutter`.

## Build & Test Locally
**Prerequisites:** JDK 17+, Android SDK 35 (`platforms;android-35`, `build-tools;35.0.0`).

```bash
./gradlew lintDebug testDebugUnitTest assembleDebug --no-daemon
```

## CI/CD & Release Standards
- **Workflow:** [`.github/workflows/android.yml`](.github/workflows/android.yml)
  - On pushes/PRs to `main`: runs Lint, unit tests, and verifies debug compilation.
  - On version tags (`v*`): **requires** all four signing secrets below (`apksigner verify` runs before upload; no debug fallback):
    - `ANDROID_KEYSTORE_BASE64`
    - `ANDROID_KEYSTORE_PASSWORD`
    - `ANDROID_KEY_ALIAS`
    - `ANDROID_KEY_PASSWORD`
  - **Release Title:** `WatchShutter vX.Y.Z`
  - **Release Asset:** `watchshutter-vX.Y.Z-universal-release.apk`
- **Versioning:** Semantic Versioning (`MAJOR.MINOR.PATCH`). Update `versionCode` and `versionName` in `app/build.gradle.kts`.

## Security & Privacy
- `RemoteActivity` and `RemoteReceiver` are `exported="false"` with constant-time 32-byte token verification (fail-closed).
- Cloud/device backups are disabled (`allowBackup="false"`, `backup_rules.xml`, `data_extraction_rules.xml`).
- Sensitive data (Account ID, auth tokens, pairing keys) is encrypted with **Android Keystore (`AES-256-GCM`)**.
- Login WebView restricts navigation strictly to `https://` on trusted hosts, cancels SSL errors, disables file/content access, and clears cookies/cache on close.
- No telemetry or tracking; the only background network feature is the optional GitHub Releases update check.

## Contributing & License
- **Author & Maintainer:** Agus Wahyu Dupayana ([@putuwahyu29](https://github.com/putuwahyu29))
- **License:** [MIT License](LICENSE)
- Contributions, bug reports, and pull requests are welcome. Please keep secrets, keystores, and compiled APKs out of Git commits.
