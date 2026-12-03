#!/usr/bin/env bash
set -euo pipefail

CALLER_PWD="$(pwd -P)"
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd -P)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd -P)"
APP_BUILD_GRADLE="${REPO_ROOT}/app/build.gradle.kts"
SYNCTHING_DIR="${REPO_ROOT}/syncthing/src/github.com/syncthing/syncthing"

REHEARSAL=false
PUBLISH=false
ALLOW_DIRTY=false
BUILD_IMAGE=false
FINGERPRINT_FILE_EXPLICIT=false
RELEASE_TAG=""
ARCHIVE_DIR="${SYNCTHING_RELEASE_ARCHIVE_DIR:-${HOME}/syncthing-android-releases}"
FINGERPRINT_FILE=""
IMAGE_NAME="st-android-builder"
CACHE_DIR="${SYNCTHING_BUILDER_CACHE_DIR:-}"

usage() {
    cat >&2 <<'EOF'
Usage: scripts/release.sh [options]

Builds, signs, verifies, and archives a local release APK using the pinned Docker
toolchain (docker/Dockerfile) without uploading signing keys to CI, or publishes an
already-archived, device-tested APK to GitHub Releases.

Must be run from a standalone clone of the repository (linked git worktrees have
external .git pointers that cannot be resolved inside the Docker /mnt mount).

Required environment variables (build and --rehearsal modes):
  SYNCTHING_RELEASE_STORE_FILE   Path to keystore file (must reside outside the git repo)
  SYNCTHING_RELEASE_KEY_ALIAS    Key alias inside the keystore
  SIGNING_PASSWORD               Keystore and key password

Optional environment variables:
  SYNCTHING_ABIS                 Comma/space-separated ABIs (default: arm64-v8a)
  SYNCTHING_RELEASE_ARCHIVE_DIR  Default archive directory (default: $HOME/syncthing-android-releases)
  SYNCTHING_BUILDER_CACHE_DIR    Optional host cache directory mounted at /cache in Docker
  BUILD_USER                     Syncthing core build user metadata (default: release)
  BUILD_HOST                     Syncthing core build host metadata (default: codexGW/syncthing-android)

Options:
  --rehearsal                 Build signed rehearsal APK (-PreleaseRehearsal=true, versionCode - 1);
                              writes to clearly labeled rehearsal artifact and never publishes
  --publish                   Opt-in: re-verify the exact already-archived APK against
                              <tag>:.github/release-cert-sha256.txt, confirm origin's remote tag
                              matches HEAD, and create a non-draft GitHub Release via
                              gh release create --verify-tag (refuses --rehearsal, --allow-dirty,
                              and --fingerprint-file)
  --tag <tag>                 Expected git tag for release (must match HEAD and v<versionName> on --publish)
  --archive-dir <dir>         Offline archive directory (default: $HOME/syncthing-android-releases)
  --fingerprint-file <path>   Expected signing cert SHA-256 file (default: .github/release-cert-sha256.txt;
                              not allowed with --publish)
  --image <tag>               Docker image tag (default: st-android-builder)
  --build-image               Force rebuilding docker/Dockerfile before building
  --cache-dir <dir>           Host directory to mount at /cache for Gradle/Go caches
  --allow-dirty               Allow building from an uncommitted checkout into <archive-dir>/dirty
                              with a distinct -dirty-<short-sha> filename (refused with --publish)
  -h, --help                  Show this help message
EOF
    exit 2
}

require_opt_arg() {
    local opt="$1"
    local val="${2:-}"
    if [ -z "$val" ]; then
        echo "ERROR: Option ${opt} requires a non-empty argument." >&2
        usage
    fi
}

while [ $# -gt 0 ]; do
    case "$1" in
        --rehearsal)
            REHEARSAL=true
            shift
            ;;
        --publish)
            PUBLISH=true
            shift
            ;;
        --tag)
            require_opt_arg "$1" "${2:-}"
            RELEASE_TAG="$2"
            shift 2
            ;;
        --archive-dir)
            require_opt_arg "$1" "${2:-}"
            ARCHIVE_DIR="$2"
            shift 2
            ;;
        --fingerprint-file)
            require_opt_arg "$1" "${2:-}"
            FINGERPRINT_FILE="$2"
            FINGERPRINT_FILE_EXPLICIT=true
            shift 2
            ;;
        --image)
            require_opt_arg "$1" "${2:-}"
            IMAGE_NAME="$2"
            shift 2
            ;;
        --build-image)
            BUILD_IMAGE=true
            shift
            ;;
        --cache-dir)
            require_opt_arg "$1" "${2:-}"
            CACHE_DIR="$2"
            shift 2
            ;;
        --allow-dirty)
            ALLOW_DIRTY=true
            shift
            ;;
        -h|--help)
            usage
            ;;
        *)
            echo "ERROR: Unknown option or argument: $1" >&2
            usage
            ;;
    esac
done

# Fail-closed option combinations
if [ "$REHEARSAL" = true ] && [ "$PUBLISH" = true ]; then
    echo "ERROR: Refusing --rehearsal combined with --publish. Rehearsal builds must never be published." >&2
    exit 1
fi

if [ "$ALLOW_DIRTY" = true ] && [ "$PUBLISH" = true ]; then
    echo "ERROR: Refusing --allow-dirty combined with --publish. Published releases require a clean git checkout." >&2
    exit 1
fi

if [ "$FINGERPRINT_FILE_EXPLICIT" = true ] && [ "$PUBLISH" = true ]; then
    echo "ERROR: Refusing --fingerprint-file combined with --publish. Published releases must verify against .github/release-cert-sha256.txt from the tagged commit." >&2
    exit 1
fi

