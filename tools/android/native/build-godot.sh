#!/usr/bin/env bash
# Linux x86-64 host, private source checkout outside the launcher repository.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd -P)
root=$(cd "${1:?usage: build-godot.sh NATIVE_ROOT}" && pwd -P)
source "$here/../../env/load-local-config.sh"
sts2_init_env
tools="$ANDROID_HOME/ndk/28.1.13356709/toolchains/llvm/prebuilt/linux-x86_64/bin"
[[ -x $tools/llvm-nm && -x $tools/llvm-strip ]] || { echo 'Install NDK 28.1.13356709' >&2; exit 1; }
cd "$root/godot"
[[ $(git rev-parse HEAD) == f62fdbde15035c5576dad93e586201f4d41ef0cb ]] || {
    echo 'Expected Godot 4.5.1-stable' >&2; exit 1; }
patches=(godot.patch canvas.patch frame-stages.patch uid.patch material-scan.patch noise-jobs.patch particle-batches.patch tree-trace.patch deferred-release.patch
         particle-variants.patch shader-trace.patch shader-learning.patch)
case ${STS2_NATIVE_MODE:-template} in
    dual|coreclr)
        patches+=(coreclr.patch)
        output="$root/out/dual-godot"
        ;;
    template|godot|full) output="$root/out/godot" ;;
    *) echo 'STS2_NATIVE_MODE must be template, godot, full, coreclr or dual' >&2; exit 1 ;;
esac
patches+=(text-fallback.patch mod-pack-scope.patch canvas-primitive.patch material-remap.patch power-saving.patch
          spine-atlas.patch spine-mesh.patch spine-stream-cache.patch card-direct.patch alpha-geometry.patch
          particle-draw.patch canvas-static.patch canvas-replay.patch clear-transition.patch astc-bounds.patch canvas-coverage.patch
          frame-work.patch canvas-idle.patch selection-clip.patch dock-mask.patch particle-lifetime.patch
          particle-alpha.patch reduced-coverage.patch card-ripple.patch group-clear.patch)
patches+=(powervr-cache.patch vulkan-descriptors.patch)
patches+=(stock-layers.patch spine-contour.patch particle-contour.patch fx-buffer.patch
          opaque-tiles.patch direct-window.patch adaptive-mips.patch)
patches+=(opensl-idle.patch occlusion-budget.patch shader-variants-cpu.patch pck-read-batch.patch mp3-batch.patch
          canvas-dispatch.patch tween-tail.patch gles-multitex-batch.patch power-shader-warmup.patch line-reuse.patch
          cpu-particle-display.patch richtext-idle.patch spine-slot-state.patch gles-multitex-runs.patch canvas-z-buckets.patch)
patches+=(refcount-unreference.patch pck-directory.patch startup-timing.patch)
patches+=(setup2-failure.patch pck-open.patch managed-binding.patch window-lifecycle.patch joy-lifecycle.patch)
bash "$here/apply-series.sh" "${patches[@]/#/$here/}"
archive="$root/godot-swappy.zip"
if [[ ! -f $archive ]]; then
    curl -fL --proto '=https' --proto-redir '=https' -o "$archive.part" \
        https://github.com/godotengine/godot-swappy/releases/download/from-source-2025-01-31/godot-swappy.zip
    mv "$archive.part" "$archive"
fi
printf '2dd05484de29a3040106658d6f95915778fd71abc3261130eada6090ed1c153d  %s\n' "$archive" | sha256sum -c -
unzip -qo "$archive" '*/libswappy_static.a' -d thirdparty/swappy-frame-pacing
scons -j"${GODOT_JOBS:-6}" platform=android target=template_release arch=arm64 ndk_platform=android-24 \
    module_mono_enabled=yes optimize=speed scu_build=yes scu_limit=6 debug_symbols=no lto=none progress=no \
    swappy=yes 'ccflags=-mtune=cortex-a76 -fdata-sections' 'linkflags=-Wl,--icf=safe'
mkdir -p "$output"
lib=platform/android/java/lib/libs/release/arm64-v8a/libgodot_android.so
# Keep all exported JNI names; the paired GLThread hook uses RegisterNatives.
jni=$("$tools/llvm-nm" -D --defined-only -j "$lib" | grep -E '^Java_|^JNI_O|^godot_.*init' | LC_ALL=C sort | sha256sum)
[[ ${jni%% *} == bae7015247dd6205650d29f27e006d689b079a5e350e1ca4324617a018444fa2 ]] || {
    echo "Godot template JNI export mismatch: $jni" >&2; exit 1; }
"$tools/llvm-strip" --strip-unneeded -o "$output/libgodot_android.so" "$lib"
(cd "$output" && sha256sum libgodot_android.so > SHA256SUMS)
(cd "$here" && sha256sum "${patches[@]}" apply-series.sh build-godot.sh PatchGodotSwap.java > "$output/recipe.sha256")
cat "$output/SHA256SUMS"
