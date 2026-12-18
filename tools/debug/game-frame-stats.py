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


def rss_samples(trace, processor):
    query = """SELECT c.ts, c.value FROM counter c JOIN process_counter_track t
        ON t.id=c.track_id JOIN process p USING(upid)
        WHERE t.name='mem.rss' AND p.name='com.megacrit.sts2re.perf' ORDER BY c.ts;"""
    output = subprocess.run([processor, '-q', '/dev/stdin', str(trace)], input=query,
                            check=True, text=True, stdout=subprocess.PIPE).stdout
    return [(int(row['ts']), float(row['value']) / 2**20) for row in csv.DictReader(io.StringIO(output))]


def frame_stats(times, start, end):
    lo, hi = bisect_left(times, start), bisect_left(times, end)
    if hi - lo < 2:
        raise ValueError('too few presentations in window')
    # Include the interval entering the window, so a long stall spanning a
    # gameplay marker isn't dropped from both adjacent windows.
    gaps = sorted((times[i] - times[i - 1]) / 1e6 for i in range(max(1, lo), hi))
    return {
        'seconds': round((end - start) / NS, 3),
        'fps': round((hi - lo) * NS / (end - start), 2),
        **{f'p{q}_ms': round(gaps[math.ceil(len(gaps) * q / 100) - 1], 2) for q in (50, 95, 99)},
        'max_ms': round(gaps[-1], 2),
        'over_ms': {str(ms): len(gaps) - bisect_right(gaps, ms) for ms in (12.5, 25, 50, 100)},
    }


def analyze(base, processor):
    events = []
    for line in base.with_suffix('.godot').read_text(errors='replace').splitlines():
        if not line.startswith('PERFPROBE '):
            continue
        _, ts, cpu, event, *fields = line.split()
        data = dict(item.split('=', 1) for item in [cpu, *fields] if '=' in item)
        events.append((int(ts), event, {key: int(data[key]) for key in ('mono', 'cpu', 'vram', 'fpsCap')}))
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
    rss = rss_samples(base.with_suffix('.pftrace'), processor) if processor else []
    if processor and (not rss or rss[0][0] > phases[0][0] or rss[-1][0] < phases[-1][0] - NS):
        raise ValueError('missing process RSS coverage')
    result = {'cards': sum(e[1] == 'card' for e in events), 'windows': {}}
    for name, i, j in [('menu', 0, 1), ('idle_tail', 0, 1), ('entry', 1, 2), ('combat1', 2, 3),
                       ('rewards_map', 3, 4), ('combat2', 4, 5), ('run', 1, 5)]:
        a, _, first = phases[i]
        b, _, last = phases[j]
        if name == 'idle_tail':
            a = b - 5 * NS
        stats = frame_stats(times, a + offset, b + offset)
        if name != 'idle_tail':
            stats['cpu_seconds_per_second'] = round((last['cpu'] - first['cpu']) / (b - a), 3)
        loads = [(busy, total) for ts, busy, total in gpu if a <= ts < b]
        if loads:
            stats['gpu_busy_pct'] = round(100 * sum(g for g, _ in loads) / sum(d for _, d in loads), 1)
        memory = [mb for ts, mb in rss if a <= ts < b]
        if memory:
            stats['rss_mean_mib'] = round(statistics.mean(memory), 1)
            stats['rss_peak_mib'] = round(max(memory), 1)
        stats['renderer_end_mib'] = round(last['vram'] / 2**20, 1)
        stats['end_fps_limit'] = last['fpsCap']
        result['windows'][name] = stats
    return result


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('base', type=Path, help='capture path without .godot/.surf/.pftrace suffix')
    parser.add_argument('--processor', default=os.getenv('TRACE_PROCESSOR_SHELL'),
                        help='Perfetto trace_processor_shell executable for process RSS')
    args = parser.parse_args()
    print(json.dumps(analyze(args.base, args.processor), indent=2))
