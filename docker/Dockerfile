FROM eclipse-temurin:11-jdk-jammy@sha256:fa06af5287b6a06f90151cc8f1cedd3572616bba9ce73c0adc9f0591f4a9dba8

ENV GO_VERSION=1.27.4
ARG GO_SHA256=7226736c2339719cda28fbf3a54d71aa63bcefe376e98cef00034268dab24840

# https://developer.android.com/studio/index.html#command-tools
ARG ANDROID_SDK_FILENAME=commandlinetools-linux-9123335_latest.zip
ARG ANDROID_SDK_SHA256=0bebf59339eaa534f4217f8aa0972d14dc49e7207be225511073c661ae01da0a

WORKDIR /opt

# The '--reinstall' combined with 'build-essential' is necessary for cgo
# compilation of go std libs to work.
RUN apt-get update && \
    apt-get install --reinstall --no-install-recommends -y \
      build-essential \
      ca-certificates \
      gcc \
      git \
      gnupg \
      python3 \
      unzip \
      wget && \
    rm -rf /var/lib/apt/lists/* && \
    git config --system --add safe.directory '*'

# Install Go (exact version + SHA-256 verification)
RUN wget -nv "https://dl.google.com/go/go${GO_VERSION}.linux-amd64.tar.gz" && \
    echo "${GO_SHA256}  go${GO_VERSION}.linux-amd64.tar.gz" | sha256sum -c - && \
    tar -zxf "go${GO_VERSION}.linux-amd64.tar.gz" && \
    rm "go${GO_VERSION}.linux-amd64.tar.gz"

ENV GOROOT=/opt/go \
    GOTOOLCHAIN=local \
    PATH=/opt/go/bin:${PATH}

# Install Android SDK command-line tools (SHA-256 verified)
ENV ANDROID_HOME=/opt/android-sdk
RUN mkdir -p "${ANDROID_HOME}/cmdline-tools" && \
    wget -q -O "/tmp/${ANDROID_SDK_FILENAME}" "https://dl.google.com/android/repository/${ANDROID_SDK_FILENAME}" && \
    echo "${ANDROID_SDK_SHA256}  /tmp/${ANDROID_SDK_FILENAME}" | sha256sum -c - && \
    unzip -q "/tmp/${ANDROID_SDK_FILENAME}" -d "${ANDROID_HOME}/cmdline-tools" && \
    mv "${ANDROID_HOME}/cmdline-tools/cmdline-tools" "${ANDROID_HOME}/cmdline-tools/latest" && \
    rm "/tmp/${ANDROID_SDK_FILENAME}"

ARG SDKMANAGER="${ANDROID_HOME}/cmdline-tools/latest/bin/sdkmanager --sdk_root=${ANDROID_HOME}"

# Accept SDK licenses before installing packages
RUN (yes || true) | $SDKMANAGER --licenses > /dev/null

# NDK version (must stay aligned with root build.gradle.kts ndkVersionShared)
ENV NDK_VERSION=28.2.13676358

# Install required Android SDK packages and NDK (obsolete 'tools' package dropped)
RUN $SDKMANAGER \
      "platform-tools" \
      "build-tools;34.0.0" \
      "platforms;android-34" \
      "extras;android;m2repository" \
      "ndk;${NDK_VERSION}"

# Accept licenses of newly installed packages
RUN (yes || true) | $SDKMANAGER --licenses > /dev/null

# Writable cache defaults for host-UID bind-mount runs (-u "$(id -u):$(id -g)")
ENV HOME=/tmp \
    ANDROID_USER_HOME=/tmp/android \
    GRADLE_USER_HOME=/tmp/gradle \
    GRADLE_OPTS="-Duser.home=/tmp" \
    GOCACHE=/tmp/gocache \
    GOPATH=/tmp/gopath

WORKDIR /mnt
