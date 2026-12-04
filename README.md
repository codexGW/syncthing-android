# syncthing-android

[![License: MPLv2](https://img.shields.io/badge/License-MPLv2-blue.svg)](LICENSE)

An unofficial maintenance fork of the archived [`syncthing/syncthing-android`](https://github.com/syncthing/syncthing-android) wrapper, updated to bundle [Syncthing](https://github.com/syncthing/syncthing) v2.x for Android.

> **Notice:** This repository is built on upstream Syncthing and the work of all upstream contributors. It is an independent maintenance fork and is not affiliated with or endorsed by the Syncthing project.

## Package Identity & Target ABI

- **Release package ID:** `io.github.codexgw.syncthingandroid` (launcher label: `Syncthing`)
- **Debug package ID:** `io.github.codexgw.syncthingandroid.debug` (launcher label: `Syncthing (Debug)`)
- **Side-by-side isolation:** Separate application ID, broadcast actions, and backup directory allow installation alongside the archived official app (`com.nutomic.syncthingandroid`) without package, intent, process, or backup path collisions.
- **Default ABI:** `arm64-v8a` (`SYNCTHING_ABIS=arm64-v8a`). Override `SYNCTHING_ABIS` (comma- or whitespace-separated, e.g. `arm64-v8a,armeabi-v7a,x86,x86_64`) to build additional targets.

## Installing

### GitHub Releases

Download the signed APK and its `.sha256` checksum from [GitHub Releases](https://github.com/codexGW/syncthing-android/releases), then verify integrity before installing:

```bash
sha256sum -c syncthing-android-v<version>-arm64-v8a.apk.sha256
```

You can also verify the APK's signing certificate SHA-256 fingerprint against `.github/release-cert-sha256.txt` using `apksigner verify --print-certs`.

### Obtainium

To track releases automatically with [Obtainium](https://github.com/ImranR98/Obtainium):

- **App source URL:** `https://github.com/codexGW/syncthing-android`
- **Filter APKs by Regular Expression:** `arm64-v8a\.apk$`

### Google Play Protect

The app targets Android 14 (API 34). In testing with `x86_64` debug builds on an Android 17 Google Play emulator image, a build targeting API 33 triggered the Play Protect **"Unsafe app blocked"** dialog while a build targeting API 34 installed without that dialog.

Sideloading an APK that Google Play Protect has not seen before can still show **"App scan recommended"** with **Scan app** and **Don't install app**. Verify the release APK against its `.sha256` file and compare its signing certificate fingerprint against `.github/release-cert-sha256.txt` before installing; you can then choose **Scan app**, or tap **More details** → **Install without scanning** to proceed.

See [`MAINTAINING.md`](MAINTAINING.md#2-target-sdk-and-future-targetsdk--35-considerations) for the current `targetSdk` details and future upgrade considerations.

## Migrating from the Archived Official App

Because this fork uses a distinct package ID (`io.github.codexgw.syncthingandroid`) and signing key, it does not overwrite `com.nutomic.syncthingandroid`. Migrating requires exporting and independently verifying your 5-file Syncthing configuration backup, stopping and disabling the archived app offline, importing into the fork, and verifying folders and Device ID before reconnecting peers.

Follow the complete phased migration and rollback runbook in [`MAINTAINING.md`](MAINTAINING.md#5-migration-from-the-archived-official-app-and-rollback).

## Building with Docker

The repository includes a pinned Docker build environment ([`docker/Dockerfile`](docker/Dockerfile)) used by both local builds and GitHub Actions CI. See [`docker/README.md`](docker/README.md) for full details and cache-mount options.

1. Clone the repository and initialize the Syncthing submodule:

   ```bash
   git clone --recursive https://github.com/codexGW/syncthing-android.git
   cd syncthing-android
   ```

2. Build the toolchain image:

   ```bash
   docker build -t st-android-builder -f docker/Dockerfile docker
   ```

3. Build, lint, and test (debug + unsigned release inspection APK):

   ```bash
   docker run --rm -u "$(id -u):$(id -g)" -v "$PWD:/mnt" -w /mnt st-android-builder \
     ./gradlew --no-daemon -PallowUnsignedRelease=true \
     buildNative lintDebug testDebugUnitTest assembleDebug assembleRelease
   ```

   Bare `./gradlew assembleRelease` fails closed unless release signing environment variables are provided. Pass `-PallowUnsignedRelease=true` only for unsigned local inspection or CI builds.

4. Build and verify a locally signed release APK:

   ```bash
   ./scripts/release.sh
   ```

   `scripts/release.sh` mounts a local keystore read-only inside Docker, signs and verifies the APK against `.github/release-cert-sha256.txt`, runs `scripts/verify-apk.sh`, and archives the signed APK and `.sha256` file.

For toolchain invariants, signing setup, device testing, migration, and ongoing maintenance procedures, see [`MAINTAINING.md`](MAINTAINING.md).

## License

This project is licensed under the [Mozilla Public License 2.0 (MPLv2)](LICENSE).
