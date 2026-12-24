#!/usr/bin/env python3
"""Unattended physical-device gameplay benchmark. Never builds or modifies an APK."""
import argparse
import json
import math
import os
from pathlib import Path
import re
import secrets
import signal
import subprocess
import sys
import time

from autoplay_lib.build import ROOT, build_mod, importer_path
from autoplay_lib.device import Device, DeviceError
from autoplay_lib.launcher import LAUNCH_OPTIONS, Launcher, identifier, recover
from autoplay_lib.runner import CHECKPOINTS, pull, run_batch, write_json


def duration(text):
    value = re.fullmatch(r'([1-9][0-9]*)([smh]?)', text)
    if not value:
        raise argparse.ArgumentTypeError('expected duration such as 30s, 15m, 8h')
    return int(value[1]) * {'': 1, 's': 1, 'm': 60, 'h': 3600}[value[2]]


def mod_ids(text):
    ids = [part.strip() for part in text.split(',')]
    if any(not name or '|' in name for name in ids):
        raise argparse.ArgumentTypeError('expected comma-separated MOD IDs')
    return ids


def setting(text):
    key, sep, value = text.partition('=')
    if not sep or not re.fullmatch(r'[A-Za-z0-9_]+', key) or not value:
        raise argparse.ArgumentTypeError('expected KEY=VALUE')
    try:
        return key, json.loads(value)
    except json.JSONDecodeError:
        return key, value


def scenario_options(path, allowed):
    config = json.loads(Path(path).read_text())
    if not isinstance(config, dict):
        raise ValueError('Scenario must be a JSON object')
    result = []
    for key, value in config.items():
        if key == 'settings' and isinstance(value, dict):
            key, value = 'settings_json', json.dumps(value)
        elif key in ('mods_only', 'mods_enable', 'mods_disable') and isinstance(value, list):
            value = ','.join(value)
        if key not in allowed or type(value) not in (str, int, float):
            raise ValueError(f'Invalid scenario option: {key}')
        result.append(f"--{key.replace('_', '-')}={value}")
    return result


