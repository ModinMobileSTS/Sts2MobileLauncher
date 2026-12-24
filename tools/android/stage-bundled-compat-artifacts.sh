#!/usr/bin/env bash
# Stage all bundled compatibility artifacts into Android assets.
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd -P)"
# shellcheck disable=SC1091
source "$ROOT/tools/env/load-local-config.sh"
sts2_init_env

ASSET_DIR="$(sts2_config_path COMPAT_PACK_ASSET_DIR compat.asset_dir "$ROOT/android/assets/compat_packs")"
OFFLINE_ROOT="$(sts2_config_path OFFLINE_BOOTSTRAP_ROOT offline_bootstrap.root "$ROOT/offline-bootstrap")"
OFFLINE_ENABLED="$(sts2_config_value OFFLINE_BOOTSTRAP_ENABLED offline_bootstrap.enabled 1)"

mkdir -p "$ASSET_DIR"
rm -f "$ASSET_DIR"/*.zip

COMPAT_PACK_SKIP_ASSET_CLEAN=1 "$ROOT/tools/android/stage-bundled-compat-packs.sh"

if [[ "$OFFLINE_ENABLED" == "1" || "$OFFLINE_ENABLED" == "true" || "$OFFLINE_ENABLED" == "yes" ]]; then
  if [[ ! -x "$OFFLINE_ROOT/tools/build-offline-pack.sh" ]]; then
    echo "Missing offline bootstrap build script: $OFFLINE_ROOT/tools/build-offline-pack.sh" >&2
    exit 1
  fi
  "$OFFLINE_ROOT/tools/build-offline-pack.sh"
  cp -f "$OFFLINE_ROOT"/dist/offline-bootstrap/*.zip "$ASSET_DIR"/
fi

if [[ ${STS2_NATIVE_MODE:-template} == coreclr || ${STS2_NATIVE_MODE:-template} == dual ]]; then
  # Release staging must still verify the original signed family before this gate.
  python3 - "$ASSET_DIR" <<'PY'
import json, pathlib, sys, zipfile
for name in ('sts2-android-compat', 'sts2-android-offline-bootstrap'):
    with zipfile.ZipFile(pathlib.Path(sys.argv[1]) / (name + '.zip')) as pack:
        manifest = json.loads(pack.read(name + '/compat_manifest.json'))
        if not {'mono', 'coreclr'}.issubset(manifest.get('supported_runtimes', [])):
            sys.exit(f'{name} lacks dual-runtime support. Pin a signed dual release or use COMPAT_PACK_BUILD_MODE=matrix locally.')
PY
fi
sha256sum "$ASSET_DIR"/*.zip
