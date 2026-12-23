"""Opt-in Perfetto wall-time breakdown. EGL return is not a display fence."""
from bisect import bisect_left, bisect_right
from collections import Counter
import csv
import io
import subprocess


SQL = """SELECT s.ts AS ts, s.dur AS dur, t.utid AS utid, s.name AS name
FROM slice s JOIN thread_track tt ON s.track_id=tt.id
JOIN thread t ON tt.utid=t.utid JOIN process p ON t.upid=p.upid
WHERE p.name='com.megacrit.sts2re.perf' AND s.name GLOB 'sts2.*'
ORDER BY s.ts, s.depth, s.id;"""


def sections(trace, processor):
    result = subprocess.run([processor, '-q', '/dev/stdin', str(trace)], input=SQL,
                            check=True, text=True, stdout=subprocess.PIPE)
    for row in csv.DictReader(io.StringIO(result.stdout)):
        ts, dur = int(row['ts']), int(row['dur'])
        if dur > 0:
            yield ts, ts + dur, int(row['utid']), row['name'][5:]


def exclusive(start, end, spans):
    """Subtract direct children once, even for recursive scenes and nested JITs."""
    costs = Counter(outside=end - start)
    parents = [(end, 'outside')]
    for a, b, name in spans:
        while parents and a >= parents[-1][0]:
            parents.pop()
        if a < start or not parents or b > parents[-1][0]:
            raise ValueError('crossing or incomplete ATrace slices')
        costs[parents[-1][1]] -= b - a
        costs[name] += b - a
        parents.append((b, name))
    return costs


def frames(slices, counters, start, end):
    renderers = {tid for a, _, tid, name in slices if start <= a < end and name == 'egl'}
    if len(renderers) != 1:
        raise ValueError('expected a single native GLES thread; check app tracing and the engine/AAR pair')
    renderer = renderers.pop()
    other_gc = [(a, b) for a, b, tid, name in slices if tid != renderer and name.startswith('gc_')]
    gc_index = 0
    times = [row[0] for row in counters]
    position = bisect_left(times, start)
    limit = bisect_left(times, end)
    if not 0 < position < limit or any(b <= a for a, b in zip(times, times[1:])):
        raise ValueError('missing or unordered FramePostDraw counters')
    previous = None
    spans = []
    for a, b, tid, name in slices:
        if tid != renderer:
            continue
        spans.append((a, b, name))
        if name != 'egl':
            continue
        if previous is not None and previous <= times[position] < b:
            steps = [(lo, hi) for lo, hi, n in spans if n == 'step']
            if (len(steps) != 1 or not steps[0][0] <= times[position] <= steps[0][1]
                    or (position + 1 < len(times) and times[position + 1] < b)):
                raise ValueError('lost swap/step or mismatched probe counters; cannot attribute this interval')
            allocation = counters[position][1] - counters[position - 1][1]
            if allocation < 0:
                raise ValueError('FramePostDraw thread allocation counter went backwards')
            # A collection initiated by another thread may suspend this thread;
            # report overlap separately, not as additional GLThread elapsed time.
            while gc_index < len(other_gc) and other_gc[gc_index][1] <= previous:
                gc_index += 1
            overlap = 0
            for i in range(gc_index, len(other_gc)):
                lo, hi = other_gc[i]
                if lo >= b:
                    break
                overlap += min(b, hi) - max(previous, lo)
            costs = exclusive(previous, b, spans)
            jit_count = sum(n == 'jit' or n.startswith('jit:') for _, _, n in spans)
            yield times[position], b, b - previous, costs, jit_count, allocation, counters[position][2], overlap
            position += 1
            if position == limit:
                return
        previous = b
        spans.clear()
    raise ValueError('incomplete EGL coverage for FramePostDraw samples')


def report(base, processor, events, phases):
    slices = list(sections(base.with_suffix('.pftrace'), processor))
    with base.with_suffix('.counters').open() as f:
        counters = [tuple(map(int, line.split())) for line in f]
    if any(len(row) != 3 for row in counters):
        raise ValueError('invalid frame counters')
    boundaries = [row[0] for row in phases]
    labels = ['menu', 'entry', 'combat1', 'rewards_map', 'combat2']
    cards = [ts for ts, name, _ in events if name == 'card']
    totals = Counter()
    hot = Counter()
    rows = []
    for post, swap, elapsed, costs, jits, allocated, draws, overlap in frames(
            slices, counters, boundaries[1], boundaries[5]):
        row = {'post_ns': post, 'swap_return_ns': swap, 'interval_ms': elapsed / 1e6,
               'phase': labels[bisect_right(boundaries, post) - 1], 'cards_so_far': bisect_right(cards, post),
               'jit_count': jits, 'allocated_thread_bytes': allocated, 'draw_calls': draws,
               'other_thread_gc_overlap_ms': overlap / 1e6}
        by_kind = Counter()
        for name, duration in costs.items():
            kind, _, token = name.partition(':')
            by_kind[kind] += duration
            if elapsed > 12_500_000 and kind == 'jit' and token:
                hot[token] += duration
        if elapsed > 12_500_000:
            totals.update(by_kind)
        row.update({kind + '_ms': ns / 1e6 for kind, ns in by_kind.items()})
        rows.append(row)
    with base.with_suffix('.frames.csv').open('w', newline='') as f:
        writer = csv.DictWriter(f, fieldnames=list(dict.fromkeys(k for row in rows for k in row)), restval=0)
        writer.writeheader()
        writer.writerows(rows)
    return {'swap_intervals': len(rows), 'over_12_5_ms': sum(row['interval_ms'] > 12.5 for row in rows),
            'slow_interval_exclusive_ms': {k: round(v / 1e6, 3) for k, v in totals.most_common()},
            'slow_interval_game_jit_tokens_ms': {k: round(v / 1e6, 3) for k, v in hot.most_common(32)},
            'worst_swap_interval': max(rows, key=lambda row: row['interval_ms'])}
