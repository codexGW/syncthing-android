#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd -P)"
PROJECT_DIR="$(cd "${SCRIPT_DIR}/.." && pwd -P)"
SYNCTHING_DIR="${PROJECT_DIR}/syncthing/src/github.com/syncthing/syncthing"
DOCKERFILE="${PROJECT_DIR}/docker/Dockerfile"

usage() {
    cat >&2 <<EOF
Usage: $0 <STABLE_TAG>

Fetches tags in the Syncthing submodule and checks out the exact commit for a stable release tag
(e.g. v2.1.7) without staging, committing, or tagging in the parent repository.

Prerelease tags (containing '-', such as '-rc') are refused.
EOF
    exit 2
}

if [ $# -ne 1 ]; then
    usage
fi

TARGET_TAG="$1"
case "$TARGET_TAG" in
    -h|--help)
        usage
        ;;
esac

if [ -z "$TARGET_TAG" ]; then
    echo "ERROR: Release tag argument is required." >&2
    usage
fi

if [[ "$TARGET_TAG" == *-* ]]; then
    echo "ERROR: Refusing prerelease tag '${TARGET_TAG}'. Only stable release tags (vMAJOR.MINOR.PATCH) are allowed." >&2
    exit 1
fi

if [[ ! "$TARGET_TAG" =~ ^v(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)$ ]]; then
    echo "ERROR: Invalid tag format '${TARGET_TAG}'. Expected stable tag format vMAJOR.MINOR.PATCH (e.g. v2.1.7)." >&2
    exit 1
fi

if [ ! -e "${SYNCTHING_DIR}/.git" ]; then
    echo "ERROR: Syncthing submodule is not initialized at ${SYNCTHING_DIR}" >&2
    echo "Run: git submodule update --init" >&2
    exit 1
fi

echo "Fetching tags in Syncthing submodule..."
git -C "$SYNCTHING_DIR" fetch --tags

if ! TARGET_COMMIT="$(git -C "$SYNCTHING_DIR" rev-parse --verify "refs/tags/${TARGET_TAG}^{commit}" 2>/dev/null)"; then
    echo "ERROR: Tag '${TARGET_TAG}' not found in Syncthing submodule." >&2
    exit 1
fi

git -C "$SYNCTHING_DIR" checkout --detach "$TARGET_COMMIT"

GO_MOD_VERSION="$(sed -nE 's/^go[[:space:]]+([0-9]+\.[0-9]+(\.[0-9]+)?).*/\1/p' "${SYNCTHING_DIR}/go.mod" | head -n 1 || true)"
DOCKER_GO_VERSION="$(sed -nE 's/^ENV[[:space:]]+GO_VERSION=([^[:space:]]+).*/\1/p' "$DOCKERFILE" | head -n 1 || true)"
CORE_VERSION="${TARGET_TAG#v}"

cat <<EOF

Syncthing submodule updated (nothing was staged, committed, or tagged):
  Tag:               ${TARGET_TAG}
  Pinned commit SHA: ${TARGET_COMMIT}
  go.mod Go version: ${GO_MOD_VERSION:-<unknown>}
  Docker GO_VERSION: ${DOCKER_GO_VERSION:-<unknown>}

Next manual steps:
  1. Check whether docker/Dockerfile GO_VERSION meets or exceeds go.mod (update toolchain in a separate PR if needed).
  2. Review upstream Syncthing release notes for config/REST/CLI changes.
  3. Update app version with: ./scripts/bump-version.bash ${CORE_VERSION}.1
  4. Build, lint, and test inside Docker (see docker/README.md).
  5. Inspect git status and git diff, then commit manually.
EOF
