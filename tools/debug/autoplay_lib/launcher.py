"""Drive the existing token-authorized DebugAutomationActivity, not screen coordinates."""
import hashlib
import json
from pathlib import Path
import re
import secrets
import shlex
import time

from .build import BOT, sync_compat_for
from .device import Device

TX = 'files/automation/autoplay-active'
ARM = 'files/automation/autoplay-request.json'
RUNS = 'files/automation/runs'
SANDBOX = Path(__file__).with_name('sandbox.sh')
FULL_PACK = 'sts2-android-compat'


class ConfigurationError(ValueError):
    """A new attempt under the same configuration would be unsafe or meaningless."""


def identifier(value: str) -> str:
    if not re.fullmatch(r'[A-Za-z0-9_][A-Za-z0-9_.-]*', value):
        raise ConfigurationError(f'Invalid profile or run ID: {value!r}')
    return value


def isolated(profile: dict, expected: str):
    if (profile.get('id') != expected or profile.get('save_mode') != 'isolated'
            or profile.get('mods_mode') != 'isolated'):
        raise ConfigurationError('A dedicated test profile with both saves AND mods isolated is required')


def validate_status(status: dict, profile: str, package: str):
    selected = status['selected_profile']
    isolated(selected, profile)
    root = status['files_dir'] + '/instances/' + profile
    if (status['package'] != package or status['selected_profile_id'] != profile or selected['dir'] != root
            or status['paths']['selected_account_root'] != root + '/default/1'
            or status['paths']['settings_file'] != root + '/default/1/settings.save'
            or status['paths']['selected_mods_root'] != root + '/mods'):
        raise ConfigurationError('The launcher resolved a different test profile, save or MOD directory')
    if not status['first_run_completed'] or not selected['ready'] or not status['selected_payload']['ready']:
        raise ConfigurationError('Initialize the launcher, payload and test save first')
    pack = status['selected_compat']
    if (not pack['ready'] or pack.get('pack_kind') == 'offline-bootstrap'
            or selected['compat_pack_id'] != pack['pack_id'] or selected['compat_target_id'] != pack['target_id']
            or not status.get('selected_compat_matches', True)):
        raise ConfigurationError('Select a matching, installed full compatibility pack for this profile')


def choose_mods(status: dict, mode: str, only: list[str], enable: list[str], disable: list[str]) -> set[str]:
    entries = status['mods']
    installed = {m['id'].casefold(): m['id'] for m in entries}
    if len(installed) != len(entries) or BOT not in installed.values():
        raise ConfigurationError(f'Duplicate MOD IDs or missing {BOT} manifest')

    def resolve(names):
        for name in names:
            if name.casefold() not in installed or name.casefold() == BOT.casefold():
                raise ConfigurationError(f'Unknown or reserved MOD ID: {name}; installed: {list(installed.values())}')
            yield installed[name.casefold()]

    enabled, disabled = set(resolve(enable)), set(resolve(disable))
    if enabled & disabled:
        raise ConfigurationError(f'Conflicting MOD overrides: {sorted(enabled & disabled)}')
    wanted = set(resolve(only))
    if not only:
        if mode == 'all':
            wanted.update(installed.values())
        elif mode == 'current' and status['settings'].get('mod_settings', {}).get('mods_enabled'):
            wanted.update(m['id'] for m in entries if m['enabled'])
    return (wanted | enabled | {BOT}) - disabled


def sandbox(device: Device, action: str, profile: str, run: str, option='repeat') -> str:
    cmd = shlex.join(['sh', '-s', '--', action, identifier(profile), identifier(run), option])
    return device.private(cmd, data=SANDBOX.read_bytes(), timeout=120)


