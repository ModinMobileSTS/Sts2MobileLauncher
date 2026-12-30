"""Bounded, serial-specific capture for one Android foreground epoch."""
from itertools import islice
import json
import os
from pathlib import Path
import re
import secrets
import select
import shlex
import subprocess
import threading
import time

from .device import Device, DeviceError
from .record_stats import Intervals, analyze, light_coverage, system_stats


_RECORDS = 'files/performance-records'
_FILE = re.compile(r'performance-[0-9]{8}-[0-9]{6}-[0-9]{3}-[0-9]+\.jsonl')


def _inventory(device, skip=()):
    # Newest mtime first, even after a reboot resets elapsedRealtime. Headers
    # identify epochs; only the small footer may be read from the live tail.
    ignore = f'case "$f" in {"|".join(skip)}) continue;; esac' if skip else ''
    data = device.private(f'''
        if [ ! -d {_RECORDS} ]; then exit 0; fi
        [ ! -L {_RECORDS} ] || exit 1
        cd {_RECORDS} || exit 1
        ls -1t | while IFS= read -r f; do
            case "$f" in performance-*.jsonl) ;; *) continue;; esac
            [ -f "$f" ] && [ ! -L "$f" ] || continue
            {ignore}
            printf '%s\\t' "$f"
            head -c 16384 "$f" | head -n 1 | tr -d '\\n'
            printf '\\t'
            tail -c 512 "$f" | tail -n 1 | grep '"session_end"' || echo -
        done''')
    files = {}
    for line in data.splitlines():
        name, _, info = line.partition('\t')
        if not _FILE.fullmatch(name):
            continue
        header, _, footer = info.partition('\t')
        session = elapsed = reason = None
        try:
            meta = json.loads(header)
            # Schema 1 has no shared rotation ID. Each such file stands alone.
            epoch = meta['elapsed_ns'] if meta.get('schema') == 1 else meta['session_elapsed_ns']
            if meta['event'] == 'session_start' and type(epoch) is int and type(meta['elapsed_ns']) is int:
                session, elapsed = epoch, meta['elapsed_ns']
            if footer != '-':
                reason = json.loads(footer)['reason']
        except (ValueError, KeyError, TypeError, AttributeError):
            pass  # Live writer, interrupted flush or incompatible schema. Save it at finish.
        files[name] = session, elapsed, reason
    return files


class _Segments:
    def __init__(self, device, folder):
        self.device, self.folder = device, folder
        self.baseline = set()
        self.started = None
        self.files = {}
        self.session = None
        self.errors = []

    def start(self):
        self.baseline = set(_inventory(self.device))
        self.started = int(float(self.device.shell('cat /proc/uptime').split()[0]) * 1e9)

    def pull(self, files):
        for name, info in files.items():
            self.device.pull(f'{_RECORDS}/{name}', self.folder / name)
            self.files[name] = info
            if self.session is None:
                self.session = info[0]
            elif info[0] is not None and info[0] != self.session:
                self.errors.append('multiple foreground recorder sessions since launch')

    def collect(self, finish=False):
        if self.started is None:
            self.errors.append('no pre-launch recorder baseline')
            return
        deadline = time.monotonic() + 5
        while True:
            # Bound command length independently of how many segments were archived.
            skip = self.baseline.union(islice(reversed(self.files), 8))
            files = _inventory(self.device, skip)
            fresh = {k: v for k, v in files.items() if k not in self.files and (v[0] is None or v[0] >= self.started)}
            closed = {k: v for k, v in reversed(fresh.items()) if v[2] in ('rotated', 'paused')}
            self.pull(closed)
            if not finish:
                return
            pending = {k: v for k, v in fresh.items() if k not in closed}
            if not pending and any(info[2] == 'paused' for info in self.files.values()):
                break
            if time.monotonic() >= deadline:
                self.pull(pending)
                break
            time.sleep(0.25)

    def latest(self):
        files = _inventory(self.device)
        if files:
            name = next(iter(files))
            self.session = files[name][0]
            if self.session is None:
                # Never silently fall back to a previous complete recording.
                self.pull({name: files[name]})
            else:
                self.pull({k: v for k, v in reversed(files.items()) if v[0] == self.session})

    def report(self, run_id):
        if not self.files:
            self.errors.append('no matching performance-records')
        paths = [self.folder / name for name in sorted(self.files, key=lambda k: self.files[k][1] or 0)]
        return analyze(self.folder.parent, paths, self.device.package, self.session, run_id, self.errors)


