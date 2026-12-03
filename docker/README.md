# Docker build environment

This `Dockerfile` provides the pinned Android SDK/NDK, JDK, and Go toolchain used by both local builds and GitHub Actions CI.

## Prerequisites

Initialize the Syncthing core submodule first:

```bash
git submodule update --init
```

## Build the image

From the repository root:

```bash
docker build -t st-android-builder -f docker/Dockerfile .
```

## Build the app

Run Gradle inside the container using your host UID/GID so build outputs are owned by your user (the image configures writable cache defaults under `/tmp`):

```bash
docker run --rm -u "$(id -u):$(id -g)" -v "$PWD:/mnt" -w /mnt st-android-builder \
  ./gradlew --no-daemon buildNative lintDebug testDebugUnitTest assembleDebug assembleRelease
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
  ./gradlew --no-daemon buildNative lintDebug testDebugUnitTest assembleDebug assembleRelease
```

Built APKs are written under `app/build/outputs/apk/`.
