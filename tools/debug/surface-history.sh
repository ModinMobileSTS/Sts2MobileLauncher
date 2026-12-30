# Run under Android sh. Keep --list discovery and --latency sampling on the
# phone: even one forwarded ADB round trip can outlast the display history.
set -eu
package=$1
mode=$2
shift 2

layers() {
    # The hex view ID and space on Android 17 are part of the latency key.
    # Exclude background layers, parent views, sibling packages and old IDs.
    grep -F "SurfaceView[$package/com.godot.game.GodotApp](BLAST)#" |
        sed -nE 's/^RequestedLayerState\{//; s/^(([[:xdigit:]]+ )?SurfaceView\[[^]]+\]\(BLAST\)#[0-9]+)([ }].*)?$/\1/p' |
        while IFS= read -r name; do
            for old do
                [ "$name" != "$old" ] || continue 2
            done
            echo "$name"
        done
}

if [ "$mode" = list ]; then layers "$@"; exit; fi
end=$(($(date +%s) + $1))
shift
layer=''
while [ "$(date +%s)" -lt "$end" ]; do
    if [ -z "$layer" ]; then
        layer=$(dumpsys SurfaceFlinger --list | layers "$@")
        case "$layer" in
            '')
                if [ "$mode" = light ]; then echo END; fi
                sleep 0.15
                continue ;;
            *'
'*)
                echo 'ambiguous GodotApp BLAST layers' >&2
                if [ "$mode" = light ]; then echo END; fi
                exit 1 ;;
        esac
        echo "$layer"
    fi
    if [ "$mode" = benchmark ]; then
        busy=$(cat /sys/class/kgsl/kgsl-3d0/gpubusy 2>/dev/null || echo '0 0')
        echo BEGIN $(cat /proc/uptime) $busy
    fi
    dumpsys SurfaceFlinger --latency "$layer"
    if [ "$mode" = light ]; then echo END; fi
    sleep 0.2
done
[ -n "$layer" ] || { echo 'No game SurfaceView' >&2; exit 1; }