class _Trace:
    """Perfetto detached sessions have a private key, not a global kill switch."""
    def __init__(self, device, folder, timeout):
        self.device, self.folder, self.timeout = device, folder, timeout
        self.key = 'autoplay-' + secrets.token_hex(12)
        self.remote = f'/data/misc/perfetto-traces/{self.key}.pftrace'
        self.started = False

    def start(self):
        config = (Path(__file__).resolve().parents[1] / 'gameplay.pbtxt').read_text()
        config += '''
buffers { size_kb: 16384 fill_policy: RING_BUFFER }
data_sources { config { name: "linux.ftrace" target_buffer: 2 ftrace_config {
    ftrace_events: "sched/sched_switch" ftrace_events: "sched/sched_waking"
    ftrace_events: "binder/binder_transaction" ftrace_events: "binder/binder_transaction_received"
    ftrace_events: "power/cpu_frequency" ftrace_events: "power/cpu_idle"
} } }
max_file_size_bytes: 268435456
'''
        config += f'duration_ms: {self.timeout * 1000}\n'
        (self.folder / 'perfetto.pbtxt').write_text(config)
        self.device.shell(f'perfetto --txt -c - --detach={self.key} -o {self.remote}', data=config.encode())
        self.started = True

    def finish(self, errors):
        if not self.started:
            errors.append('Perfetto did not start')
            return
        # Exit code 2 means the finite session has already ended.
        self.device.shell(f'perfetto --attach={self.key} --stop || [ "$?" -eq 2 ]', timeout=30)
        trace = self.folder / 'game.pftrace'
        try:
            subprocess.run([*self.device.adb, 'pull', self.remote, str(trace)], check=True,
                           capture_output=True, timeout=120)
        except (OSError, subprocess.CalledProcessError, subprocess.TimeoutExpired) as exc:
            raise DeviceError(f'cannot pull {self.remote}: {exc}') from exc
        if not trace.stat().st_size:
            errors.append('empty Perfetto trace')
        self.device.shell(f'rm -f {self.remote}')
        self.started = False


_HISTORY = Path(__file__).resolve().parents[1] / 'surface-history.sh'


def _history_command(package, mode, *args):
    return shlex.join(['sh', '-c', _HISTORY.read_text(), 'surface-history', package, mode, *args])


def _layers(device):
    command = 'dumpsys SurfaceFlinger --list | ' + _history_command(device.package, 'list')
    return set(device.shell(command, timeout=5).splitlines())


