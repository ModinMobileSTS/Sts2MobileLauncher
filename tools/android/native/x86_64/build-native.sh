#!/usr/bin/env bash
# Build only in the private x86_64 tree. Never patch the ARM source checkout.
set -euo pipefail
here=$(cd "$(dirname "$0")/.." && pwd -P)
repo=$(cd "$here/../../.." && pwd -P)
source "$repo/tools/env/load-local-config.sh"
sts2_init_env
export LC_ALL=C
root="$repo/.agent/x86_64/native"
ndk="${ANDROID_HOME:?}/ndk/28.1.13356709"
tools="$ndk/toolchains/llvm/prebuilt/linux-x86_64/bin"
component=${1:?usage: build-native.sh dual-godot|mono|spine [spine source root]}
inputs=$(python3 "$here/native_recipes.py" "$component")
read -r -a recipe <<< "$inputs"
patches=()
for input in "${recipe[@]}"; do
    if [[ $input == *.patch ]]; then patches+=("$here/$input"); fi
done
[[ $(realpath -m "$root/out/$component") == "$root/out/$component" ]] || { echo "Expected private native tree: $root" >&2; exit 1; }
mkdir -p "$root/out"
stage=$(mktemp -d "$root/out/.$component.XXXXXXXX")
trap 'rm -rf -- "$stage"' EXIT
source_tree() {
    local src=$root/$1
    if [[ $(realpath "$src") != "$src" || ! -d $src/.git || $(git -C "$src" rev-parse HEAD) != "$2" ]]; then
        echo "Expected a separate checkout of $2 in $src" >&2; exit 1
    fi
    cd "$src"
}

case "$component" in
    dual-godot)
        source_tree godot f62fdbde15035c5576dad93e586201f4d41ef0cb
        bash "$here/apply-series.sh" "${patches[@]}"
        archive="$root/godot-swappy.zip"
        if [[ ! -f $archive ]]; then
            curl -fsSL --proto '=https' --proto-redir '=https' -o "$stage/swappy.zip" \
                https://github.com/godotengine/godot-swappy/releases/download/from-source-2025-01-31/godot-swappy.zip
            mv "$stage/swappy.zip" "$archive"
        fi
        printf '2dd05484de29a3040106658d6f95915778fd71abc3261130eada6090ed1c153d  %s\n' "$archive" | sha256sum -c -
        unzip -qo "$archive" '*/libswappy_static.a' -d thirdparty/swappy-frame-pacing
        scons -j"${GODOT_JOBS:-5}" platform=android target=template_release arch=x86_64 ndk_platform=android-24 \
            module_mono_enabled=yes optimize=speed scu_build=yes scu_limit=6 debug_symbols=no lto=none progress=no \
            swappy=yes ccflags=-fdata-sections 'linkflags=-Wl,--icf=safe -Wl,-z,max-page-size=16384'
        lib=platform/android/java/lib/libs/release/x86_64/libgodot_android.so
        jni=$("$tools/llvm-nm" -D --defined-only -j "$lib" | grep -E '^Java_|^JNI_O|^godot_.*init' | sort | sha256sum)
        [[ ${jni%% *} == bae7015247dd6205650d29f27e006d689b079a5e350e1ca4324617a018444fa2 ]] || {
            echo "Godot template JNI export mismatch: $jni" >&2; exit 1; }
        "$tools/llvm-strip" --strip-unneeded -o "$stage/libgodot_android.so" "$lib"
        ;;
    mono)
        source_tree runtime 3c298d9f00936d651cc47d221762474e25277672
        export SOURCE_DATE_EPOCH=1751932800
        bash "$here/apply-series.sh" "${patches[@]}" -- src/mono src/native eng/native
        build="$root/mono-build"
        # Standalone CMake otherwise emits placeholder 6.0.0 / 42.42.* metadata.
        mkdir -p artifacts/obj
        printf '%s\n' 'static char sccsid[] __attribute__((used)) = "@(#)Version 9.0.7 @Commit: 3c298d9f00936d651cc47d221762474e25277672";' > artifacts/obj/_version.c
        cat > artifacts/obj/runtime_version.h <<'EOF'
