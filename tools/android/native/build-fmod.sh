#!/usr/bin/env bash
# Build only the Godot bridge; no FMOD runtime, headers or binaries are vendored.
set -euo pipefail
[[ $# == 2 ]] || { echo 'Usage: build-fmod.sh FMOD_GDEXTENSION_REPO FMOD_FOR_UNREAL_REPO' >&2; exit 2; }
here=$(cd "$(dirname "$0")" && pwd -P)
root=$(cd "$here/../../.." && pwd -P)
source "$root/tools/env/load-local-config.sh"
sts2_init_env
plugin=$(realpath -e "$1")
headers=$(realpath -e "$2")
plugin_rev=fda1f89a08c0048ed313b333f90b7a7258ce2e61
bindings_rev=$(git -C "$plugin" rev-parse "$plugin_rev:godot-cpp")
headers_rev=716995c9b06c664871de311141af8658661ee9b8
ndk=28.1.13356709
sts2_require_executable "$ANDROID_HOME/ndk/$ndk/toolchains/llvm/prebuilt/linux-x86_64/bin/clang++" 'NDK r28b clang++'
aar=$(sts2_config_path STS2_FMOD_PLUGIN_AAR runtime.fmod_plugin_aar)
libs=$(sts2_config_path STS2_FMOD_ANDROID_LIBS_DIR runtime.fmod_android_libs_dir "$(dirname "$aar")/arm64")
python3 "$here/verify-libs.py" "$libs" --allow-upstream-bridge

base="$root/local-inputs/fmod-16k/playback-io"
mkdir -p "$base"
work=$(mktemp -d "$base/.build.XXXXXXXX")
trap 'rm -rf "$work"' EXIT
mkdir -p "$work/plugin/"{src,godot-cpp,demo/addons/fmod/libs/android/arm64} \
    "$work/api/android/core/inc" "$work/api/android/"{core,studio}/lib/arm64-v8a
# Read pinned Git objects, never the developer's working copies. The addon root has export-ignore.
git -C "$plugin" archive "$plugin_rev:src" | tar -xC "$work/plugin/src"
patch -d "$work/plugin" --batch -p1 --fuzz=0 < "$here/fmod-audible.patch"
patch -d "$work/plugin" --batch -p1 --fuzz=0 < "$here/fmod-io.patch"
cp "$here/fmod-audible.h" "$here/fmod-io.h" "$work/plugin/src/"
git -C "$plugin/godot-cpp" archive "$bindings_rev" | tar -xC "$work/plugin/godot-cpp"
git -C "$headers" archive "$headers_rev:FMODStudio/Source/FMODStudio/Public/FMOD" | tar -xC "$work/api/android/core/inc"
git -C "$plugin" show "$plugin_rev:SConstruct" | sed '/^library = env.SharedLibrary/i env.Append(LINKFLAGS=["-Wl,-z,max-page-size=16384", "-Wl,-z,common-page-size=16384", "-Wl,--no-undefined"])' > "$work/plugin/SConstruct.16k"
cp "$libs/libfmod.so" "$work/api/android/core/lib/arm64-v8a/"
cp "$libs/libfmodstudio.so" "$work/api/android/studio/lib/arm64-v8a/"
cd "$work/plugin"
scons -f SConstruct.16k -j"${FMOD_JOBS:-6}" platform=android arch=arm64 target=template_release \
    ndk_version="$ndk" android_api_level=24 fmod_lib_dir=../api/ build_profile="$here/fmod-profile.json"
out=demo/addons/fmod/libs/android/arm64
python3 "$here/verify-libs.py" "$out"
# Never overwrite an existing reference directory. Reuse only an identical pinned build.
if [[ -e $base/arm64 ]]; then
    python3 "$here/verify-libs.py" "$base/arm64"
    cmp "$out/libGodotFmod.android.template_release.arm64.so" "$base/arm64/libGodotFmod.android.template_release.arm64.so"
else
    mv -T "$out" "$base/arm64"
fi
printf 'Select the rebuilt bridge: STS2_FMOD_ANDROID_LIBS_DIR=%s/arm64\n' "$base"