class _Light:
    def __init__(self, device, folder, timeout):
        self.timeout = timeout
        self.device, self.folder = device, folder
        self.stop = threading.Event()
        self.thread = None
        self.failure = None
        self.layer = None
        self.newest = self.holes = 0
        self.first_count = self.widest = 0
        self.updated = None
        self.gaps = Intervals()
        self.system = []

    def start(self):
        baseline = _layers(self.device)
        self.thread = threading.Thread(target=self._sample, args=(baseline,), daemon=True)
        self.thread.start()

    def _sample(self, baseline):
        try:
            command = _history_command(self.device.package, 'light', str(self.timeout), *baseline)
            with (self.folder / 'present_ns.txt').open('w') as output, subprocess.Popen(
                    [*self.device.adb, 'shell', '-T', command], stdin=subprocess.DEVNULL,
                    stdout=subprocess.PIPE, stderr=subprocess.STDOUT) as adb:
                try:
                    self._read_history(adb.stdout, output)
                finally:
                    # Closing this ADB channel stops only our sampler. The device
                    # deadline also bounds it if the tunnel disappears.
                    adb.kill()
        except (DeviceError, ValueError, OSError) as exc:
            self.failure = exc

    def _read_history(self, stream, output):
        pending = b''
        while not self.stop.is_set():
            if not select.select([stream], [], [], 5)[0]:
                raise DeviceError('SurfaceFlinger stream timed out')
            chunk = os.read(stream.fileno(), 16384)
            if not chunk:
                raise DeviceError('SurfaceFlinger stream ended before capture finished')
            # A read can split one history or coalesce several. Only compare
            # overlaps between complete dumps, never between ADB packets.
            *dumps, pending = (pending + chunk).split(b'END\n')
            for data in dumps:
                if not data:  # keepalive while waiting for the new layer
                    continue
                dump = data.decode('utf-8', errors='replace')
                if self.layer is None:
                    name, _, dump = dump.partition('\n')
                    if not name.startswith('SurfaceView[') and ' SurfaceView[' not in name:
                        raise ValueError(name[:120])
                    self.layer = name
                self._fences(dump, output)

    def _fences(self, dump, output):
        times = set()
        slots = 0
        for line in dump.splitlines():
            if line.strip().isdigit() or not line.strip():
                continue  # refresh period, not a presentation
            if not re.fullmatch(r'\s*-?\d+\s+-?\d+\s+-?\d+\s*', line):
                raise ValueError(f'unrecognized SurfaceFlinger output: {line[:120]}')
            slots += 1
            present = int(line.split()[1])
            if 0 < present < (1 << 63) - 1:
                times.add(present)
        # Some ROMs pad unused slots with zeros. Android 17 returns only the
        # rows in use, so a short first dump can grow as presentations arrive.
        self.widest = max(self.widest, slots)
        if not times or max(times) <= self.newest:
            return
        if not self.newest:
            self.first_count = len(times)
        self.updated = time.monotonic()
        hole = self.newest > 0 and min(times) > self.newest
        self.holes += int(hole)
        if hole:
            output.write('GAP\n')
        for present in sorted(times):
            if present > self.newest:
                self.gaps.add(present - self.newest if self.newest and not hole else -1)
                self.newest, hole = present, False
                output.write(f'{present}\n')
        output.flush()

    def poll(self):
        if isinstance(self.failure, DeviceError):
            raise self.failure
        if self.updated and time.monotonic() - self.updated > 2 and self.layer not in _layers(self.device):
            self.failure = ValueError('lost GodotApp SurfaceView during capture')
            self.stop.set()
        data = self.device.shell(f'''cat /proc/uptime
            pid=$(pidof {shlex.quote(self.device.package)})
            if [ -n "$pid" ]; then ps -p "$pid" -o RSS; fi
            dumpsys battery | grep 'temperature:' || :''')
        sample = {'elapsed_ns': int(float(data.split()[0]) * 1e9)}
        rss = re.search(r'^\s*(\d+)\s*$', data, re.M)
        temp = re.search(r'temperature:\s*(-?\d+)', data)
        if rss:
            sample['VmRSS_kb'] = int(rss[1])
        if temp:
            sample['battery_temp_deci_c'] = int(temp[1])
        self.system.append(sample)
        with (self.folder / 'system.jsonl').open('a') as log:
            print(json.dumps(sample), file=log)

    def finish(self, errors):
        self.stop.set()
        if self.thread and self.thread.ident is not None:
            self.thread.join()
        if self.failure:
            errors.append(str(self.failure))
        if not self.layer:
            errors.append('no new GodotApp BLAST SurfaceView')
        if self.holes:
            errors.append(f'{self.holes} gaps in SurfaceFlinger history')
        full_start = self.first_count > 0 and self.first_count == self.widest
        if full_start:
            errors.append('SurfaceFlinger history already full at first sample')
        return {**self.gaps.report(), **system_stats(self.system), 'measurement': 'surfaceflinger_actual_present',
                'layer': self.layer, 'history_gaps': self.holes + int(full_start)}


def _save(directory, mode, stats, errors):
    if not stats['intervals']:
        errors.append('no valid frame intervals')
    stats.update(mode=mode, complete=not errors)
    if errors:
        stats['error'] = '; '.join(dict.fromkeys(errors))
    pending = directory / 'stats.tmp'
    pending.write_text(json.dumps(stats, indent=2) + '\n')
    pending.replace(directory / 'stats.json')
    return stats


class Recording:
    def __init__(self, device: Device, directory: Path, run_id: str, mode: str, timeout: int):
        self.directory, self.run_id, self.mode = directory, run_id, mode
        self.folder = directory / 'performance'
        self.segments = _Segments(device, self.folder)
        self.trace = _Trace(device, self.folder, timeout) if mode == 'deep' else None
        self.light = _Light(device, self.folder, timeout) if mode == 'light' else None

    def start(self):
        self.folder.mkdir(parents=True, exist_ok=True)
        if self.light:
            self.light.start()
        else:
            self.segments.start()
            if self.trace:
                self.trace.start()

    def poll(self):
        if self.light:
            self.light.poll()
        else:
            self.segments.collect()

    def finish(self) -> dict:
        self.folder.mkdir(parents=True, exist_ok=True)
        errors = self.segments.errors
        failure = None
        if self.light:
            stats = self.light.finish(errors)
            stats['coverage'] = light_coverage(self.directory, self.run_id, errors)
            if isinstance(self.light.failure, DeviceError):
                failure = self.light.failure
        else:
            try:
                self.segments.collect(finish=True)
            except DeviceError as exc:
                failure = exc
                errors.append(str(exc))
            if self.trace:
                try:
                    self.trace.finish(errors)
                except DeviceError as exc:
                    failure = exc
                    errors.append(str(exc))
            stats = self.segments.report(self.run_id)
        _save(self.directory, self.mode, stats, errors)
        if failure:
            raise failure
        return stats


def pull_latest(device: Device, directory: Path) -> dict:
    segments = _Segments(device, directory / 'performance')
    segments.folder.mkdir(parents=True, exist_ok=True)
    segments.latest()
    return _save(directory, 'standard', segments.report(None), segments.errors)
