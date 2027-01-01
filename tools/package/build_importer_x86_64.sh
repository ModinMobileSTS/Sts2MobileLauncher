#!/usr/bin/env bash
# Explicit-only: no shared Gradle directory, assets, signing output, or dist override.
set -euo pipefail
ROOT=$(cd "$(dirname "$0")/../.." && pwd -P)
case "${1:-}" in
    '') [[ $# == 0 ]] || exit 2; mode=matrix ;;
    --github) [[ $# == 2 ]] || { echo 'Expected --github ARCHIVED_ARM64_IMPORTER' >&2; exit 2; }
        arm=$(realpath -e "$2"); mode=release ;;
    --test-shell) shift; mode=test ;;
    *) echo 'Usage: build_importer_x86_64.sh [--github ARCHIVED_ARM64_IMPORTER | --test-shell [--tests CLASS ...]]' >&2; exit 2 ;;
esac
pins=${STS2_X86_64_FMOD_SHA256SUMS:-}
source "$ROOT/tools/env/load-local-config.sh"
sts2_init_env
base="$ROOT/.agent/x86_64"
export STS2_NATIVE_ROOT="$base/native" STS2_NATIVE_MODE=dual
export PATH="$base/tools/usr/bin:$PATH"
# Resolve any local.properties-only inputs before discarding all user output
# and staging overrides in the isolated project.
STS2_X86_64_FMOD_SHA256SUMS=$(sts2_resolve_path "${pins:-${STS2_X86_64_FMOD_SHA256SUMS:-}}")
STS2_ANDROID_RUNTIME_REFERENCE_ROOT=$(sts2_config_path STS2_ANDROID_RUNTIME_REFERENCE_ROOT runtime.android_reference_root)
STS2_FMOD_PLUGIN_AAR=$(sts2_config_path STS2_FMOD_PLUGIN_AAR runtime.fmod_plugin_aar)
STS2_FMOD_ANDROID_LIBS_DIR=$(sts2_config_path STS2_FMOD_ANDROID_LIBS_DIR runtime.fmod_android_libs_dir)
STS2_CRYPTO_NATIVE_JAR=$(sts2_config_path STS2_CRYPTO_NATIVE_JAR runtime.crypto_native_jar)
DOTNET_BIN=$(sts2_config_path DOTNET_BIN build.dotnet)
export STS2_X86_64_FMOD_SHA256SUMS STS2_ANDROID_RUNTIME_REFERENCE_ROOT STS2_FMOD_PLUGIN_AAR
export STS2_FMOD_ANDROID_LIBS_DIR STS2_CRYPTO_NATIVE_JAR DOTNET_BIN
if [[ $mode != test ]]; then
    sts2_require_file "$STS2_X86_64_FMOD_SHA256SUMS" 'STS2_X86_64_FMOD_SHA256SUMS for FMOD 2.03.06 (see doc/build/building-and-packaging.md#x86-64)'
    for part in fmod dual-godot mono spine; do
        sts2_require_file "$STS2_NATIVE_ROOT/out/$part/SHA256SUMS" "x86_64 $part build"
    done
    keystore=$(sts2_config_path RELEASE_KEYSTORE_FILE android.release_keystore_file "${HOME:-}/.android/debug.keystore")
    password=$(sts2_config_value RELEASE_KEYSTORE_PASSWORD android.release_keystore_password android)
    alias=$(sts2_config_value RELEASE_KEYSTORE_ALIAS android.release_keystore_alias androiddebugkey)
    sts2_require_file "$keystore" 'launcher signing keystore'
fi

# The ordinary sync, compatibility and Gradle scripts all write relative to their
# own checkout. Give them a clean, short-lived source tree, never a symlink farm.
mkdir -p "$base"
[[ $(realpath "$base") == "$base" ]] || { echo 'Expected private .agent/x86_64 directory' >&2; exit 1; }
project=$(mktemp -d "$base/project.XXXXXXXX")
trap 'rm -rf -- "$project"' EXIT
{
    git -C "$ROOT" ls-files -z -- android tools/android tools/env offline-bootstrap
    git -C "$ROOT" ls-files -z --others --exclude-standard -- android/src android/test tools/android offline-bootstrap/src
} | rsync -a --from0 --files-from=- "$ROOT/" "$project/"
# Match editable source and Git metadata without copying any ignored references,
# compiled code or distribution files from the submodule.
git clone -q --shared --no-checkout "$ROOT/port-mod" "$project/port-mod"
git -C "$project/port-mod" read-tree HEAD
git -C "$ROOT/port-mod" ls-files -z --cached --others --exclude-standard | \
    rsync -a --from0 --files-from=- "$ROOT/port-mod/" "$project/port-mod/"
cd "$project"
export STS2_RE_ROOT="$project" STS2_LOCAL_CONFIG_FILE="$project/local.properties"
export COMPAT_PACK_ASSET_DIR="$project/android/assets/compat_packs" COMPAT_MATRIX_OUT_ROOT="$project/port-mod/dist/compat-matrix"
export OFFLINE_BOOTSTRAP_ROOT="$project/offline-bootstrap" OFFLINE_BOOTSTRAP_ENABLED=1
export OFFLINE_BOOTSTRAP_OUT_ROOT="$project/offline-bootstrap/dist/offline-bootstrap"
export OFFLINE_BOOTSTRAP_REFERENCE_DIR="$project/android/assets/dotnet_bcl"
export MONO_MEMORY_STATS_FIX=0 GRADLE_TASK=assembleMonoRelease
unset STS2_PAYLOAD_ZIP COMPAT_BUNDLED_RELEASE_TAG COMPAT_BUNDLED_RELEASE_DIR
# Only the verified reference Java bindings and patched managed inputs are
# reused. Reopen the untouched AAR before instrumenting the custom swap path.
STS2_NATIVE_MODE=template tools/android/sync-runtime-from-references.sh
rm -rf android/libs/debug android/libs/release/arm64-v8a
args=(-Psts2_x86_64=true -Pexport_enabled_abis=x86_64 -Pcompress_native_libraries=true)
if [[ $mode == test ]]; then
    # Exercise the launcher's JNI targets as well as the JVM. Never package a
    # template or publish any artifact from this test-only project.
    for ((i=1; i<=$#; i+=2)); do
        j=$((i+1))
        [[ ${!i} == --tests && ${!j:-} == com.godot.game.* ]] || { echo 'Expected --tests com.godot.game.CLASS' >&2; exit 2; }
    done
    tools/android/gradle-with-s2-env.sh :mergeMonoReleaseNativeLibs :testMonoReleaseUnitTest "${args[@]}" "$@"
    python3 - <<'PY'
from pathlib import Path
import runpy
import xml.etree.ElementTree as ET

build = Path('android/build')
verify = runpy.run_path('tools/android/native/verify-libs.py')['verify_elf']
libs = list((build / 'intermediates/merged_native_libs/monoRelease').rglob('*.so'))
if {lib.parent.name for lib in libs} != {'x86_64'}:
    raise SystemExit(f'Expected only x86_64 native inputs: {libs}')
names = {lib.name for lib in libs}
if {'libsts2_steam.so', 'libsteam_api.so', 'libzstd.so'} & names:
    raise SystemExit(f'Unexpected native input: {names}')
for name in ('libworkshop_zstd.so', 'libarchive-jni.so', 'libmonomod_android_libc_shim.so', 'libsts2_frame_trace.so'):
    verify(next(lib for lib in libs if lib.name == name), x86_64=True)
print('x86_64 shell: JNI and archive libraries verified, no native Steam client')
for result in sorted((build / 'test-results/testMonoReleaseUnitTest').glob('TEST-*.xml')):
    suite = ET.parse(result).getroot()
    print(f"{suite.get('name')}: {suite.get('tests')} tests, {suite.get('skipped')} skipped")
PY
    exit 0
fi

aar=libs/release/godot-lib.template_release.aar
cp "$STS2_ANDROID_RUNTIME_REFERENCE_ROOT/$aar" "android/$aar"
python3 tools/android/patch-godot-input-pool.py "android/$aar" --javac "$JAVA_HOME/bin/javac" \
    --android-jar "$ANDROID_HOME/platforms/android-35/android.jar"
python3 tools/android/native/stage-runtime.py "$STS2_NATIVE_ROOT/out" dual --x86-64
export COMPAT_PACK_BUILD_MODE="$mode"
if [[ $mode == release ]]; then
    pin=$(python3 -c 'import json; print(json.load(open("tools/android/bundled-compat-release.json"))["tag"])')
    # Only read the existing verified cache. Any download or staging happens here.
    cache="$ROOT/.agent/cache/compat-releases/$pin"
    if [[ -d $cache ]]; then export COMPAT_BUNDLED_RELEASE_DIR="$cache"; fi
fi
tools/android/build-port-mod.sh
tools/android/stage-bundled-compat-artifacts.sh
tools/android/gradle-with-s2-env.sh cleanPackageMonoRelease assembleMonoRelease "${args[@]}" \
    "-Prelease_keystore_file=$keystore" "-Prelease_keystore_password=$password" "-Prelease_keystore_alias=$alias"
apk=android/build/outputs/apk/mono/release/sts2-re.apk
python3 tools/android/native/verify-libs.py android/libs/release/x86_64 --x86-64 --apk "$apk"
verify=("$JAVA_HOME/bin/java" --class-path "$ANDROID_HOME/build-tools/35.0.0/lib/apksigner.jar" "$ROOT/tools/package/VerifyApkSignatures.java")
dest="$ROOT/dist/sts2-re-importer-x86_64.apk"
if [[ $mode == release ]]; then
    version=$(python3 "$ROOT/tools/package/check_x86_64_release.py" "$arm" "$apk")
    "${verify[@]}" "$arm"
    "${verify[@]}" "$apk" "$arm"
    dest="$ROOT/dist/github/$version/sts2-re-$version-importer-x86_64.apk"
else
    "${verify[@]}" "$apk" "$dest"
fi
mkdir -p "$(dirname "$dest")"
# Publish after every check; do not follow a pre-existing symlink or replace
# an already archived GitHub candidate.
if [[ $mode == release ]]; then
    ln "$apk" "$dest"
else
    mv -fT "$apk" "$dest"
fi
sha256sum "$dest"
