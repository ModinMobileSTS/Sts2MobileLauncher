#!/usr/bin/env python3
"""Analyze benchmark-gameplay.sh output: actual display fences, not submitted frames."""
import argparse
from bisect import bisect_left, bisect_right
import csv
import io
import json
import math
import os
from pathlib import Path
import re
import statistics
import subprocess

NS = 1_000_000_000
MAX_FENCE = (1 << 63) - 1


def read_fences(path):
    # Each dump is a rolling history. Don't silently turn lost samples into stalls.
    times, gpu, holes = set(), [], []
    with path.open() as src:
        if 'SurfaceView[com.megacrit.sts2re.perf/com.godot.game.GodotApp]' not in next(src, ''):
            raise ValueError('not the isolated GodotApp SurfaceView')
        newest = oldest = 0
        for line in src:
            if line.startswith('BEGIN '):
                oldest = 0
                _, boot, _, busy, total = line.split()
                if int(total) > 0:
                    gpu.append((round(float(boot) * NS), int(busy), int(total)))
            elif re.fullmatch(r'\d+\s+\d+\s+\d+\s*', line):
                present = int(line.split()[1])
                if not 0 < present < MAX_FENCE:
                    continue
                if not oldest:
                    oldest = present
                    if newest and oldest > newest:
                        holes.append((newest, oldest))
                times.add(present)
                newest = max(newest, present)
    return sorted(times), gpu, holes


def trace_samples(base, processor):
    # Cold traces can catch the fork before Android names the process. Perfetto
    # then calls it zygote64 even though its FrameTimeline owns the game layer.
    with base.with_suffix('.surf').open() as src:
        layer = next(src).strip().replace("'", "''")
    query = f"""WITH owners AS (
        SELECT DISTINCT upid FROM actual_frame_timeline_slice
        WHERE layer_name IN ('{layer}', 'TX - {layer}')
    ), game AS (
        SELECT upid FROM owners
        UNION ALL SELECT upid FROM process
        WHERE name='com.megacrit.sts2re.perf' AND NOT EXISTS (SELECT 1 FROM owners)
    )
        SELECT c.ts, t.name, c.value FROM counter c JOIN process_counter_track t ON t.id=c.track_id
        WHERE t.name IN ('mem.rss','mem.swap') AND t.upid=(SELECT min(upid) FROM game HAVING count(*)=1)
        UNION ALL SELECT c.ts, t.name, c.value FROM counter c JOIN counter_track t ON t.id=c.track_id
        WHERE t.name IN ('batt.power_mw','batt.charge_uah') ORDER BY 1;"""
    output = subprocess.run([processor, '-q', '/dev/stdin', str(base.with_suffix('.pftrace'))], input=query,
                            check=True, text=True, stdout=subprocess.PIPE).stdout
    samples = {'mem.rss': [], 'mem.swap': [], 'batt.power_mw': [], 'batt.charge_uah': []}
    for row in csv.DictReader(io.StringIO(output)):
        samples[row['name']].append((int(row['ts']), float(row['value'])))
    path = base.with_suffix('.power')
    state = path.read_text() if path.is_file() else ''
    charge = samples['batt.charge_uah']
    # The battery counter covers the whole device. USB input, missing status
    # or a rising counter makes it unsuitable even if Perfetto reports watts.
    if (re.findall(r'^\s*status:\s*(\d+)', state, re.M) != ['3', '3'] or 'powered: true' in state
            or len(charge) < 2 or any(b[1] > a[1] for a, b in zip(charge, charge[1:]))):
        samples['batt.power_mw'].clear()
    return samples


def device_watts(samples, start, end):
    # Integrate the last reported value until the next sample. Don't extrapolate
    # missing edges or gaps larger than three 500 ms sampling periods.
    total = covered = 0
    for (a, mw), (b, _) in zip(samples, samples[1:]):
        interval = min(b, end) - max(a, start)
        if interval > 0 and b - a <= 1.5 * NS:
            total += interval * abs(mw)
            covered += interval
    return round(total / covered / 1000, 3) if covered == end - start else None


