#!/usr/bin/env bash
# Copy large Android runtime artifacts from reference projects into this working tree.
# These files are intentionally gitignored because they are generated/copied runtime
# dependencies, not source code or user-provided game payloads.
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd -P)"
# shellcheck disable=SC1091
source "$ROOT/tools/env/load-local-config.sh"
sts2_init_env

ANDROID_SRC="$(sts2_config_path STS2_ANDROID_RUNTIME_REFERENCE_ROOT runtime.android_reference_root "${STS2_ANDROID_RUNTIME_REFERENCE_ROOT:-}")"
ANDROID_DST="$ROOT/android"
CRYPTO_JAR="$(sts2_config_path STS2_CRYPTO_NATIVE_JAR runtime.crypto_native_jar "${STS2_CRYPTO_NATIVE_JAR:-}")"
FMOD_PLUGIN_AAR="$(sts2_config_path STS2_FMOD_PLUGIN_AAR runtime.fmod_plugin_aar "${STS2_FMOD_PLUGIN_AAR:-}")"
fm_default="$(dirname "$FMOD_PLUGIN_AAR")/arm64"
# Preparing the checked playback set opts dual builds in. A partial set
# must fail verification rather than silently selecting another bridge.
if [[ ${STS2_NATIVE_MODE:-template} == dual ]]; then
  if [[ -e "$ROOT/local-inputs/fmod-16k/playback-io/arm64" ]]; then
    fm_default="$ROOT/local-inputs/fmod-16k/playback-io/arm64"
  elif [[ -e "$ROOT/local-inputs/fmod-16k/playback/arm64" ]]; then
    fm_default="$ROOT/local-inputs/fmod-16k/playback/arm64"
  fi
fi
FMOD_ANDROID_LIBS_DIR="$(sts2_config_path STS2_FMOD_ANDROID_LIBS_DIR runtime.fmod_android_libs_dir "$fm_default")"
FMOD_SHIM_SRC="$ROOT/tools/android/fmod-shim/org/fmod/FMOD.java"
LOCAL_JAVAC="${JAVA_HOME:-}/bin/javac"
ANDROID_JAR="${ANDROID_HOME:-}/platforms/android-35/android.jar"
MONO_MEMORY_STATS_FIX="$(sts2_config_value MONO_MEMORY_STATS_FIX runtime.mono_memory_stats_fix 0)"
NATIVE_MODE="${STS2_NATIVE_MODE:-template}"
case "$NATIVE_MODE" in
  template) ;;
  godot|full|coreclr|dual)
    sts2_require_dir "${STS2_NATIVE_ROOT:?set STS2_NATIVE_ROOT to the private native build directory}/out" 'native outputs'
    [[ "$(sts2_config_value GRADLE_TASK android.gradle.task assembleMonoRelease)" == assembleMonoRelease ]] || {
      echo 'Custom native libraries are built for assembleMonoRelease only' >&2; exit 1; }
    [[ "$MONO_MEMORY_STATS_FIX" == 0 ]] || { echo 'Do not mix the template Mono experiment with a native build' >&2; exit 1; }
    ;;
  *) echo 'STS2_NATIVE_MODE must be template, godot, full, coreclr or dual' >&2; exit 1 ;;
esac
export DOTNET_BIN="$(sts2_config_path DOTNET_BIN build.dotnet "${DOTNET_BIN:-}")"
sts2_require_executable "$DOTNET_BIN" dotnet

# Keep the original runtime as the default. Unknown values must not silently
# produce an APK that was expected to contain the experimental repair.
case "$MONO_MEMORY_STATS_FIX" in
  0|1) ;;
  *) echo "MONO_MEMORY_STATS_FIX / runtime.mono_memory_stats_fix must be 0 or 1" >&2; exit 1 ;;
esac

