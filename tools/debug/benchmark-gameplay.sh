#!/usr/bin/env bash
# Run only against a disposable, already selected and initialized test profile.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/../.." && pwd -P)"
source "$ROOT/tools/env/load-local-config.sh"
sts2_load_dotenv
pkg=com.megacrit.sts2re.perf
profile=${1:?usage: benchmark-gameplay.sh PROFILE_ID [capture_seconds] [ironclad|silent] [cold|repeat]}
seconds=${2:-110}
actor=${3:-}
cache=${4:-cold}
[[ $# -le 4 && $actor =~ ^(ironclad|silent)?$ && $cache =~ ^(cold|repeat)$ ]] || exit 2
native=${STS2_TRACE_FRAMES:-0}
args=()
case "$native" in
    0) ;;
    1) : "${TRACE_PROCESSOR_SHELL:?set TRACE_PROCESSOR_SHELL for per-frame analysis}"; args+=(--native) ;;
    *) echo 'STS2_TRACE_FRAMES must be 0 or 1' >&2; exit 2 ;;
esac
[[ $profile =~ ^[a-zA-Z0-9_-][a-zA-Z0-9_.-]*$ && $seconds =~ ^[1-9][0-9]{1,2}$ ]] || exit 2
id="gameplay-$(date '+%Y%m%d-%H%M%S')-$$"
out="$ROOT/.agent/debug/runs/$id"
mkdir -p "$out"
dir="files/instances/$profile"
probe="$ROOT/tools/debug/GameplayProbe"
serial=${ANDROID_SERIAL:-$(adb get-serialno)}
phone() { adb -s "$serial" "$@"; }
private() { phone exec-out run-as "$pkg" "$@"; }
debug() { "$ROOT/tools/debug/sts2-adb-debug.sh" --serial "$serial" --package "$pkg" "$@"; }
private cat files/launcher/selected_instance.json | jq -e --arg profile "$profile" '
  .profile_id == $profile and .payload_version == "v0.115.0" and .compat_target_id == "v0.115.0" and
  .mods_mode == "isolated" and .save_mode == "isolated" and
  .selected_account_root == (.data_dir + "/instances/" + $profile + "/default/1")' >/dev/null || {
    echo 'Select the indicated isolated v0.115.0 test profile first.' >&2; exit 1; }
phone shell "run-as $pkg sh -c 'test ! -e $dir/default/1/modded && test ! -e files/automation/gameplay-probe.once'" || {
    echo 'Refusing to reuse a modded save or an armed probe. Use an empty test profile.' >&2; exit 1; }
if [[ -n $actor ]]; then
    [[ $native == 0 ]] || { echo 'Cold routes use presentation timestamps, not per-frame instrumentation.' >&2; exit 2; }
    if [[ $cache == cold ]]; then
        phone shell "run-as $pkg sh -c 'test ! -e files/shader_cache || { test -d files/shader_cache && test -z \"\$(ls -A files/shader_cache)\"; }'" || {
            echo 'Stop the disposable app and move its shader_cache aside first. No cache was deleted.' >&2; exit 1; }
    fi
fi
"$DOTNET_BIN" build "$probe/GameplayProbe.csproj" -c Release -v:q \
    -p:STS2_ORIGINAL_V1150_REFERENCE_DIR="$(sts2_compat_reference_dir_for_flavor original-v0.115.0)"
phone shell "am force-stop $pkg"
debug token
tar -C "$probe/bin/Release/net9.0" -cf - GameplayProbe.json GameplayProbe.dll | \
    phone shell -T "run-as $pkg mkdir -p $dir/mods/GameplayProbe && run-as $pkg tar -C $dir/mods/GameplayProbe -xf -"
trap 'phone shell "run-as $pkg rm -f files/automation/gameplay-probe.once"' EXIT
{ echo "$profile"; if [[ -n $actor ]]; then echo "$actor"; fi; if [[ $native == 1 ]]; then echo frames; fi; } | \
    phone shell -T "run-as $pkg sh -c 'cat > files/automation/gameplay-probe.once'"
launch() {
    debug --run-id "$id" run --profile "$profile" --launch --mods-only GameplayProbe --renderer opengl_es3 \
        --performance-overlay-mode off --log-level info --settings-json \
        "'{\"fps_limit\":120,\"vsync\":\"off\",\"skip_intro_logo\":true,\"mobile_selection_confirmation\":false,\"preload_enabled\":true,\"preload_combat_code_enabled\":true}'" > "$out/launch.log"
}
if [[ -z $actor ]]; then launch; fi
trace="/data/misc/perfetto-traces/$id.pftrace"
battery() { phone shell 'dumpsys battery' | grep -E 'powered:|Charge counter:|status:|level:|temperature:' || true; }
battery > "$out/game.power"
{
    if [[ -n $actor ]]; then
        sed 's/proc_stats_poll_ms: 1000/proc_stats_poll_ms: 250/' "$ROOT/tools/debug/gameplay.pbtxt"
    else
        cat "$ROOT/tools/debug/gameplay.pbtxt"
    fi
    if [[ $native == 1 ]]; then
        echo 'buffers { size_kb: 16384 fill_policy: RING_BUFFER }'
        echo "data_sources { config { name: \"linux.ftrace\" target_buffer: 2 ftrace_config { atrace_apps: \"$pkg\" atrace_categories: \"gfx\" atrace_categories: \"view\" } } }"
    fi
    echo "duration_ms: ${seconds}000"
} | \
    phone shell -T "perfetto --txt -c - -o $trace" > "$out/perfetto.log" 2>&1 &
tracing=$!
if [[ -n $actor ]]; then
    phone shell cat /proc/uptime > "$out/game.start"
    launch
fi
# Sample on the device: a forwarded ADB round trip can exceed the 128-frame
# history. Exact BLAST layer identity prevents counting launcher/compositor frames.
phone shell -T "sh -s $pkg $seconds" > "$out/game.surf" <<'DEVICE'
set -e
layer=$(dumpsys SurfaceFlinger --list | grep -F "SurfaceView[$1/com.godot.game.GodotApp](BLAST)#" | sed -n 's/^RequestedLayerState{\(.*(BLAST)#[0-9]*\) .*/\1/; /^.*(BLAST)#[0-9]*$/p' | head -1)
[ -n "$layer" ] || { echo 'No game SurfaceView' >&2; exit 1; }
echo "$layer"
end=$(($(date +%s) + $2))
while [ "$(date +%s)" -lt "$end" ]; do
    busy=$(cat /sys/class/kgsl/kgsl-3d0/gpubusy 2>/dev/null || echo '0 0')
    echo BEGIN $(cat /proc/uptime) $busy
    dumpsys SurfaceFlinger --latency "$layer"
    sleep 0.27
done
DEVICE
wait "$tracing"
battery >> "$out/game.power"
phone pull "$trace" "$out/game.pftrace"
phone shell rm "$trace"
private cat "$dir/logs/godot.log" > "$out/game.godot"
private cat files/logs/sts2.log > "$out/game.log"
private cat files/automation/submits.txt > "$out/game.submit"
if [[ -n $actor ]]; then
    phone shell "run-as $pkg sh -c 'cd files/shader_cache && find . -type f -name \"*.cache\" -exec stat -c \"%y %s %n\" {} + '" > "$out/game.cache"
fi
if [[ $native == 1 ]]; then private cat files/automation/frame-counters.txt > "$out/game.counters"; fi
echo "Capture: $out"
python3 "$ROOT/tools/debug/game-frame-stats.py" "$out/game" "${args[@]}" | tee "$out/stats.json"