def frame_stats(times, *windows):
    count = duration = 0
    gaps = []
    for start, end in windows:
        lo, hi = bisect_left(times, start), bisect_left(times, end)
        if hi - lo < 2:
            raise ValueError('too few presentations in window')
        count += hi - lo
        duration += end - start
        # Use each interval's actual predecessor, never bridge disjoint fights.
        gaps.extend((times[i] - times[i - 1]) / 1e6 for i in range(max(1, lo), hi))
    gaps.sort()
    return {
        'seconds': round(duration / NS, 3),
        'fps': round(count * NS / duration, 2),
        **{f'p{q}_ms': round(gaps[math.ceil(len(gaps) * q / 100) - 1], 2) for q in (50, 95, 99)},
        'max_ms': round(gaps[-1], 2),
        'over_ms': {str(ms): len(gaps) - bisect_right(gaps, ms) for ms in (12.5, 25, 50, 100)},
    }


def first_plays(base, rows, events, processor):
    actor = rows[0][2]['actor']
    sequence = {'IRONCLAD': ['STRIKE_IRONCLAD', 'DEFEND_IRONCLAD', 'BASH'],
                'SILENT': ['STRIKE_SILENT', 'DEFEND_SILENT', 'NEUTRALIZE']}[actor]
    if rows[-1][1] != 'complete' or any(k == 'failed' or d['actor'] != actor for _, k, d in rows):
        raise ValueError('incomplete first-play probe')
    actions = [(t, k, d) for t, k, d in rows if k in ('try', 'effect', 'settled')]
    if [(k, d['id']) for _, k, d in actions] != [(k, card) for card in sequence for k in ('try', 'effect', 'settled')]:
        raise ValueError('missing or unexpected confirmed play')
    times, _, holes = read_fences(base.with_suffix('.surf'))
    offsets = [data['mono'] - t for t, _, data in events]
    if not offsets or max(offsets) - min(offsets) > 5_000_000:
        raise ValueError('missing or unstable clock offset')
    offset = int(statistics.median(offsets))
    start = actions[0][0] + offset
    end = actions[-1][0] + offset
    if not times or times[0] >= start or times[-1] < end or any(a < end and b > start for a, b in holes):
        raise ValueError('incomplete SurfaceFlinger coverage of first plays')
    result = {'actor': actor, 'seed': rows[0][2]['seed'], 'plays': {}}
    for i, card in enumerate(sequence):
        (a, _, first), (effect, _, _), (z, _, last) = actions[3*i:3*i+3]
        stats = frame_stats(times, (a + offset, z + offset))
        stats['effect_ms'] = round((effect - a) / 1e6, 2)
        stats['turn'] = int(first['turn'])
        for count in ('source', 'binary', 'failed', 'rejected'):
            if count in first:
                stats[count] = int(last[count]) - int(first[count])
        result['plays'][card] = stats
    if base.with_suffix('.start').exists():
        request = round(float(base.with_suffix('.start').read_text().split()[0]) * NS)
        menu = next(t for t, k, _ in rows if k == 'menu')
        result['request_to_menu_s'] = round((menu - request) / NS, 3)
        if processor:
            rss = trace_samples(base, processor)['mem.rss']
            peak = max((v for ts, v in rss if request <= ts <= menu), default=None)
            if peak is None:
                raise ValueError('missing or ambiguous game process RSS during startup')
            result['startup_rss_peak_mib'] = round(peak / 2**20, 1)
    return result