sts2_require_value "$ANDROID_SRC" "runtime.android_reference_root / STS2_ANDROID_RUNTIME_REFERENCE_ROOT"
sts2_require_value "$CRYPTO_JAR" "runtime.crypto_native_jar / STS2_CRYPTO_NATIVE_JAR"
sts2_require_value "$FMOD_PLUGIN_AAR" "runtime.fmod_plugin_aar / STS2_FMOD_PLUGIN_AAR"
sts2_require_value "${JAVA_HOME:-}" "JAVA_HOME"
sts2_require_value "${ANDROID_HOME:-}" "ANDROID_HOME"
sts2_require_dir "$ANDROID_SRC/libs" "reference Android libs directory"
sts2_require_dir "$ANDROID_SRC/assets/dotnet_bcl" "reference dotnet_bcl directory"
sts2_require_file "$ANDROID_SRC/gradle/wrapper/gradle-wrapper.jar" "reference Gradle wrapper jar"
sts2_require_file "$CRYPTO_JAR" "crypto native jar"
sts2_require_file "$FMOD_PLUGIN_AAR" "FMOD plugin AAR"
sts2_require_dir "$FMOD_ANDROID_LIBS_DIR" "FMOD 2.03.06 Android arm64 libraries"
sts2_require_file "$FMOD_SHIM_SRC" "FMOD shim source"
sts2_require_executable "$LOCAL_JAVAC" "javac"
sts2_require_file "$ANDROID_JAR" "Android platform jar"
# Verify the entire 2.03.06 set before replacing any staged runtime files.
python3 "$ROOT/tools/android/native/verify-libs.py" "$FMOD_ANDROID_LIBS_DIR" --allow-upstream-bridge

mkdir -p "$ANDROID_DST/libs" "$ANDROID_DST/assets" "$ANDROID_DST/gradle/wrapper"
rsync -a --delete "$ANDROID_SRC/libs/" "$ANDROID_DST/libs/"
for variant in debug release; do
  for name in libfmod.so libfmodstudio.so libGodotFmod.android.template_release.arm64.so; do
    cp -f "$FMOD_ANDROID_LIBS_DIR/$name" "$ANDROID_DST/libs/$variant/arm64-v8a/$name"
  done
  # Both Godot Android build types use the release bridge and release FMOD.
  # The reference's unused debug bridge requires unbundled libfmodL libraries.
  rm -f "$ANDROID_DST/libs/$variant/arm64-v8a/libGodotFmod.android.template_debug.arm64.so"
done
# Godot 4.5.1 obtains a pooled runnable before rejecting mouse button
# press/release actions.  Patch only the staged AARs so the reference runtime
# remains immutable; the wrapper rejects unsupported actions before allocation.
for variant in debug release; do
  godot_input_aar="$ANDROID_DST/libs/$variant/godot-lib.template_$variant.aar"
  sts2_require_file "$godot_input_aar" "Godot $variant template AAR"
  python3 "$ROOT/tools/android/patch-godot-input-pool.py" \
    "$godot_input_aar" \
    --javac "$LOCAL_JAVAC" \
    --android-jar "$ANDROID_JAR"
done
rm -rf -- "$ANDROID_DST/assets/dotnet_mono"
rsync -a --delete "$ANDROID_SRC/assets/dotnet_bcl/" "$ANDROID_DST/assets/dotnet_bcl/"
cp -f "$ANDROID_SRC/gradle/wrapper/gradle-wrapper.jar" "$ANDROID_DST/gradle/wrapper/gradle-wrapper.jar"
# Only patch staged copies, never the reference libraries. A normal sync with
# MONO_MEMORY_STATS_FIX=0 therefore restores the original runtime.
if [[ "$MONO_MEMORY_STATS_FIX" == 1 ]]; then
  for variant in debug release; do
    python3 "$ROOT/tools/android/patch-mono-memory-stats.py" \
      "$ANDROID_SRC/libs/$variant/arm64-v8a/libmonosgen-2.0.so" \
      "$ANDROID_DST/libs/$variant/arm64-v8a/libmonosgen-2.0.so"
  done
fi
# This Mono already bypasses native access checks. The old MonoMod helper's
# Mono 6 layout write corrupts a Mono 9 assembly pointer; retain only its cache.
# Both staged native variants must match the audited runtime before publishing.
python3 "$ROOT/tools/android/patch-monomod-corlib.py" \
  "$ANDROID_SRC/assets/dotnet_bcl/MonoMod.Utils.dll" \
  "$ANDROID_DST/assets/dotnet_bcl/MonoMod.Utils.dll" \
  --mono "$ANDROID_DST/libs/debug/arm64-v8a/libmonosgen-2.0.so" \
  --mono "$ANDROID_DST/libs/release/arm64-v8a/libmonosgen-2.0.so"
# Forward desktop Harmony TypeRefs before the dual runtime computes either BCL identity.
"$DOTNET_BIN" run --project "$ROOT/tools/android/native/HarmonyForwarders" -c Release -- \
  "$ANDROID_SRC/assets/dotnet_bcl" "$ANDROID_DST/assets/dotnet_bcl"
