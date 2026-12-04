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

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_BUILD_GRADLE="${SCRIPT_DIR}/../build.gradle.kts"

# Resolve pinned NDK version consistently with root build.gradle.kts and validate source.properties
PINNED_NDK_VERSION=""
if [ -f "$ROOT_BUILD_GRADLE" ]; then
  PINNED_NDK_VERSION="$(python3 - "$ROOT_BUILD_GRADLE" <<'PY'
import re, sys
with open(sys.argv[1], encoding="utf-8") as fh:
    m = re.search(r'set\(\s*"ndkVersionShared"\s*,\s*"([^"]+)"\s*\)', fh.read())
print(m.group(1) if m else "")
PY
)"
fi

ENV_NDK_VERSION="${NDK_VERSION:-}"
if [ -n "$PINNED_NDK_VERSION" ] && [ -n "$ENV_NDK_VERSION" ] && [ "$ENV_NDK_VERSION" != "$PINNED_NDK_VERSION" ]; then
  echo "ERROR: NDK_VERSION (${ENV_NDK_VERSION}) disagrees with root build.gradle.kts ndkVersionShared (${PINNED_NDK_VERSION})" >&2
  exit 1
fi

EXPECTED_NDK_VERSION="${PINNED_NDK_VERSION:-${ENV_NDK_VERSION}}"
if [ -z "$EXPECTED_NDK_VERSION" ]; then
  echo "ERROR: Could not determine pinned NDK version from build.gradle.kts or NDK_VERSION" >&2
  exit 1
fi

if [ -n "${ANDROID_NDK_HOME:-}" ]; then
  NDK_HOME="${ANDROID_NDK_HOME}"
else
  NDK_HOME="${ANDROID_HOME}/ndk/${EXPECTED_NDK_VERSION}"
fi

NDK_PROPS="${NDK_HOME}/source.properties"
if [ ! -f "$NDK_PROPS" ]; then
  echo "ERROR: NDK source.properties not found at: ${NDK_PROPS}" >&2
  exit 1
fi
ACTUAL_NDK_VERSION="$(python3 - "$NDK_PROPS" <<'PY'
import sys
with open(sys.argv[1], encoding="utf-8") as fh:
    for line in fh:
        key, sep, val = line.partition("=")
        if sep and key.strip() == "Pkg.Revision":
            print(val.strip())
            sys.exit(0)
print("")
PY
)"
if [ "$ACTUAL_NDK_VERSION" != "$EXPECTED_NDK_VERSION" ]; then
  echo "ERROR: NDK at ${NDK_HOME} has Pkg.Revision=${ACTUAL_NDK_VERSION:-<missing>}, expected pinned NDK ${EXPECTED_NDK_VERSION}" >&2
  exit 1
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
echo "Pinned NDK:       ${EXPECTED_NDK_VERSION} (${NDK_HOME})"
echo "Using aapt2:      ${AAPT2}"
echo "Using readelf:    ${READELF}"

TMPDIR="$(mktemp -d)"
trap 'rm -rf "$TMPDIR"' EXIT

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
import os
import re
import shutil
import subprocess
import sys
import zipfile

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

