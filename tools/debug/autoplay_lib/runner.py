"""One foreground session per trial. A successful activity dispatch isn't a game result."""
import csv
import json
from pathlib import Path
import secrets
import shlex
import time

from .device import Device, DeviceError
from .launcher import ConfigurationError, Launcher, RUNS, TX, identifier, read_result, restore
from .mod_load import mod_load_report
from .recording import Recording, pull_latest

CHECKPOINTS = {goal: goal.replace('-', '_') for goal in
               ('first-fight', 'first-shop', 'first-upgrade', 'floor', 'card-screens')}
TERMINAL = {'victory', 'defeat', 'unsupported_api', 'failed', 'stalled', *CHECKPOINTS.values()}
LOGS = {'godot.log': 'files/instances/{profile}/logs/godot.log',
        'android-launch.log': 'files/instances/{profile}/logs/android-launch.log',
        'sts2.log': 'files/logs/sts2.log'}


def write_json(path: Path, data):
    pending = path.with_suffix('.tmp')
    pending.write_text(json.dumps(data, indent=2, ensure_ascii=False) + '\n')
    pending.replace(path)


def battery_limit(args, battery: tuple[int, float]):
    level, degrees = battery
    if level < args.min_battery:
        return 'battery_low'
    if degrees >= args.max_battery_temp:
        return 'thermal_limit'
    return None


class Watchdog:
    def __init__(self, run: str, args, start: float):
        self.run, self.args = run, args
        self.start = self.last_beat = self.last_progress = start
        self.heartbeat = self.progress = None
        self.playing = False

    def check(self, state: dict | None, now: float) -> str | None:
        if state:
            if state.get('run_id') != self.run:
                raise ConfigurationError('Foreign task state; not accepting a stale result')
            status = state['status']
            if status in TERMINAL:
                return status
            if status not in ('starting', 'playing'):
                raise ConfigurationError(f'Unknown driver status: {status}')
            if self.heartbeat != state['heartbeat']:
                self.heartbeat, self.last_beat = state['heartbeat'], now
            if self.progress != state['progress'] or (not self.playing and status == 'playing'):
                self.progress, self.last_progress = state['progress'], now
            self.playing |= status == 'playing'
        if now - self.start >= self.args.run_timeout:
            return 'timeout'
        if not self.playing and now - self.start >= self.args.startup_timeout:
            return 'launch_failed'
        if self.playing and (now - self.last_beat >= self.args.heartbeat_timeout or
                             now - self.last_progress >= self.args.stall_timeout):
            return 'stalled'
        return None


def process_id(device: Device) -> str:
    return device.shell(f'pidof {shlex.quote(device.package)} || true').strip()


def monitor(device, args, recorder, result):
    run = result['run_id']
    guard = Watchdog(run, args, time.monotonic())
    next_battery = 0
    while True:
        now = time.monotonic()
        state = read_result(device, f'{RUNS}/{run}/state.json')
        previous = guard.progress
        status = guard.check(state, now)
        if state:
            result['state'] = state
            if previous != guard.progress or status:
                print(f"  {state['status']}: {state.get('phase')} floor={state.get('floor')} "
                      f"turn={state.get('turn')} cards={state.get('cards_played')}", flush=True)
        if status:
            return status
        if process_id(device) != result['pid']:
            return 'crashed'
        recorder.poll()
        if now >= next_battery:
            result['battery'] = battery = device.battery()
            reason = battery_limit(args, battery)
            if reason:
                return reason
            next_battery = now + 15
        time.sleep(2)


def log_stamps(device: Device, profile: str) -> dict[str, str]:
    files = [path.format(profile=identifier(profile)) for path in LOGS.values()]
    # Include inode and nanoseconds: a new log may have the same length as the last.
    command = 'for f in ' + shlex.join(files) + '; do if [ -f "$f" ] && [ ! -L "$f" ]; then '
    lines = device.private(command + 'stat -c "%n %i %s %y" "$f"; fi; done').splitlines()
    return dict(line.split(' ', 1) for line in lines if ' ' in line)


def pull_logs(device, directory, profile, before, pid=''):
    current = log_stamps(device, profile)
    for name, template in LOGS.items():
        path = template.format(profile=profile)
        if current.get(path) != before.get(path) and path in current:
            device.pull(path, directory / name)
    if pid.isdecimal():
        # No global logcat dump: other apps' output is not part of a benchmark.
        text = device.shell(f'logcat -d --pid={pid} -v threadtime -t 3000', timeout=30)
        (directory / 'logcat.txt').write_text(text)


