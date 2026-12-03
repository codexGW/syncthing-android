from __future__ import print_function

import os
import os.path
import platform
import re
import shutil
import subprocess
import sys

PLATFORM_DIRS = {
    'Windows': 'windows-x86_64',
    'Linux': 'linux-x86_64',
    'Darwin': 'darwin-x86_64',
}

BUILD_TARGETS = [
    {
        'arch': 'arm',
        'goarch': 'arm',
        'jni_dir': 'armeabi-v7a',
        'cc': 'armv7a-linux-androideabi{}-clang',
    },
    {
        'arch': 'arm64',
        'goarch': 'arm64',
        'jni_dir': 'arm64-v8a',
        'cc': 'aarch64-linux-android{}-clang',
    },
    {
        'arch': 'x86',
        'goarch': '386',
        'jni_dir': 'x86',
        'cc': 'i686-linux-android{}-clang',
    },
    {
        'arch': 'x86_64',
        'goarch': 'amd64',
        'jni_dir': 'x86_64',
        'cc': 'x86_64-linux-android{}-clang',
    },
]

ABI_ALIASES = {
    'arm': 'arm',
    'armeabi-v7a': 'arm',
    'arm64': 'arm64',
    'arm64-v8a': 'arm64',
    'x86': 'x86',
    'x86_64': 'x86_64',
}

DEFAULT_ABIS = 'arm64'
PAGE_SIZE_LDFLAG = '-extldflags=-Wl,-z,max-page-size=16384'
CHECKLINKNAME_LDFLAG = '-checklinkname=0'
REQUIRED_EXTRA_LDFLAGS = (PAGE_SIZE_LDFLAG, CHECKLINKNAME_LDFLAG)


def fail(message, *args, **kwargs):
    print((message % args).format(**kwargs), file=sys.stderr)
    sys.exit(1)


def get_min_sdk(project_dir):
    with open(os.path.join(project_dir, 'app', 'build.gradle.kts')) as file_handle:
        for line in file_handle:
            tokens = list(filter(None, line.split()))
            if len(tokens) == 3 and tokens[0] == 'minSdk':
                return int(tokens[2])

    fail('Failed to find minSdkVersion')


def get_pinned_ndk_version(project_dir):
    root_build = os.path.join(project_dir, 'build.gradle.kts')
    pinned = None
    if os.path.isfile(root_build):
        with open(root_build) as file_handle:
            content = file_handle.read()
        match = re.search(r'set\(\s*"ndkVersionShared"\s*,\s*"([^"]+)"\s*\)', content)
        if match:
            pinned = match.group(1)

    env_version = os.environ.get('NDK_VERSION', '').strip()
    if pinned and env_version and env_version != pinned:
        fail(
            'NDK_VERSION=%s disagrees with root build.gradle.kts ndkVersionShared=%s',
            env_version,
            pinned,
        )
    if pinned:
        return pinned
    if env_version:
        return env_version
    fail('Could not determine pinned NDK version from build.gradle.kts or NDK_VERSION')


def read_ndk_revision(ndk_home):
    props_path = os.path.join(ndk_home, 'source.properties')
    if not os.path.isfile(props_path):
        fail('NDK source.properties not found at %s', props_path)
    with open(props_path) as file_handle:
        for line in file_handle:
            key, sep, val = line.partition('=')
            if sep and key.strip() == 'Pkg.Revision':
                return val.strip()
    fail('Pkg.Revision not found in %s', props_path)


def get_ndk_home(expected_version):
    override = os.environ.get('ANDROID_NDK_HOME', '').strip()
    if override:
        ndk_home = os.path.realpath(override)
        actual_version = read_ndk_revision(ndk_home)
        if actual_version != expected_version:
            fail(
                'ANDROID_NDK_HOME (%s) has Pkg.Revision=%s, expected pinned NDK %s',
                override,
                actual_version,
                expected_version,
            )
        return ndk_home

    android_home = os.environ.get('ANDROID_HOME', '').strip()
    if not android_home:
        fail('ANDROID_HOME or ANDROID_NDK_HOME environment variable must be defined')
    ndk_home = os.path.realpath(os.path.join(android_home, 'ndk', expected_version))
    actual_version = read_ndk_revision(ndk_home)
    if actual_version != expected_version:
        fail(
            'NDK at %s has Pkg.Revision=%s, expected pinned NDK %s',
            ndk_home,
            actual_version,
            expected_version,
        )
    return ndk_home


def select_targets():
    raw_abis = os.environ.get('SYNCTHING_ABIS')
    if raw_abis is None:
        raw_abis = DEFAULT_ABIS

    tokens = [token for token in re.split(r'[,\s]+', raw_abis.strip()) if token]
    if not tokens:
        fail(
            'SYNCTHING_ABIS must specify at least one ABI (valid values: %s)',
            ', '.join(sorted(ABI_ALIASES.keys())),
        )

    selected_arches = set()
    for token in tokens:
        arch = ABI_ALIASES.get(token)
        if arch is None:
            fail(
                'Unknown ABI %r in SYNCTHING_ABIS (valid values: %s)',
                token,
                ', '.join(sorted(ABI_ALIASES.keys())),
            )
        selected_arches.add(arch)

    return [target for target in BUILD_TARGETS if target['arch'] in selected_arches]