#define RuntimeFileMajorVersion 9
#define RuntimeFileMinorVersion 0
#define RuntimeFileBuildVersion 725
#define RuntimeFileRevisionVersion 31616
#define RuntimeProductMajorVersion 9
#define RuntimeProductMinorVersion 0
#define RuntimeProductPatchVersion 7
#define RuntimeProductVersion 9.0.7
EOF
        flags="-fpic -fstack-protector-strong -DANDROID64 -DL_cuserid=9 -D__POSIX_VISIBLE=201002 -DSK_RELEASE -DNDEBUG -UDEBUG"
        flags+=" -ffile-prefix-map=\"$root\"=. -ffile-prefix-map=\"$ndk\"=ndk"
        cmake -G Ninja -S src/mono -B "$build" -DCMAKE_BUILD_TYPE=Release \
            -DCMAKE_INSTALL_PREFIX="$build/install" -DCMAKE_INSTALL_LIBDIR=lib \
            -DGC_SUSPEND=hybrid -DMONO_LIB_NAME=monosgen-2.0 -DMONO_SHARED_LIB_NAME=monosgen-2.0 \
            -DCMAKE_TOOLCHAIN_FILE="$ndk/build/cmake/android.toolchain.cmake" -DANDROID_NDK="$ndk" \
            -DANDROID_STL=none '-DANDROID_CPP_FEATURES=no-rtti no-exceptions' -DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON \
            -DANDROID_PLATFORM=android-24 -DANDROID_ABI=x86_64 -DENABLE_MINIMAL=ssa,logging \
            -DFEATURE_PERFTRACING_PAL_TCP=1 -DFEATURE_PERFTRACING_DISABLE_DEFAULT_LISTEN_PORT=1 \
            -DMONO_COMPONENTS_RID=android-x64 -DCLR_CMAKE_HOST_ARCH=x64 \
            -DCMAKE_C_FLAGS="$flags" -DCMAKE_CXX_FLAGS="$flags" -DCLR_CMAKE_KEEP_NATIVE_SYMBOLS=true
        components=(mono-component-{marshal-ilgen,debugger,hot_reload,diagnostics_tracing})
        cmake --build "$build" -j"${MONO_JOBS:-4}" --target monosgen-shared "${components[@]}"
        # Match the official 9.0.7 android-x64 pack apart from our VM controls.
        exports="$build/mono-exports.txt"
        : > "$exports"
        controls=(mono_sts2_{warm_token,cctor_completed,collect_step,prejit_method,jit_profile}_v1)
        for target in monosgen-2.0 "${components[@]}"; do
            lib=lib$target.so
            "$tools/llvm-strip" --strip-unneeded -o "$stage/$lib" "$build/mono/mini/$lib"
            echo "$lib" >> "$exports"
            "$tools/llvm-nm" -D --defined-only -j "$stage/$lib" | sort > "$build/$target.exports"
            if [[ $target == monosgen-2.0 ]]; then
                for symbol in "${controls[@]}"; do
                    grep -Fxq "$symbol" "$build/$target.exports" || { echo "Missing Mono export: $symbol" >&2; exit 1; }
                done
            fi
            grep -Fxvf <(printf '%s\n' "${controls[@]}") "$build/$target.exports" >> "$exports"
        done
        [[ $(sha256sum "$exports" | cut -d' ' -f1) == bd28b7ced09daba5e18f4a8a8b88af2ce12c81b51ff83c1825ae0bbb099ccdd2 ]] || {
            echo "Export mismatch vs stock Mono x64; inspect $exports" >&2; exit 1; }
        ;;
    spine)
        sources=$(realpath -e "${2:-$repo/.agent/dual}")
        spine=0cc0803ea7003a51a1939b87262c8bedb4986494
        cpp=e83fd0904c13356ed1d4c3d09f8bb9132bdc6b77
        # Use the pinned Git objects only. Keep generated bindings and objects separate.
        mkdir -p "$stage/src/godot-cpp" "$stage/src/spine_godot/spine-cpp" "$root/spine-build"
        git -C "$sources/spine-runtimes" archive "$spine:spine-godot" SConstruct methods.py spine_godot | tar -xC "$stage/src"
        git -C "$sources/spine-runtimes" archive "$spine:spine-cpp/spine-cpp" src include | tar -xC "$stage/src/spine_godot/spine-cpp"
        git -C "$sources/godot-cpp" archive "$cpp" | tar -xC "$stage/src/godot-cpp"
        for change in "${patches[@]}"; do patch -d "$stage/src" --batch -p1 --fuzz=0 < "$change"; done
        cp "$here/spine-skinning.h" "$stage/src/spine_godot/"
        cd "$root/spine-build"
        rsync -ac "$stage/src/" ./
        rm -rf "$stage/src"
        scons -j"${SPINE_JOBS:-5}" platform=android arch=x86_64 target=template_release optimize=speed \
            debug_symbols=no lto=none build_profile="$here/spine-profile.json" compiledb=no
        lib=libspine_godot.android.template_release.x86_64.so
        "$tools/llvm-strip" --strip-unneeded -o "$stage/$lib" "bin/android/$lib"
        "$tools/llvm-nm" -D --defined-only "$stage/$lib" | grep -E ' T spine_godot_library_init$'
        git -C "$sources/spine-runtimes" show "$spine:LICENSE" > "$stage/Spine-Runtimes.txt"
        git -C "$sources/godot-cpp" show "$cpp:LICENSE.md" > "$stage/godot-cpp.txt"
        ;;
esac
(cd "$here" && sha256sum "${recipe[@]}") > "$stage/recipe.sha256"
(cd "$stage" && shopt -s nullglob && sha256sum *.so *.txt > SHA256SUMS)
mkdir -p "$root/out/$component"
mv -f "$stage"/* "$root/out/$component/"
cat "$root/out/$component/SHA256SUMS"