def pull_actions(device, directory, run):
    base = f'{RUNS}/{identifier(run)}'
    paths = device.private(f'for f in actions.jsonl state.json result.json; do '
                           f'if [ -f {base}/$f ]; then echo "$f"; fi; done').splitlines()
    for name in ('actions.jsonl', 'state.json', 'result.json'):
        if name in paths:
            device.pull(f'{base}/{name}', directory / ('dispatch.json' if name == 'result.json' else name))


def pull(device, directory, profile):
    """Read-only quick export. Do not wake, start activities or rotate the recorder."""
    stats = pull_latest(device, directory)
    last = read_result(device, 'files/automation/last_result.json') or {}
    run = last.get('run_id', '')
    if run.startswith('auto-') and last.get('command') == 'launch':
        previous = last.get('details', {}).get('status', {}).get('selected_profile_id')
        # A later manual launch does not update last_result.json. Don't attach
        # a stale bot's actions or log path to an unrelated device recording.
        state = read_result(device, f'{RUNS}/{identifier(run)}/state.json') or {}
        if (state.get('run_id') == run and (not profile or profile == previous)
                and stats.get('session_elapsed_ns') and stats.get('last_system_ns')
                and stats['session_elapsed_ns'] <= state['elapsed_ns'] <= stats['last_system_ns']):
            profile = previous
            pull_actions(device, directory, run)
    if not profile:
        selected = read_result(device, 'files/launcher/selected_instance.json') or {}
        profile = selected.get('profile_id')
    if not profile:
        raise ConfigurationError('Specify --profile to choose the log directory')
    pull_logs(device, directory, identifier(profile), {}, process_id(device))
    return stats


def completed(status: str, goal: str) -> bool:
    return status in ('victory', 'defeat') if goal == 'full' else CHECKPOINTS.get(goal) == status


def checkpoint_met(args, result):
    """Reject a partial marker file, e.g. after an interrupted final pull."""
    if args.goal == 'full':
        return True
    coverage = result['stats'].get('coverage', {})
    events = coverage.get('actions', {})
    if coverage.get('last_action') != result['status'] or not events.get('map_ready'):
        return False
    if args.goal == 'floor':
        return result['state']['floor'] >= args.floor
    if args.goal == 'first-fight':
        return bool(events.get('card_played') and events.get('combat_ended'))
    if args.goal == 'first-shop':
        return bool(events.get('purchase_completed'))
    if args.goal == 'first-upgrade':
        return bool(events.get('smith_completed'))
    visits = [visit['screen'] for visit in coverage['selections']]
    return (visits.count('NCardRewardSelectionScreen') >= 2 and visits.count('NDeckCardSelectScreen') >= 2
            and events.get('removal_cancelled', 0) > 0 and events.get('purchase_completed', 0) > 0)


def finish_capture(device, directory, args, recorder, result, before):
    errors = result['errors']
    if not completed(result['status'], args.goal):
        try:
            device.foreground('GodotApp', timeout=1)
            device.screenshot(directory / 'failure.png')
        except DeviceError as error:
            errors.append(f'No game screenshot: {error}')
    try:
        device.home()
        pull_actions(device, directory, result['run_id'])
    except DeviceError as error:
        errors.append(f'Final state: {error}')
    finally:
        try:
            result['stats'] = recorder.finish()
        finally:
            pull_logs(device, directory, args.profile, before, result.get('pid', ''))
            report = mod_load_report(directory)
            write_json(directory / 'mod-load.json', report)
            result['mod_load'] = report['counts']


