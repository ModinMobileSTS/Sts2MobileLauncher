#!/usr/bin/env bash
# Linux, Godot 4.5.1 .NET, an already built local matrix and the original DLLs.
# No Steam client, account, external connections or commercial game assets.
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd -P)"
source "$ROOT/tools/env/load-local-config.sh"
sts2_init_env
: "${GODOT_BIN:?Set GODOT_BIN to the Godot 4.5.1 .NET executable}"
project="$ROOT/tools/android/tests/BionicSteam.Tests"
cpp="$ROOT/android/src/main/cpp"
variants="$ROOT/port-mod/dist/compat-matrix/${COMPAT_MATRIX_PACK_ID:-sts2-android-compat-bionic}/variants"
temp=$(mktemp -d)
trap 'rm -rf "$temp"' EXIT
cc -std=gnu17 -fPIC -shared -I"$cpp" "$cpp/bionic_steam_api.c" "$project/pipe.c" -o "$temp/libsts2_steam.so"
export DOTNET_ROOT="$(dirname "$(realpath "$DOTNET_BIN")")"
"$DOTNET_BIN" build "$project/BionicSteam.Tests.csproj" -v:q \
  "-p:CompatReferenceDir=$STS2_ORIGINAL_V1150_REFERENCE_DIR" "-p:HarmonyReferenceDir=$ROOT/android/assets/dotnet_bcl"
run() {
  local ref="$1" target="$2" mode="$3"
  LD_LIBRARY_PATH="$temp${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}" LD_PRELOAD=libgcc_s.so.1 \
    "$GODOT_BIN" --headless --path "$project" --nomods -- "$ref" "$variants/$target/STS2Mobile.dll" "$mode"
}
run "$STS2_ORIGINAL_V1150_REFERENCE_DIR" v0.115.0 transport
if [[ "${1:-}" == --matrix ]]; then
  for target in "$variants"/*; do
    id=${target##*/}
    [[ "$id" != v0.115.0 ]] || continue
    case "$id" in
      v0.103.x) key=103 ;;
      v0.111.1) key=1110 ;;
      *) key=${id#v0.}; key=${key%-beta}; key=${key//./} ;;
    esac
    name=STS2_ORIGINAL_V${key}_REFERENCE_DIR
    run "${!name}" "$id" menu
  done
fi
