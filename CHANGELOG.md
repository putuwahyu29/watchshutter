# Changelog

## [Unreleased] — Public Open-Source Standardization
- Standardized repository name to `watchshutter` and updated in-app update checker URLs and tests.
- Standardized copyright holder in `LICENSE` and app strings to **Agus Wahyu Dupayana (`@putuwahyu29`)**.
- Updated CI/CD workflow to strictly publish **verified signed release APKs only** (`watchshutter-vX.Y.Z-universal-release.apk`); debug APKs are no longer published to GitHub Releases.
- Cleaned up legacy signing env fallbacks and removed deprecated patch / generation metadata files.
- Added English primary `README.md` alongside Indonesian `README.id.md`.

## 1.0.0 — Initial Public Release
- Initial release using Semantic Versioning (`versionCode = 1`, `versionName = "1.0.0"`).
- Direct Huawei/Honor Bluetooth Remote Shutter trigger for stock Android camera apps via Accessibility Service.
- Encrypted storage (`AES-256-GCM` via Android Keystore), hardened Huawei WebView login, protocol diagnostics, bilingual UI (ID/EN), and GitHub Releases update checker.