def trial(device, args, directory: Path, artifacts) -> dict:
    run = 'auto-' + secrets.token_hex(10)
    seed = secrets.token_hex(5).upper() if args.seed == 'random' else args.seed
    launcher = Launcher(device, args.profile, run, args.startup_timeout)
    result = dict(run_id=run, profile=args.profile, goal=args.goal, seed=seed, character=args.character,
                  record=args.record, status='launch_failed', errors=[], stats={}, ok=False)
    started = time.monotonic()
    directory.mkdir()
    print(f'{directory.name} {run}: {args.character} seed={seed}', flush=True)
    try:
        device.wake()
        launcher.begin(artifacts, args.cache)
        device.keep_awake(f'{TX}/screen-timeout', args.run_timeout + 4 * args.startup_timeout + 120)
        version = launcher.configure(args, directory)
        before = log_stamps(device, args.profile)
        recorder = Recording(device, directory, run, args.record, args.run_timeout + args.startup_timeout)
        try:
            recorder.start()
            dispatch = launcher.launch(version, seed, args)
            result['prepare_ms'] = dispatch.get('prepare_elapsed_ms')
            result['pid'] = process_id(device)
            result['status'] = monitor(device, args, recorder, result) if result['pid'] else 'crashed'
            if result['status'] in ('defeat', 'victory') and args.goal != 'full':
                result['errors'].append(f'Game ended before reaching {args.goal} checkpoint')
        finally:
            finish_capture(device, directory, args, recorder, result, before)
    except KeyboardInterrupt:
        result['status'] = 'interrupted'
        raise
    except ConfigurationError as error:
        result['errors'].append(str(error))
        result['status'] = 'configuration_error'
    except (DeviceError, TimeoutError) as error:
        result['errors'].append(str(error))
        if not launcher.started:
            result['status'] = 'configuration_error'
    finally:
        # Never start another trial with the previous test copy or token still installed.
        try:
            if launcher.started:
                device.reconnect(45)
                restore(device, args.profile, run)
        except DeviceError as error:
            result['errors'].append(f'Restore failed; use recover: {error}')
            result['status'] = 'recovery_required'
        finally:
            try:
                device.sleep()
            except DeviceError as error:
                result['errors'].append(f'Power off display: {error}')
                if result['status'] != 'recovery_required':
                    result['status'] = 'display_error'
            result['elapsed_s'] = round(time.monotonic() - started, 2)
            if completed(result['status'], args.goal) and not result['stats'].get('complete'):
                result['outcome'] = result['status']
                result['status'] = 'recording_incomplete'
            if completed(result['status'], args.goal) and not checkpoint_met(args, result):
                result['errors'].append(f'Missing action evidence for {args.goal}')
                result['status'] = 'checkpoint_incomplete'
            result['ok'] = completed(result['status'], args.goal) and not result['errors']
            write_json(directory / 'result.json', result)
    return result


def summarize(directory, results):
    fields = ('fps', 'p95_ms', 'p99_ms', 'max_ms', 'frames', 'rss_peak_mib', 'battery_temp_peak_c')
    rows = []
    for r in results:
        state = r.get('state', {})
        row = {key: r[key] for key in ('run_id', 'status', 'ok', 'elapsed_s', 'seed')}
        row.update(character=state.get('character', r['character']), floor=state.get('floor'),
                   cards=state.get('cards_played'), error='; '.join(filter(None, [*r['errors'], state.get('error'),
                                                                                 r['stats'].get('error')])))
        coverage = r['stats'].get('coverage', {})
        actions = coverage.get('actions', {})
        selections = [visit['screen'] for visit in coverage.get('selections', [])]
        row.update(goal=r.get('goal'), fights=actions.get('combat_ended', 0), purchases=actions.get('purchase_completed', 0),
                   upgrades=actions.get('smith_completed', 0), reward_selections=selections.count('NCardRewardSelectionScreen'),
                   deck_selections=selections.count('NDeckCardSelectScreen'))
        row.update({key: r['stats'].get(key) for key in fields})
        for status in ('selected', 'observed', 'degraded', 'unobserved'):
            row['mods_' + status] = r.get('mod_load', {}).get(status)
        rows.append(row)
    write_json(directory / 'summary.json', {'completed': sum(r['ok'] for r in results), 'runs': rows})
    if rows:
        with (directory / 'summary.csv').open('w', newline='') as output:
            writer = csv.DictWriter(output, fieldnames=list(rows[0]))
            writer.writeheader()
            writer.writerows(rows)


def run_batch(device, args, directory, artifacts):
    deadline = time.monotonic() + args.duration if args.duration else float('inf')
    results = []
    failures = 0
    while (not args.runs or len(results) < args.runs) and time.monotonic() < deadline:
        if results:
            time.sleep(min(args.cooldown, max(0, deadline - time.monotonic())))
        cold_deadline = min(deadline, time.monotonic() + 900)
        while time.monotonic() < cold_deadline:
            reason = battery_limit(args, device.battery())
            if not reason:
                break
            if reason == 'battery_low':
                raise ConfigurationError('Battery below --min-battery; stopped before launch')
            device.sleep()
            print('Battery too warm; cooling with screen off', flush=True)
            time.sleep(min(30, max(0, cold_deadline - time.monotonic())))
        else:
            if time.monotonic() >= deadline:
                break
            raise ConfigurationError('Battery did not cool below the configured limit within 15 minutes')
        result = trial(device, args, directory / f'run-{len(results) + 1:04}', artifacts)
        results.append(result)
        summarize(directory, results)
        print(f"{result['status']} ({result['elapsed_s']}s); {result['stats'].get('frames', 0)} frames", flush=True)
        for message in [*result['errors'], result.get('state', {}).get('error'), result['stats'].get('error')]:
            if message:
                print(f'  {message}', flush=True)
        failures = 0 if result['ok'] else failures + 1
        if (failures >= args.max_consecutive_failures or result['status'] in
                ('configuration_error', 'unsupported_api', 'recovery_required', 'display_error', 'battery_low')):
            break
    return bool(results) and all(r['ok'] for r in results)