cp -f "$CRYPTO_JAR" "$ANDROID_DST/libs/debug/libSystem.Security.Cryptography.Native.Android.jar"
cp -f "$CRYPTO_JAR" "$ANDROID_DST/libs/release/libSystem.Security.Cryptography.Native.Android.jar"
# Use the release FMOD Android plugin even for monoDebug APKs. The plugin
# BuildConfig.DEBUG branch tries to load libfmodL/libfmodstudioL debug
# libraries, while the packaged Godot/FMOD runtime uses libfmod/libfmodstudio.
cp -f "$FMOD_PLUGIN_AAR" "$ANDROID_DST/libs/debug/fmod-release.aar"
rm -f "$ANDROID_DST/libs/debug/fmod-debug.aar"

patch_fmod_aar() {
  local aar="$1"
  local work
  work="$(mktemp -d)"
  trap 'rm -rf "$work"' RETURN
  mkdir -p "$work/classes"
  "$LOCAL_JAVAC" -source 17 -target 17 -cp "$ANDROID_JAR" -d "$work/classes" "$FMOD_SHIM_SRC"
  python3 - "$aar" "$work/classes" <<'PYEOF'
import io
import os
import sys
import tempfile
import zipfile

aar_path = sys.argv[1]
classes_root = sys.argv[2]
replacement_names = {}
for root, _, files in os.walk(classes_root):
    for name in files:
        if not name.endswith('.class'):
            continue
        path = os.path.join(root, name)
        relative = os.path.relpath(path, classes_root).replace(os.sep, '/')
        if relative.startswith('org/fmod/FMOD'):
            with open(path, 'rb') as fh:
                replacement_names[relative] = fh.read()

if not replacement_names:
    raise SystemExit('FMOD shim compilation produced no org/fmod/FMOD class files')

fd, tmp_path = tempfile.mkstemp(prefix=os.path.basename(aar_path), suffix='.tmp', dir=os.path.dirname(aar_path) or '.')
os.close(fd)
try:
    with zipfile.ZipFile(aar_path, 'r') as src, zipfile.ZipFile(tmp_path, 'w') as dst:
        found_fmod_jar = False
        for item in src.infolist():
            data = src.read(item.filename)
            if item.filename == 'libs/fmod.jar':
                found_fmod_jar = True
                jar_in = io.BytesIO(data)
                jar_out = io.BytesIO()
                replaced_names = set()
                with zipfile.ZipFile(jar_in, 'r') as jsrc, zipfile.ZipFile(jar_out, 'w') as jdst:
                    for jitem in jsrc.infolist():
                        jdata = replacement_names.get(jitem.filename, jsrc.read(jitem.filename))
                        if jitem.filename in replacement_names:
                            replaced_names.add(jitem.filename)
                        jdst.writestr(jitem, jdata)
                    for name, replacement in replacement_names.items():
                        if name not in replaced_names:
                            jdst.writestr(name, replacement)
                data = jar_out.getvalue()
            dst.writestr(item, data)

    if not found_fmod_jar:
        raise SystemExit(f'FMOD plugin AAR has no libs/fmod.jar: {aar_path}')

    with zipfile.ZipFile(tmp_path, 'r') as patched_aar:
        with zipfile.ZipFile(io.BytesIO(patched_aar.read('libs/fmod.jar')), 'r') as patched_jar:
            for name, replacement in replacement_names.items():
                try:
                    actual = patched_jar.read(name)
                except KeyError as error:
                    raise SystemExit(f'Patched FMOD jar is missing {name}: {aar_path}') from error
                if actual != replacement:
                    raise SystemExit(f'Patched FMOD class verification failed for {name}: {aar_path}')

    os.replace(tmp_path, aar_path)
finally:
    if os.path.exists(tmp_path):
        os.unlink(tmp_path)
PYEOF
  rm -rf "$work"
  trap - RETURN
}

patch_fmod_aar "$ANDROID_DST/libs/debug/fmod-release.aar"
patch_fmod_aar "$ANDROID_DST/libs/release/fmod-release.aar"
printf 'Staged FMOD 2.03.06 Android runtime from %s\n' "$FMOD_ANDROID_LIBS_DIR"

# First validate the unchanged reference pair and patch the staged Java/BCL assets.
# The local release engine and its exact GLThread handoff must be staged together.
if [[ "$NATIVE_MODE" == template ]]; then
  python3 "$ROOT/tools/android/native/stage-runtime.py" template
else
  python3 "$ROOT/tools/android/native/stage-runtime.py" "$STS2_NATIVE_ROOT/out" "$NATIVE_MODE"
fi

printf 'Synced runtime artifacts from %s to %s\n' "$ANDROID_SRC" "$ANDROID_DST"
