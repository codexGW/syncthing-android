#!/usr/bin/env bash
set -euo pipefail

usage() {
  echo "Usage: $0 <apk-path> <expected-package> <expected-label> [expected-abis-csv]" >&2
  exit 2
}

if [ $# -lt 3 ] || [ $# -gt 4 ]; then
  usage
fi

APK_PATH="$1"
EXPECTED_PACKAGE="$2"
EXPECTED_LABEL="$3"
EXPECTED_ABIS_RAW="${4:-${SYNCTHING_ABIS:-arm64-v8a}}"

if [ ! -f "$APK_PATH" ]; then
  echo "ERROR: APK not found: $APK_PATH" >&2
  exit 1
fi

if [ -z "${ANDROID_HOME:-}" ]; then
  echo "ERROR: ANDROID_HOME must be set" >&2
  exit 1
fi

if [ -d "${ANDROID_HOME}/build-tools/34.0.0" ]; then
  BUILD_TOOLS_DIR="${ANDROID_HOME}/build-tools/34.0.0"
else
  BUILD_TOOLS_DIR="$(find "${ANDROID_HOME}/build-tools" -mindepth 1 -maxdepth 1 -type d | sort -V | tail -n 1 || true)"
fi

if [ -z "$BUILD_TOOLS_DIR" ] || [ ! -x "${BUILD_TOOLS_DIR}/aapt2" ]; then
  echo "ERROR: aapt2 not found under ${ANDROID_HOME}/build-tools" >&2
  exit 1
fi

AAPT2="${BUILD_TOOLS_DIR}/aapt2"
ZIPALIGN="${BUILD_TOOLS_DIR}/zipalign"

NDK_HOME="${ANDROID_NDK_HOME:-}"
if [ -z "$NDK_HOME" ]; then
  if [ -z "${NDK_VERSION:-}" ]; then
    echo "ERROR: ANDROID_NDK_HOME or NDK_VERSION must be set" >&2
    exit 1
  fi
  NDK_HOME="${ANDROID_HOME}/ndk/${NDK_VERSION}"
fi

case "$(uname -s)" in
  Linux)  HOST_PREBUILT="linux-x86_64" ;;
  Darwin) HOST_PREBUILT="darwin-x86_64" ;;
  *)
    echo "ERROR: Unsupported host OS: $(uname -s)" >&2
    exit 1
    ;;
esac

READELF="${NDK_HOME}/toolchains/llvm/prebuilt/${HOST_PREBUILT}/bin/llvm-readelf"
if [ ! -x "$READELF" ]; then
  echo "ERROR: llvm-readelf not found at: $READELF" >&2
  exit 1
fi

echo "=== Verifying APK: ${APK_PATH} ==="
echo "Expected package: ${EXPECTED_PACKAGE}"
echo "Expected label:   ${EXPECTED_LABEL}"
echo "Expected ABIs:    ${EXPECTED_ABIS_RAW}"
echo "Using aapt2:      ${AAPT2}"
echo "Using readelf:    ${READELF}"

TMPDIR="$(mktemp -d)"
trap 'rm -rf "$TMPDIR"' EXIT

# Extract all packaged native libraries from the APK
set +e
unzip -q -o "$APK_PATH" "lib/*/*.so" -d "$TMPDIR"
UNZIP_RC=$?
set -e
if [ "$UNZIP_RC" -ne 0 ]; then
  echo "ERROR: Failed to extract lib/*/*.so from ${APK_PATH} (unzip exit ${UNZIP_RC})" >&2
  exit 1
fi

BADGING_FILE="${TMPDIR}/aapt2-badging.txt"
XMLTREE_FILE="${TMPDIR}/aapt2-xmltree.txt"
UNZIP_LIST_FILE="${TMPDIR}/unzip-v.txt"

"$AAPT2" dump badging "$APK_PATH" > "$BADGING_FILE"
if ! "$AAPT2" dump xmltree "$APK_PATH" --file AndroidManifest.xml > "$XMLTREE_FILE" 2>/dev/null; then
  "$AAPT2" dump xmltree "$APK_PATH" AndroidManifest.xml > "$XMLTREE_FILE"
fi
unzip -v "$APK_PATH" > "$UNZIP_LIST_FILE"

