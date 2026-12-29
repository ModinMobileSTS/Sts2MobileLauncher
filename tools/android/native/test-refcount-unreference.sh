#!/usr/bin/env bash
# Run against the same ARM64 object files used to link libgodot_android.so.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd -P)
godot=$(cd "${1:?usage: test-refcount-unreference.sh NATIVE_ROOT SERIAL}/godot" && pwd -P)
device=(adb -s "${2:?Specify the authorized ARM64 test device serial}")
source "$here/../../env/load-local-config.sh"
sts2_init_env
cxx="$ANDROID_HOME/ndk/28.1.13356709/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android24-clang++"
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
cd "$godot"
shopt -s globstar
"$cxx" -std=c++17 -O2 -fno-exceptions -ffunction-sections -fdata-sections -static-libstdc++ \
    -DANDROID_ENABLED -DUNIX_ENABLED -DTHREADS_ENABLED -DGLES3_ENABLED -DRD_ENABLED -DVULKAN_ENABLED \
    -I. -Iplatform/android -Ithirdparty/vulkan/include \
    "$here/test-refcount-unreference.cpp" "$here/test-runtime-lifetime.cpp" \
    -o "$tmp/test" -Wl,--gc-sections -Wl,--icf=safe -s \
    bin/obj/platform/android/**/*.os bin/obj/thirdparty/misc/ifaddrs-android.os \
    bin/obj/**/*.android.template_release.arm64.a thirdparty/swappy-frame-pacing/arm64-v8a/libswappy_static.a \
    -lOpenSLES -lEGL -landroid -llog -lz -ldl -lGLESv3 -lcamera2ndk -lmediandk
remote="/data/local/tmp/sts2-refcount-${tmp##*/}"
trap 'rm -rf "$tmp"; "${device[@]}" shell rm -f "$remote"' EXIT
"${device[@]}" push -Z "$tmp/test" "$remote"
"${device[@]}" shell "chmod 700 $remote && timeout 15 $remote"