def parse(argv):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('command', nargs='?', choices=['run', 'init', 'pull', 'recover', 'build-mod'], default='run',
                        help='run once by default; init creates a fresh isolated profile; pull is read-only; recover restores an interrupted trial')
    parser.add_argument('-s', '--serial', help='explicit, authorized physical adb serial')
    parser.add_argument('--package', default='com.megacrit.sts2re')
    parser.add_argument('--profile', help='initialized isolated test profile ID; for pull, defaults to last run')
    parser.add_argument('--apk', type=Path, help='existing importer; defaults to configured android.importer.dist')
    parser.add_argument('--out', type=Path, default=ROOT / '.agent/debug/autoplay')
    parser.add_argument('--scenario', type=Path, help='JSON defaults; command-line options take precedence')
    parser.add_argument('--goal', choices=['full', *CHECKPOINTS], default='full',
                        help='finish the run or return to the map after a verified checkpoint')
    parser.add_argument('--floor', type=int, help='total floor to finish for --goal floor (not just enter)')
    parser.add_argument('--shop', choices=['buy', 'leave', 'remove', 'preview-remove'],
                        help='buy a card, leave, remove a card, or preview/cancel and then remove')
    parser.add_argument('--rest', choices=['heal', 'smith'], help='preferred rest site action')
    parser.add_argument('--reward', choices=['first', 'last'], default='first', help='pick first or last visible card')
    parser.add_argument('--runs', type=int)
    parser.add_argument('--duration', type=duration, help='schedule new games for e.g. 8h, finishing the last game')
    parser.add_argument('--character', choices=['ironclad', 'silent', 'regent', 'defect', 'necrobinder', 'random'],
                        default='ironclad')
    parser.add_argument('--seed', default='1', help='1-13 letters/digits, or random')
    parser.add_argument('--cache', choices=['repeat', 'cold', 'isolated'], default='repeat',
                        help='reuse, temporarily clear shaders, or isolate both shader and learning state per trial')
    parser.add_argument('--record', choices=['light', 'standard', 'deep'], default='standard')
    parser.add_argument('--cooldown', type=int, default=60, help='seconds with display off between runs')
    parser.add_argument('--min-battery', type=int, default=15)
    parser.add_argument('--max-battery-temp', type=float, default=42, help='battery temperature in degrees Celsius')
    parser.add_argument('--startup-timeout', type=duration, default=300)
    parser.add_argument('--run-timeout', type=duration, default=2700)
    parser.add_argument('--heartbeat-timeout', type=duration, default=30)
    parser.add_argument('--stall-timeout', type=duration, default=60)
    parser.add_argument('--max-consecutive-failures', type=int, default=3)
    mods = parser.add_argument_group('Installed MODs (the automation MOD is always enabled)')
    mods.add_argument('--mods', choices=['none', 'current', 'all'], default='none')
    for name in ('only', 'enable', 'disable'):
        mods.add_argument('--mods-' + name, type=mod_ids, default=[], metavar='ID,ID')
    settings = parser.add_argument_group('Launcher settings for the trial only')
    for name, options in LAUNCH_OPTIONS.items():
        settings.add_argument('--' + name.replace('_', '-'), choices=options)
    settings.add_argument('--settings-json', default='{}', help='settings.save override JSON or @path.json')
    settings.add_argument('--set', type=setting, action='append', default=[], metavar='KEY=VALUE',
                          help='repeatable launcher override; JSON value or bare string')
    if '--scenario' in argv or any(x.startswith('--scenario=') for x in argv):
        pre = argparse.ArgumentParser(add_help=False)
        pre.add_argument('--scenario', required=True)
        path = pre.parse_known_args(argv)[0].scenario
        allowed = set(vars(parser.parse_args([]))) - {'command', 'serial', 'profile', 'package', 'apk', 'out', 'scenario', 'set'}
        argv = scenario_options(path, allowed) + argv
    args = parser.parse_args(argv)
    if args.command == 'build-mod':
        return args
    if not args.serial or (args.command in ('run', 'recover') and not args.profile):
        parser.error('explicit --serial required; pass --profile for run and recover')
    if args.command == 'init' and args.profile:
        parser.error('init creates a new test profile for the currently selected game; omit --profile')
    if args.profile:
        identifier(args.profile)
    if (args.goal == 'floor') != (args.floor is not None) or (args.floor is not None and not 1 <= args.floor <= 2147483647):
        parser.error('use --goal floor and a positive --floor N together')
    if args.goal == 'card-screens' and args.shop not in (None, 'preview-remove'):
        parser.error('card-screens needs the merchant preview-remove workflow')
    if args.goal == 'first-shop' and args.shop == 'leave':
        parser.error('first-shop requires a completed purchase')
    if args.goal == 'first-upgrade' and args.rest == 'heal':
        parser.error('first-upgrade needs --rest smith')
    args.shop = args.shop or ('preview-remove' if args.goal == 'card-screens' else 'buy')
    args.rest = args.rest or ('smith' if args.goal == 'first-upgrade' else 'heal')
    if args.runs is not None and (args.runs < 1 or args.duration):
        parser.error('use either positive --runs or --duration')
    if not args.duration and not args.runs:
        args.runs = 1
    if args.cooldown < 0 or args.max_consecutive_failures < 1 or not 0 <= args.min_battery <= 100:
        parser.error('invalid cooldown, consecutive failure limit or minimum battery')
    if not math.isfinite(args.max_battery_temp) or not 0 < args.max_battery_temp <= 60:
        parser.error('expected --max-battery-temp in (0,60] degrees Celsius')
    if args.seed != 'random':
        if not re.fullmatch(r'[a-zA-Z0-9]{1,13}', args.seed):
            parser.error('seed must be random or 1-13 alphanumeric characters')
        args.seed = args.seed.upper()
    if args.mods_only and args.mods != 'none':
        parser.error('--mods-only is an allowlist, not an override for current/all')
    raw = args.settings_json
    args.settings = json.loads(Path(raw[1:]).read_text() if raw.startswith('@') else raw)
    if not isinstance(args.settings, dict):
        parser.error('--settings-json must contain an object')
    args.settings.update(args.set)
    if {'mod_settings', 'android_compat_pack_enabled', 'android_performance_recording_enabled'} & args.settings.keys():
        parser.error('use --mods-* and --record, not MOD, compatibility or recording keys in settings')
    if len(json.dumps(args.settings, allow_nan=False)) > 32768:
        parser.error('settings patch too large (32 KiB); give only changed keys')
    del args.settings_json, args.set
    return args


def main(argv):
    args = parse(argv)
    if args.command == 'build-mod':
        print(*build_mod(), sep='\n')
        return 0
    device = Device(args.serial, args.package)
    with device.lock():
        device.connect()
        if args.command == 'recover':
            recover(device, args.profile)
            device.sleep()
            print('Test profile restored')
            return 0
        directory = args.out / (time.strftime('%Y%m%d-%H%M%S-') + secrets.token_hex(3))
        directory.mkdir(parents=True)
        print(f'Output: {directory}', flush=True)
        if args.command == 'pull':
            stats = pull(device, directory, args.profile)
            print(f"Latest performance session: {stats.get('frames', 0)} frames; {stats.get('error', '')}")
            return 0 if stats['complete'] else 1
        args.apk = args.apk or importer_path()
        if not args.apk.is_file():
            raise FileNotFoundError(f'No importer at {args.apk}; no APK will be built')
        installation, identity = device.install(args.apk.resolve())
        print(f'Importer: {installation} ({identity[:12]})', flush=True)
        if args.command == 'init':
            profile = Launcher.create_profile(device, args.startup_timeout)
            write_json(directory / 'profile.json', {'profile': profile})
            print(f'Test profile created: {profile}')
            return 0
        artifacts = build_mod()
        config = {key: str(value) if isinstance(value, Path) else value for key, value in vars(args).items()}
        write_json(directory / 'config.json', dict(config, apk_sha256=identity))
        return 0 if run_batch(device, args, directory, artifacts) else 1


def interrupted(signum, frame):
    raise KeyboardInterrupt


if __name__ == '__main__':
    os.umask(0o077)
    signal.signal(signal.SIGTERM, interrupted)
    try:
        sys.exit(main(sys.argv[1:]))
    except KeyboardInterrupt:
        sys.exit(130)
    except (DeviceError, OSError, ValueError, subprocess.CalledProcessError) as error:
        print(f'autoplay: {error}', file=sys.stderr)
        sys.exit(2)
