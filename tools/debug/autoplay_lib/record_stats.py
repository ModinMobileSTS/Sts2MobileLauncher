"""Per-epoch PerformanceRecorder analysis; all timestamps here are CLOCK_BOOTTIME."""
from bisect import bisect_right
from collections import Counter, defaultdict
from heapq import heappush, heappushpop
import json
from pathlib import Path


def _medium_cause(interval, render, cpu, swap):
    if not 33_000_000 < interval <= 50_000_000:
        return None
    # CPU covers the entire step including swap. Charge ALL of it to render
    # to obtain a lower bound on non-running time outside the swap call.
    if 2 * swap > interval:
        return 'swap'
    if 2 * (interval - render - max(swap, 0)) > interval:
        return 'between_frames'
    if cpu < 0:
        return 'unknown'
    if 2 * (render - cpu) > interval:
        return 'render_off_cpu'
    if 2 * cpu > interval:
        return 'thread_cpu'
    return 'mixed'


class Intervals:
    def __init__(self):
        self.frames = 0
        self.values = []
        self.medium = Counter()

    def add(self, ns, medium=None):
        self.frames += 1
        if ns > 0:
            self.values.append(ns)
        if medium:
            self.medium[medium] += 1

    def report(self):
        values = self.values
        values.sort()
        n, duration = len(values), sum(values)
        over = {str(ms): n - bisect_right(values, ms * 1_000_000) for ms in (33, 50, 100)}
        return {
            'frames': self.frames, 'intervals': n, 'seconds': round(duration / 1e9, 3),
            'fps': round(n * 1e9 / duration, 2) if n else None,
            **{f'p{q}_ms': round(values[(q * n - 1) // 100] / 1e6, 3) if n else None for q in (50, 95, 99)},
            'max_ms': round(values[-1] / 1e6, 3) if n else None,
            'over_ms': over,
            **({'medium_33_50_ms': dict(self.medium)} if self.medium else {}),
            'over_ms_per_minute': {k: round(v * 60e9 / duration, 2) if n else None for k, v in over.items()},
        }


def system_stats(samples):
    result = {}
    for key, output, scale in [('VmRSS_kb', 'rss_peak_mib', 1024), ('VmSwap_kb', 'swap_peak_mib', 1024),
                               ('battery_temp_deci_c', 'battery_temp_peak_c', 10), ('thermal_status', 'thermal_peak', 1)]:
        peak = max((s[key] for s in samples if key in s), default=None)
        result[output] = round(peak / scale, 2) if peak is not None else None
    cpu = [s for s in samples if 'cpu_process_ms' in s]
    if cpu and (ns := cpu[-1]['elapsed_ns'] - cpu[0]['elapsed_ns']) > 0:
        result['cpu_seconds_per_second'] = round((cpu[-1]['cpu_process_ms'] - cpu[0]['cpu_process_ms']) * 1e6 / ns, 3)
    return result


class Coverage:
    """Count observed UI, not attempted clicks. Pair ready and exit within one visit."""
    def __init__(self):
        self.rooms = Counter()
        self.overlays = Counter()
        self.actions = Counter()
        self.selections = []
        self.active = {}
        self.last = None

    def observe(self, row):
        action, detail = row.get('action'), row.get('detail')
        if not action:
            return
        self.last = action
        self.actions[action] += 1
        if action == 'room_entered' and detail:
            self.rooms[detail] += 1
        elif action == 'overlay' and detail:
            self.overlays[detail] += 1
        elif action == 'selection_enter':
            self.active[detail] = dict(screen=detail, floor=row['floor'], enter_ns=row['elapsed_ns'])
        elif action == 'selection_ready' and detail in self.active:
            self.active[detail]['ready_ns'] = row['elapsed_ns']
        elif action == 'selection_exit':
            visit = self.active.pop(detail, None)
            if visit and 'ready_ns' in visit:
                visit['exit_ns'] = row['elapsed_ns']
                visit['enter_to_ready_ms'] = round((visit['ready_ns'] - visit['enter_ns']) / 1e6, 3)
                self.selections.append(visit)

    def report(self):
        return dict(rooms=self.rooms, overlays=self.overlays, actions=self.actions,
                    selections=self.selections, last_action=self.last)


def light_coverage(directory, run_id, errors):
    coverage = Coverage()
    path = directory / 'actions.jsonl'
    if path.is_file():
        try:
            with path.open('rb') as stream:
                for line in stream:
                    row = json.loads(line)
                    if row['run_id'] != run_id:
                        raise ValueError('foreign action marker')
                    coverage.observe(row)
        except (ValueError, TypeError, KeyError) as exc:
            errors.append(f'autoplay markers: {exc}')
    return coverage.report()


class _Timeline:
    """Frame windows are indexed by return time, not by number of progress messages."""
    def __init__(self):
        self.coverage = Coverage()
        self.starts = []
        self.windows = []
        self.times = {}
        self.last_ns = None

    def read(self, path, run_id):
        fight = plays = 0
        play = None
        with path.open('rb') as stream:
            for line in stream:
                row = json.loads(line)
                when, phase, action = row['elapsed_ns'], row['phase'], row.get('action')
                if (row['run_id'] != run_id or type(when) is not int or not isinstance(phase, str)
                        or (self.starts and when < self.starts[-1])):
                    raise ValueError('foreign or out-of-order action marker')
                self.coverage.observe(row)
                if action in ('menu_ready', 'character_selected', 'room_entered'):
                    self.times.setdefault(action, when)
                if action == 'combat_started':
                    fight += 1
                if action == 'try_play':
                    play = len(self.windows)
                if action == 'card_played' and play is not None:
                    # Do not count a cancelled attempt as the first completed card.
                    for i in range(play, len(self.windows)):
                        self.windows[i].append('first_play' if not plays else 'later_plays')
                    plays += 1
                    play = None
                elif action in ('combat_ended', 'end_turn'):
                    play = None
                self.starts.append(when)
                self.windows.append([phase])
                if phase == 'combat' and fight:
                    self.windows[-1].append('first_fight' if fight == 1 else 'later_fights')
        if self.starts:
            self.last_ns = self.starts[-1]

    def milestones(self, start):
        result = {}
        if 'menu_ready' in self.times:
            result['recorder_to_menu_ms'] = round((self.times['menu_ready'] - start) / 1e6, 2)
        if 'character_selected' in self.times and 'room_entered' in self.times:
            result['character_to_room_ms'] = round((self.times['room_entered'] - self.times['character_selected']) / 1e6, 2)
        return result


class _Report:
    def __init__(self, timeline):
        self.timeline = timeline
        self.all = Intervals()
        self.visibility = defaultdict(Intervals)
        self.stages = defaultdict(Intervals)
        self.highlights = defaultdict(Intervals)
        self.dominant = Counter()
        self.phases = Counter()
        self.worst = []
        self.system = []
        self.last_frame = self.last_ns = self.dropped = self.egl_errors = 0
        self.gc_count = self.gc_ns = self.dropped_gc = self.dropped_spans = 0
        self.errors = []

    def _slow(self, row):
        duration, frame_id = row['duration_ns'], row['frame_id']
        self.dominant[row['dominant']] += 1
        self.dropped_spans += row['dropped_spans']
        for phase in row['phases']:
            self.phases[phase['phase']] += phase['exclusive_ns']
        if len(self.worst) < 10 or duration > self.worst[0][0]:
            top = max(row['phases'], key=lambda p: p['exclusive_ns'], default=None)
            item = {k: row[k] for k in ('frame_id', 'elapsed_ns', 'dominant', 'visibility')}
            item.update(duration_ms=round(duration / 1e6, 3), top_phase=top)
            push = heappush if len(self.worst) < 10 else heappushpop
            push(self.worst, (duration, frame_id, item))

    def _frames(self, row, legacy):
        samples = row['samples']
        self.dropped += row['dropped_samples']
        self.egl_errors += row['egl_errors']
        first = row.get('first_frame_id')
        states = row.get('state_runs', ())
        if legacy and samples:
            first = self.last_frame + 1
            states = ({'sample_index': 0, 'end_sample_index': len(samples) - 1, 'frame_id': first,
                       'end_frame_id': first + len(samples) - 1, 'visibility': 'unknown'},)
        if samples:
            if first != self.last_frame + 1:
                self.errors.append(f'missing or overlapping frames: expected {self.last_frame + 1}, got {first}')
            self.last_frame = first + len(samples) - 1
        index = 0
        for state in states:
            end = state['end_sample_index'] + 1
            if (index != state['sample_index'] or not index < end <= len(samples)
                    or state['frame_id'] != first + index or state['end_frame_id'] != first + end - 1):
                raise ValueError('inconsistent state_runs')
            visible = self.visibility[state['visibility']]
            context = state.get('context', {}).get('phase', 'unknown')
            while index < end:
                sample = samples[index]
                when, interval, render, cpu, swap = sample
                if (not all(type(v) is int for v in sample) or when <= self.last_ns or interval < -1
                        or render < 0 or swap < -1):
                    raise ValueError('invalid frame timing')
                self.last_ns = when
                medium = _medium_cause(interval, render, cpu, swap)
                pos = bisect_right(self.timeline.starts, when) - 1
                if pos < 0:
                    stage = 'startup' if self.timeline.starts else context
                else:
                    window = self.timeline.windows[pos]
                    stage = window[0]
                    for j in range(1, len(window)):
                        self.highlights[window[j]].add(interval, medium)
                self.all.add(interval, medium)
                visible.add(interval, medium)
                self.stages[stage].add(interval, medium)
                index += 1
        if index != len(samples):
            raise ValueError('missing state_runs')
        for slow in row.get('slow_attribution', ()):
            self._slow(slow)
        for pause in row.get('gc_events', ()):
            self.gc_count += 1
            self.gc_ns += pause['end_ns'] - pause['start_ns']
        self.dropped_gc += row.get('dropped_gc_events', 0)

    def segment(self, path, package, session, expected_reason):
        before = self.all.frames, self.dropped, self.egl_errors
        reason = None
        with path.open('rb') as stream:
            for number, line in enumerate(stream, 1):
                if not line.endswith(b'\n'):
                    raise ValueError(f'truncated line {number}')
                row = json.loads(line)
                event = row['event']
                if number == 1:
                    legacy = row['schema'] == 1
                    epoch = row['elapsed_ns'] if legacy else row['session_elapsed_ns']
                    if (not session or event != 'session_start' or row['schema'] not in (1, 2) or row['package'] != package
                            or epoch != session or row['columns'] != [
                                'elapsed_ns', 'interval_ns', 'render_ns', 'thread_cpu_ns', 'swap_ns']):
                        raise ValueError('wrong recorder session, package or schema')
                elif reason is not None:
                    raise ValueError('data after session_end')
                elif event == 'frames':
                    self._frames(row, legacy)
                elif event == 'system':
                    if type(row['elapsed_ns']) is not int or any(type(row[k]) is not int for k in (
                            'cpu_process_ms', 'VmRSS_kb', 'VmSwap_kb', 'battery_temp_deci_c', 'thermal_status') if k in row):
                        raise ValueError('invalid system sample')
                    self.system.append(row)
                elif event == 'session_end':
                    reason = row['reason']
                    if (self.all.frames - row['frames'], self.dropped - row['dropped_samples'],
                            self.egl_errors - row['egl_errors']) != before:
                        raise ValueError('session_end counters do not match batches')
                else:
                    raise ValueError(f'unexpected event {event}')
        if reason != expected_reason:
            raise ValueError(f'expected session_end {expected_reason}, got {reason}')

    def result(self):
        if self.dropped:
            self.errors.append(f'recorder dropped {self.dropped} samples')
        if self.timeline.last_ns and (not self.system or self.timeline.last_ns > self.system[-1]['elapsed_ns']):
            self.errors.append('recording ended before the last action or state')
        return {
            **self.all.report(), **system_stats(self.system),
            'last_system_ns': self.system[-1]['elapsed_ns'] if self.system else None,
            'measurement': 'egl_swap_or_vulkan_step_return',
            'dropped_samples': self.dropped, 'egl_errors': self.egl_errors,
            'by_stage': {k: v.report() for k, v in self.stages.items()},
            'by_visibility': {k: v.report() for k, v in self.visibility.items()},
            'highlights': {k: v.report() for k, v in self.highlights.items()},
            'slow_attribution': {
                'dominant': dict(self.dominant), 'dropped_spans': self.dropped_spans,
                'phase_exclusive_ms': {k: round(ns / 1e6, 3) for k, ns in self.phases.most_common()},
                'worst': [entry for _, _, entry in sorted(self.worst, reverse=True)],
            },
            'gc_events': self.gc_count, 'gc_pause_ms': round(self.gc_ns / 1e6, 3),
            'dropped_gc_events': self.dropped_gc,
        }


def analyze(directory: Path, paths: list[Path], package: str, session: int | None, run_id: str | None, errors: list):
    timeline = _Timeline()
    actions = directory / 'actions.jsonl'
    if run_id:
        state = directory / 'state.json'
        try:
            if actions.is_file():
                timeline.read(actions, run_id)
                if session and timeline.starts and timeline.starts[0] < session:
                    raise ValueError('recording started after the first action')
            if state.is_file():
                latest = json.loads(state.read_bytes())
                if latest['run_id'] != run_id or type(latest['elapsed_ns']) is not int:
                    raise ValueError('foreign or invalid state marker')
                timeline.last_ns = max(timeline.last_ns or 0, latest['elapsed_ns'])
        except (ValueError, KeyError, TypeError) as exc:
            errors.append(f'autoplay markers: {exc}')
            timeline = _Timeline()
    report = _Report(timeline)
    for i, path in enumerate(paths):
        try:
            report.segment(path, package, session, 'paused' if i == len(paths) - 1 else 'rotated')
        except (ValueError, KeyError, TypeError, IndexError, AttributeError, OverflowError) as exc:
            errors.append(f'{path.name}: {exc}')
    result = report.result()
    result.update(session_elapsed_ns=session, segments=len(paths))
    if run_id:
        result['coverage'] = timeline.coverage.report()
    if session:
        result.update(timeline.milestones(session))
    errors.extend(report.errors)
    return result