def analyze(base, processor, native=False):
    events, cold = [], []
    for line in base.with_suffix('.godot').read_text(errors='replace').splitlines():
        if line.startswith('COLDCASE '):
            _, ts, kind, *fields = line.split()
            cold.append((int(ts), kind, dict(item.split('=', 1) for item in fields if '=' in item)))
        if not line.startswith('PERFPROBE '):
            continue
        _, ts, cpu, event, *fields = line.split()
        data = dict(item.split('=', 1) for item in [cpu, *fields] if '=' in item)
        events.append((int(ts), event, {key: int(data[key]) for key in ('mono', 'cpu', 'vram', 'fpsCap')}))
    if cold:
        return first_plays(base, cold, events, processor)
    phases = [row for row in events if row[1] not in ('room', 'card')]
    if [e[1] for e in phases] != ['menu', 'begin', 'fight', 'endfight', 'fight', 'endfight', 'complete']:
        raise ValueError('incomplete two-combat run; inspect game.godot')
    times, gpu, holes = read_fences(base.with_suffix('.surf'))
    # GPU, RSS and CPU markers use CLOCK_BOOTTIME. SurfaceFlinger presents use
    # CLOCK_MONOTONIC. Avoid silently comparing clocks across device suspend.
    offsets = [d['mono'] - t for t, _, d in events]
    if max(offsets) - min(offsets) > 5_000_000:
        raise ValueError('unstable clock offset; possible suspend during trace')
    offset = int(statistics.median(offsets))
    start, end = phases[0][0] + offset, phases[-1][0] + offset
    if not times or times[0] > start or times[-1] < end or any(a < end and b > start for a, b in holes):
        raise ValueError('incomplete SurfaceFlinger history; use a longer capture or sample more often')
    samples = trace_samples(base, processor) if processor else {}
    rss = samples.get('mem.rss', [])
    if processor and (not rss or rss[0][0] > phases[0][0] or rss[-1][0] < phases[-1][0] - NS):
        raise ValueError('missing process RSS coverage')
    result = {'cards': sum(e[1] == 'card' for e in events), 'windows': {}}
    for name, i, j in [('menu', 0, 1), ('idle_tail', 0, 1), ('entry', 1, 2), ('combat1', 2, 3),
                       ('rewards_map', 3, 4), ('combat2', 4, 5), ('run', 1, 5)]:
        a, _, first = phases[i]
        b, _, last = phases[j]
        if name == 'idle_tail':
            a = b - 5 * NS
        stats = frame_stats(times, (a + offset, b + offset))
        if name != 'idle_tail':
            stats['cpu_seconds_per_second'] = round((last['cpu'] - first['cpu']) / (b - a), 3)
        loads = [(busy, total) for ts, busy, total in gpu if a <= ts < b]
        if loads:
            stats['gpu_busy_pct'] = round(100 * sum(g for g, _ in loads) / sum(d for _, d in loads), 1)
        for kind in ('rss', 'swap'):
            memory = [value for ts, value in samples.get('mem.' + kind, ()) if a <= ts < b]
            if memory:
                stats[kind + '_mean_mib'] = round(statistics.mean(memory) / 2**20, 1)
                stats[kind + '_peak_mib'] = round(max(memory) / 2**20, 1)
        watts = device_watts(samples.get('batt.power_mw', ()), a, b)
        if watts is not None:
            stats['device_battery_w'] = watts
        stats['renderer_end_mib'] = round(last['vram'] / 2**20, 1)
        stats['end_fps_limit'] = last['fpsCap']
        result['windows'][name] = stats
    result['windows']['combat'] = frame_stats(times, *((phases[i][0] + offset, phases[i + 1][0] + offset) for i in (2, 4)))
    if native:
        from native_frames import report
        result['native'] = report(base, processor, events, phases)
    return result


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('base', type=Path, help='capture path without .godot/.surf/.pftrace suffix')
    parser.add_argument('--processor', default=os.getenv('TRACE_PROCESSOR_SHELL'),
                        help='Perfetto trace_processor_shell for process RSS, swap and unplugged device power')
    parser.add_argument('--native', action='store_true', help='analyze opt-in ATrace sections and write .frames.csv')
    args = parser.parse_args()
    if args.native and not args.processor:
        parser.error('--native requires --processor or TRACE_PROCESSOR_SHELL')
    print(json.dumps(analyze(args.base, args.processor, args.native), indent=2))