python3 - "$APK_PATH" "$EXPECTED_PACKAGE" "$EXPECTED_LABEL" "$EXPECTED_ABIS_RAW" \
  "$TMPDIR" "$READELF" "$BADGING_FILE" "$XMLTREE_FILE" "$UNZIP_LIST_FILE" <<'PY'
import glob
import os
import re
import shutil
import subprocess
import sys

(
    apk_path,
    expected_package,
    expected_label,
    expected_abis_raw,
    tmpdir,
    readelf_path,
    badging_file,
    xmltree_file,
    unzip_list_file,
) = sys.argv[1:10]

ABI_ALIASES = {
    "arm": "armeabi-v7a",
    "armeabi-v7a": "armeabi-v7a",
    "arm64": "arm64-v8a",
    "arm64-v8a": "arm64-v8a",
    "x86": "x86",
    "x86_64": "x86_64",
}

EXPECTED_MACHINES = {
    "arm64-v8a": "AArch64",
    "armeabi-v7a": "ARM",
    "x86_64": "Advanced Micro Devices X86-64",
    "x86": "Intel 80386",
}

errors = []


def fail(msg):
    errors.append(msg)
    print(f"FAIL: {msg}", file=sys.stderr)


# 1. Normalize expected ABIs
raw_tokens = [t for t in re.split(r"[,\s]+", expected_abis_raw.strip()) if t]
if not raw_tokens:
    print("ERROR: Expected ABI list is empty", file=sys.stderr)
    sys.exit(1)

expected_abis = set()
for tok in raw_tokens:
    abi = ABI_ALIASES.get(tok)
    if abi is None:
        print(
            f"ERROR: Unknown ABI {tok!r} (valid: {', '.join(sorted(ABI_ALIASES.keys()))})",
            file=sys.stderr,
        )
        sys.exit(1)
    expected_abis.add(abi)

expected_abis_sorted = sorted(expected_abis)

# 2. Verify extracted lib/*/*.so and exact ABI set
so_paths = sorted(glob.glob(os.path.join(tmpdir, "lib", "*", "*.so")))
if not so_paths:
    fail(f"No lib/*/*.so files extracted from {apk_path}")

packaged_abis = sorted({os.path.basename(os.path.dirname(p)) for p in so_paths})
print(f"Packaged ABIs in APK: {packaged_abis}")
if packaged_abis != expected_abis_sorted:
    fail(f"Packaged ABIs {packaged_abis} != expected {expected_abis_sorted}")

# 3. Verify ELF headers and PT_LOAD alignment on every extracted .so (post-strip)
has_go = shutil.which("go") is not None
for so_path in so_paths:
    abi = os.path.basename(os.path.dirname(so_path))
    rel_so = os.path.relpath(so_path, tmpdir)
    print(f"--- ELF check: {rel_so} (ABI: {abi}) ---")
    proc = subprocess.run(
        [readelf_path, "-W", "-h", "-l", so_path],
        capture_output=True,
        text=True,
        check=True,
    )
    out = proc.stdout

    machine_match = re.search(r"^\s*Machine:\s*(.+?)\s*$", out, re.MULTILINE)
    type_match = re.search(r"^\s*Type:\s*(.+?)\s*$", out, re.MULTILINE)

    if not machine_match:
        fail(f"{rel_so}: missing ELF Machine header")
    else:
        actual_machine = machine_match.group(1)
        expected_machine = EXPECTED_MACHINES.get(abi)
        print(f"  Machine: {actual_machine}")
        if expected_machine is None:
            fail(f"{rel_so}: unexpected ABI directory {abi!r}")
        elif actual_machine != expected_machine:
            fail(f"{rel_so}: e_machine {actual_machine!r} != expected {expected_machine!r}")

    if not type_match:
        fail(f"{rel_so}: missing ELF Type header")
    else:
        actual_type = type_match.group(1)
        print(f"  Type:    {actual_type}")
        if not re.match(r"^DYN(\b|\s|\()", actual_type):
            fail(f"{rel_so}: e_type {actual_type!r} is not DYN (PIE)")

    load_lines = [line.strip() for line in out.splitlines() if re.match(r"^\s*LOAD\s+", line)]
    if not load_lines:
        fail(f"{rel_so}: no PT_LOAD program headers found")
    for line in load_lines:
        tokens = line.split()
        align_tok = tokens[-1]
        try:
            p_align = int(align_tok, 0)
        except ValueError:
            fail(f"{rel_so}: could not parse PT_LOAD p_align from line: {line}")
            continue
        print(f"  PT_LOAD: {line}")
        if p_align < 0x4000:
            fail(f"{rel_so}: PT_LOAD p_align {hex(p_align)} ({p_align}) < 0x4000 (16384)")

    if has_go:
        go_info = subprocess.run(
            ["go", "version", "-m", so_path],
            capture_output=True,
            text=True,
        )
        if go_info.returncode == 0:
            for line in go_info.stdout.splitlines()[:6]:
                print(f"  go: {line}")

