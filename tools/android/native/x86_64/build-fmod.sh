#!/usr/bin/env bash
# Use a licensed FMOD Engine 2.03.06 Android SDK; never fetch or modify its binaries.
set -euo pipefail
[[ $# == 3 ]] || { echo 'Usage: build-fmod.sh NATIVE_ROOT FMOD_GDEXTENSION_REPO FMOD_FOR_UNREAL_REPO' >&2; exit 2; }
here=$(cd "$(dirname "$0")" && pwd -P)
recipes=$(dirname "$here")
root=$(cd "$recipes/../../.." && pwd -P)
native=$(realpath -e "$1")
out="$native/out/fmod"
if [[ $native != "$root/.agent/x86_64/native" || -L $native/out || -L $out ]]; then
    echo 'FMOD x86_64 requires an isolated .agent/x86_64/native root and non-symlink output directories' >&2
    exit 1
fi
plugin=$(realpath -e "$2")
headers=$(realpath -e "$3")
plugin_rev=fda1f89a08c0048ed313b333f90b7a7258ce2e61
bindings_rev=$(git -C "$plugin" rev-parse "$plugin_rev:godot-cpp")
headers_rev=716995c9b06c664871de311141af8658661ee9b8
ndk=28.1.13356709

# Explicit one-off inputs take precedence over .env. Never select the ARM plugin directory.
sdk=${STS2_X86_64_FMOD_SDK:-}
manifest=${STS2_X86_64_FMOD_SHA256SUMS:-}
source "$root/tools/env/load-local-config.sh"
sts2_init_env
sdk=$(sts2_resolve_path "${sdk:-${STS2_X86_64_FMOD_SDK:-}}")
manifest=$(sts2_resolve_path "${manifest:-${STS2_X86_64_FMOD_SHA256SUMS:-}}")
sts2_require_dir "$sdk" 'STS2_X86_64_FMOD_SDK (FMOD Engine 2.03.06 Android SDK)'
sts2_require_file "$manifest" 'STS2_X86_64_FMOD_SHA256SUMS (independently reviewed Core and Studio hashes)'
sts2_require_file "$root/android/assets/native-licenses/FMOD-bridge.txt" 'FMOD bridge notices'
tools="$ANDROID_HOME/ndk/$ndk/toolchains/llvm/prebuilt/linux-x86_64/bin"
sts2_require_executable "$tools/clang++" 'NDK r28b clang++'
python3 "$here/verify-fmod.py" --manifest "$manifest" --sdk "$sdk"

work=$(mktemp -d "$native/.fmod.XXXXXXXX")
trap 'rm -rf "$work"' EXIT
build="$work/plugin/demo/addons/fmod/libs/android/x86_64"
api="$work/api/android"
mkdir -p "$build" "$work/plugin/"{src,godot-cpp} "$api/core/inc" "$api/"{core,studio}/lib/x86_64
# The addon root is export-ignored. Extract only the pinned trees, not working copies.
git -C "$plugin" archive "$plugin_rev:src" | tar -xC "$work/plugin/src"
patch -d "$work/plugin" --batch -p1 --fuzz=0 < "$recipes/fmod-audible.patch"
patch -d "$work/plugin" --batch -p1 --fuzz=0 < "$recipes/fmod-io.patch"
cp "$recipes/fmod-audible.h" "$recipes/fmod-io.h" "$work/plugin/src/"
git -C "$plugin/godot-cpp" archive "$bindings_rev" | tar -xC "$work/plugin/godot-cpp"
git -C "$headers" archive "$headers_rev:FMODStudio/Source/FMODStudio/Public/FMOD" | tar -xC "$api/core/inc"
git -C "$plugin" show "$plugin_rev:SConstruct" | sed '/^library = env.SharedLibrary/i env.Append(LINKFLAGS=["-Wl,-z,max-page-size=16384", "-Wl,-z,common-page-size=16384", "-Wl,--no-undefined"])' > "$work/plugin/SConstruct.16k"
# Upstream copies every library in these directories. Supply only the release pair.
cp "$sdk/api/core/lib/x86_64/libfmod.so" "$api/core/lib/x86_64/"
cp "$sdk/api/studio/lib/x86_64/libfmodstudio.so" "$api/studio/lib/x86_64/"
cd "$work/plugin"
scons -f SConstruct.16k -j"${FMOD_JOBS:-6}" platform=android arch=x86_64 target=template_release \
    ndk_version="$ndk" android_api_level=24 fmod_lib_dir=../api/ build_profile="$recipes/fmod-profile.json"
bridge=libGodotFmod.android.template_release.x86_64.so
"$tools/llvm-strip" --strip-unneeded "$build/$bridge"
python3 "$here/verify-fmod.py" --manifest "$manifest" --output "$build"
(cd "$build" && sha256sum libfmod.so libfmodstudio.so "$bridge" > SHA256SUMS)
(cd "$recipes" && sha256sum x86_64/build-fmod.sh x86_64/verify-fmod.py fmod-profile.json \
    fmod-audible.patch fmod-io.patch fmod-audible.h fmod-io.h > "$build/recipe.sha256")

# Publish only a complete set. An existing reference must be identical, never merged.
mkdir -p "$native/out"
if [[ -e $out ]]; then
    diff -qr --no-dereference "$build" "$out"
else
    mv -T "$build" "$out"
fi
printf 'FMOD 2.03.06 Android x86_64: %s\n' "$out"
