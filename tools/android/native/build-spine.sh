#!/usr/bin/env bash
# Evaluation builds only. Do not redistribute a Spine Runtime without the necessary license.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd -P)
root=$(cd "${1:?usage: build-spine.sh NATIVE_ROOT [android|linux]}" && pwd -P)
platform=${2:-android}
spine=0cc0803ea7003a51a1939b87262c8bedb4986494
cpp=e83fd0904c13356ed1d4c3d09f8bb9132bdc6b77
case "$platform" in
    android)
        source "$here/../../env/load-local-config.sh"
        sts2_init_env
        tools="$ANDROID_HOME/ndk/28.1.13356709/toolchains/llvm/prebuilt/linux-x86_64/bin"
        target=arm64
        out="$root/out/spine" ;;
    linux)
        target=x86_64
        out="$root/out/spine-linux" ;;
    *) echo "expected android or linux" >&2; exit 2 ;;
esac
# Extract pinned objects into a scratch tree. Neither checkout nor the reference
# Android plugin is ever patched in place. Repeated builds reuse SCons objects.
work=$(mktemp -d "$root/.spine-$platform.XXXXXXXX")
trap 'rm -rf "$work"' EXIT
mkdir -p "$work/src/godot-cpp" "$work/src/spine_godot/spine-cpp" "$out" "$root/spine-build-$platform"
git -C "$root/spine-runtimes" archive "$spine:spine-godot" SConstruct methods.py spine_godot spine_godot_extension.gdextension | tar -xC "$work/src"
git -C "$root/spine-runtimes" archive "$spine:spine-cpp/spine-cpp" src include | tar -xC "$work/src/spine_godot/spine-cpp"
git -C "$root/godot-cpp" archive "$cpp" | tar -xC "$work/src/godot-cpp"
patches=(spine-skinning.patch spine-pose.patch spine-empty.patch spine-retain.patch spine-balance.patch spine-cpu.patch
         spine-wrapper-lifetime.patch)
for change in "${patches[@]}"; do
    (cd "$work/src" && patch --batch -p1 --fuzz=0 < "$here/$change")
done
cp "$here/spine-skinning.h" "$work/src/spine_godot/"
cd "$root/spine-build-$platform"
rsync -ac "$work/src/" ./
scons -j"${SPINE_JOBS:-6}" platform="$platform" arch="$target" target=template_release optimize=speed \
    debug_symbols=no lto=none build_profile="$here/spine-profile.json" compiledb=no
lib=libspine_godot.$platform.template_release.$target.so
if [[ $platform == linux ]]; then
    mkdir -p "$out/linux"
    cp spine_godot_extension.gdextension "$out/"
    # The desktop Godot .NET editor selects the editor tag during native pixel tests.
    for kind in editor template_debug template_release; do
        cp "bin/linux/$lib" "$out/linux/libspine_godot.linux.$kind.x86_64.so"
    done
    exit 0
fi
"$tools/llvm-strip" --strip-unneeded -o "$out/$lib" "bin/android/$lib"
"$tools/llvm-nm" -D --defined-only "$out/$lib" | grep -E ' T spine_godot_library_init$'
git -C "$root/spine-runtimes" show "$spine:LICENSE" > "$out/Spine-Runtimes.txt"
git -C "$root/godot-cpp" show "$cpp:LICENSE.md" > "$out/godot-cpp.txt"
(cd "$out" && sha256sum "$lib" Spine-Runtimes.txt godot-cpp.txt > SHA256SUMS)
(cd "$here" && sha256sum build-spine.sh spine-profile.json "${patches[@]}" spine-skinning.h > "$out/recipe.sha256")
