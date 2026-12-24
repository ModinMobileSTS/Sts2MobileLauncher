# Run as the app UID, with the app stopped. No account/prefs ever leave the device.
# Only the disposable working copy is removed; originals are moved back on recovery.
set -eu
umask 077
action=$1
profile=$2
run=$3
option=${4:-repeat}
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
# Move originals instead of copying or recreating them. A shader cache can
# itself be a blocker file. Recovery uses the journal, not CLI options.
learning='files/.sts2-gles-cache files/launcher/preload-jit.json files/launcher/preload-jit-coreclr.json
files/launcher/preload-gles.json files/launcher/preload-learned-assets.json'
hide() {
    name=${1##*/}
    [ ! -L "$1" ] || fail "linked cache: $1"
    if [ -e "$1" ]; then mv "$1" "$tx/$name"; else touch "$tx/no-$name"; fi
}
restore_cache() {
    name=${1##*/}
    if [ -e "$tx/$name" ] || [ -f "$tx/no-$name" ]; then
        if [ -e "$1" ] || [ -L "$1" ]; then mv "$1" "$tx/used-$name"; fi
        if [ -e "$tx/$name" ]; then mv "$tx/$name" "$1"; fi
    fi
}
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
    if [ "$option" = cold ] || [ "$option" = isolated ]; then hide files/shader_cache; fi
    if [ "$option" = isolated ]; then
        for file in $learning; do
            hide "$file"
            case "$file" in *.json) hide "$file.tmp";; esac
        done
    fi
    mkdir -p "$root/mods" "$tx/mod"
    printf '%s\n' "$run" > "$tx/mod/.autoplay-owner"
    ;;
stage-compat)
    [ "$(cat "$tx/owner")" = "$profile $run" ] || fail 'transaction belongs to another task'
    pack=sts2-android-compat
    # Use the installed APK, not a mutable dist/ copy or a sibling build artifact.
    (set -C; unzip -p "$option" "assets/compat_packs/$pack.zip" > "$tx/$pack.zip") || fail 'missing full APK family'
    sha256sum "$tx/$pack.zip"
    unzip -p "$tx/$pack.zip" "$pack/compat_manifest.json" || fail 'missing bundled manifest'
    ;;
verify-compat)
    [ "$(cat "$tx/owner")" = "$profile $run" ] || fail 'transaction belongs to another task'
    check_path "$option"
    pack=sts2-android-compat
    for file in files/.godot/mono/publish/arm64/STS2Mobile.dll files/port_compat.pck; do
        [ -s "$file" ] && unzip -p "$tx/$pack.zip" "$pack/variants/$option/${file##*/}" | cmp -s "$file" - \
            || fail "wrong staged ${file##*/} for $option"
    done
    ;;
publish)
    [ "$(cat "$tx/owner")" = "$profile $run" ] || fail 'transaction belongs to another task'
    [ ! -e "$bot" ] || fail 'probe directory already exists'
    # Learning depends on the manifest and DLL times. Remember the first
    # deployment times only for a verified pair, never retain a second MOD.
    a=$(sha256sum "$tx/mod/Sts2AutoPlay.dll"); b=$(sha256sum "$tx/mod/Sts2AutoPlay.json")
    [ "${a%% *}:${b%% *}" = "$option" ] || fail 'test mod transfer mismatch'
    for ext in dll json; do
        stamp=files/automation/autoplay-mod.$ext.stamp
        [ ! -L "$stamp" ] || fail 'linked probe timestamp'
        artifact=$tx/mod/Sts2AutoPlay.$ext
        if [ -f "$stamp" ] && [ "$(cat "$stamp")" = "$option" ]; then
            touch -r "$stamp" "$artifact"
        else
            printf '%s\n' "$option" > "$tx/stamp"
            touch -r "$artifact" "$tx/stamp"
            mv -f "$tx/stamp" "$stamp"
        fi
    done
    mv "$tx/mod" "$bot"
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
        restore_cache files/shader_cache
        for file in $learning; do
            restore_cache "$file"
            case "$file" in *.json) restore_cache "$file.tmp";; esac
        done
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
