# Run as the app UID, with the app stopped. No account/prefs ever leave the device.
# Only the disposable working copy is removed; originals are moved back on recovery.
set -eu
umask 077
action=$1
profile=$2
run=$3
cache=${4:-repeat}
tx=files/automation/autoplay-active
root=files/instances/$profile
account=$root/default/1
bot=$root/mods/Sts2AutoPlay
arm=files/automation/autoplay-request.json
fail() { echo "autoplay: $*" >&2; exit 1; }
check_path() {
    case "$1" in ''|[.-]*|*[!A-Za-z0-9_.-]*) fail 'invalid identifier';; esac
}
check_path "$profile"
check_path "$run"
for path in files files/automation files/launcher files/instances "$root" "$root/instance.json" \
            "$root/default" "$account" "$root/mods" "$bot" shared_prefs "$tx" "$arm"; do
    [ ! -L "$path" ] || fail "symlink: $path"
done
# These are all the global settings/pointers changed by DebugAutomationActivity.
files='shared_prefs/sts2_extra_settings.xml shared_prefs/sts2_version_manager.xml
files/launcher/selected_instance.json files/launcher/selected_game_version.json
files/launcher/selected_compat_pack.json files/launcher/expected_clean_game_exit.json
files/automation/token.txt'
case "$action" in
inspect)
    [ ! -e "$tx" ] || fail 'unfinished transaction; use recover first'
    [ ! -e "$bot" ] && [ ! -e "$arm" ] || fail 'existing bot or armed request'
    [ -f "$account/settings.save" ] || fail 'initialize the isolated test save first'
    unsafe=$(find "$account" \( -type l -o -name 'current_run*.save*' \) -print)
    [ -z "$unsafe" ] || fail 'existing run or linked save; refusing to play'
    # Old launchers without require_isolated_profile must also refuse online play.
    if grep -Fq "name=\"bionic_steam_profile.$profile\"" shared_prefs/sts2_extra_settings.xml; then
        fail 'disable Steam multiplayer for the test profile'
    fi
    cat "$root/instance.json"
    ;;
begin)
    mkdir -p files/automation
    mkdir "$tx" || fail 'another autoplay transaction is active'
    printf '%s %s\n' "$profile" "$run" > "$tx/owner"
    for file in $files; do
        [ ! -L "$file" ] && [ ! -e "$file.bak" ] || fail "unsafe or unfinished write: $file"
        if [ -e "$file" ]; then
            [ -f "$file" ] || fail "not a regular file: $file"
            cp -p "$file" "$tx/${file##*/}"
        fi
    done
    touch "$tx/ready"
    rm -f files/launcher/expected_clean_game_exit.json
    mv "$account" "$tx/account"
    cp -R "$tx/account" "$account"
    if [ "$cache" = cold ]; then
        [ ! -L files/shader_cache ] || fail 'linked shader cache'
        if [ -e files/shader_cache ]; then
            [ -d files/shader_cache ] || fail 'non-directory shader cache'
            mv files/shader_cache "$tx/shader_cache"
        else
            touch "$tx/no-cache"
        fi
    fi
    mkdir -p "$root/mods" "$tx/mod"
    printf '%s\n' "$run" > "$tx/mod/.autoplay-owner"
    ;;
restore)
    [ -d "$tx" ] || exit 0
    [ "$(cat "$tx/owner")" = "$profile $run" ] || fail 'transaction belongs to another task'
    if [ -f "$tx/ready" ]; then
        rm -f "$arm"
        if [ -d "$bot" ] && [ "$(cat "$bot/.autoplay-owner")" = "$run" ]; then
            mv "$bot" "$tx/used-mod"
        fi
        if [ -d "$tx/account" ]; then
            if [ -e "$account" ]; then mv "$account" "$tx/played"; fi
            mv "$tx/account" "$account"
        fi
        if [ -d "$tx/shader_cache" ] || [ -e "$tx/no-cache" ]; then
            if [ -e files/shader_cache ]; then mv files/shader_cache "$tx/used-cache"; fi
            if [ -d "$tx/shader_cache" ]; then mv "$tx/shader_cache" files/shader_cache; fi
        fi
        for file in $files; do
            original=$tx/${file##*/}
            if [ -f "$original" ]; then
                cp -p "$original" "$tx/restore.tmp"
                mv -f "$tx/restore.tmp" "$file"
            else
                rm -f "$file"
            fi
            rm -f "$file.bak"
        done
    fi
    # Unpublish the journal only when all originals are back. A disconnect
    # during cleanup cannot turn a partially deleted backup into a baseline.
    done_dir=files/automation/autoplay-done-$run
    [ ! -e "$done_dir" ] || fail 'cleanup path in use'
    mv "$tx" "$done_dir"
    rm -rf "$done_dir"
    ;;
*) fail 'unknown operation';;
esac
