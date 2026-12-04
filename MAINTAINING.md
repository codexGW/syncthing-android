# Maintaining `syncthing-android`

This runbook documents the build invariants, signing and release workflow, verification checks, device migration/rollback procedure, and ongoing maintenance cadence for this fork.

---

## 1. Toolchain and Build Invariants

All CI and local release builds run inside the pinned container defined in [`docker/Dockerfile`](docker/Dockerfile).

### Pinned Toolchain Versions

| Component | Pinned Version / Setting | Source of Truth |
| --- | --- | --- |
| Base image | `eclipse-temurin:11-jdk-jammy` (pinned by SHA-256 digest) | `docker/Dockerfile` |
| JDK | Java 11 (`sourceCompatibility` / `targetCompatibility` = `11`) | `docker/Dockerfile`, `app/build.gradle.kts` |
| Gradle | `8.5` | `gradle/wrapper/gradle-wrapper.properties` |
| Android Gradle Plugin | `7.3.1` | `build.gradle.kts` |
| `compileSdk` / `buildToolsVersion` | `34` / `34.0.0` | `app/build.gradle.kts`, `docker/Dockerfile` |
| `targetSdk` / `minSdk` | `34` / `21` | `app/build.gradle.kts` |
| Android NDK | r28c (`28.2.13676358`) | `build.gradle.kts` (`ndkVersionShared`), `docker/Dockerfile` (`NDK_VERSION`) |
| Go toolchain | `1.27.4` with `GOTOOLCHAIN=local` (SHA-256 verified) | `docker/Dockerfile` |
| Native packaging | `useLegacyPackaging = true` | `app/build.gradle.kts` |
| Native linker flags | `-extldflags=-Wl,-z,max-page-size=16384` and `-checklinkname=0` | `syncthing/build-syncthing.py` |

### Key Invariants

- **Unsuppressed AGP `compileSdk` warning:** AGP `7.3.1` emits a warning when compiling against `compileSdk = 34`. `android.suppressUnsupportedCompileSdk` is intentionally **not** set so the warning stays visible as a reminder of the pinned AGP/SDK boundary.
- **No silent NDK drift:** Both `syncthing/build-syncthing.py` and `scripts/verify-apk.sh` fail closed if `NDK_VERSION` disagrees with `ndkVersionShared` in `build.gradle.kts` or if `source.properties` does not match the pinned revision.
- **NDK fallback rule:** Never fall back to NDK r25c. Falling back to NDK r27d is permitted **only** for a verified NDK r28c CGO bug, with the minimal reproduction documented in the PR.
- **Standalone toolchain PR rule:** Any toolchain change (Go, NDK, JDK, Gradle, AGP, Android SDK, or Docker base image) must land in its own standalone PR, separate from Syncthing core bumps and application code changes, so regressions are easy to isolate and revert.
- **Upgrade triggers:** Only upgrade pinned toolchain components when one or more of the following triggers apply:
  - **(a)** Upstream Syncthing `go.mod` requires a newer Go version than `GO_VERSION` in `docker/Dockerfile`.
  - **(b)** A security vulnerability or critical defect affects Go, JDK, NDK, Gradle, AGP, or an app dependency.
  - **(c)** An Android OS update breaks runtime behavior, foreground service execution, packaging, or ELF loading under the current SDK/NDK.
  - **(d)** A platform/compatibility change requires raising `compileSdk` or `targetSdk`.
  - **(e)** Upstream base image, Gradle, or SDK download deprecation breaks reproducible builds.
  - **(f)** Build or verification tooling (`aapt2`, `apksigner`, `llvm-readelf`, Android command-line tools) requires an update.

---

## 2. Target SDK and Future `targetSdk >= 35` Considerations

`targetSdk` is set to `34` (Android 14) using the `specialUse` foreground service type (`android.permission.FOREGROUND_SERVICE_SPECIAL_USE`, `android:foregroundServiceType="specialUse"`, and `android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE`).