def bundled_variant(staged: str, target: str) -> dict:
    stamp, _, text = staged.partition('\n')
    digest = stamp.partition(' ')[0]
    manifest = json.loads(text)
    if (not re.fullmatch('[0-9a-f]{64}', digest) or manifest.get('schema') != 2
            or manifest.get('pack_id') != FULL_PACK or manifest.get('pack_kind') == 'offline-bootstrap'
            or not any(t.get('target_id') == target for t in manifest.get('targets', []))):
        raise ConfigurationError(f'APK does not bundle {FULL_PACK}/{target}; refusing replacement')
    return {'target_id': target, 'zip_sha256': digest, 'commit': manifest.get('build_info', {}).get('commit')}


def restore(device: Device, profile: str, run: str):
    device.stop()
    owner = device.private(f'if [ -f {TX}/owner ]; then cat {TX}/owner; fi').split()
    if owner == [profile, run]:
        device.restore_timeout(f'{TX}/screen-timeout')
    sandbox(device, 'restore', profile, run)


def recover(device: Device, profile: str):
    owner = device.private(f'if [ -f {TX}/owner ]; then cat {TX}/owner; fi').split()
    if len(owner) != 2 or owner[0] != profile:
        raise ConfigurationError('No interrupted transaction for this profile; nothing changed')
    restore(device, profile, identifier(owner[1]))


def write_private(device: Device, path: str, data: bytes):
    dest = shlex.quote(path)
    device.private(f'umask 077; cat > {TX}/pending && mv -f {TX}/pending {dest}', data=data)


def read_result(device: Device, path: str) -> dict | None:
    path = shlex.quote(path)
    text = device.private(f'if [ -f {path} ]; then cat {path}; fi')
    if not text:
        return None
    try:
        return json.loads(text)
    except json.JSONDecodeError:
        # Older launcher versions write result.json in place. Never accept a partial document.
        return None


