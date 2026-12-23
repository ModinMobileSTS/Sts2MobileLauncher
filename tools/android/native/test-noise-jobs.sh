#!/usr/bin/env bash
# Build a Linux x86-64 Godot template with noise-jobs.patch and sts2_trace.h,
# target=template_release threads=yes ccflags=-DSTS2_NOISE_JOBS_HOST.
# The production guard remains Android-only without this explicit test flag.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd -P)
host=${1:?usage: test-noise-jobs.sh PATCHED_GODOT_HOST}
[[ -x $host ]] || { echo "Not executable: $host" >&2; exit 2; }
case "$(file -b "$host")" in
  *x86-64*|*x86_64*) ;;
  *) echo "Expected a runnable host Godot binary, not an Android/ARM64 artifact: $host" >&2; exit 2 ;;
esac
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
cp "$here/test-noise-jobs.gd" "$tmp/test-noise-jobs.gd"
mkdir "$tmp/.godot"
printf 'list=[]\n' > "$tmp/.godot/global_script_class_cache.cfg"
cat > "$tmp/project.godot" <<'EOF'
; Minimal source-built host project for NoiseTexture2D's native async path.
config_version=5

[application]
config/name="STS2 Noise Jobs Host"

[display]
window/size/viewport_width=64
window/size/viewport_height=64

[rendering]
renderer/rendering_method="gl_compatibility"
renderer/rendering_method.mobile="gl_compatibility"
EOF
# Exercise multiple physics callbacks per rendered frame.
"$host" --headless --max-fps 20 --path "$tmp" --script res://test-noise-jobs.gd