# Resolve caller-relative paths before changing working directory
resolve_caller_path() {
    local p="$1"
    if [[ "$p" = /* ]]; then
        printf '%s\n' "$p"
    else
        printf '%s/%s\n' "$CALLER_PWD" "$p"
    fi
}

parse_fingerprint_stream() {
    local source_label="$1"
    python3 -c '
import re
import sys

label = sys.argv[1]
entries = []
for raw_line in sys.stdin:
    line = raw_line.strip()
    if not line or line.startswith("#"):
        continue
    entries.append(line)

if len(entries) != 1:
    print(
        f"ERROR: Fingerprint source {label} must contain exactly one SHA-256 digest "
        f"(found {len(entries)} non-comment lines).",
        file=sys.stderr,
    )
    sys.exit(1)

entry = entries[0]
if re.fullmatch(r"[0-9a-fA-F]{64}", entry):
    normalized = entry.lower()
elif re.fullmatch(r"([0-9a-fA-F]{2}:){31}[0-9a-fA-F]{2}", entry):
    normalized = entry.replace(":", "").lower()
else:
    print(
        f"ERROR: Invalid SHA-256 fingerprint format in {label}: {entry!r} "
        "(expected 64 hex characters or 32 colon-separated hex bytes).",
        file=sys.stderr,
    )
    sys.exit(1)

print(normalized)
' "$source_label"
}

if [ -z "$FINGERPRINT_FILE" ]; then
    FINGERPRINT_FILE="${REPO_ROOT}/.github/release-cert-sha256.txt"
else
    FINGERPRINT_FILE="$(resolve_caller_path "$FINGERPRINT_FILE")"
fi

ARCHIVE_DIR="$(resolve_caller_path "$ARCHIVE_DIR")"
if [ -n "$CACHE_DIR" ]; then
    CACHE_DIR="$(resolve_caller_path "$CACHE_DIR")"
fi

# Validate required host tools
for cmd in git python3 docker sha256sum flock; do
    if ! command -v "$cmd" >/dev/null 2>&1; then
        echo "ERROR: Required command not found on PATH: ${cmd}" >&2
        exit 1
    fi
done

if [ "$PUBLISH" = true ]; then
    if ! command -v gh >/dev/null 2>&1; then
        echo "ERROR: --publish requires the GitHub CLI (gh) to be installed and on PATH." >&2
        exit 1
    fi
fi

# Validate standalone-clone layout for repo and submodule (no external linked-worktree gitdirs)
check_gitdirs_inside_repo() {
    python3 - "$REPO_ROOT" "$@" <<'PY'
import os
import sys

repo_root = os.path.realpath(sys.argv[1])
args = sys.argv[2:]
for idx in range(0, len(args), 2):
    label, raw_path = args[idx], args[idx + 1]
    real_path = os.path.realpath(raw_path)
    try:
        common = os.path.commonpath([repo_root, real_path])
    except ValueError:
        common = ""
    if common != repo_root:
        print(
            f"ERROR: Linked git worktree or external .git pointer detected: {label} ({real_path}) "
            f"resolves outside repository root ({repo_root}).\n"
            "Docker mounts only the repository root at /mnt, so external git metadata cannot be "
            "resolved inside the container. Run scripts/release.sh from a standalone clone instead.",
            file=sys.stderr,
        )
        sys.exit(1)
PY
}

REPO_GIT_DIR="$(git -C "$REPO_ROOT" rev-parse --path-format=absolute --git-dir)"
REPO_GIT_COMMON_DIR="$(git -C "$REPO_ROOT" rev-parse --path-format=absolute --git-common-dir)"
check_gitdirs_inside_repo \
    "repository git-dir" "$REPO_GIT_DIR" \
    "repository git-common-dir" "$REPO_GIT_COMMON_DIR"

if [ ! -e "${SYNCTHING_DIR}/.git" ]; then
    echo "ERROR: Syncthing submodule is not initialized at ${SYNCTHING_DIR}" >&2
    echo "Run: git submodule update --init" >&2
    exit 1
fi

SUB_GIT_DIR="$(git -C "$SYNCTHING_DIR" rev-parse --path-format=absolute --git-dir)"
SUB_GIT_COMMON_DIR="$(git -C "$SYNCTHING_DIR" rev-parse --path-format=absolute --git-common-dir)"
check_gitdirs_inside_repo \
    "submodule git-dir" "$SUB_GIT_DIR" \
    "submodule git-common-dir" "$SUB_GIT_COMMON_DIR"

# Strict cleanliness check (never respects status.showUntrackedFiles=no or discards git status exit code)
if [ "$ALLOW_DIRTY" != true ]; then
    GIT_STATUS_OUT="$(git -C "$REPO_ROOT" status --porcelain=v1 --untracked-files=all --ignore-submodules=none)"
    if [ -n "$GIT_STATUS_OUT" ]; then
        echo "ERROR: Git working tree is not clean (including untracked files and submodules). Commit or clean changes, or pass --allow-dirty (not allowed with --publish)." >&2
        printf '%s\n' "$GIT_STATUS_OUT" >&2
        exit 1
    fi
    SUBMODULE_STATUS_OUT="$(git -C "$SYNCTHING_DIR" status --porcelain=v1 --untracked-files=all)"
    if [ -n "$SUBMODULE_STATUS_OUT" ]; then
        echo "ERROR: Syncthing submodule working tree is not clean:" >&2
        printf '%s\n' "$SUBMODULE_STATUS_OUT" >&2
        exit 1
    fi
fi

# Parse expected app versionName and baseVersionCode from app/build.gradle.kts
VERSION_INFO="$(python3 - "$APP_BUILD_GRADLE" <<'PY'
import re
import sys

with open(sys.argv[1], "r", encoding="utf-8") as fh:
    content = fh.read()

name_matches = re.findall(r'^[ \t]*versionName[ \t]*=[ \t]*"([^"]+)"[ \t]*$', content, re.MULTILINE)
if len(name_matches) != 1:
    print(f"ERROR: Could not uniquely parse versionName from {sys.argv[1]}", file=sys.stderr)
    sys.exit(1)

code_matches = re.findall(r'^[ \t]*val[ \t]+baseVersionCode[ \t]*=[ \t]*([0-9]+)[ \t]*$', content, re.MULTILINE)
if len(code_matches) != 1:
    code_matches = re.findall(r'^[ \t]*versionCode[ \t]*=[ \t]*([0-9]+)[ \t]*$', content, re.MULTILINE)
if len(code_matches) != 1:
    print(f"ERROR: Could not uniquely parse baseVersionCode/versionCode from {sys.argv[1]}", file=sys.stderr)
    sys.exit(1)

print(name_matches[0], code_matches[0])
PY
)"
read -r EXPECTED_VERSION_NAME BASE_VERSION_CODE <<< "$VERSION_INFO"

# Validate app version (including 1..99 bounds) against submodule tag on host before any arithmetic
"${REPO_ROOT}/scripts/check-version.bash" "$EXPECTED_VERSION_NAME"

IFS='.' read -r CORE_MAJOR CORE_MINOR CORE_PATCH WRAPPER_N <<< "$EXPECTED_VERSION_NAME"
FORMULA_VERSION_CODE=$((10#$CORE_MAJOR * 1000000 + 10#$CORE_MINOR * 10000 + 10#$CORE_PATCH * 100 + 10#$WRAPPER_N))
if [ "$BASE_VERSION_CODE" -ne "$FORMULA_VERSION_CODE" ]; then
    echo "ERROR: baseVersionCode (${BASE_VERSION_CODE}) in app/build.gradle.kts does not match formula (${FORMULA_VERSION_CODE}) for versionName ${EXPECTED_VERSION_NAME}." >&2
    exit 1
fi

if [ "$REHEARSAL" = true ]; then
    if [ "$BASE_VERSION_CODE" -le 1 ]; then
        echo "ERROR: baseVersionCode (${BASE_VERSION_CODE}) must be > 1 for --rehearsal." >&2
        exit 1
    fi
    EXPECTED_VERSION_CODE=$((BASE_VERSION_CODE - 1))
else
    EXPECTED_VERSION_CODE=$((BASE_VERSION_CODE))
fi

EXPECTED_CORE_VERSION="${EXPECTED_VERSION_NAME%.*}"
EXPECTED_CORE_COMMIT="$(git -C "$SYNCTHING_DIR" rev-parse --verify "refs/tags/v${EXPECTED_CORE_VERSION}^{commit}")"
ACTUAL_SUBMODULE_HEAD="$(git -C "$SYNCTHING_DIR" rev-parse HEAD)"
if [ "$ACTUAL_SUBMODULE_HEAD" != "$EXPECTED_CORE_COMMIT" ]; then
    echo "ERROR: Syncthing submodule HEAD (${ACTUAL_SUBMODULE_HEAD}) != tag v${EXPECTED_CORE_VERSION} (${EXPECTED_CORE_COMMIT})." >&2
    exit 1
fi

# Resolve and normalize ABIs (matching syncthing/build-syncthing.py and scripts/verify-apk.sh)
if [ -z "${SYNCTHING_ABIS+x}" ]; then
    RAW_ABIS="arm64-v8a"
else
    RAW_ABIS="${SYNCTHING_ABIS}"
fi

ABI_INFO="$(python3 - "$RAW_ABIS" <<'PY'
import re
import sys

aliases = {
    "arm": "armeabi-v7a",
    "armeabi-v7a": "armeabi-v7a",
    "arm64": "arm64-v8a",
    "arm64-v8a": "arm64-v8a",
    "x86": "x86",
    "x86_64": "x86_64",
}

tokens = [t for t in re.split(r"[,\s]+", sys.argv[1].strip()) if t]
if not tokens:
    print("ERROR: SYNCTHING_ABIS must not be empty.", file=sys.stderr)
    sys.exit(1)

abis = set()
for tok in tokens:
    if tok not in aliases:
        print(f"ERROR: Unknown ABI {tok!r} in SYNCTHING_ABIS.", file=sys.stderr)
        sys.exit(1)
    abis.add(aliases[tok])

sorted_abis = sorted(abis)
csv = ",".join(sorted_abis)
slug = "+".join(sorted_abis)
print(csv, slug)
PY
)"
read -r EXPECTED_ABIS_CSV ABI_SLUG <<< "$ABI_INFO"

HEAD_SHA="$(git -C "$REPO_ROOT" rev-parse HEAD)"
HEAD_SHORT_SHA="$(git -C "$REPO_ROOT" rev-parse --short=12 HEAD)"

if [ "$REHEARSAL" = true ] && [ "$ALLOW_DIRTY" = true ]; then
    BUILD_MODE="rehearsal-dirty"
    ARTIFACT_BASENAME="syncthing-android-v${EXPECTED_VERSION_NAME}-rehearsal-vc${EXPECTED_VERSION_CODE}-dirty-${HEAD_SHORT_SHA}-${ABI_SLUG}.apk"
    DEST_ARCHIVE_DIR="${ARCHIVE_DIR}/rehearsal"
elif [ "$REHEARSAL" = true ]; then
    BUILD_MODE="rehearsal"
    ARTIFACT_BASENAME="syncthing-android-v${EXPECTED_VERSION_NAME}-rehearsal-vc${EXPECTED_VERSION_CODE}-${ABI_SLUG}.apk"
    DEST_ARCHIVE_DIR="${ARCHIVE_DIR}/rehearsal"
elif [ "$ALLOW_DIRTY" = true ]; then
    BUILD_MODE="dirty"
    ARTIFACT_BASENAME="syncthing-android-v${EXPECTED_VERSION_NAME}-dirty-${HEAD_SHORT_SHA}-${ABI_SLUG}.apk"
    DEST_ARCHIVE_DIR="${ARCHIVE_DIR}/dirty"
else
    BUILD_MODE="release"
    ARTIFACT_BASENAME="syncthing-android-v${EXPECTED_VERSION_NAME}-${ABI_SLUG}.apk"
    DEST_ARCHIVE_DIR="${ARCHIVE_DIR}"
fi

RELEASE_OUT_DIR="${REPO_ROOT}/app/build/outputs/release"

# Validate archive and staging directories cannot overlap (including via symlinks)
validate_archive_and_staging_paths() {
    python3 - "$REPO_ROOT" "$RELEASE_OUT_DIR" "$ARCHIVE_DIR" "$DEST_ARCHIVE_DIR" <<'PY'
import os
import sys

repo_real = os.path.realpath(sys.argv[1])
staging_raw, archive_raw, dest_archive_raw = sys.argv[2:5]
staging_real = os.path.realpath(staging_raw)

try:
    staging_common = os.path.commonpath([repo_real, staging_real])
except ValueError:
    staging_common = ""
if staging_common != repo_real:
    print(
        f"ERROR: Staging directory ({staging_raw}) resolves outside the git repository ({staging_real}). "
        "Refusing to write staging artifacts outside the repository.",
        file=sys.stderr,
    )
    sys.exit(1)

for label, raw_path in (("archive directory", archive_raw), ("destination archive directory", dest_archive_raw)):
    abs_path = os.path.abspath(raw_path)
    real_path = os.path.realpath(raw_path)
    for variant, candidate in (("path", abs_path), ("canonical path", real_path)):
        try:
            common = os.path.commonpath([repo_real, candidate])
        except ValueError:
            common = ""
        if common == repo_real:
            print(
                f"ERROR: {label} {variant} ({candidate}) resides inside the git repository ({repo_real}). "
                "Store offline release archives outside the repository (never under app/build/outputs/release).",
                file=sys.stderr,
            )
            sys.exit(1)
    try:
        overlap = os.path.commonpath([staging_real, real_path])
    except ValueError:
        overlap = ""
    if overlap in (staging_real, real_path):
        print(
            f"ERROR: {label} ({real_path}) overlaps staging directory ({staging_real}). "
            "Use a distinct offline archive directory.",
            file=sys.stderr,
        )
        sys.exit(1)
PY
}

validate_archive_and_staging_paths

# Validate git tag and origin GitHub repository if publishing (or explicit --tag)
ORIGIN_GH_REPO=""
if [ "$PUBLISH" = true ]; then
    ORIGIN_GH_REPO="$(python3 - "$REPO_ROOT" "${GH_REPO:-}" "${GH_HOST:-}" <<'PY'
import re
import subprocess
import sys

repo_root, env_gh_repo, env_gh_host = sys.argv[1:4]
pat = re.compile(
    r"^(?:(?:https?://|ssh://git@)github\.com/|git@github\.com:)"
    r"([A-Za-z0-9._-]+/[A-Za-z0-9._-]+?)(?:\.git)?/?$"
)


def read_origin_urls(kind: str):
    cmd = ["git", "-C", repo_root, "remote", "get-url", "--all"]
    if kind == "push":
        cmd.append("--push")
    cmd.append("origin")
    proc = subprocess.run(cmd, capture_output=True, text=True)
    if proc.returncode != 0:
        print(
            f"ERROR: Failed to read remote 'origin' {kind} URL(s); refusing --publish.",
            file=sys.stderr,
        )
        sys.exit(1)
    urls = proc.stdout.splitlines()
    if not urls:
        print(f"ERROR: Remote 'origin' has no {kind} URLs configured; refusing --publish.", file=sys.stderr)
        sys.exit(1)
    return urls


fetch_urls = read_origin_urls("fetch")
push_urls = read_origin_urls("push")

resolved_repos = {}
for kind, urls in (("fetch", fetch_urls), ("push", push_urls)):
    for idx, url in enumerate(urls, 1):
        m = pat.fullmatch(url)
        if not m:
            print(
                f"ERROR: Remote 'origin' {kind} URL #{idx} does not identify a github.com repository "
                "(<owner>/<repo>); refusing --publish to avoid targeting the wrong GitHub repository.",
                file=sys.stderr,
            )
            sys.exit(1)
        repo = m.group(1)
        resolved_repos.setdefault(repo.lower(), repo)

if len(resolved_repos) != 1:
    print(
        f"ERROR: Remote 'origin' has conflicting fetch/push repository destinations "
        f"({', '.join(sorted(resolved_repos.values()))}); refusing --publish.",
        file=sys.stderr,
    )
    sys.exit(1)

canonical_repo = next(iter(resolved_repos.values()))

if env_gh_host.strip() and env_gh_host.strip().lower() != "github.com":
    print(
        f"ERROR: Environment variable GH_HOST ({env_gh_host}) is not github.com; "
        "refusing --publish to avoid targeting the wrong GitHub host.",
        file=sys.stderr,
    )
    sys.exit(1)

if env_gh_repo.strip():
    env_trimmed = env_gh_repo.strip()
    if "/" in env_trimmed and env_trimmed.count("/") >= 2:
        host_part, rest = env_trimmed.split("/", 1)
        if host_part.lower() != "github.com":
            print(
                f"ERROR: Environment variable GH_REPO ({env_gh_repo}) targets non-github.com host '{host_part}'; "
                "refusing --publish.",
                file=sys.stderr,
            )
            sys.exit(1)
        normalized_env = rest
    else:
        normalized_env = env_trimmed
    if normalized_env.lower() != canonical_repo.lower():
        print(
            f"ERROR: Environment variable GH_REPO ({env_gh_repo}) disagrees with verified origin repository "
            f"({canonical_repo}); refusing --publish.",
            file=sys.stderr,
        )
        sys.exit(1)

print(canonical_repo)
PY
)"

    if [ -n "$RELEASE_TAG" ]; then
        TAG_COMMIT="$(git -C "$REPO_ROOT" rev-parse -q --verify "refs/tags/${RELEASE_TAG}^{commit}" 2>/dev/null || true)"
        if [ -z "$TAG_COMMIT" ]; then
            echo "ERROR: Tag '${RELEASE_TAG}' does not exist in git repository." >&2
            exit 1
        fi
        if [ "$TAG_COMMIT" != "$HEAD_SHA" ]; then
            echo "ERROR: Tag '${RELEASE_TAG}' points to ${TAG_COMMIT}, not HEAD (${HEAD_SHA})." >&2
            exit 1
        fi
    else
        mapfile -t HEAD_TAGS < <(git -C "$REPO_ROOT" tag --points-at HEAD)
        if [ "${#HEAD_TAGS[@]}" -eq 0 ]; then
            echo "ERROR: --publish requires an annotated or lightweight git tag pointing to HEAD (${HEAD_SHA})." >&2
            exit 1
        elif [ "${#HEAD_TAGS[@]}" -gt 1 ]; then
            echo "ERROR: Multiple git tags point to HEAD (${HEAD_TAGS[*]}). Specify one with --tag <tag>." >&2
            exit 1
        fi
        RELEASE_TAG="${HEAD_TAGS[0]}"
    fi

    if [ "$RELEASE_TAG" != "v${EXPECTED_VERSION_NAME}" ]; then
        echo "ERROR: Published tag '${RELEASE_TAG}' must match app versionName 'v${EXPECTED_VERSION_NAME}'." >&2
        exit 1
    fi

    # Verify remote tag on origin points to the exact same peeled commit as HEAD
    REMOTE_TAG_LINES="$(git -C "$REPO_ROOT" ls-remote --tags origin "refs/tags/${RELEASE_TAG}" "refs/tags/${RELEASE_TAG}^{}")"
    REMOTE_TAG_COMMIT="$(python3 - "$RELEASE_TAG" "$REMOTE_TAG_LINES" <<'PY'
import sys

tag, output = sys.argv[1], sys.argv[2]
direct_sha = None
peeled_sha = None
for line in output.splitlines():
    parts = line.split()
    if len(parts) != 2:
        continue
    sha, ref = parts
    if ref == f"refs/tags/{tag}^{{}}":
        peeled_sha = sha
    elif ref == f"refs/tags/{tag}":
        direct_sha = sha

resolved = peeled_sha or direct_sha
if not resolved:
    print(f"ERROR: Tag '{tag}' does not exist on remote 'origin'. Push the tag before publishing.", file=sys.stderr)
    sys.exit(1)
print(resolved)
PY
)"
    if [ "$REMOTE_TAG_COMMIT" != "$HEAD_SHA" ]; then
        echo "ERROR: Remote tag 'origin/${RELEASE_TAG}' points to ${REMOTE_TAG_COMMIT}, not HEAD (${HEAD_SHA})." >&2
        exit 1
    fi

    # Read expected production fingerprint strictly from the tagged commit
    if ! TAG_FP_CONTENT="$(git -C "$REPO_ROOT" show "${RELEASE_TAG}:.github/release-cert-sha256.txt" 2>/dev/null)"; then
        echo "ERROR: Tagged commit '${RELEASE_TAG}' does not contain .github/release-cert-sha256.txt." >&2
        exit 1
    fi
    EXPECTED_CERT_SHA256="$(printf '%s\n' "$TAG_FP_CONTENT" | parse_fingerprint_stream "${RELEASE_TAG}:.github/release-cert-sha256.txt")"
else
    if [ -n "$RELEASE_TAG" ]; then
        TAG_COMMIT="$(git -C "$REPO_ROOT" rev-parse -q --verify "refs/tags/${RELEASE_TAG}^{commit}" 2>/dev/null || true)"
        if [ -z "$TAG_COMMIT" ]; then
            echo "ERROR: Specified --tag '${RELEASE_TAG}' does not exist in git repository." >&2
            exit 1
        fi
        if [ "$TAG_COMMIT" != "$HEAD_SHA" ]; then
            echo "ERROR: Specified --tag '${RELEASE_TAG}' points to ${TAG_COMMIT}, not HEAD (${HEAD_SHA})." >&2
            exit 1
        fi
    fi

    # Fail-closed signing environment validation (build and rehearsal modes)
    check_non_blank_env() {
        local var_name="$1"
        local val="${!var_name:-}"
        if [ -z "${val//[[:space:]]/}" ]; then
            echo "ERROR: Required signing environment variable ${var_name} is unset or blank." >&2
            exit 1
        fi
    }

    check_non_blank_env "SYNCTHING_RELEASE_STORE_FILE"
    check_non_blank_env "SYNCTHING_RELEASE_KEY_ALIAS"
    check_non_blank_env "SIGNING_PASSWORD"

    KEYSTORE_RAW="$(resolve_caller_path "$SYNCTHING_RELEASE_STORE_FILE")"
    if [ ! -f "$KEYSTORE_RAW" ] || [ ! -r "$KEYSTORE_RAW" ]; then
        echo "ERROR: SYNCTHING_RELEASE_STORE_FILE is not a readable regular file: ${SYNCTHING_RELEASE_STORE_FILE}" >&2
        exit 1
    fi

    KEYSTORE_ABS="$(python3 - "$KEYSTORE_RAW" "$REPO_ROOT" <<'PY'
import os
import sys

keystore_raw, repo_root = sys.argv[1], sys.argv[2]
repo_real = os.path.realpath(repo_root)
keystore_abs = os.path.abspath(keystore_raw)
keystore_real = os.path.realpath(keystore_raw)

for label, candidate in (("path", keystore_abs), ("canonical path", keystore_real)):
    try:
        common = os.path.commonpath([repo_real, candidate])
    except ValueError:
        common = ""
    if common == repo_real:
        print(
            f"ERROR: Keystore {label} ({candidate}) resides inside the git repository ({repo_real}). "
            "Store release keystores outside the repository.",
            file=sys.stderr,
        )
        sys.exit(1)

print(keystore_real)
PY
)"

    if [ ! -f "$FINGERPRINT_FILE" ] || [ ! -r "$FINGERPRINT_FILE" ]; then
        echo "ERROR: Expected signing certificate fingerprint file is missing or unreadable: ${FINGERPRINT_FILE}" >&2
        exit 1
    fi
    EXPECTED_CERT_SHA256="$(parse_fingerprint_stream "$FINGERPRINT_FILE" < "$FINGERPRINT_FILE")"
fi

# Build Docker image if requested or missing
if [ "$BUILD_IMAGE" = true ] || ! docker image inspect "$IMAGE_NAME" >/dev/null 2>&1; then
    echo "Building Docker toolchain image '${IMAGE_NAME}' from docker/Dockerfile..."
    docker build -t "$IMAGE_NAME" -f "${REPO_ROOT}/docker/Dockerfile" "${REPO_ROOT}/docker"
fi

# Shared in-container verification script run on both newly built APKs and archived APKs being published
VERIFY_APK_IN_CONTAINER_SCRIPT='
    if [ ! -f "$TARGET_APK" ]; then
        echo "ERROR: Expected signed release APK was not found at ${TARGET_APK}" >&2
        exit 1
    fi

    if [ -d "${ANDROID_HOME}/build-tools/34.0.0" ]; then
        BUILD_TOOLS_DIR="${ANDROID_HOME}/build-tools/34.0.0"
    else
        BUILD_TOOLS_DIR="$(find "${ANDROID_HOME}/build-tools" -mindepth 1 -maxdepth 1 -type d | sort -V | tail -n 1 || true)"
    fi

    APKSIGNER="${BUILD_TOOLS_DIR}/apksigner"
    AAPT2="${BUILD_TOOLS_DIR}/aapt2"
    if [ ! -x "$APKSIGNER" ] || [ ! -x "$AAPT2" ]; then
        echo "ERROR: apksigner or aapt2 not found under ${BUILD_TOOLS_DIR}" >&2
        exit 1
    fi

    echo "=== Verifying APK signature and signing certificate ==="
    APKSIGNER_OUT="$("$APKSIGNER" verify --verbose --print-certs "$TARGET_APK")"
    printf "%s\n" "$APKSIGNER_OUT"

    BADGING_OUT="$("$AAPT2" dump badging "$TARGET_APK")"

    python3 - "$TARGET_APK" "$APKSIGNER_OUT" "$BADGING_OUT" \
        "$EXPECTED_CERT_SHA256" "$EXPECTED_VERSION_NAME" "$EXPECTED_VERSION_CODE" \
        "$EXPECTED_CORE_VERSION" "$EXPECTED_CORE_COMMIT" <<"PY"
import os
import re
import subprocess
import sys
import tempfile
import zipfile

(
    apk_path,
    apksigner_out,
    badging_out,
    expected_cert,
    expected_vname,
    expected_vcode,
    expected_core,
    expected_core_commit,
) = sys.argv[1:9]

# 1. Verify apksigner output: exactly one signer matching expected SHA-256 fingerprint
num_match = re.search(r"^Number of signers:\s*([0-9]+)\s*$", apksigner_out, re.MULTILINE)
if num_match and int(num_match.group(1)) != 1:
    print(f"ERROR: Expected exactly 1 APK signer, got {num_match.group(1)}", file=sys.stderr)
    sys.exit(1)

signer_digests = re.findall(
    r"^Signer #([0-9]+) certificate SHA-256 digest:\s*([0-9a-fA-F:]+)\s*$",
    apksigner_out,
    re.MULTILINE,
)
if len(signer_digests) != 1 or signer_digests[0][0] != "1":
    print(f"ERROR: Expected exactly one Signer #1 SHA-256 digest, found: {signer_digests}", file=sys.stderr)
    sys.exit(1)

actual_cert = signer_digests[0][1].replace(":", "").lower()
if actual_cert != expected_cert.lower():
    print(
        f"ERROR: APK signer certificate SHA-256 mismatch!\n"
        f"  Expected: {expected_cert.lower()}\n"
        f"  Actual:   {actual_cert}",
        file=sys.stderr,
    )
    sys.exit(1)
print(f"PASS: APK signer SHA-256 matches expected fingerprint ({actual_cert})")

# 2. Verify aapt2 badging versionName and versionCode
pkg_match = re.search(
    r"^package:\s+name='\''([^'\'']+)'\''\s+versionCode='\''([^'\'']+)'\''\s+versionName='\''([^'\'']+)'\''",
    badging_out,
    re.MULTILINE,
)
if not pkg_match:
    print("ERROR: Could not parse package/versionCode/versionName from aapt2 dump badging", file=sys.stderr)
    sys.exit(1)

actual_pkg, actual_vcode, actual_vname = pkg_match.groups()
if actual_pkg != "io.github.codexgw.syncthingandroid":
    print(f"ERROR: Unexpected package {actual_pkg!r}", file=sys.stderr)
    sys.exit(1)
if actual_vname != expected_vname:
    print(f"ERROR: APK versionName {actual_vname!r} != expected {expected_vname!r}", file=sys.stderr)
    sys.exit(1)
if actual_vcode != expected_vcode:
    print(f"ERROR: APK versionCode {actual_vcode!r} != expected {expected_vcode!r}", file=sys.stderr)
    sys.exit(1)
print(f"PASS: APK versionName={actual_vname} versionCode={actual_vcode}")

# 3. Verify embedded Syncthing core build metadata inside every lib/<abi>/libsyncthing.so via go version -m
expected_core_tag = f"v{expected_core}"
with tempfile.TemporaryDirectory() as tmpdir:
    with zipfile.ZipFile(apk_path, "r") as zf:
        core_entries = sorted(
            info.filename for info in zf.infolist()
            if re.fullmatch(r"lib/[^/]+/libsyncthing\.so", info.filename)
        )
        if not core_entries:
            print("ERROR: No lib/<abi>/libsyncthing.so found in signed APK", file=sys.stderr)
            sys.exit(1)
        for entry in core_entries:
            abi = entry.split("/")[1]
            out_path = os.path.join(tmpdir, f"libsyncthing-{abi}.so")
            with open(out_path, "wb") as out_fh:
                out_fh.write(zf.read(entry))
            proc = subprocess.run(
                ["go", "version", "-m", out_path],
                capture_output=True,
                text=True,
                check=True,
            )
            info_out = proc.stdout
            path_match = re.search(r"^\tpath\t(\S+)\s*$", info_out, re.MULTILINE)
            if not path_match or path_match.group(1) != "github.com/syncthing/syncthing/cmd/syncthing":
                print(
                    f"ERROR: {entry} unexpected Go main path in buildinfo: {path_match.group(1) if path_match else None!r}",
                    file=sys.stderr,
                )
                sys.exit(1)
            rev_match = re.search(r"^\tbuild\tvcs\.revision=([0-9a-fA-F]{40})\s*$", info_out, re.MULTILINE)
            if not rev_match:
                print(f"ERROR: {entry} missing vcs.revision in go version -m output", file=sys.stderr)
                sys.exit(1)
            actual_rev = rev_match.group(1).lower()
            if actual_rev != expected_core_commit.lower():
                print(
                    f"ERROR: {entry} vcs.revision {actual_rev} != expected {expected_core_commit} ({expected_core_tag})",
                    file=sys.stderr,
                )
                sys.exit(1)
            mod_match = re.search(r"^\tbuild\tvcs\.modified=(\S+)\s*$", info_out, re.MULTILINE)
            if not mod_match or mod_match.group(1) != "false":
                print(
                    f"ERROR: {entry} expected build vcs.modified=false, got {mod_match.group(1) if mod_match else None!r}",
                    file=sys.stderr,
                )
                sys.exit(1)
            tags_match = re.search(r"^\tbuild\t-tags=(\S+)\s*$", info_out, re.MULTILINE)
            tags_set = set(tags_match.group(1).split(",")) if tags_match else set()
            if "noupgrade" not in tags_set:
                print(f"ERROR: {entry} missing noupgrade build tag (got {sorted(tags_set)})", file=sys.stderr)
                sys.exit(1)
            if not re.search(r"^\tbuild\tGOOS=android\s*$", info_out, re.MULTILINE):
                print(f"ERROR: {entry} missing GOOS=android in buildinfo", file=sys.stderr)
                sys.exit(1)
            if not re.search(r"^\tbuild\tCGO_ENABLED=1\s*$", info_out, re.MULTILINE):
                print(f"ERROR: {entry} missing CGO_ENABLED=1 in buildinfo", file=sys.stderr)
                sys.exit(1)
            print(f"PASS: {entry} core={expected_core_tag} commit={actual_rev} (vcs.modified=false, noupgrade)")
PY

    echo "=== Running verify-apk.sh ==="
    ./scripts/verify-apk.sh \
        "$TARGET_APK" \
        io.github.codexgw.syncthingandroid \
        "Syncthing" \
        "$EXPECTED_ABIS_CSV"
'

if [ "$PUBLISH" = true ]; then
    ARCHIVED_APK="${ARCHIVE_DIR}/${ARTIFACT_BASENAME}"
    ARCHIVED_SHA256="${ARCHIVED_APK}.sha256"
    ARCHIVED_BUILD_INFO="${ARCHIVED_APK}.build-info"
    if [ ! -f "$ARCHIVED_APK" ] || [ ! -f "$ARCHIVED_SHA256" ] || [ ! -f "$ARCHIVED_BUILD_INFO" ]; then
        echo "ERROR: Complete archived release artifact not found at ${ARCHIVED_APK} (+ .sha256 + .build-info)." >&2
        echo "Run ./scripts/release.sh on the tagged commit first to build and archive the release APK, complete device verification on that exact APK, then run ./scripts/release.sh --publish --tag ${RELEASE_TAG}." >&2
        exit 1
    fi

    echo "=== Verifying archived release APK before publishing ${RELEASE_TAG} ==="
    echo "GitHub repo:      ${ORIGIN_GH_REPO}"
    echo "Archived APK:     ${ARCHIVED_APK}"
    echo "Tag / commit:     ${RELEASE_TAG} (${HEAD_SHA}, verified on origin)"
    echo "Expected signer:  ${EXPECTED_CERT_SHA256} (from ${RELEASE_TAG}:.github/release-cert-sha256.txt)"

    APK_SHA256="$(sha256sum "$ARCHIVED_APK" | awk '{print $1}')"

    # Byte-for-byte validation of .sha256 and .build-info BEFORE sha256sum -c and Docker verification
    python3 - "$ARCHIVED_SHA256" "$ARCHIVED_BUILD_INFO" \
        "$ARTIFACT_BASENAME" "$APK_SHA256" "$HEAD_SHA" \
        "$EXPECTED_CORE_VERSION" "$EXPECTED_CORE_COMMIT" \
        "$EXPECTED_VERSION_NAME" "$EXPECTED_VERSION_CODE" \
        "$EXPECTED_ABIS_CSV" "$EXPECTED_CERT_SHA256" <<'PY'
import sys

(
    sha_path,
    info_path,
    basename,
    apk_sha256,
    head_sha,
    core_version,
    core_commit,
    version_name,
    version_code,
    abis_csv,
    cert_sha256,
) = sys.argv[1:12]

expected_sha_bytes = f"{apk_sha256}  {basename}\n".encode("ascii")
with open(sha_path, "rb") as fh:
    actual_sha_bytes = fh.read()
if actual_sha_bytes != expected_sha_bytes:
    print(
        f"ERROR: Archived checksum file {sha_path} failed exact byte-for-byte format validation "
        f"(expected single line '{apk_sha256}  {basename}\\n' with no extra lines or trailing blank lines).",
        file=sys.stderr,
    )
    sys.exit(1)

expected_fields = [
    ("mode", "release"),
    ("wrapper_commit", head_sha),
    ("core_version", core_version),
    ("core_commit", core_commit),
    ("version_name", version_name),
    ("version_code", version_code),
    ("abis", abis_csv),
    ("cert_sha256", cert_sha256.lower()),
    ("apk_filename", basename),
    ("apk_sha256", apk_sha256.lower()),
]

with open(info_path, "rb") as fh:
    raw_info_bytes = fh.read()

try:
    info_text = raw_info_bytes.decode("ascii")
except UnicodeDecodeError:
    print(f"ERROR: Archived build provenance file {info_path} is not valid ASCII.", file=sys.stderr)
    sys.exit(1)

parsed = {}
for line in info_text.splitlines():
    if "=" not in line:
        print(f"ERROR: Malformed line in {info_path}: {line!r}", file=sys.stderr)
        sys.exit(1)
    k, v = line.split("=", 1)
    if k in parsed:
        print(f"ERROR: Duplicate key {k!r} in {info_path}", file=sys.stderr)
        sys.exit(1)
    parsed[k] = v

for key, expected_val in expected_fields:
    actual_val = parsed.get(key)
    if actual_val != expected_val:
        print(
            f"ERROR: Archived build provenance {info_path} mismatch for '{key}': "
            f"archived={actual_val!r} != expected={expected_val!r}. "
            "Rebuild and re-verify on the tagged clean checkout before publishing.",
            file=sys.stderr,
        )
        sys.exit(1)

expected_info_bytes = "".join(f"{k}={v}\n" for k, v in expected_fields).encode("ascii")
if raw_info_bytes != expected_info_bytes:
    print(
        f"ERROR: Archived build provenance file {info_path} contains unexpected keys, ordering, or extra whitespace.",
        file=sys.stderr,
    )
    sys.exit(1)

print(f"PASS: Archived checksum and build provenance verified (mode=release, wrapper_commit={head_sha})")
PY

    (
        cd "$ARCHIVE_DIR"
        sha256sum -c "${ARTIFACT_BASENAME}.sha256"
    )

    docker run --rm \
        -u "$(id -u):$(id -g)" \
        -v "${REPO_ROOT}:/mnt:ro" \
        -v "${ARCHIVED_APK}:/run/release/release.apk:ro" \
        -w /mnt \
        -e "TARGET_APK=/run/release/release.apk" \
        -e "SYNCTHING_ABIS=${EXPECTED_ABIS_CSV}" \
        -e "EXPECTED_VERSION_NAME=${EXPECTED_VERSION_NAME}" \
        -e "EXPECTED_VERSION_CODE=${EXPECTED_VERSION_CODE}" \
        -e "EXPECTED_CORE_VERSION=${EXPECTED_CORE_VERSION}" \
        -e "EXPECTED_CORE_COMMIT=${EXPECTED_CORE_COMMIT}" \
        -e "EXPECTED_CERT_SHA256=${EXPECTED_CERT_SHA256}" \
        -e "EXPECTED_ABIS_CSV=${EXPECTED_ABIS_CSV}" \
        "$IMAGE_NAME" bash -euo pipefail -c "$VERIFY_APK_IN_CONTAINER_SCRIPT"

    RELEASE_NOTES="$(cat <<EOF
Unofficial maintenance fork release of \`syncthing-android\` bundling Syncthing \`v${EXPECTED_CORE_VERSION}\`.

- **App version:** \`v${EXPECTED_VERSION_NAME}\` (\`versionCode\` \`${EXPECTED_VERSION_CODE}\`)
- **Wrapper commit:** \`${HEAD_SHA}\`
- **Syncthing core:** \`v${EXPECTED_CORE_VERSION}\` (\`${EXPECTED_CORE_COMMIT}\`)
- **Package ID:** \`io.github.codexgw.syncthingandroid\`
- **ABI(s):** \`${ABI_SLUG}\`
- **Signing certificate SHA-256:** \`${EXPECTED_CERT_SHA256}\`
- **APK SHA-256:** \`${APK_SHA256}\`

Verify download integrity:

\`\`\`bash
sha256sum -c ${ARTIFACT_BASENAME}.sha256
\`\`\`
EOF
)"
    echo ""
    echo "=== Publishing GitHub Release ${RELEASE_TAG} to github.com/${ORIGIN_GH_REPO} ==="
    (
        cd "$REPO_ROOT"
        env -u GH_REPO -u GH_HOST gh release create "$RELEASE_TAG" "$ARCHIVED_APK" "$ARCHIVED_SHA256" \
            --repo "github.com/${ORIGIN_GH_REPO}" \
            --verify-tag \
            --title "$RELEASE_TAG" \
            --notes "$RELEASE_NOTES"
    )
    exit 0
fi

# Serialize builds per clone from Docker build through verified APK capture and archival
mkdir -p "${REPO_ROOT}/app/build"
exec 9>"${REPO_ROOT}/app/build/.release-build.lock"
flock -x 9

VERIFIED_DIGEST_TMP="$(mktemp -d)"
cleanup_verified_digest_tmp() {
    rm -rf "$VERIFIED_DIGEST_TMP" || true
}
trap cleanup_verified_digest_tmp EXIT

export SYNCTHING_RELEASE_KEY_ALIAS SIGNING_PASSWORD
export BUILD_USER="${BUILD_USER:-release}"
export BUILD_HOST="${BUILD_HOST:-codexGW/syncthing-android}"

DOCKER_ARGS=(
    run --rm
    -u "$(id -u):$(id -g)"
    -v "${REPO_ROOT}:/mnt"
    -v "${KEYSTORE_ABS}:/run/secrets/release.keystore:ro"
    -v "${VERIFIED_DIGEST_TMP}:/run/verified"
    -w /mnt
    -e SYNCTHING_RELEASE_STORE_FILE=/run/secrets/release.keystore
    -e SYNCTHING_RELEASE_KEY_ALIAS
    -e SIGNING_PASSWORD
    -e BUILD_USER
    -e BUILD_HOST
    -e "SYNCTHING_ABIS=${EXPECTED_ABIS_CSV}"
    -e "EXPECTED_VERSION_NAME=${EXPECTED_VERSION_NAME}"
    -e "EXPECTED_VERSION_CODE=${EXPECTED_VERSION_CODE}"
    -e "EXPECTED_CORE_VERSION=${EXPECTED_CORE_VERSION}"
    -e "EXPECTED_CORE_COMMIT=${EXPECTED_CORE_COMMIT}"
    -e "EXPECTED_CERT_SHA256=${EXPECTED_CERT_SHA256}"
    -e "EXPECTED_ABIS_CSV=${EXPECTED_ABIS_CSV}"
    -e "REHEARSAL_MODE=${REHEARSAL}"
    -e "TARGET_APK=app/build/outputs/apk/release/app-release.apk"
)

if [ -n "$CACHE_DIR" ]; then
    mkdir -p "$CACHE_DIR"
    DOCKER_ARGS+=(
        -v "${CACHE_DIR}:/cache"
        -e GRADLE_USER_HOME=/cache/gradle
        -e GOCACHE=/cache/gocache
        -e GOPATH=/cache/gopath
    )
fi

echo "=== Building and verifying signed release APK in Docker (${IMAGE_NAME}) ==="
echo "Mode:             $([ "$REHEARSAL" = true ] && echo 'REHEARSAL (non-publishable)' || ([ "$ALLOW_DIRTY" = true ] && echo 'DIRTY LOCAL BUILD (non-publishable)' || echo 'RELEASE'))"
echo "App version:      v${EXPECTED_VERSION_NAME} (versionCode=${EXPECTED_VERSION_CODE})"
echo "Syncthing core:   v${EXPECTED_CORE_VERSION} (${EXPECTED_CORE_COMMIT})"
echo "Target ABIs:      ${EXPECTED_ABIS_CSV}"
echo "Expected signer:  ${EXPECTED_CERT_SHA256}"

BUILD_AND_VERIFY_SCRIPT='
    ./scripts/check-version.bash "$EXPECTED_VERSION_NAME"

    rm -f app/build/outputs/apk/release/app-release.apk \
          app/build/outputs/apk/release/app-release-unsigned.apk

    GRADLE_ARGS=(--no-daemon)
    if [ "$REHEARSAL_MODE" = "true" ]; then
        GRADLE_ARGS+=(-PreleaseRehearsal=true)
    fi
    # Never pass -PallowUnsignedRelease=true
    ./gradlew "${GRADLE_ARGS[@]}" buildNative assembleRelease
'"${VERIFY_APK_IN_CONTAINER_SCRIPT}"'
    sha256sum "$TARGET_APK" | awk "{print \$1}" > /run/verified/apk.sha256
'

docker "${DOCKER_ARGS[@]}" "$IMAGE_NAME" bash -euo pipefail -c "$BUILD_AND_VERIFY_SCRIPT"

VERIFIED_IN_CONTAINER_SHA256="$(tr -d '[:space:]' < "${VERIFIED_DIGEST_TMP}/apk.sha256")"
if [[ ! "$VERIFIED_IN_CONTAINER_SHA256" =~ ^[0-9a-f]{64}$ ]]; then
    echo "ERROR: Missing or invalid verified APK digest captured inside Docker." >&2
    exit 1
fi

# Re-validate staging/archive isolation inside the clone lock before writing staging files
validate_archive_and_staging_paths

# Package final named release artifact, SHA-256, and provenance record under gitignored app/build/outputs/release/
# using fresh temporary files and atomic os.replace so hard-linked files in external archives are never overwritten in place
mkdir -p "$RELEASE_OUT_DIR"

OUT_APK="${RELEASE_OUT_DIR}/${ARTIFACT_BASENAME}"
OUT_SHA256="${OUT_APK}.sha256"
OUT_BUILD_INFO="${OUT_APK}.build-info"

APK_SHA256="$(python3 - \
    "${REPO_ROOT}/app/build/outputs/apk/release/app-release.apk" \
    "$RELEASE_OUT_DIR" "$ARTIFACT_BASENAME" "$VERIFIED_IN_CONTAINER_SHA256" \
    "$BUILD_MODE" "$HEAD_SHA" "$EXPECTED_CORE_VERSION" "$EXPECTED_CORE_COMMIT" \
    "$EXPECTED_VERSION_NAME" "$EXPECTED_VERSION_CODE" "$EXPECTED_ABIS_CSV" \
    "$EXPECTED_CERT_SHA256" <<'PY'
import hashlib
import os
import sys
import tempfile

(
    built_apk,
    release_out_dir,
    basename,
    verified_sha256,
    build_mode,
    head_sha,
    core_version,
    core_commit,
    version_name,
    version_code,
    abis_csv,
    cert_sha256,
) = sys.argv[1:13]

out_apk = os.path.join(release_out_dir, basename)
out_sha = f"{out_apk}.sha256"
out_info = f"{out_apk}.build-info"

for p in (out_apk, out_sha, out_info):
    if os.path.islink(p):
        print(f"ERROR: Refusing to write staging artifact through symlink: {p}", file=sys.stderr)
        sys.exit(1)

staged = []
try:
    fd_apk, tmp_apk = tempfile.mkstemp(prefix=".stage-out-apk-", dir=release_out_dir)
    staged.append(tmp_apk)
    hasher = hashlib.sha256()
    with open(built_apk, "rb") as in_fh, os.fdopen(fd_apk, "wb") as out_fh:
        while True:
            chunk = in_fh.read(1024 * 1024)
            if not chunk:
                break
            hasher.update(chunk)
            out_fh.write(chunk)
        out_fh.flush()
        os.fsync(out_fh.fileno())
    os.chmod(tmp_apk, 0o644)

    actual_sha256 = hasher.hexdigest()
    if actual_sha256 != verified_sha256:
        print(
            f"ERROR: Built APK changed between in-container verification ({verified_sha256}) "
            f"and host capture ({actual_sha256}).",
            file=sys.stderr,
        )
        sys.exit(1)

    sha_bytes = f"{actual_sha256}  {basename}\n".encode("ascii")
    fd_sha, tmp_sha = tempfile.mkstemp(prefix=".stage-out-sha-", dir=release_out_dir)
    staged.append(tmp_sha)
    with os.fdopen(fd_sha, "wb") as fh:
        fh.write(sha_bytes)
        fh.flush()
        os.fsync(fh.fileno())
    os.chmod(tmp_sha, 0o644)

    info_lines = [
        f"mode={build_mode}",
        f"wrapper_commit={head_sha}",
        f"core_version={core_version}",
        f"core_commit={core_commit}",
        f"version_name={version_name}",
        f"version_code={version_code}",
        f"abis={abis_csv}",
        f"cert_sha256={cert_sha256.lower()}",
        f"apk_filename={basename}",
        f"apk_sha256={actual_sha256}",
    ]
    info_bytes = ("\n".join(info_lines) + "\n").encode("ascii")
    fd_info, tmp_info = tempfile.mkstemp(prefix=".stage-out-info-", dir=release_out_dir)
    staged.append(tmp_info)
    with os.fdopen(fd_info, "wb") as fh:
        fh.write(info_bytes)
        fh.flush()
        os.fsync(fh.fileno())
    os.chmod(tmp_info, 0o644)

    for tmp_path, dst_path in ((tmp_apk, out_apk), (tmp_sha, out_sha), (tmp_info, out_info)):
        os.replace(tmp_path, dst_path)
        staged.remove(tmp_path)

    dir_fd = os.open(release_out_dir, os.O_RDONLY)
    try:
        os.fsync(dir_fd)
    finally:
        os.close(dir_fd)

    print(actual_sha256)
finally:
    for p in staged:
        try:
            os.unlink(p)
        except OSError:
            pass
PY
)"

(
    cd "$RELEASE_OUT_DIR"
    sha256sum -c "${ARTIFACT_BASENAME}.sha256"
)

# Install to offline archive using exclusive locking and crash-safe atomic no-replace creation for clean releases
mkdir -p "$DEST_ARCHIVE_DIR"
ARCHIVED_APK="${DEST_ARCHIVE_DIR}/${ARTIFACT_BASENAME}"
ARCHIVED_SHA256="${ARCHIVED_APK}.sha256"
ARCHIVED_BUILD_INFO="${ARCHIVED_APK}.build-info"

python3 - "$BUILD_MODE" "$DEST_ARCHIVE_DIR" "$ARTIFACT_BASENAME" \
    "$OUT_APK" "$OUT_SHA256" "$OUT_BUILD_INFO" "$APK_SHA256" <<'PY'
import fcntl
import hashlib
import os
import shutil
import sys
import tempfile

build_mode, dest_dir, basename, src_apk, src_sha, src_info, expected_sha256 = sys.argv[1:8]

archived_apk = os.path.join(dest_dir, basename)
archived_sha = f"{archived_apk}.sha256"
archived_info = f"{archived_apk}.build-info"
lock_path = os.path.join(dest_dir, f".{basename}.lock")

expected_sha_bytes = f"{expected_sha256}  {basename}\n".encode("ascii")
with open(src_info, "rb") as fh:
    expected_info_bytes = fh.read()


def sha256_file(path: str) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as fh:
        while True:
            chunk = fh.read(1024 * 1024)
            if not chunk:
                break
            h.update(chunk)
    return h.hexdigest()


def stage_temp_file(src_path: str, prefix: str) -> str:
    fd, tmp_path = tempfile.mkstemp(prefix=prefix, dir=dest_dir)
    try:
        with open(src_path, "rb") as in_fh, os.fdopen(fd, "wb") as out_fh:
            shutil.copyfileobj(in_fh, out_fh, length=1024 * 1024)
            out_fh.flush()
            os.fsync(out_fh.fileno())
        os.chmod(tmp_path, 0o644)
        return tmp_path
    except BaseException:
        try:
            os.unlink(tmp_path)
        except OSError:
            pass
        raise


def fsync_dir(path: str) -> None:
    dir_fd = os.open(path, os.O_RDONLY)
    try:
        os.fsync(dir_fd)
    finally:
        os.close(dir_fd)


with open(lock_path, "a+", encoding="utf-8") as lock_fh:
    fcntl.flock(lock_fh.fileno(), fcntl.LOCK_EX)
    staged = []
    created_targets = []
    try:
        if build_mode == "release":
            entries = [
                ("apk", src_apk, archived_apk, ".stage-apk-"),
                ("sha256", src_sha, archived_sha, ".stage-sha-"),
                ("build-info", src_info, archived_info, ".stage-info-"),
            ]
            existing = [(kind, dst) for kind, _, dst, _ in entries if os.path.lexists(dst)]
            missing = [(kind, src, dst, pfx) for kind, src, dst, pfx in entries if not os.path.lexists(dst)]

            for kind, dst in existing:
                if os.path.islink(dst) or not os.path.isfile(dst):
                    print(
                        f"ERROR: Existing archive entry is invalid ({dst}). "
                        "Refusing to overwrite existing archived release APK.",
                        file=sys.stderr,
                    )
                    sys.exit(1)
                if kind == "apk":
                    existing_apk_sha = sha256_file(dst)
                    if existing_apk_sha != expected_sha256:
                        print(
                            f"ERROR: Refusing to overwrite existing archived release APK ({dst}) "
                            "with a different SHA-256 digest.\n"
                            f"  Existing archived SHA-256: {existing_apk_sha}\n"
                            f"  Newly built SHA-256:       {expected_sha256}",
                            file=sys.stderr,
                        )
                        sys.exit(1)
                elif kind == "sha256":
                    with open(dst, "rb") as fh:
                        if fh.read() != expected_sha_bytes:
                            print(
                                f"ERROR: Refusing to overwrite existing archived release APK ({archived_apk}): "
                                f"checksum file {dst} failed exact byte-for-byte format validation.",
                                file=sys.stderr,
                            )
                            sys.exit(1)
                elif kind == "build-info":
                    with open(dst, "rb") as fh:
                        if fh.read() != expected_info_bytes:
                            print(
                                f"ERROR: Refusing to overwrite existing archived release APK ({archived_apk}): "
                                f"build provenance {dst} differs from current checkout.",
                                file=sys.stderr,
                            )
                            sys.exit(1)

            if not missing:
                print(
                    f"INFO: Identical archived release APK and provenance already present at {archived_apk}; "
                    "preserved without overwriting."
                )
            else:
                stage_pairs = []
                for _, src, dst, pfx in missing:
                    tmp_path = stage_temp_file(src, pfx)
                    staged.append(tmp_path)
                    stage_pairs.append((tmp_path, dst))
                try:
                    for tmp_path, dst in stage_pairs:
                        os.link(tmp_path, dst)
                        created_targets.append(dst)
                    fsync_dir(dest_dir)
                except FileExistsError:
                    for p in created_targets:
                        try:
                            os.unlink(p)
                        except OSError:
                            pass
                    print(
                        f"ERROR: Concurrent archive creation detected for {archived_apk}; "
                        "refusing to overwrite existing archived release APK.",
                        file=sys.stderr,
                    )
                    sys.exit(1)
                except BaseException:
                    for p in created_targets:
                        try:
                            os.unlink(p)
                        except OSError:
                            pass
                    raise
                if existing:
                    print(
                        f"INFO: Recovered interrupted identical archive at {archived_apk} "
                        f"by installing missing file(s) without overwriting existing files."
                    )
        else:
            tmp_apk = stage_temp_file(src_apk, ".stage-apk-")
            staged.append(tmp_apk)
            tmp_sha = stage_temp_file(src_sha, ".stage-sha-")
            staged.append(tmp_sha)
            tmp_info = stage_temp_file(src_info, ".stage-info-")
            staged.append(tmp_info)
            os.replace(tmp_apk, archived_apk)
            staged.remove(tmp_apk)
            os.replace(tmp_sha, archived_sha)
            staged.remove(tmp_sha)
            os.replace(tmp_info, archived_info)
            staged.remove(tmp_info)
            fsync_dir(dest_dir)
    finally:
        for p in staged:
            try:
                os.unlink(p)
            except OSError:
                pass
        fcntl.flock(lock_fh.fileno(), fcntl.LOCK_UN)
PY

(
    cd "$DEST_ARCHIVE_DIR"
    sha256sum -c "${ARTIFACT_BASENAME}.sha256"
)

echo ""
echo "=== Release artifacts ready ==="
echo "Output APK:       ${OUT_APK}"
echo "Output SHA-256:   ${OUT_SHA256}"
echo "Archived APK:     ${ARCHIVED_APK}"
echo "Archived SHA-256: ${ARCHIVED_SHA256}"
echo "Build provenance: ${ARCHIVED_BUILD_INFO}"
echo "Release record:   app=v${EXPECTED_VERSION_NAME} (vc=${EXPECTED_VERSION_CODE}) wrapper=${HEAD_SHA} core=v${EXPECTED_CORE_VERSION} | abi=${ABI_SLUG} | signer=${EXPECTED_CERT_SHA256} | sha256=${APK_SHA256}"

if [ "$REHEARSAL" = true ]; then
    echo ""
    echo "REMINDER: Rehearsal APK archived under ${DEST_ARCHIVE_DIR}. Delete it after completing your forward upgrade test."
elif [ "$ALLOW_DIRTY" = true ]; then
    echo ""
    echo "REMINDER: Dirty local build archived separately under ${DEST_ARCHIVE_DIR} and cannot be published."
fi