# 4. Verify aapt2 dump badging
with open(badging_file, encoding="utf-8", errors="replace") as fh:
    badging = fh.read()

pkg_match = re.search(r"^package:\s+name='([^']+)'", badging, re.MULTILINE)
if not pkg_match:
    fail("aapt2 badging: missing package name")
else:
    actual_pkg = pkg_match.group(1)
    print(f"Badging package:          {actual_pkg}")
    if actual_pkg != expected_package:
        fail(f"aapt2 badging: package {actual_pkg!r} != expected {expected_package!r}")

sdk_match = re.search(r"^targetSdkVersion:'([^']+)'", badging, re.MULTILINE)
if not sdk_match:
    fail("aapt2 badging: missing targetSdkVersion")
else:
    actual_sdk = sdk_match.group(1)
    print(f"Badging targetSdkVersion: {actual_sdk}")
    if actual_sdk != "33":
        fail(f"aapt2 badging: targetSdkVersion {actual_sdk!r} != expected '33'")

label_match = re.search(r"^application-label:'([^']*)'", badging, re.MULTILINE)
if not label_match:
    fail("aapt2 badging: missing application-label")
else:
    actual_label = label_match.group(1)
    print(f"Badging label:            {actual_label}")
    if actual_label != expected_label:
        fail(f"aapt2 badging: application-label {actual_label!r} != expected {expected_label!r}")

native_match = re.search(r"^native-code:(.*)$", badging, re.MULTILINE)
if not native_match:
    fail("aapt2 badging: missing native-code")
else:
    badging_abis = sorted(re.findall(r"'([^']+)'", native_match.group(1)))
    print(f"Badging native-code:      {badging_abis}")
    if badging_abis != expected_abis_sorted:
        fail(f"aapt2 badging: native-code {badging_abis} != expected {expected_abis_sorted}")

# 5. Verify aapt2 dump xmltree AndroidManifest.xml
with open(xmltree_file, encoding="utf-8", errors="replace") as fh:
    xmltree_lines = fh.read().splitlines()

ATTR_NS = r"(?:android|http://schemas\.android\.com/apk/res/android)"
extract_native_libs_vals = []
authorities_found = []
all_actions = []

# Parse element tree by indentation to inspect AppConfigReceiver's intent-filter actions
stack = []  # list of (indent, tag, metadata_dict)
app_config_receiver_found = False
app_config_receiver_actions = []

for line in xmltree_lines:
    stripped = line.lstrip(" ")
    indent = len(line) - len(stripped)

    if stripped.startswith("E: "):
        m_elem = re.match(r"^E:\s+(\S+)", stripped)
        if m_elem:
            tag = m_elem.group(1)
            while stack and stack[-1][0] >= indent:
                stack.pop()
            stack.append((indent, tag, {}))
    elif stripped.startswith("A: "):
        # Check extractNativeLibs
        m_enl = re.match(rf"^A:\s+{ATTR_NS}:extractNativeLibs(?:\([^)]*\))?=(.+)$", stripped)
        if m_enl:
            val = m_enl.group(1).strip()
            extract_native_libs_vals.append(val)

        # Check authorities
        m_auth = re.match(rf'^A:\s+{ATTR_NS}:authorities(?:\([^)]*\))?="([^"]*)"', stripped)
        if m_auth:
            authorities_found.append(m_auth.group(1))

        # Check android:name on receiver / action elements
        m_name = re.match(rf'^A:\s+{ATTR_NS}:name(?:\([^)]*\))?="([^"]*)"', stripped)
        if m_name and stack:
            name_val = m_name.group(1)
            cur_indent, cur_tag, cur_meta = stack[-1]
            cur_meta["name"] = name_val
            if cur_tag == "receiver" and name_val in (
                "com.nutomic.syncthingandroid.receiver.AppConfigReceiver",
                ".receiver.AppConfigReceiver",
            ):
                app_config_receiver_found = True
            elif cur_tag == "action":
                all_actions.append(name_val)
                # Check if enclosed in AppConfigReceiver
                for _, anc_tag, anc_meta in reversed(stack[:-1]):
                    if anc_tag == "receiver":
                        if anc_meta.get("name") in (
                            "com.nutomic.syncthingandroid.receiver.AppConfigReceiver",
                            ".receiver.AppConfigReceiver",
                        ):
                            app_config_receiver_actions.append(name_val)
                        break