EXPECTED_INTERPRETERS = {
    "arm64-v8a": "/system/bin/linker64",
    "armeabi-v7a": "/system/bin/linker",
    "x86_64": "/system/bin/linker64",
    "x86": "/system/bin/linker",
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

# 2. Inspect ZIP structure directly: reject duplicate entries, require lib/<abi>/libsyncthing.so
#    for every requested ABI, verify compressed storage, and extract every lib/*/*.so safely.
so_entries = []  # list of (rel_name, abi, basename, extracted_path)
seen_zip_entries = set()
duplicate_entries = set()

with zipfile.ZipFile(apk_path, "r") as zf:
    for info in zf.infolist():
        name = info.filename
        if name in seen_zip_entries:
            duplicate_entries.add(name)
            continue
        seen_zip_entries.add(name)

        m_so = re.match(r"^lib/([^/]+)/([^/]+\.so)$", name)
        if m_so:
            abi, so_base = m_so.group(1), m_so.group(2)
            if info.compress_type != zipfile.ZIP_DEFLATED:
                fail(
                    f"{name}: expected ZIP_DEFLATED ({zipfile.ZIP_DEFLATED}), "
                    f"got compress_type={info.compress_type}"
                )
            dest = os.path.join(tmpdir, "extracted", abi, so_base)
            os.makedirs(os.path.dirname(dest), exist_ok=True)
            with open(dest, "wb") as out_fh:
                out_fh.write(zf.read(info))
            so_entries.append((name, abi, so_base, dest))

if duplicate_entries:
    fail(f"APK contains duplicate ZIP entries: {sorted(duplicate_entries)}")

if not so_entries:
    fail(f"No lib/*/*.so entries found in {apk_path}")

packaged_abis = sorted({abi for _, abi, _, _ in so_entries})
print(f"Packaged ABIs in APK: {packaged_abis}")
if packaged_abis != expected_abis_sorted:
    fail(f"Packaged ABIs {packaged_abis} != expected {expected_abis_sorted}")

packaged_cores = sorted(name for name, _, base, _ in so_entries if base == "libsyncthing.so")
expected_cores = sorted(f"lib/{abi}/libsyncthing.so" for abi in expected_abis_sorted)
print(f"Packaged Syncthing cores: {packaged_cores}")
if packaged_cores != expected_cores:
    fail(f"Packaged Syncthing cores {packaged_cores} != expected {expected_cores}")

# 3. Verify ELF headers and PT_LOAD alignment on every extracted .so (post-strip)
has_go = shutil.which("go") is not None
for rel_so, abi, so_base, so_path in sorted(so_entries):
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
    entry_match = re.search(r"^\s*Entry point address:\s*(0x[0-9a-fA-F]+|[0-9]+)\s*$", out, re.MULTILINE)
    interp_match = re.search(r"\[Requesting program interpreter:\s*([^\]]+)\]", out)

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

    if so_base == "libsyncthing.so":
        if not entry_match:
            fail(f"{rel_so}: missing ELF Entry point address")
        else:
            entry_addr = int(entry_match.group(1), 0)
            print(f"  Entry:   {hex(entry_addr)}")
            if entry_addr == 0:
                fail(f"{rel_so}: Entry point address is 0 (not a launchable PIE executable)")

        expected_interp = EXPECTED_INTERPRETERS.get(abi)
        if not interp_match:
            fail(f"{rel_so}: missing PT_INTERP program interpreter (not a launchable Android PIE)")
        else:
            actual_interp = interp_match.group(1).strip()
            print(f"  Interp:  {actual_interp}")
            if expected_interp is None or actual_interp != expected_interp:
                fail(f"{rel_so}: PT_INTERP {actual_interp!r} != expected {expected_interp!r}")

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

    if has_go and so_base == "libsyncthing.so":
        go_info = subprocess.run(
            ["go", "version", "-m", so_path],
            capture_output=True,
            text=True,
        )
        if go_info.returncode == 0:
            for line in go_info.stdout.splitlines()[:6]:
                print(f"  go: {line}")

# 4. Verify aapt2 dump badging (package, targetSdkVersion, default/localized/launcher labels, native-code)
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
    if actual_sdk != "34":
        fail(f"aapt2 badging: targetSdkVersion {actual_sdk!r} != expected '34'")

label_matches = re.findall(r"^(application-label(?:-[^:]+)?):'([^']*)'", badging, re.MULTILINE)
if not label_matches:
    fail("aapt2 badging: missing application-label")
else:
    has_default_label = any(k == "application-label" for k, _ in label_matches)
    if not has_default_label:
        fail("aapt2 badging: missing default application-label")
    bad_labels = [(k, v) for k, v in label_matches if v != expected_label]
    print(f"Badging labels checked:   {len(label_matches)} (expected {expected_label!r})")
    if bad_labels:
        fail(f"aapt2 badging: mismatched application-label entries: {bad_labels[:5]}")

launcher_labels = re.findall(r"^launchable-activity:.*\blabel='([^']*)'", badging, re.MULTILINE)
if not launcher_labels:
    fail("aapt2 badging: missing launchable-activity label")
else:
    print(f"Badging launcher labels:  {launcher_labels}")
    for l_label in launcher_labels:
        if l_label != expected_label:
            fail(f"aapt2 badging: launchable-activity label {l_label!r} != expected {expected_label!r}")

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
authorities_raw_unrecognized = []
all_actions = []

stack = []  # list of (indent, tag, metadata_dict)
app_config_receiver_found = False
app_config_receiver_actions = []
uses_permissions = []
services = []

for line in xmltree_lines:
    stripped = line.lstrip(" ")
    indent = len(line) - len(stripped)

    if stripped.startswith("E: "):
        m_elem = re.match(r"^E:\s+(\S+)", stripped)
        if m_elem:
            tag = m_elem.group(1)
            while stack and stack[-1][0] >= indent:
                stack.pop()
            meta = {}
            if tag == "uses-permission" and stack and stack[-1][1] == "manifest":
                perm = {"name": None, "maxSdkVersion": None}
                meta["uses_permission"] = perm
                uses_permissions.append(perm)
            elif tag == "service":
                svc = {
                    "name": None,
                    "exported": None,
                    "foregroundServiceType": None,
                    "properties": [],
                }
                meta["service"] = svc
                services.append(svc)
            elif tag == "property" and stack and stack[-1][1] == "service":
                prop = {"name": None, "value": None, "raw_value": None}
                meta["property"] = prop
                stack[-1][2]["service"]["properties"].append(prop)
            stack.append((indent, tag, meta))
    elif stripped.startswith("A: "):
        m_enl = re.match(rf"^A:\s+{ATTR_NS}:extractNativeLibs(?:\([^)]*\))?=(.+)$", stripped)
        if m_enl:
            extract_native_libs_vals.append(m_enl.group(1).strip())

        m_auth_any = re.match(rf"^A:\s+{ATTR_NS}:authorities(?:\([^)]*\))?=(.+)$", stripped)
        if m_auth_any:
            raw_auth = m_auth_any.group(1).strip()
            m_quoted = re.match(r'^"([^"]*)"(?:\s+\(Raw:.*\))?$', raw_auth)
            if m_quoted:
                authorities_found.append(m_quoted.group(1))
            else:
                authorities_raw_unrecognized.append(raw_auth)

        m_name = re.match(rf'^A:\s+{ATTR_NS}:name(?:\([^)]*\))?="([^"]*)"', stripped)
        if m_name and stack:
            name_val = m_name.group(1)
            cur_indent, cur_tag, cur_meta = stack[-1]
            cur_meta["name"] = name_val
            if cur_tag == "uses-permission" and "uses_permission" in cur_meta:
                cur_meta["uses_permission"]["name"] = name_val
            elif cur_tag == "service" and "service" in cur_meta:
                cur_meta["service"]["name"] = name_val
            elif cur_tag == "property" and "property" in cur_meta:
                cur_meta["property"]["name"] = name_val
            elif cur_tag == "receiver" and name_val in (
                "com.nutomic.syncthingandroid.receiver.AppConfigReceiver",
                ".receiver.AppConfigReceiver",
            ):
                app_config_receiver_found = True
            elif cur_tag == "action":
                all_actions.append(name_val)
                for _, anc_tag, anc_meta in reversed(stack[:-1]):
                    if anc_tag == "receiver":
                        if anc_meta.get("name") in (
                            "com.nutomic.syncthingandroid.receiver.AppConfigReceiver",
                            ".receiver.AppConfigReceiver",
                        ):
                            app_config_receiver_actions.append(name_val)
                        break

        if stack and stack[-1][1] == "uses-permission" and "uses_permission" in stack[-1][2]:
            perm = stack[-1][2]["uses_permission"]
            m_max_sdk = re.match(rf"^A:\s+{ATTR_NS}:maxSdkVersion(?:\([^)]*\))?=(.+)$", stripped)
            if m_max_sdk:
                perm["maxSdkVersion"] = m_max_sdk.group(1).strip()
        elif stack and stack[-1][1] == "service" and "service" in stack[-1][2]:
            svc = stack[-1][2]["service"]
            m_exported = re.match(rf"^A:\s+{ATTR_NS}:exported(?:\([^)]*\))?=(.+)$", stripped)
            if m_exported:
                svc["exported"] = m_exported.group(1).strip()
            m_fgs_type = re.match(rf"^A:\s+{ATTR_NS}:foregroundServiceType(?:\([^)]*\))?=(.+)$", stripped)
            if m_fgs_type:
                svc["foregroundServiceType"] = m_fgs_type.group(1).strip()
        elif stack and stack[-1][1] == "property" and "property" in stack[-1][2]:
            prop = stack[-1][2]["property"]
            m_val = re.match(rf"^A:\s+{ATTR_NS}:value(?:\([^)]*\))?=(.+)$", stripped)
            if m_val:
                raw_val = m_val.group(1).strip()
                prop["raw_value"] = raw_val
                m_raw_pair = re.match(r'^"(.*)"\s+\(Raw:\s+"(.*)"\)$', raw_val)
                if m_raw_pair:
                    prop["value"] = m_raw_pair.group(1)
                elif raw_val.startswith('"') and raw_val.endswith('"') and len(raw_val) >= 2:
                    prop["value"] = raw_val[1:-1]

print(f"Manifest extractNativeLibs: {extract_native_libs_vals or ['<absent (default true)>']}")
TRUE_BOOL_RE = re.compile(r"^(?:true|(?:\(type\s+0x12\))?0x(?:ffffffff|1))$", re.IGNORECASE)
for val in extract_native_libs_vals:
    if not TRUE_BOOL_RE.match(val):
        fail(f"Manifest extractNativeLibs must be absent or true (got {val!r})")

print(f"Manifest authorities:       {authorities_found or ['<none>']}")
if authorities_raw_unrecognized:
    fail(f"Manifest has unresolved or unrecognized android:authorities: {authorities_raw_unrecognized}")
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

REQUIRED_FGS_PERMS = (
    "android.permission.FOREGROUND_SERVICE",
    "android.permission.FOREGROUND_SERVICE_SPECIAL_USE",
)
SYNCTHING_SERVICE_FQCN = "com.nutomic.syncthingandroid.service.SyncthingService"
SPECIAL_USE_TYPE = 0x40000000
SPECIAL_USE_SUBTYPE_PROP = "android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE"
FALSE_BOOL_RE = re.compile(r"^(?:false|(?:\(type\s+0x12\))?0x0)$", re.IGNORECASE)
INT_ATTR_RE = re.compile(r"^(?:\(type\s+0x[0-9a-f]+\))?(0x[0-9a-f]+|[0-9]+)$", re.IGNORECASE)

fgs_perm_summary = {}
for req_perm in REQUIRED_FGS_PERMS:
    matches = [p for p in uses_permissions if p["name"] == req_perm]
    if not matches:
        fgs_perm_summary[req_perm] = "MISSING"
        fail(f"Manifest missing required permission {req_perm}")
    else:
        capped = [p["maxSdkVersion"] for p in matches if p["maxSdkVersion"] is not None]
        if capped:
            fgs_perm_summary[req_perm] = f"maxSdkVersion={capped}"
            fail(f"Manifest permission {req_perm} must not declare android:maxSdkVersion (got {capped})")
        else:
            fgs_perm_summary[req_perm] = "present"
print(f"Manifest FGS permissions:   {fgs_perm_summary}")

syncthing_services = [
    svc
    for svc in services
    if svc["name"] == SYNCTHING_SERVICE_FQCN
]
if len(syncthing_services) != 1:
    fail(f"Manifest must declare exactly one {SYNCTHING_SERVICE_FQCN} (found {len(syncthing_services)})")
else:
    svc = syncthing_services[0]
    exported_val = svc["exported"]
    fgs_type_raw = svc["foregroundServiceType"]
    subtype_props = [p for p in svc["properties"] if p["name"] == SPECIAL_USE_SUBTYPE_PROP]

    print(
        "Manifest SyncthingService:  "
        f"exported={exported_val!r} foregroundServiceType={fgs_type_raw!r} "
        f"subtype_props={len(subtype_props)}"
    )

    if exported_val is None or not FALSE_BOOL_RE.match(exported_val):
        fail(f"SyncthingService must declare android:exported=\"false\" (got {exported_val!r})")

    if fgs_type_raw is None:
        fail("SyncthingService missing android:foregroundServiceType=\"specialUse\"")
    else:
        m_int = INT_ATTR_RE.match(fgs_type_raw)
        if not m_int or int(m_int.group(1), 0) != SPECIAL_USE_TYPE:
            fail(
                f"SyncthingService android:foregroundServiceType must be specialUse "
                f"({hex(SPECIAL_USE_TYPE)}), got {fgs_type_raw!r}"
            )

    if len(subtype_props) != 1:
        fail(
            f"SyncthingService must declare exactly one {SPECIAL_USE_SUBTYPE_PROP} property "
            f"(found {len(subtype_props)})"
        )
    else:
        subtype_val = subtype_props[0]["value"]
        if subtype_val is None or not subtype_val.strip():
            fail(
                f"SyncthingService {SPECIAL_USE_SUBTYPE_PROP} property must have a non-empty value "
                f"(got {subtype_props[0]['raw_value']!r})"
            )

# 6. Verify unzip -v shows every lib/*/*.so is stored compressed (Defl, not Stored)
with open(unzip_list_file, encoding="utf-8", errors="replace") as fh:
    unzip_lines = fh.read().splitlines()

zip_so_methods = {}
for line in unzip_lines:
    parts = line.split()
    if len(parts) >= 8 and re.match(r"^lib/[^/]+/[^/]+\.so$", parts[-1]):
        name = parts[-1]
        method = parts[1]
        if name in zip_so_methods:
            fail(f"unzip -v reported duplicate entry: {name}")
        zip_so_methods[name] = method

print(f"APK native library storage: {zip_so_methods}")
expected_rel_sos = sorted(name for name, _, _, _ in so_entries)
if sorted(zip_so_methods.keys()) != expected_rel_sos:
    fail(
        f"unzip -v lib/*/*.so entries {sorted(zip_so_methods.keys())} "
        f"!= inspected {expected_rel_sos}"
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
