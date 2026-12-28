# OneUI DSU Manager

A root-powered Android Dynamic System Updates (DSU) manager styled with [Koch2333/Oneuix](https://github.com/Koch2333/Oneuix) (One UI 8 / Android 16 Jetpack Compose components).

## Features

- **Direct `dynamic_system` root engine** (`DsuHelper` bundled as `assets/dsu_helper.dex`, executed via `su` + `app_process` — does not require `com.android.dynsystem`).
- **Multiple input formats:**
  - Multi-partition DSU `.zip` (streams `*.img` entries directly)
  - Single raw GSI `.img`
  - Gzip-compressed single GSI `.img.gz` / `.gz` (exact uncompressed size tracking, safe for ≥ 4 GB images)
  - Android A/B OTA custom ROM `.zip` with `payload.bin` (`CrAU v2`, pure-Java protobuf parser + XZ/BZip2 decoding for `REPLACE`, `REPLACE_BZ`, `REPLACE_XZ`, and `ZERO`; automatically filters to dynamic OS partitions and skips firmware/boot partitions)
- **Userdata storage selector:** `8 GB`, `16 GB`, `32 GB`, `64 GB` via Oneuix `SpinnerPreference`.
- **Keep vs. Discard userdata on update:** When flashing another image while a DSU is already installed, prompts to either preserve existing userdata (`userdata_gsi.img.0000` + `/metadata/vold/metadata_encryption/dsu/dsu` with extent-preserving sparse copy-back and rollback on failure) or start fresh.
- **Sticky mode & Reboot controls:** Toggle between one-shot boot and sticky mode (`setEnable(true, !sticky)` + `/metadata/gsi/dsu/one_shot_boot`).
- **Dynamic UI controls:**
  - `Select` turns into a red `Discard` button when a DSU is installed (tapping the Source Image row still lets you pick an update).
  - `Install DSU` turns into `Reboot to DSU` when a DSU is installed and no new image is selected.
  - 2×2 individual `OneuixCard` System Status tiles with per-tile refresh spinner.

## Project Structure

- `app/` — Jetpack Compose UI (`MainActivity.kt`, `DsuController.kt`) using `Oneuix`
- `src/com/oneui/dsumanager/root/` — Root `app_process` helper (`DsuHelper.java`, `PayloadParser.java`)
- `libs/` — Pure-Java `xz-1.10.jar` and `commons-compress-1.21.jar` for `payload.bin` decoding
- `build.ps1` — Compiles `dsu_helper.dex` (and also supports building the standalone legacy View APK)

## Building

1. Clone the UI library into `Oneuix/`:
   ```powershell
   git clone --depth 1 https://github.com/Koch2333/Oneuix.git Oneuix
   ```
2. If you only have Android SDK Platform 36 installed, change `compileSdk = 35` to `compileSdk = 36` in:
   - `Oneuix/oneuix/build.gradle.kts`
   - `Oneuix/oneuix-preference/build.gradle.kts`
3. Create `local.properties` pointing to your Android SDK:
   ```properties
   sdk.dir=D\:\\Android\\Sdk
   ```
4. Build the root helper dex (`app/src/main/assets/dsu_helper.dex`) using `javac` + `d8` (see step 1 of `build.ps1`), ensure a signing keystore exists (`dsu-debug.keystore`), then build the APK:
   ```powershell
   .\Oneuix\gradlew.bat :app:assembleRelease
   ```
   Output: `app/build/outputs/apk/release/app-release.apk`.

## Requirements

- Android 10+ (API 29+)
- Unlocked bootloader
- Root access (`su` via KernelSU / Magisk)
- JDK 21 & Android SDK 36