print(f"Manifest extractNativeLibs: {extract_native_libs_vals or ['<absent (default true)>']}")
for val in extract_native_libs_vals:
    lower = val.lower()
    if lower == "false" or lower == "0x0" or lower.endswith(")0x0"):
        fail(f"Manifest extractNativeLibs must not be false (got {val!r})")

print(f"Manifest authorities:       {authorities_found or ['<none>']}")
for auth_entry in authorities_found:
    for auth in auth_entry.split(";"):
        auth = auth.strip()
        if auth == "com.nutomic.syncthingandroid" or auth.startswith("com.nutomic.syncthingandroid."):
            fail(f"Manifest android:authorities collides with upstream package: {auth!r}")

expected_receiver_actions = sorted([
    f"{expected_package}.action.START",
    f"{expected_package}.action.STOP",
])
print(f"AppConfigReceiver actions:  {sorted(app_config_receiver_actions)}")
if not app_config_receiver_found:
    fail("Manifest missing AppConfigReceiver")
elif sorted(app_config_receiver_actions) != expected_receiver_actions:
    fail(
        f"AppConfigReceiver actions {sorted(app_config_receiver_actions)} "
        f"!= expected {expected_receiver_actions}"
    )

for act in all_actions:
    if act.startswith("com.nutomic.syncthingandroid.action."):
        fail(f"Manifest contains legacy upstream action: {act!r}")

# 6. Verify unzip -v shows every lib/*/*.so is stored compressed (Defl, not Stored)
with open(unzip_list_file, encoding="utf-8", errors="replace") as fh:
    unzip_lines = fh.read().splitlines()

zip_so_methods = {}
for line in unzip_lines:
    parts = line.split()
    if len(parts) >= 8 and re.match(r"^lib/[^/]+/[^/]+\.so$", parts[-1]):
        name = parts[-1]
        method = parts[1]
        zip_so_methods[name] = method

print(f"APK native library storage: {zip_so_methods}")
expected_rel_sos = sorted(os.path.relpath(p, tmpdir) for p in so_paths)
if sorted(zip_so_methods.keys()) != expected_rel_sos:
    fail(
        f"unzip -v lib/*/*.so entries {sorted(zip_so_methods.keys())} "
        f"!= extracted {expected_rel_sos}"
    )
for name, method in sorted(zip_so_methods.items()):
    if method.lower() == "stored" or not method.startswith("Defl"):
        fail(f"{name}: expected compressed storage (Defl*), got {method!r}")

if errors:
    print(f"VERIFICATION FAILED ({len(errors)} error(s))", file=sys.stderr)
    sys.exit(1)

print("PASS: All enforced ELF, ABI, manifest, and packaging checks passed.")
PY

# 7. Informational zipalign -c -P 16 -v 4 check (never fails the gate)
if [ -x "$ZIPALIGN" ]; then
  set +e
  ZIPALIGN_OUT="$("$ZIPALIGN" -c -P 16 -v 4 "$APK_PATH" 2>&1)"
  ZIPALIGN_RC=$?
  set -e
  if [ "$ZIPALIGN_RC" -eq 0 ]; then
    echo "[INFO] zipalign -c -P 16 -v 4: PASS (informational)"
  elif printf '%s\n' "$ZIPALIGN_OUT" | grep -qiE "unknown option|invalid option|usage:.*zipalign"; then
    echo "[INFO] zipalign -c -P 16 -v 4: unavailable in pinned build-tools (${BUILD_TOOLS_DIR##*/}) — lacks -P option (informational only)"
  else
    echo "[INFO] zipalign -c -P 16 -v 4: exited ${ZIPALIGN_RC} (informational only; useLegacyPackaging stores compressed .so entries)"
    printf '%s\n' "$ZIPALIGN_OUT" | tail -n 10
  fi
else
  echo "[INFO] zipalign binary not found at ${ZIPALIGN} (informational only)"
fi