- **Why `specialUse` (and never `dataSync`):** For apps targeting Android 15 (API 35) or higher, `dataSync` foreground services are capped at 6 hours per 24-hour window and restricted from starting from `BOOT_COMPLETED`. `specialUse` fits a sideloaded, continuously running user-configured peer-to-peer sync daemon without those restrictions.
- **Invariants for `targetSdk = 34`:**
  - `SyncthingService` enters the foreground via `ForegroundServiceCompat.startForegroundSpecialUse(...)` passing `ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE` on API 34+ and the two-argument `startForeground` on API < 34.
  - `SyncthingService.onStartCommand` promotes the service to the foreground first thing (before constructing `RunConditionMonitor`), and if Android refuses that initial promotion with an exception on API 26 or higher, the service stops without starting the daemon (so background restarts on Android 12 and later depend on the battery-optimization exemption or one of Android's other background-start exemptions). Android can also decline a promotion without throwing, for example when the `START_FOREGROUND` app-op is ignored or a background restriction applies; the app does not detect that case and carries on as it did before `targetSdk = 34`.
  - Service startup (`BootReceiver`, `AppConfigReceiver`, `MainActivity`, `WebGuiActivity`) pre-checks storage permission and handles refused background starts (`IllegalStateException` / `ForegroundServiceStartNotAllowedException` / `SecurityException`) without crashing.
  - Internal non-exported components (such as `LogActivity`) are launched only with explicit intents.
  - Dynamic receivers in `ReceiverManager` intentionally keep the two-argument `registerReceiver` without an export flag: their filters contain only protected system broadcasts (exempt from the `targetSdk = 34` flag requirement), and Android 13 does not deliver the initial sticky `CONNECTIVITY_ACTION` broadcast to a receiver registered with `Context.RECEIVER_NOT_EXPORTED`.
- **Before raising `targetSdk` to `35` or higher:**
  1. **Standalone toolchain PR:** Raising `compileSdk` past 34 requires updating `docker/Dockerfile` (`platforms;android-35+`, `build-tools`), AGP (`8.x`), and JDK (`17`) in a dedicated toolchain PR per Section 1.
  2. **Edge-to-edge layout retrofit (API 35+, opt-out removed at API 36):** Audit and apply `WindowInsets` / `fitsSystemWindows` across `FirstStartActivity` and every toolbar-bearing Activity so toolbars and bottom buttons do not collide with system bars or display cutouts.
  3. **Predictive back (API 36+) and `ACCESS_LOCAL_NETWORK` (API 37+):** Migrate `onBackPressed()` overrides to `OnBackPressedCallback` for API 36+, and add `ACCESS_LOCAL_NETWORK` permission handling (plus localhost Certificate Transparency verification) for API 37+.
  4. **Full OS compatibility review:** Re-verify `BOOT_COMPLETED` / `MY_PACKAGE_REPLACED`, `specialUse` eligibility, ongoing notification dismissal, and background LAN discovery / Doze stability on target OS releases.

---

## 3. Versioning, Local Signing, and Release Workflow

### Versioning Formula

- **`versionName`:** `MAJOR.MINOR.PATCH.N`
  - `MAJOR.MINOR.PATCH` must match the pinned stable Syncthing core tag `vMAJOR.MINOR.PATCH` in `syncthing/src/github.com/syncthing/syncthing`.
  - `N` is the wrapper release counter for that core version (`1 <= N <= 99`).
- **`versionCode`:** `MAJOR * 1_000_000 + MINOR * 10_000 + PATCH * 100 + N`
  - Example: `versionName = "2.1.7.1"` -> `baseVersionCode = 2010701`.
- **Rehearsal builds (`-PreleaseRehearsal=true`):** Sets `versionCode = baseVersionCode - 1` (e.g. `2010700`) so a first production release can verify a signed forward same-key upgrade (`2010700` -> `2010701`). Rehearsal builds must always be signed and are never published.

### Keystore Generation and Backup (One-Time Setup)

Keep signing keys completely outside the repository and never upload them to GitHub Actions or any remote CI.

1. Generate a dedicated PKCS12 release keystore in a private directory outside the repository (for example, under a secure host directory):

   ```bash
   mkdir -p "$HOME/.keys/syncthing-android"
   chmod 700 "$HOME/.keys/syncthing-android"

   keytool -genkeypair -v \
     -keystore "$HOME/.keys/syncthing-android/release.p12" \
     -storetype PKCS12 \
     -alias syncthing-release \
     -keyalg RSA \
     -keysize 4096 \
     -validity 10000
   chmod 600 "$HOME/.keys/syncthing-android/release.p12"
   ```

2. Extract the certificate's SHA-256 fingerprint (DER SHA-256, matching `apksigner verify --print-certs`):

   ```bash
   keytool -exportcert \
     -keystore "$HOME/.keys/syncthing-android/release.p12" \
     -storetype PKCS12 \
     -alias syncthing-release \
     | sha256sum | awk '{print $1}'
   ```

   You can cross-check the same digest in colon-separated form with `keytool -list -v`.

3. **Create and test 2 independent offline backups before the first production install:**
   - Store the keystore file and its password (separately or in an encrypted password manager/vault) on at least two independent offline backup media.
   - Test recovery from **each** backup by copying the keystore to a temporary directory and running `keytool -list -v` and `keytool -exportcert | sha256sum` to confirm the alias unlocks and produces the exact SHA-256 fingerprint.

4. **Commit the public certificate fingerprint (one-file PR before the first release tag):**
   - Write the single 64-character lowercase hex SHA-256 digest into `.github/release-cert-sha256.txt` (optional `#` comment lines are allowed; only one fingerprint line may be present).
   - Land `.github/release-cert-sha256.txt` in a clean one-file PR on `main` before creating your first release tag.

### Local Signed Build, Rehearsal, and Publish

`app/build.gradle.kts` fails closed on bare `./gradlew assembleRelease` unless `SYNCTHING_RELEASE_STORE_FILE`, `SYNCTHING_RELEASE_KEY_ALIAS`, and `SIGNING_PASSWORD` are all set and readable. Never pass `-PallowUnsignedRelease=true` for release builds. Run `scripts/release.sh` from a **standalone clone** (not a linked `git worktree`, because Docker mounts only the repository root at `/mnt`).

Export your signing variables in a local shell session (avoid saving passwords in shell history):

```bash
export SYNCTHING_RELEASE_STORE_FILE="$HOME/.keys/syncthing-android/release.p12"
export SYNCTHING_RELEASE_KEY_ALIAS="syncthing-release"
read -rsp "Signing password: " SIGNING_PASSWORD; echo
export SIGNING_PASSWORD
```

1. **Optional forward upgrade rehearsal (before first production release):**

   ```bash
   ./scripts/release.sh --rehearsal
   ```

   This builds `syncthing-android-v<versionName>-rehearsal-vc<versionCode-1>-<abi-slug>.apk` + `.sha256`, verifies `apksigner`, `scripts/verify-apk.sh`, `aapt2` metadata, and embedded core version, and archives it under `<archive-dir>/rehearsal`. Delete the rehearsal APK once your forward same-key upgrade test succeeds.

2. **Build, sign, verify, and archive a release locally (does not publish):**

   ```bash
   ./scripts/release.sh
   ```

   Outputs:
   - Staging copy under gitignored `app/build/outputs/release/syncthing-android-v<versionName>-<abi-slug>.apk` (+ `.sha256`)
   - Offline archive copy under `${SYNCTHING_RELEASE_ARCHIVE_DIR:-$HOME/syncthing-android-releases}` (+ `.sha256` and `.build-info` provenance record; clean archives are installed with locking and atomic no-replace creation so an existing release is never silently overwritten)
   - One-line release record summary printed to stdout

3. **Tag and publish the exact archived APK to GitHub Releases (opt-in):**
   - Ensure `main` is clean, CI is green, and the archived APK from step 2 has passed device verification.
   - Create an annotated tag on `HEAD` matching `v<versionName>` (e.g. `git tag -a v2.1.7.1 -m "v2.1.7.1"`) and push the tag to `origin` (`git push origin v2.1.7.1`).
   - Run:

     ```bash
     ./scripts/release.sh --publish --tag v2.1.7.1
     ```

   `--publish` refuses dirty trees, rehearsal mode, `--fingerprint-file` overrides, non-GitHub or multi-destination `origin` remotes, and conflicting `GH_REPO` / `GH_HOST` settings. It reads the expected signing fingerprint directly from `${TAG}:.github/release-cert-sha256.txt`, verifies that `origin`'s peeled tag matches `HEAD`, checks the archived `.sha256` byte-for-byte and confirms `.build-info` records `mode=release` on the exact tagged `wrapper_commit` before re-verifying the exact already-archived APK (`sha256sum -c`, `apksigner`, `aapt2`, `go version -m`, `scripts/verify-apk.sh`) without rebuilding or overwriting it, and runs a non-draft `gh release create --repo github.com/<origin-owner/repo> --verify-tag` (with `GH_REPO` and `GH_HOST` unset) uploading only the verified `.apk` and `.sha256` (matching Obtainium's `arm64-v8a\.apk$` asset filter).

