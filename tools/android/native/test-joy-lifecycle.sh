#!/usr/bin/env bash
# Compile the actual lifecycle helpers and atomic step from the patched engine.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd -P)
godot=$(cd "${1:?usage: test-joy-lifecycle.sh NATIVE_ROOT}/godot" && pwd -P)
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
jni="$godot/platform/android/java_godot_lib_jni.cpp"
stages="$godot/platform/android/sts2_window_lifecycle.h"
# The window lifecycle patch moves the enum out of the JNI translation unit.
[[ -f $stages ]] || stages=$jni
sed -n '/^enum StartupStep {/,/^};/p' "$stages" > "$tmp/joy-lifecycle.inc"
sed -n -e '/^static SafeNumeric<int> step;/p' \
    -e '/^static std::recursive_mutex sts2_input_mutex;/,/^static void sts2_deliver_joy(/{ /^static void sts2_deliver_joy(/!p; }' \
    "$jni" >> "$tmp/joy-lifecycle.inc"
"${CXX:-c++}" -std=c++17 -O2 -pthread -fno-exceptions -I"$tmp" -I"$godot" -I"$godot/platform/android" \
    "$here/test-joy-lifecycle.cpp" -o "$tmp/test"
timeout 5 "$tmp/test"
