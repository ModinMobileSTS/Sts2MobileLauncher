#!/usr/bin/env bash
# Build only the Android Mono VM and its matching dynamic components, not the SDK/BCL.
set -euo pipefail
export LC_ALL=C SOURCE_DATE_EPOCH=1751932800

fail() { echo "build-mono: $*" >&2; exit 1; }
[[ $# == 1 && $1 == /* ]] || fail "usage: bash build-mono.sh /absolute/native-root"
root=$(realpath -e "$1")
here=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)
src=$root/runtime
build=$root/mono-build
out=$root/out/mono
bcl=$here/../../../android/assets/dotnet_bcl
pin=3c298d9f00936d651cc47d221762474e25277672
ndk=${ANDROID_HOME:?set ANDROID_HOME}/ndk/28.1.13356709
tools=$ndk/toolchains/llvm/prebuilt/linux-x86_64/bin
[[ -x $tools/llvm-strip && -x $tools/llvm-nm ]] || fail "install Linux Android NDK 28.1.13356709"
[[ -d $src/src/mono && $(git -C "$src" rev-parse HEAD) == "$pin" ]] || fail "expected dotnet/runtime v9.0.7 ($pin) in $src"
for tool in cmake ninja python3; do
    command -v "$tool" >/dev/null || fail "missing $tool"
done
# Never pair this VM with a different CoreLib or the legacy private MonoAssembly writer.
(cd "$bcl" && sha256sum --check --strict <<'EOF'
294891aabf9fb28435b3af2bf371660b3bfad166cfd6ef0095fcaa0369fe48ff  System.Private.CoreLib.dll
0557563916172c0517314d669aaf1d996fb69af1710b2b9c99a481f28235b4f0  MonoMod.Utils.dll
EOF
) || fail "stage the matching 9.0.7 BCL and cache-only MonoMod helper first"

if git -C "$src" apply --check --quiet "$here/mono.patch"; then
    git -C "$src" apply "$here/mono.patch"
elif ! git -C "$src" apply --reverse --check "$here/mono.patch"; then
    fail "runtime must be pristine or already patched with mono.patch"
fi
(
    scratch=$(mktemp -d)
    trap 'rm -rf "$scratch"' EXIT
    cd "$src"
    export GIT_INDEX_FILE="$scratch/index"
    git read-tree HEAD
    git apply --cached "$here/mono.patch"
    git diff --exit-code --stat -- src/mono src/native eng/native
)

# Standalone CMake otherwise writes placeholder 6.0.0 / 42.42.* version metadata.
obj=$src/artifacts/obj
mkdir -p "$obj" "$build" "$root/out"
version_file() {
    local name=$1
    cat > "$build/$name"
    if ! cmp -s "$build/$name" "$obj/$name"; then
        install -m 644 "$build/$name" "$obj/$name"
    fi
}
version_file _version.c <<EOF
static char sccsid[] __attribute__((used)) = "@(#)Version 9.0.7 @Commit: $pin";
EOF
version_file runtime_version.h <<'EOF'
#define RuntimeFileMajorVersion 9
#define RuntimeFileMinorVersion 0
#define RuntimeFileBuildVersion 725
#define RuntimeFileRevisionVersion 31616
#define RuntimeProductMajorVersion 9
#define RuntimeProductMinorVersion 0
#define RuntimeProductPatchVersion 7
#define RuntimeProductVersion 9.0.7
EOF

# Match src/mono/mono.proj Android. Tune scheduling, not the ABI or minimum ISA;
# outlined atomics select LSE on capable CPUs without requiring it at install time.
flags="-fpic -fstack-protector-strong -DANDROID64 -DL_cuserid=9 -D__POSIX_VISIBLE=201002 -DSK_RELEASE -DNDEBUG -UDEBUG"
flags+=" -ffile-prefix-map=\"$root\"=. -ffile-prefix-map=\"$ndk\"=ndk -mtune=cortex-a710 -moutline-atomics"
cmake -G Ninja -S "$src/src/mono" -B "$build" \
    -DCMAKE_BUILD_TYPE=Release -DCMAKE_INSTALL_PREFIX="$build/install" -DCMAKE_INSTALL_LIBDIR=lib \
    -DGC_SUSPEND=hybrid -DMONO_LIB_NAME=monosgen-2.0 -DMONO_SHARED_LIB_NAME=monosgen-2.0 \
    -DCMAKE_TOOLCHAIN_FILE="$ndk/build/cmake/android.toolchain.cmake" -DANDROID_NDK="$ndk" \
    -DANDROID_STL=none '-DANDROID_CPP_FEATURES=no-rtti no-exceptions' \
    -DANDROID_PLATFORM=android-24 -DANDROID_ABI=arm64-v8a -DENABLE_MINIMAL=ssa,logging \
    -DFEATURE_PERFTRACING_PAL_TCP=1 -DFEATURE_PERFTRACING_DISABLE_DEFAULT_LISTEN_PORT=1 \
    -DMONO_COMPONENTS_RID=android-arm64 -DCLR_CMAKE_HOST_ARCH=arm64 \
    -DCMAKE_C_FLAGS="$flags" -DCMAKE_CXX_FLAGS="$flags" -DCLR_CMAKE_KEEP_NATIVE_SYMBOLS=true
components=(mono-component-{marshal-ilgen,debugger,hot_reload,diagnostics_tracing})
cmake --build "$build" -j3 --target monosgen-shared "${components[@]}"

stage=$(mktemp -d "$root/out/.mono.XXXXXXXX")
trap 'rm -rf -- "$stage"' EXIT
# Require the performance controls and passive initialization probe. Everything else
# must still match the complete stock ARM64 ABI, including component names.
exports=$build/mono-exports.txt
: > "$exports"
for target in monosgen-2.0 "${components[@]}"; do
    lib=lib$target.so
    "$tools/llvm-strip" --strip-unneeded -o "$stage/$lib" "$build/mono/mini/$lib"
    echo "$lib" >> "$exports"
    if [[ $target == monosgen-2.0 ]]; then
        "$tools/llvm-nm" -D --defined-only -j "$stage/$lib" | sort > "$build/mono-vm-exports.txt"
        grep -Fxq mono_sts2_warm_token_v1 "$build/mono-vm-exports.txt" || fail 'missing JIT profile control'
        grep -Fxq mono_sts2_cctor_completed_v1 "$build/mono-vm-exports.txt" || fail 'missing JIT initialization probe'
        grep -Fxq mono_sts2_collect_step_v1 "$build/mono-vm-exports.txt" || fail 'missing asset GC control'
        grep -Fxv -e mono_sts2_warm_token_v1 -e mono_sts2_cctor_completed_v1 -e mono_sts2_collect_step_v1 "$build/mono-vm-exports.txt" >> "$exports"
    else
        "$tools/llvm-nm" -D --defined-only -j "$stage/$lib" | sort >> "$exports"
    fi
done
[[ $(sha256sum "$exports" | cut -d' ' -f1) == 6981bf38bb3972dab18fec3dd2a04661ba87461779d3b190033c9de4a7e42984 ]] || fail "export mismatch vs stock Mono; inspect $exports"
(cd "$here" && sha256sum mono.patch build-mono.sh) > "$stage/recipe.sha256"
(cd "$stage" && sha256sum *.so > SHA256SUMS)
mkdir -p "$out"
for file in "$out"/*.so; do
    [[ ! -e $file || -f $stage/${file##*/} ]] || fail "unexpected library in Mono output: $file"
done
mv -f "$stage"/*.so "$stage/recipe.sha256" "$stage/SHA256SUMS" "$out/"
cat "$out/SHA256SUMS"