### Offline Release Archive

Keep every published `.apk` and `.sha256` in your offline archive directory (`--archive-dir` / `SYNCTHING_RELEASE_ARCHIVE_DIR`, default `$HOME/syncthing-android-releases`) and include it in regular backups so you can always inspect or reinstall a known-good signed APK offline.

### Signing Key Loss Recovery

Android does not allow in-place upgrades across different signing certificates. If the release signing key is ever permanently lost:

1. Generate a new PKCS12 keystore outside the repository and create 2 tested offline backups.
2. Export a verified 5-file configuration backup from every installed device (see [Phase 1](#phase-1-quiesce-offline-backup-and-verified-export)).
3. Update `.github/release-cert-sha256.txt` with the new certificate's SHA-256 fingerprint and clearly document the signer rotation in the GitHub Release notes.
4. On each device, uninstall the old-key installation (`io.github.codexgw.syncthingandroid`), install the new-key release APK, import the verified config backup offline, restore wrapper settings, and reconnect peers one at a time.

---

## 4. Verification, Test-Install Isolation, and Device Checklist

### Automated CI Verification

Every pull request and push to `main` runs `.github/workflows/build-app.yaml` inside `docker/Dockerfile` and verifies:

- **Native ELF & 16 KB `PT_LOAD` alignment (`scripts/verify-apk.sh`):** Every post-strip `lib/*/*.so` is checked with pinned NDK `llvm-readelf` for expected `e_machine`, PIE (`ET_DYN`), non-zero entry point and valid `PT_INTERP` on `libsyncthing.so`, and `PT_LOAD` segment alignment `p_align >= 0x4000` (16384).
- **Manifest & badging (`aapt2`):** Exact `applicationId`, default/localized/launcher labels, `targetSdkVersion='34'`, `FOREGROUND_SERVICE` and `FOREGROUND_SERVICE_SPECIAL_USE` permissions without `maxSdkVersion`, `com.nutomic.syncthingandroid.service.SyncthingService` with `foregroundServiceType="specialUse"`, `exported="false"`, and non-empty `PROPERTY_SPECIAL_USE_FGS_SUBTYPE`, requested `native-code` ABIs, `extractNativeLibs` absent or `true`, exact `${applicationId}.action.START/STOP` actions on `AppConfigReceiver`, and zero `com.nutomic.syncthingandroid` authority or action collisions.
- **Compressed native packaging:** No duplicate ZIP entries and every `lib/*/*.so` stored compressed (`ZIP_DEFLATED` / `Defl*`), consistent with `useLegacyPackaging = true`.
- **Informational `zipalign -c -P 16 -v 4`:** Logged for visibility only and never fails the check (compressed `.so` entries under `useLegacyPackaging = true` are extracted at install time rather than memory-mapped directly from the APK).
- **Fail-closed release signing & `scripts/release.sh` self-test:** Verifies `check-version.bash`, bare `assembleDebug` without signing env, fail-closed rejections of unsigned/partial/conflicting release invocations, and an end-to-end `scripts/release.sh` run (normal + `--rehearsal` + negative guards) using a throwaway PKCS12 keystore outside the workspace.
- **Honest 16 KB page-size runtime claim:** Passing static 16 KB `PT_LOAD` checks in CI is necessary but **not** sufficient to claim verified 16 KB runtime compatibility. Only claim full verified 16 KB runtime support for the shipped `arm64-v8a` release after running the device checklist on an actual 16 KB page-size device confirmed via `adb shell getconf PAGE_SIZE` returning `16384`.
  - **Recorded partial check (2026-12-03, app `2.1.7.2` debug, `x86_64`):** On an Android 17 16 KB emulator image (`google_apis_ps16k`, `getconf PAGE_SIZE` = `16384`, running natively without page-size compatibility mode), the `x86_64` debug build starts and runs: clean install, first start, service reaching `ACTIVE`, a single `libsyncthing.so` process staying alive through a 3-minute soak, Web GUI responding over localhost HTTPS, **Exit** stopping the daemon cleanly, no Android 16 KB compatibility warning dialog, and no linker, page-alignment, `SIGSEGV`, or `SIGBUS` errors in `logcat`.
  - **Still unverified on 16 KB:** The shipped `arm64-v8a` binary, any real 16 KB hardware, the release-signed APK, peer file transfer, overnight idle, reboot auto-start, run conditions and network toggles, debug facilities / delta reset, config preservation, and export/import. Until those are tested, do not claim more than that the `x86_64` debug build starts and runs on a 16 KB Android 17 emulator.

### Test-Install Isolation Rules

Because Android tracks a single APK, `versionCode`, and signer per package ID across all users on a device:

- **Pre-cutover (before production install exists on the device):** You may test release APKs (`io.github.codexgw.syncthingandroid`) in a secondary Android user or work profile:
  - First list all users (`adb shell pm list users`) and verify the package is absent from every other user (`adb shell pm list packages --user <id> io.github.codexgw.syncthingandroid` for each `<id>`).
  - Always pass `--user <test-id>` on every `adb install`, `adb shell pm`, and `adb shell am` command (including `adb shell pm uninstall --user <test-id>`).
  - Perform a full uninstall across all users (without `-k`) before switching signers (for example, when replacing a test-signed APK with the production-signed APK), and confirm `adb shell pm path io.github.codexgw.syncthingandroid` prints nothing.
- **Post-cutover (once production is installed on your primary device):** **Prefer a separate disposable device or matching isolated Android image** for same-package release upgrade testing. Never install or test candidate release APKs in another profile on the production phone.
- **Practical single-device fallback (when no spare device is available):**
  1. Build or download the exact release tag's `.debug` APK (`io.github.codexgw.syncthingandroid.debug`, which has a separate package ID, data directory, and backup path).
  2. Run the smoke checklist on the `.debug` build side-by-side without disturbing production.
  3. Take a fresh, off-device-verified 5-file config export from the production install.
  4. Update the production install in place (`adb install -r --user <production-id> <signed-release.apk>` or via Obtainium).

### Emulator Testing

Use an Android emulator for quick smoke checks, UI/lifecycle regression tests, and initial 16 KB page-size startup checks without touching a production phone.

- **Build and verify an `x86_64` debug APK:** The default build produces `arm64-v8a` only. From a standalone clone using the pinned Docker image ([`docker/README.md`](docker/README.md)), override `SYNCTHING_ABIS=x86_64` to build and verify a debug APK (`scripts/verify-apk.sh` validates the `x86_64` ELF headers and 16 KB `PT_LOAD` alignment):

  ```bash
  docker run --rm -u "$(id -u):$(id -g)" \
    -e SYNCTHING_ABIS=x86_64 \
    -v "$PWD:/mnt" -w /mnt st-android-builder \
    ./gradlew --no-daemon buildNative assembleDebug

  docker run --rm -u "$(id -u):$(id -g)" \
    -v "$PWD:/mnt" -w /mnt st-android-builder \
    ./scripts/verify-apk.sh \
      app/build/outputs/apk/debug/app-debug.apk \
      io.github.codexgw.syncthingandroid.debug \
      "Syncthing (Debug)" \
      x86_64
  ```

- **System images:** The `x86_64` debug build has been run on Google APIs emulator images for Android 12, 13, 14, and 17 (including an Android 17 16 KB page-size image, `google_apis_ps16k`). Confirm the active page size with `adb -s <serial> shell getconf PAGE_SIZE` (`4096` vs. `16384`).
- **`adb` cautions when a physical phone is attached:** Always pass an explicit `-s <serial>` to every `adb` command so installs or shell actions never hit the wrong target, and do not mix `adb` binaries of different versions on the same host (on a version mismatch `adb` kills and restarts the shared server, interrupting commands, port forwards, and sessions running through it).
- **Limits of emulator testing:**
  - **Play Protect check requires a Play Store image:** Google APIs images without the Google Play Store show no Play Protect prompt during install. In testing with `x86_64` debug builds on an Android 17 Google Play emulator image, a build targeting API 33 was blocked with **"Unsafe app blocked"** and a build targeting API 34 installed without that dialog; over `adb install` the dialog appeared only when the `verifier_verify_adb_installs` global setting was `1`, while sideloading on the device showed it regardless.
  - **Not the shipped ABI:** On Android 17 `x86_64` emulator images, the shipped `arm64-v8a` release APK installs, but its `libsyncthing.so` crashes with `SIGSEGV` under ARM translation, so emulator runtime tests use `x86_64` debug builds rather than the shipped `arm64-v8a` release binary.
  - **No peers by default:** Emulators have no configured Syncthing peers out of the box and do not replace physical-device testing for peer transfers, OEM background/Doze behavior, or final release sign-off.

### 13-Item Device Verification Checklist

Run this checklist before cutover, after major Android OS updates, and whenever Syncthing core or wrapper runtime code changes significantly:

1. **Install & no default Camera share:** Clean install completes cleanly and does not automatically create or share a default Camera folder. With `targetSdk = 34`, testing with `x86_64` debug builds on an Android 17 Google Play emulator image did not trigger the Play Protect **"Unsafe app blocked"** dialog, though sideloading an APK that Play Protect has not seen before can still show **"App scan recommended"** (**Scan app** and **Don't install app**; **More details** → **Install without scanning** proceeds). When a blocking Play Protect prompt appears during `adb install`, choose **More details** → **Install anyway** on the device to proceed; tapping **Got it** fails the install immediately with `INSTALL_FAILED_VERIFICATION_FAILURE`, and in one test on a single device an unanswered prompt timed out and failed the same way after about 11 minutes. Do **not** disable Play Protect or the Android package verifier on a production device.
2. **Version & single process:** App UI and Web GUI report the expected app version and Syncthing core v2.x version, and exactly one `libsyncthing.so` process is running for the app's UID.
3. **Web GUI over localhost TLS:** Opening the Web GUI connects cleanly over HTTPS to localhost without certificate or authentication errors.
4. **End-to-end file transfer (`sha256sum`):** Sync test files in both directions with a peer and verify byte-for-byte integrity via `sha256sum`.
5. **Background / overnight idle stability:** With battery optimization exempted, leave the app running overnight; confirm the foreground notification remains intact, the daemon stays alive, and changes sync promptly on wake.
6. **Reboot auto-start:** With **Start on boot** enabled, reboot the device and verify the daemon starts automatically and resumes syncing.
7. **Run conditions & disabled-dialog recreation:** Toggle configured run conditions (Wi-Fi, mobile data, charging/power source, battery saver, airplane mode) and confirm Syncthing pauses and resumes cleanly without leaving stale processes. Include a regression check for the disabled-state dialog: turn on **Enable run conditions** and **Run on Wi-Fi**, turn off **Run on mobile data**, and confirm the service is `ACTIVE` on Wi-Fi. Turn Wi-Fi off, wait for `DISABLED` and the **"Syncthing is disabled"** dialog, then force an activity recreation while still disabled (rotate the screen or switch dark/light theme; Home, Recents, Settings-and-back, and screen off/on did not reproduce the issue on either build in the 4 KB emulator test). Confirm exactly one dialog is shown throughout, no orphaned dialog remains once Wi-Fi returns and the service is `ACTIVE` again, and no `WindowLeaked` lines appear in `logcat`.
8. **Network reconnect & LAN discovery:** Toggle Wi-Fi off/on and switch networks; confirm local (LAN) peer discovery and reconnection recover without manual restart.
9. **Debug facilities, delta reset & fractional watcher delay:** Toggle an `STTRACE` debug facility, verify logs reflect it, test **Reset database / deltas**, and verify a fractional `fsWatcherDelayS` (e.g. `1.5`) saves and reloads without truncation.
10. **Config preservation spot-check:** Edit a folder, device, and global setting in the Android UI, then inspect `config.xml` (or Web GUI Advanced Configuration) to confirm v2-specific and wrapper-unmanaged fields remain intact.
11. **Export / import round-trip:** Export config from Settings, verify all 5 files (`config.xml`, `cert.pem`, `key.pem`, `https-cert.pem`, `https-key.pem`) off-device, import back, and confirm identity and folders stay intact.
12. **Clean stop:** Choose **Exit** from the app and confirm no `libsyncthing.so` process remains running for the app's UID.
13. **`logcat` review:** Inspect `adb logcat` for uncaught exceptions, crashes, ANRs, or repeated REST/config serialization errors.

---

## 5. Migration from the Archived Official App and Rollback

These phases migrate an existing production install of `com.nutomic.syncthingandroid` to `io.github.codexgw.syncthingandroid` without losing Syncthing identity, folder configuration, or synced data.

### Phase 0: Read-Only Pre-Flight

1. **Confirm device ABI, page size, target Android user (`<production-id>`), and official install details:**

   ```bash
   adb shell getprop ro.product.model
   adb shell getprop ro.build.version.release
   adb shell getprop ro.build.version.sdk
   adb shell getprop ro.product.cpu.abilist
   adb shell getconf PAGE_SIZE
   adb shell pm list users
   adb shell am get-current-user
   # For every user <id> reported above:
   adb shell pm list packages --user <id> com.nutomic.syncthingandroid
   adb shell pm list packages -i --user <production-id> com.nutomic.syncthingandroid
   adb shell dumpsys package com.nutomic.syncthingandroid | grep -E "versionName|versionCode|targetSdk"
   adb shell pm path --user <production-id> com.nutomic.syncthingandroid
   ```

   Confirm `ro.product.cpu.abilist` includes `arm64-v8a` (otherwise build with the needed `SYNCTHING_ABIS` override first), and pull the official APK(s) from `pm path` for Phase 2 rollback rehearsal. User `0` is the default. If your production app runs in a nonzero user/profile, verify the exact profile-local storage path `/storage/emulated/<production-id>/...` and test pulling/pushing a harmless marker file for that user before proceeding.
2. **Record a private offline inventory (do not commit to git):**
   - Current Syncthing Device ID
   - Every shared folder: folder ID, label, filesystem path (flag any path inside `Android/data/com.nutomic.syncthingandroid/...`, which is private to the old package and must be relocated to shared storage before cutover), folder type, versioning, ignore patterns, any receive-only local changes, and encrypted/untrusted shares and passwords
   - Connected remote peers, their Syncthing versions, and their shared folder mappings
   - Free storage space on the device
   - Screenshots of every Android wrapper Settings screen (Run conditions, Behavior, Experimental, Backup, notification channels, and battery optimization settings), because Android SharedPreferences are **not** included in Syncthing's 5-file config export
   - Any automation (such as Tasker or broadcast scripts) targeting `com.nutomic.syncthingandroid`

### Phase 1: Quiesce, Offline Backup, and Verified Export

1. **Quiesce active syncs:** Let all folders reach **Up to Date** and pause editing synced files on the phone and peers. (Any intentionally kept receive-only local change needs a verified recovery copy in step 2 and a clear disposition before reconnecting peers.)
2. **Independent offline data backup:** Copy all synced folders off the device to independent offline storage and run a sample restore/checksum check to confirm the backup is readable and complete.
3. **Export and independently verify the 5-file config backup:**
   - Move any stale export aside first, then in the archived official app run **Settings → Backup → Export**.
   - **Never trust the archived app's "Export succeeded" toast alone.** Pull the export directory off the device to your workstation, verify it, and store the off-device copy encrypted:
     - All 5 files exist and are non-empty: `config.xml`, `cert.pem`, `key.pem`, `https-cert.pem`, `https-key.pem`.
     - `config.xml` is valid UTF-8 XML (`xmllint --noout config.xml` or Python `xml.etree.ElementTree`).
     - Both `(cert.pem, key.pem)` and `(https-cert.pem, https-key.pem)` are valid matching X.509 certificate and private key pairs.
     - Derive the Device ID from the exported keys using a host `syncthing` binary and confirm an exact match with your Phase 0 inventory:

       ```bash
       syncthing device-id --home /path/to/exported-backup
       ```

   - Once the encrypted off-device backup is verified, delete any moved-aside stale export copy and the official app's on-device plaintext export directory (for example `/storage/emulated/<production-id>/backups/syncthing`) so private key material (`key.pem`, `https-key.pem`) does not linger in shared storage.

### Phase 2: Rehearsals

Complete both rehearsals using **synthetic/throwaway identities only** before touching the live production app (never restore the real production `cert.pem`/`key.pem` onto a secondary profile or spare device):

1. **Synthetic `.debug` import rehearsal:**
   - Install `io.github.codexgw.syncthingandroid.debug`, rehearse the complete offline import sequence using a synthetic/throwaway export, verify startup, folders, and clean exit, then stop, clear, and uninstall `.debug` before Phase 3.
2. **Offline rollback rehearsal for the archived official app (synthetic identity only):**
   - **On a secondary test profile of the same device:** Use `adb shell pm install-existing --user <test-id> com.nutomic.syncthingandroid` rather than running `adb install` over the live production package, and rehearse offline startup/import with a **synthetic** identity only.
   - **On a separate disposable device:** Keep the disposable device in Airplane mode, install the archived official APK pulled in Phase 0 with `adb install` (or `adb install-multiple` for split APKs), and rehearse offline startup/import with a **synthetic** identity only.
   - **Mandatory offline teardown before reconnecting:** While the rehearsal target is still offline, record the rehearsal package's numeric Linux UID (`adb shell pm list packages -U --user <test-id> com.nutomic.syncthingandroid`), stop, clear, and retire the rehearsal installation (`adb shell am force-stop --user <test-id> com.nutomic.syncthingandroid`, `adb shell pm clear --user <test-id> com.nutomic.syncthingandroid`, and `adb shell pm uninstall --user <test-id> com.nutomic.syncthingandroid` — or uninstall on the disposable device), delete any synthetic export staging files, and inspect `adb shell ps -A -o UID,PID,NAME,ARGS | grep -E "libsyncthing|syncthing"` to confirm no `libsyncthing.so` process remains for that rehearsal UID (or `UID 0`) before re-enabling network connectivity. Never leave a second copy of any production identity installed or active on any profile or spare device.

### Phase 3: Offline Cutover

1. **Stop and disable the archived official app:**
   - Open `com.nutomic.syncthingandroid`, disable **Start on boot**, and choose **Exit**.
   - Force-stop and disable it for `<production-id>`, then confirm it appears in the disabled package list:

     ```bash
     adb shell am force-stop --user <production-id> com.nutomic.syncthingandroid
     adb shell pm disable-user --user <production-id> com.nutomic.syncthingandroid
     adb shell pm list packages -d --user <production-id> com.nutomic.syncthingandroid
     ```

   - If `pm disable-user` is refused by the OS, leave the archived app force-stopped with **Start on boot** off — do **not** uninstall it.
   - Stop and uninstall any `.debug` build (`io.github.codexgw.syncthingandroid.debug`) before checking processes. Look up the exact full Linux UID for `com.nutomic.syncthingandroid` under `<production-id>` (matching the exact package name) and confirm no Syncthing process is running under that numeric UID or as root (`UID 0`):

     ```bash
     adb shell pm list packages -U --user <production-id> com.nutomic.syncthingandroid
     # Match the exact line: package:com.nutomic.syncthingandroid uid:<numeric-uid>
     adb shell ps -A -o UID,PID,NAME,ARGS | grep -E "libsyncthing|syncthing"
     ```

     Verify no `libsyncthing.so` process belongs to `<numeric-uid>` (or `UID 0` if root mode was ever enabled) rather than relying solely on a bare `grep libsyncthing`, which can also match another user's instance. Remember that an empty process check only proves the daemon is stopped at that instant; the disabled state (or Start on boot off) keeps it stopped.

2. **Isolate the device offline:** Enable **Airplane mode**, confirm Wi-Fi and mobile data are off, and pause this phone on your remote peers until step 8.

3. **Install the verified signed release APK:**

   ```bash
   adb install --user <production-id> syncthing-android-v<versionName>-arm64-v8a.apk
   ```

4. **Bootstrap the fresh fork offline:**
   - Open the fork (`Syncthing`), grant storage, notification, and battery-optimization permissions.
   - Temporarily disable **Run conditions** and leave Settings so the fresh install reaches `ACTIVE` with a disposable identity and zero folders.

5. **Stage and import the verified 5-file backup:**
   - Copy the verified 5-file export into the fork's export directory as defined by `Constants.EXPORT_PATH` (currently `/storage/emulated/<production-id>/backups/io.github.codexgw.syncthingandroid`).
   - In the fork, run **Settings → Backup → Import**.
   - Note: importing a different identity triggers an identity-scoped database reset that discards the fresh disposable identity's index, whereas same-identity restores preserve the existing database/index.

6. **Verify completely offline (Airplane mode still ON):**
   - Confirm the Device ID matches your Phase 0 inventory.
   - Confirm every folder path resolves accurately and every `.stfolder` marker is present.
   - Wait for the first local scan of every folder to finish cleanly with zero unexpected deletions or errors.

7. **Restore Android wrapper preferences before reconnecting:**
   - Re-apply all Run conditions, **Start on boot**, theme, wakelock, and notification preferences from your Phase 0 screenshots.

8. **Reconnect gradually and clean up staging files:**
   - Disable Airplane mode and unpause/reconnect **one peer at a time**, confirming `Out-of-Sync = 0`, no unexpected `.sync-conflict-*` files, and no mass deletions before enabling the next peer.
   - Delete all on-device plaintext export copies once verified — the fork's staging directory (`/storage/emulated/<production-id>/backups/io.github.codexgw.syncthingandroid`), the archived official app's export directory (for example `/storage/emulated/<production-id>/backups/syncthing`), and any moved-aside stale export copy — retaining only your encrypted off-device backup.

### Phase 4: 14-Day Observation Window

- Leave `com.nutomic.syncthingandroid` **installed and disabled** for 14 days, covering at least 1 reboot and at least 1 overnight idle period, so rollback remains fast and low-risk.
- **Abort / rollback criteria:** Roll back immediately if you observe unexplained file deletions or corruption, persistent sync conflict loops, unrecoverable database/config corruption, or unacceptable background/battery failures that cannot be safely resolved.
- After 14 trouble-free days, you may optionally uninstall the archived app:

  ```bash
  adb shell pm uninstall --user <production-id> com.nutomic.syncthingandroid
  ```

### Rollback Procedure

If rollback is required during or after cutover:

1. **Isolate network immediately:** Enable **Airplane mode**.
2. **Stop and disable the fork:**
   - Open the fork and tap **Exit**.
   - Force-stop and disable it for `<production-id>`, then confirm it is listed as disabled:

     ```bash
     adb shell am force-stop --user <production-id> io.github.codexgw.syncthingandroid
     adb shell pm disable-user --user <production-id> io.github.codexgw.syncthingandroid
     adb shell pm list packages -d --user <production-id> io.github.codexgw.syncthingandroid
     ```

   - If the OS refuses `pm disable-user`, turn off the fork's **Start on boot** setting and keep it force-stopped before re-enabling the original app.
3. **Confirm daemon stopped (including any root child):** Look up the fork's exact numeric Linux UID for `<production-id>` via `adb shell pm list packages -U --user <production-id> io.github.codexgw.syncthingandroid` (matching `package:io.github.codexgw.syncthingandroid uid:<numeric-uid>`), then inspect `adb shell ps -A -o UID,PID,NAME,ARGS | grep -E "libsyncthing|syncthing"` to confirm no `libsyncthing.so` process remains under that numeric UID or under `UID 0` (if `Use root` was enabled).
4. **Preserve post-cutover edits & plan reconciliation:** Back up any files created or edited on the device after cutover to a separate location, and note changes already propagated to remote peers so you can reconcile them cleanly after rollback.
5. **Re-enable the archived official app:**

   ```bash
   adb shell pm enable --user <production-id> com.nutomic.syncthingandroid
   ```

6. **Verify offline, restore settings, and reconnect gradually:** Launch the archived app while still in Airplane mode, verify Device ID, folder paths, `.stfolder` markers, and local scan, re-enable **Start on boot** and wrapper preferences, then disable Airplane mode and reconnect **one peer at a time**.

Never hand the archived v1 client a v2 config or database, and never run the same Syncthing identity in both apps simultaneously.

---

## 6. Ongoing Maintenance Cadence and Release Record

### Syncthing Core Update Cadence

- Watch upstream [`syncthing/syncthing` releases](https://github.com/syncthing/syncthing/releases).
- **Security or data-loss fixes:** Bump promptly.
- **Routine stable releases:** Bump every **2–3 months**.
- **Never** ship prerelease tags (such as `-rc`, `-beta`, or `-alpha`).

### Step-by-Step Core Bump Checklist

1. Check out the new stable upstream tag in the submodule (does not commit):

   ```bash
   ./scripts/update-syncthing.bash v<MAJOR>.<MINOR>.<PATCH>
   ```

2. Compare the printed `go.mod` Go version against `GO_VERSION` in `docker/Dockerfile`. If a newer Go toolchain is required, land the Docker/Go bump first in a **standalone toolchain PR**.
3. Review upstream Syncthing release notes for REST API, config schema, database, or CLI flag changes.
4. Update the app version in `app/build.gradle.kts` (does not commit or tag):

   ```bash
   ./scripts/bump-version.bash <MAJOR>.<MINOR>.<PATCH>.1
   ./scripts/check-version.bash <MAJOR>.<MINOR>.<PATCH>.1
   ```

5. Build, lint, run unit + live-core preservation tests, and verify APKs inside Docker (`docker/README.md`).
6. Commit the changes on a feature branch, open a PR, verify green CI, and merge to `main`.
7. Pull merged `main`, create an annotated tag `v<MAJOR>.<MINOR>.<PATCH>.1`, and run `./scripts/release.sh` locally to produce, verify, and archive the signed APK and `.sha256`.
8. Test on device (following the test-install isolation rules and relevant items from the 13-item checklist).
9. Push the tag and publish with `./scripts/release.sh --publish --tag v<MAJOR>.<MINOR>.<PATCH>.1`.
10. Append the printed one-line release record to your local maintenance log.

### Periodic Checks and Exit-Ramp Triggers

- **After Android OS updates:** Re-run the 13-item device checklist (paying special attention to background survival, boot auto-start, run conditions, storage access, and `logcat`).
- **Yearly check:** Audit pinned dependencies and Docker base image digest, verify signing key backups by running a recovery test on both offline copies, and review the toolchain upgrade triggers in Section 1.
- **Exit-ramp triggers:** Re-evaluate continuing this fork (and plan a clean migration to a maintained alternative) if:
  - A future Android OS release enforces `targetSdk >= 35` / foreground service restrictions that break continuous sideloaded syncing without a major architectural rewrite,
  - Upstream Syncthing introduces breaking v3/REST/config changes exceeding the fork's maintenance budget, or
  - A well-maintained, auditable upstream or community Android client reaches feature and reliability parity.

### Release Record Template

`scripts/release.sh` prints the build-time fields for every release; append the tested Android OS version, `getconf PAGE_SIZE`, and device checklist result in the release notes or local maintenance log:

```text
app=v<versionName> (vc=<versionCode>) core=v<coreVersion> | abi=<abi-slug> | tested_os=Android <ver> (PAGE_SIZE=<bytes>) | signer=<cert-sha256> | sha256=<apk-sha256> | result=<PASS>
```
