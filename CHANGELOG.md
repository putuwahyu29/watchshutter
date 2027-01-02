# Changelog

## [1.0.7] - 2027-01-02

### Security, Standards & Hygiene
- Added `SECURITY.md`, `CONTRIBUTING.md`, `CODE_OF_CONDUCT.md`, `.github/dependabot.yml`, `.github/pull_request_template.md`, and issue templates.
- Hardened Huawei login `WebView` settings (disallowed mixed content, file/universal URL access, multiple windows, JS auto-open windows; enabled Safe Browsing).
- Bumped version to `1.0.7` (`versionCode` 8).

## 1.0.6 — Gated Connection Fix for GT 6/GT 7 and Band 11/11 Pro
- Watch GT 6/GT 6 Pro, GT 7/GT 7 Pro, Band 11, and Band 11 Pro now use a gated connection path (same policy as HuaFace Studio v1.0.6): secure RFCOMM only (20s), first pairing never over BLE, BLE only for saved-key reconnect from a visible advertisement, transport fallback also on auth failure, remembered successful transport per address, and a cap on repeated auth-failure reconnect cycles.
- For those models, guidance now says to unpair/unbind in Huawei Health first (the watch can only be bound to one app; do not accept data-erasure warnings). Other models keep the previous guidance.
- GT 5, Band 10, and other previously working models keep the exact v1.0.5 connection path, including connect-only-on-tap and session reconnect. The gated fix is not yet verified on physical GT 6/GT 7/Band 11 Pro units.

## 1.0.5 — Top Setup Progress Indicator
- Added a compact `Steps` / `X/3` progress header at the top of the Watch screen while setup is incomplete so users can see their overall progress without scrolling to the bottom card.

## 1.0.4 — Automatic Huawei Login "Find Device" Guidance
- Added clear **"Find Device"** guidance in the automatic Huawei sign-in dialog and cookie-not-found status message (Indonesian & English) so users know what to tap on the Huawei Mobile Cloud menu.

## 1.0.3 — GATT State Machine Hardening, 2-Phase Scan & Diagnostics UI
- Fixed duplicate/triple `discoverServices()` race in `BleTransport` by routing `onMtuChanged` and an 8s MTU fallback through a single `AtomicBoolean`-guarded discovery method.
- Added Android BLE reliability safeguards: 350ms settle delay before `discoverServices()`, 1× retry and 12s timeout, best-effort GATT cache `refresh()` when `FE86` is missing, `setCharacteristicNotification()` return check, 200ms delay before `writeDescriptor(CCCD)` with 1× retry and 8s timeout, `mainHandler` on `connectGatt`, 35s outer connect timeout so `status=147` reports clearly, and clearer recovery guidance noting no pairing-key reset is needed for `147`/`133`/`8`/`19`.
- Upgraded `findBleAdvertiser()` to a 2-phase scan (2.5s filtered, then 3.5s unfiltered fallback) with RSSI/`fe86`/packet-count logging, added Honor service UUID to the device picker scan filter, and logged phone model/OS/API, `device.type`, `bondState`, and `osGattConnected`.
- Increased protocol log retention to 150 lines and added **Share diagnostic log** buttons on both the connection error card and Protocol Diagnostics in Settings.

## 1.0.2 — Protocol Alignment, HiChain Filtering & Diagnostics
- Fixed `SecurityNegotiation` parsing so multi-byte `RESULT_SUCCESS` (`100000`) in tag `0x7F` no longer overwrites single-byte `authType`.
- Tightened HiChain reply filtering to match proof keys (`isoSalt`, `returnCodeMac`, `encAuthToken`, and completion markers) and only wipe saved keys on actual rejection (`groupErrorMsg` / proof mismatch), not transient timeouts.
- Added `0x5A` protocol-level slicing capped by the active BLE MTU (`min(mtu - 3, 512) - 8`) while leaving RFCOMM Classic unchanged.
- Added 1× `LinkParams` timeout retry (`8s` then `10s`), stale `BluetoothGattCallback` guards, `IllegalArgumentException` handling on `writeCharacteristic`, `authVersion == 4` key mapping, and `abs()` timezone minute calculation.
- Added redacted hex/ASCII/resync diagnostic logging when non-`0x5A` bytes are skipped.

## 1.0.1 — Band 9/11 Pairing Hardening, 512B BLE Cap & Auto-Update
- Capped BLE GATT write chunks at `min(mtu - 3, 512)` bytes to match Android 14+ `GATT_MAX_ATTR_LEN` limits.
- Added `PendingRequest` predicate filtering in `HuaweiWatchClient` to ignore intermediate/stale HiChain packets (Band 9 / Band 11) and clearer recovery steps on rejected pairing keys.
- Updated Account ID help/hint labels from "usually 17" to `15–20 digits (e.g. 17 or 19 digits)` and added 19-digit unit test.
- Added silent automatic update check on app launch (12-hour throttle) with direct APK download dialog and homepage link (`https://huawrist.biz.id`) in About.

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