class Launcher:
    def __init__(self, device: Device, profile: str, run: str, timeout: int):
        self.device = device
        self.profile = identifier(profile)
        self.run = identifier(run)
        self.timeout = timeout
        self.started = False
        self.bundle = None

    @classmethod
    def create_profile(cls, device: Device, timeout: int) -> str:
        selected = read_result(device, 'files/launcher/selected_instance.json') or {}
        if not selected.get('profile_id'):
            raise ConfigurationError('First import a game and select it in the launcher')
        source = cls(device, selected['profile_id'], 'init-' + secrets.token_hex(4), timeout)
        # Keep pre-existing automation credentials on the device, unmodified.
        token = 'files/automation/token.txt'
        temporary = False
        try:
            device.wake()
            device.stop()
            temporary = device.private(f'''set -eu; umask 077; mkdir -p files/automation
                test ! -e {TX} && test ! -L {token} || exit 1
                if [ ! -e {token} ]; then set -C; cat > {token}; echo new; fi''',
                                       data=secrets.token_hex(24).encode()).strip() == 'new'
            created = source.command('create_autoplay_profile', '', source_profile_id=source.profile,
                                     disable_update_check='false').get('test_profile')
            if not created:
                raise ConfigurationError('This APK does not support init; create a double-isolated profile manually')
            isolated(created, created['id'])
            return identifier(created['id'])
        finally:
            if temporary:
                device.private('rm -f ' + token)
            device.sleep()

    def begin(self, artifacts: tuple[Path, Path], cache: str):
        d = self.device
        d.stop()
        isolated(json.loads(sandbox(d, 'inspect', self.profile, self.run)), self.profile)
        space = d.private('df -k files | tail -1').split()
        size = d.private(f'du -sk files/instances/{self.profile}/default/1').split()[0]
        if len(space) < 5 or int(space[3]) < int(size) + 512 * 1024:
            raise ConfigurationError('Need free space for a test save copy plus at least 512 MiB')
        self.started = True  # even a disconnect during begin requires journal recovery
        sandbox(d, 'begin', self.profile, self.run, cache)
        write_private(d, 'files/automation/token.txt', secrets.token_hex(24).encode())
        hashes = []
        for artifact in artifacts:
            data = artifact.read_bytes()
            hashes.append(hashlib.sha256(data).hexdigest())
            write_private(d, f'{TX}/mod/{artifact.name}', data)
        sandbox(d, 'publish', self.profile, self.run, ':'.join(hashes))

    def command(self, command: str, request: str, **extras) -> dict:
        run_id = self.run + request
        package = self.device.package
        fields = {'command': command, 'run_id': run_id, 'complete_first_run': 'false', **extras}
        if request != '-select' and command != 'create_autoplay_profile':
            fields['require_isolated_profile'] = self.profile
        # Quote the whole remote command, including JSON and MOD names. Keep the
        # ephemeral token off the host command line and out of captured output.
        # With an existing task rooted at DebugAutomationActivity, NEW_TASK alone
        # just re-foregrounds GameSettingsActivity and never delivers the new request.
        args = ['am', 'start', '-W', '--activity-multiple-task', '-n',
                f'{package}/com.godot.game.DebugAutomationActivity']
        for key, value in fields.items():
            args.extend(('--es', key, str(value)))
        cmd = shlex.join(args) + f' --es token "$(run-as {shlex.quote(package)} cat files/automation/token.txt)"'
        deadline = time.monotonic() + self.timeout
        response = self.device.shell(cmd, timeout=self.timeout)
        if 'Error:' in response or 'Error type' in response or 'Activity not started' in response:
            raise ConfigurationError('The installed APK lacks a working DebugAutomationActivity')
        while time.monotonic() < deadline:
            result = read_result(self.device, f'{RUNS}/{run_id}/result.json')
            if result and result.get('run_id') == run_id and result.get('status') != 'running':
                if result.get('status') != 'succeeded':
                    raise ConfigurationError(f'{command}: {result.get("error", "launcher rejected request")}')
                details = result['details']
                if command != 'create_autoplay_profile':
                    validate_status(details['status'], self.profile, package)
                return details
            time.sleep(0.3)
        raise TimeoutError(f'Timed out waiting for launcher {command}')

    def configure(self, args, directory: Path) -> str:
        # This first request must contain NO settings: runScenario configures
        # before it selects a profile. Never patch the user's previous profile.
        base = self.command('run', '-select', profile_id=self.profile)['status']
        version = base['selected_payload']['version']
        if 'selected_compat_matches' not in base:
            pack = base['selected_compat']
            if version != pack['target_version']:
                dll = base['paths']['selected_game_dir'] + '/data_sts2_windows_x86_64/sts2.dll'
                sha = self.device.private('sha256sum ' + shlex.quote(dll)).split()[0]
                if sha not in pack['target_sts2_dll_sha256s']:
                    raise ConfigurationError('Unverified legacy APK compatibility target')
        wanted = choose_mods(base, args.mods, args.mods_only, args.mods_enable, args.mods_disable)
        if any('|' in name for name in wanted):
            raise ConfigurationError('MOD ID contains a reserved list separator')
        record = args.record != 'light'
        options = {name: getattr(args, name) for name in LAUNCH_OPTIONS if getattr(args, name) is not None}
        if args.settings:
            options['settings_json'] = json.dumps(args.settings, ensure_ascii=False, separators=(',', ':'))
        if sync_compat_for(self.device.serial):
            pack = base['selected_compat']
            apk = self.device.installed_apk()
            if not apk or pack['pack_id'] != FULL_PACK:
                raise ConfigurationError(f'Bundled sync requires an installed APK and a {FULL_PACK} profile')
            target = identifier(pack['target_id'])
            self.bundle = bundled_variant(sandbox(self.device, 'stage-compat', self.profile, self.run, apk), target)
            print(f"  Syncing shared {FULL_PACK}/{target} from APK: {self.bundle['zip_sha256'][:12]}", flush=True)
            # Use the launcher's transactional import, without rewriting the profile binding.
            options.update(compat_path=f'{TX}/{FULL_PACK}.zip', select_imported_compat='false')
        configured = self.command('run', '-configure', open_settings='true', mods_only='|'.join(sorted(wanted)),
                                  performance_recording=str(record).lower(), **options)['status']
        self.device.foreground('GameSettingsActivity')
        actual = {item['id'] for item in configured['mods'] if item['enabled']}
        if actual != wanted or not configured['settings']['mod_settings']['mods_enabled']:
            raise ConfigurationError(f'MOD selection mismatch: {sorted(wanted ^ actual)}')
        if configured['settings'].get('android_compat_pack_enabled') is False:
            raise ConfigurationError('Enable the Android compatibility pack for this profile')
        if 'performance_recording' in configured:
            enabled = configured['performance_recording']
        else:
            # Older importers support recording but not the automation switch.
            enabled = self.device.private('grep -Fq \'name="android_performance_recording_enabled" value="true"\' '
                                          'shared_prefs/sts2_extra_settings.xml && echo yes || echo no').strip() == 'yes'
        if enabled != record:
            raise ConfigurationError(f'Set Settings > System > Performance recording to {record} on this APK')
        effective = {key: configured[key] for key in ('version_name', 'version_code', 'selected_profile',
                                                     'selected_payload', 'selected_compat', 'mods', 'renderer', 'settings')}
        if args.settings:
            saved = json.loads(self.device.private(f'cat files/instances/{self.profile}/default/1/settings.save'))
            mismatch = [key for key, value in args.settings.items() if key not in saved or saved[key] != value]
            if mismatch:
                raise ConfigurationError(f'Launcher did not apply these overrides: {mismatch}')
            effective['settings'].update({key: saved[key] for key in args.settings})
        effective['performance_recording'] = enabled
        if self.bundle:
            installed = read_result(self.device, f'files/compat-packs/{FULL_PACK}/compat_manifest.json') or {}
            pack = configured['selected_compat']
            if (pack['pack_id'] != FULL_PACK or pack['target_id'] != self.bundle['target_id']
                    or installed.get('installed_source', {}).get('zip_sha256') != self.bundle['zip_sha256']):
                raise ConfigurationError('Launcher did not install the requested APK compatibility family')
            effective['bundled_compat'] = self.bundle
        (directory / 'launcher.json').write_text(json.dumps(effective, indent=2, ensure_ascii=False))
        return version

    def launch(self, version: str, seed: str, args) -> dict:
        now = int(self.device.shell('date +%s'))
        arm = dict(run_id=self.run, profile_id=self.profile, package=self.device.package, payload_version=version,
                   character=args.character, seed=seed, goal=args.goal, floor=args.floor or 0,
                   shop=args.shop, rest=args.rest, reward=args.reward, expires_unix=now + self.timeout)
        write_private(self.device, ARM, json.dumps(arm).encode())
        result = self.command('launch', '', launch='true', prepare='true')
        if result.get('started_activity') != 'GodotApp' or not result.get('launch_prepared'):
            raise ConfigurationError('Launcher did not prepare and dispatch GodotApp')
        self.device.foreground('GodotApp', timeout=min(self.timeout, 60))
        if self.bundle:
            sandbox(self.device, 'verify-compat', self.profile, self.run, self.bundle['target_id'])
            print(f"  Verified staged DLL and overlay: {self.bundle['commit'] or self.bundle['zip_sha256'][:12]}", flush=True)
        return result


LAUNCH_OPTIONS = {
    'renderer': ['opengl_es3', 'vulkan'],
    'log_level': ['off', 'info', 'debug', 'very_debug'],
    'performance_overlay_mode': ['off', 'minimal', 'compact', 'full'],
    'display_refresh_rate_mode': ['60hz', 'high', 'system'],
    'preload': ['default', 'off', 'aggressive', 'tree_warmup', 'vfx_full_tree', 'animation_full', 'runtime_only', 'startup_only'],
    'graphics_preset': ['recommended', 'quality', 'compatibility', 'custom'],
    'display_preset': ['original', 'mobile', 'custom'],
    'operation_preset': ['touch', 'original'],
    'aspect_ratio': None,
}