def clean_stale_jni_libs(jni_libs_dir, selected_targets):
    if not os.path.isdir(jni_libs_dir):
        return
    keep_dirs = {target['jni_dir'] for target in selected_targets}
    for entry in sorted(os.listdir(jni_libs_dir)):
        if entry in keep_dirs:
            continue
        stale_path = os.path.join(jni_libs_dir, entry)
        print('Removing stale ABI output:', stale_path)
        if os.path.isdir(stale_path) and not os.path.islink(stale_path):
            shutil.rmtree(stale_path)
        else:
            os.unlink(stale_path)


def build_extra_ldflags(existing_flags):
    existing = (existing_flags or '').strip()
    tokens = existing.split() if existing else []
    for flag in REQUIRED_EXTRA_LDFLAGS:
        if flag not in tokens:
            tokens.append(flag)
    return ' '.join(tokens)


def main():
    if platform.system() not in PLATFORM_DIRS:
        fail('Unsupported python platform %s. Supported platforms: %s', platform.system(),
             ', '.join(PLATFORM_DIRS.keys()))

    module_dir = os.path.dirname(os.path.realpath(__file__))
    project_dir = os.path.realpath(os.path.join(module_dir, '..'))
    # Use separate build dir so standalone ndk isn't deleted by `gradle clean`
    build_dir = os.path.join(module_dir, 'gobuild')
    go_build_dir = os.path.join(build_dir, 'go-packages')
    syncthing_dir = os.path.join(module_dir, 'src', 'github.com', 'syncthing', 'syncthing')
    jni_libs_dir = os.path.join(project_dir, 'app', 'src', 'main', 'jniLibs')
    min_sdk = get_min_sdk(project_dir)
    expected_ndk_version = get_pinned_ndk_version(project_dir)
    ndk_home = get_ndk_home(expected_ndk_version)
    selected_targets = select_targets()
    extra_ldflags = build_extra_ldflags(os.environ.get('EXTRA_LDFLAGS', ''))

    print('NDK_VERSION:', expected_ndk_version)
    print('NDK_HOME:', ndk_home)
    print('Selected ABIs:', ', '.join('{arch} ({jni_dir})'.format(**t) for t in selected_targets))
    print('EXTRA_LDFLAGS:', extra_ldflags)

    # Remove stale ABI outputs so incremental rebuilds with a changed SYNCTHING_ABIS
    # leave only the requested ABI directories.
    clean_stale_jni_libs(jni_libs_dir, selected_targets)

    # Make sure all tags are available for git describe
    # https://github.com/syncthing/syncthing-android/issues/872
    if subprocess.call([
        'git',
        '-C',
        syncthing_dir,
        'describe',
        '--tags',
        '--exact-match',
    ], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL) != 0:
        subprocess.check_call([
            'git',
            '-C',
            syncthing_dir,
            'fetch',
            '--tags',
        ])

    for target in selected_targets:
        cc = os.path.join(
            ndk_home, 'toolchains', 'llvm', 'prebuilt',
            PLATFORM_DIRS[platform.system()], 'bin',
            target['cc'].format(min_sdk))
        if not os.path.isfile(cc):
            fail('NDK compiler not found: %s', cc)

        print('Building syncthing for {arch} ({jni_dir}) using cc={cc}'.format(
            arch=target['arch'], jni_dir=target['jni_dir'], cc=cc))

        environ = os.environ.copy()
        environ.update({
            'GO111MODULE': 'on',
            'CGO_ENABLED': '1',
            'EXTRA_LDFLAGS': extra_ldflags,
        })

        subprocess.check_call(
            ['go', 'version'],
            env=environ, cwd=syncthing_dir)
        subprocess.check_call(
            ['go', 'run', 'build.go', 'version'],
            env=environ, cwd=syncthing_dir)
        subprocess.check_call(
            ['go', 'run', 'build.go', '-goos', 'android',
             '-goarch', target['goarch'], '-cc', cc,
             '-pkgdir', os.path.join(go_build_dir, target['goarch']),
             '-no-upgrade', 'build'],
            env=environ, cwd=syncthing_dir)

        # Copy compiled binary to jniLibs folder
        target_dir = os.path.join(jni_libs_dir, target['jni_dir'])
        if not os.path.isdir(target_dir):
            os.makedirs(target_dir)
        target_artifact = os.path.join(target_dir, 'libsyncthing.so')
        if os.path.exists(target_artifact):
            os.unlink(target_artifact)
        os.rename(os.path.join(syncthing_dir, 'syncthing'), target_artifact)

        print('Finished build for', target['arch'])

    clean_stale_jni_libs(jni_libs_dir, selected_targets)
    print('All builds finished')


if __name__ == '__main__':
    main()
