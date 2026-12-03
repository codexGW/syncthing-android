# Docker build environment

This `Dockerfile` provides the pinned Android SDK/NDK, JDK, and Go toolchain used by both local builds and GitHub Actions CI.

## Prerequisites

Run from a **standalone clone** of the repository (linked `git worktree` checkouts point `.git` outside `/mnt` and cannot resolve git metadata inside the container), and initialize the Syncthing core submodule first:

```bash
git submodule update --init
```

## Build the image

From the repository root:

```bash
docker build -t st-android-builder -f docker/Dockerfile docker
```

## Build the app (debug and unsigned release inspection)

Bare `./gradlew assembleRelease` fails closed unless release signing environment variables (`SYNCTHING_RELEASE_STORE_FILE`, `SYNCTHING_RELEASE_KEY_ALIAS`, `SIGNING_PASSWORD`) are set. Pass `-PallowUnsignedRelease=true` (with all signing environment variables unset) only for secret-free CI and local unsigned inspection builds.

Run Gradle inside the container using your host UID/GID so build outputs are owned by your user (the image configures writable cache defaults under `/tmp`):

```bash
docker run --rm -u "$(id -u):$(id -g)" -v "$PWD:/mnt" -w /mnt st-android-builder \
  ./gradlew --no-daemon -PallowUnsignedRelease=true \
  buildNative lintDebug testDebugUnitTest assembleDebug assembleRelease
```

To persist Gradle and Go caches across container runs, mount a host cache directory and point the cache environment variables at it:

```bash
mkdir -p "$HOME/.cache/st-android-builder"
docker run --rm -u "$(id -u):$(id -g)" \
  -v "$PWD:/mnt" \
  -v "$HOME/.cache/st-android-builder:/cache" \
  -e GRADLE_USER_HOME=/cache/gradle \
  -e GOCACHE=/cache/gocache \
  -e GOPATH=/cache/gopath \
  -w /mnt st-android-builder \
  ./gradlew --no-daemon -PallowUnsignedRelease=true \
  buildNative lintDebug testDebugUnitTest assembleDebug assembleRelease
```

Built APKs are written under `app/build/outputs/apk/`.

## Signed local releases

Do not sign release APKs manually with `-PallowUnsignedRelease=true` or upload keystores to CI. Use [`scripts/release.sh`](../scripts/release.sh), which mounts your keystore read-only into `st-android-builder`, runs bare `./gradlew --no-daemon buildNative assembleRelease`, verifies the signing certificate SHA-256 against `.github/release-cert-sha256.txt`, runs `scripts/verify-apk.sh`, and archives the signed APK and `.sha256` checksum. See [`MAINTAINING.md`](../MAINTAINING.md) for the full signing and release workflow.
