#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd -P)"
PROJECT_DIR="$(cd "${SCRIPT_DIR}/.." && pwd -P)"
APP_BUILD_GRADLE="${PROJECT_DIR}/app/build.gradle.kts"

usage() {
    cat >&2 <<EOF
Usage: $0 [--allow-same] <NEW_VERSION_NAME>

Updates baseVersionCode and versionName in app/build.gradle.kts without committing or tagging.
Version format: <MAJOR>.<MINOR>.<PATCH>.<N> (with 1 <= N <= 99)
Version code:   MAJOR * 1_000_000 + MINOR * 10_000 + PATCH * 100 + N

Options:
  --allow-same   Allow new versionCode equal to the current versionCode
  -h, --help     Show this help message

Example:
  $0 2.1.7.1
EOF
    exit 2
}

ALLOW_SAME=false
NEW_VERSION_NAME=""

while [ $# -gt 0 ]; do
    case "$1" in
        --allow-same)
            ALLOW_SAME=true
            shift
            ;;
        -h|--help)
            usage
            ;;
        -*)
            echo "ERROR: Unknown option: $1" >&2
            usage
            ;;
        *)
            if [ -n "$NEW_VERSION_NAME" ]; then
                echo "ERROR: Unexpected extra argument: $1" >&2
                usage
            fi
            NEW_VERSION_NAME="$1"
            shift
            ;;
    esac
done

if [ -z "$NEW_VERSION_NAME" ]; then
    echo "ERROR: Missing NEW_VERSION_NAME." >&2
    usage
fi

if [[ "$NEW_VERSION_NAME" == *-* ]]; then
    echo "ERROR: Prerelease versions are not allowed: ${NEW_VERSION_NAME}" >&2
    exit 1
fi

"${SCRIPT_DIR}/check-version.bash" "$NEW_VERSION_NAME"

IFS='.' read -r MAJOR MINOR PATCH WRAPPER_N <<< "$NEW_VERSION_NAME"

if [ "$((10#$MINOR))" -gt 99 ] || [ "$((10#$PATCH))" -gt 99 ]; then
    echo "ERROR: MINOR (${MINOR}) and PATCH (${PATCH}) must each be <= 99 for versionCode encoding." >&2
    exit 1
fi

if [ "$((10#$WRAPPER_N))" -lt 1 ] || [ "$((10#$WRAPPER_N))" -gt 99 ]; then
    echo "ERROR: Wrapper revision N (${WRAPPER_N}) must be between 1 and 99." >&2
    exit 1
fi

NEW_VERSION_CODE=$((10#$MAJOR * 1000000 + 10#$MINOR * 10000 + 10#$PATCH * 100 + 10#$WRAPPER_N))

python3 - "$APP_BUILD_GRADLE" "$NEW_VERSION_NAME" "$NEW_VERSION_CODE" "$ALLOW_SAME" <<'PY'
import re
import sys

gradle_path, new_version_name, new_version_code_str, allow_same_str = sys.argv[1:5]
new_version_code = int(new_version_code_str)
allow_same = allow_same_str == "true"

with open(gradle_path, "r", encoding="utf-8") as fh:
    content = fh.read()

code_patterns = [
    (re.compile(r"^([ \t]*val[ \t]+baseVersionCode[ \t]*=[ \t]*)([0-9]+)([ \t]*)$", re.MULTILINE), "baseVersionCode"),
    (re.compile(r"^([ \t]*versionCode[ \t]*=[ \t]*)([0-9]+)([ \t]*)$", re.MULTILINE), "versionCode"),
]

code_match = None
code_pattern = None
code_label = None
for pat, label in code_patterns:
    matches = list(pat.finditer(content))
    if len(matches) == 1:
        code_match = matches[0]
        code_pattern = pat
        code_label = label
        break
    if len(matches) > 1:
        print(f"ERROR: Found multiple {label} definitions in {gradle_path}", file=sys.stderr)
        sys.exit(1)

if code_match is None:
    print(f"ERROR: Could not locate baseVersionCode or versionCode in {gradle_path}", file=sys.stderr)
    sys.exit(1)

old_version_code = int(code_match.group(2))
if allow_same:
    if new_version_code < old_version_code:
        print(
            f"ERROR: New versionCode ({new_version_code}) is lower than current {code_label} ({old_version_code}).",
            file=sys.stderr,
        )
        sys.exit(1)
else:
    if new_version_code <= old_version_code:
        print(
            f"ERROR: New versionCode ({new_version_code}) must be greater than current {code_label} ({old_version_code}). "
            "Pass --allow-same if you intentionally want the same versionCode.",
            file=sys.stderr,
        )
        sys.exit(1)

name_pat = re.compile(r'^([ \t]*versionName[ \t]*=[ \t]*")([^"]+)("[ \t]*)$', re.MULTILINE)
name_matches = list(name_pat.finditer(content))
if len(name_matches) != 1:
    print(f"ERROR: Expected exactly one versionName definition in {gradle_path}, found {len(name_matches)}", file=sys.stderr)
    sys.exit(1)

old_version_name = name_matches[0].group(2)

updated = code_pattern.sub(rf"\g<1>{new_version_code}\g<3>", content, count=1)
updated = name_pat.sub(rf"\g<1>{new_version_name}\g<3>", updated, count=1)

with open(gradle_path, "w", encoding="utf-8") as fh:
    fh.write(updated)

print(f"Updated app/build.gradle.kts: versionName {old_version_name} -> {new_version_name}, {code_label} {old_version_code} -> {new_version_code}")
PY

echo ""
echo "=== git diff app/build.gradle.kts ==="
git -C "$PROJECT_DIR" diff -- app/build.gradle.kts || true

cat <<EOF

Next manual steps (nothing was staged, committed, or tagged):
  1. Review the diff above.
  2. Build, lint, and test inside Docker (see docker/README.md).
  3. Commit the change, open/merge a PR, and tag the merged commit (e.g. git tag -a v${NEW_VERSION_NAME} -m "v${NEW_VERSION_NAME}").
  4. Build and verify the locally signed release APK with ./scripts/release.sh (use --publish only when ready).
EOF
