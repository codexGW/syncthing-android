#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd -P)"
PROJECT_DIR="$(cd "${SCRIPT_DIR}/.." && pwd -P)"
SYNCTHING_DIR="${PROJECT_DIR}/syncthing/src/github.com/syncthing/syncthing"
APP_BUILD_GRADLE="${PROJECT_DIR}/app/build.gradle.kts"

usage() {
    echo "Usage: $0 <NEW_VERSION_NAME>" >&2
    echo "Example: $0 2.1.7.1" >&2
    exit 2
}

if [ $# -ne 1 ]; then
    usage
fi

NEW_VERSION_NAME="$1"
CURRENT_VERSION_NAME="$(sed -nE 's/^[[:space:]]*versionName[[:space:]]*=[[:space:]]*"([^"]+)".*/\1/p' "$APP_BUILD_GRADLE" | head -n 1 || true)"

if [ -z "$NEW_VERSION_NAME" ]; then
    echo "ERROR: New version name is empty. Current app versionName: ${CURRENT_VERSION_NAME:-<unknown>}" >&2
    exit 1
fi

if [ ! -e "${SYNCTHING_DIR}/.git" ]; then
    echo "ERROR: Syncthing submodule is not initialized at ${SYNCTHING_DIR}" >&2
    echo "Run: git submodule update --init" >&2
    exit 1
fi

if ! CURRENT_TAG="$(git -C "$SYNCTHING_DIR" describe --tags --exact-match 2>/dev/null)"; then
    CURRENT_TAG="$(git -C "$SYNCTHING_DIR" describe --tags 2>/dev/null || true)"
fi

if [ -z "$CURRENT_TAG" ]; then
    echo "ERROR: Could not determine Syncthing submodule git tag at ${SYNCTHING_DIR}" >&2
    exit 1
fi

CORE_VERSION="${CURRENT_TAG#v}"
if [[ ! "$CORE_VERSION" =~ ^(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)$ ]]; then
    echo "ERROR: Syncthing submodule is not on a stable release tag (got '${CURRENT_TAG}')" >&2
    exit 1
fi

CORE_VERSION_ESCAPED="${CORE_VERSION//./\\.}"
if [[ ! "$NEW_VERSION_NAME" =~ ^${CORE_VERSION_ESCAPED}\.([1-9][0-9]?)$ ]]; then
    printf "ERROR: New version name '%s' is not compatible with Syncthing core tag '%s' (expected %s.<N> with 1 <= N <= 99)\n" \
        "$NEW_VERSION_NAME" "$CURRENT_TAG" "$CORE_VERSION" >&2
    exit 1
fi

IFS='.' read -r CORE_MAJOR CORE_MINOR CORE_PATCH WRAPPER_N <<< "$NEW_VERSION_NAME"
if [ "${#CORE_MAJOR}" -gt 4 ] || [ "${#CORE_MINOR}" -gt 2 ] || [ "${#CORE_PATCH}" -gt 2 ] || [ "${#WRAPPER_N}" -gt 2 ]; then
    printf "ERROR: Version components out of range for versionCode encoding in '%s' (expected MINOR <= 99, PATCH <= 99, 1 <= N <= 99)\n" \
        "$NEW_VERSION_NAME" >&2
    exit 1
fi
if [ "$((10#$CORE_MAJOR))" -gt 2146 ] || [ "$((10#$CORE_MINOR))" -gt 99 ] || [ "$((10#$CORE_PATCH))" -gt 99 ] || [ "$((10#$WRAPPER_N))" -lt 1 ] || [ "$((10#$WRAPPER_N))" -gt 99 ]; then
    printf "ERROR: Version components out of range for versionCode encoding in '%s' (expected MAJOR <= 2146, MINOR <= 99, PATCH <= 99, 1 <= N <= 99)\n" \
        "$NEW_VERSION_NAME" >&2
    exit 1
fi

printf "OK: Version %s matches Syncthing core tag %s\n" "$NEW_VERSION_NAME" "$CURRENT_TAG"
