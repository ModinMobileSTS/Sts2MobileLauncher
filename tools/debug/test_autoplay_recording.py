"""Replay recorder files locally, including the run-as inventory shell command."""
import io
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import time
import unittest

from autoplay_lib.device import DeviceError
from autoplay_lib.recording import Recording, _Light, _history_command, pull_latest
from autoplay_lib.runner import pull


MS = 1_000_000


class LocalRecords:
    package = 'com.megacrit.sts2re'

    def __init__(self, root):
        self.root = root
        self.records = root / 'files/performance-records'
        self.records.mkdir(parents=True)

    def shell(self, command):
        return subprocess.check_output(['sh', '-c', command], cwd=self.root, text=True)

    private = shell

    def pull(self, remote, dest):
        shutil.copyfile(self.root / remote, dest)

    def segment(self, number, session, first, reason, gaps=(-1, 10), visibility='visible'):
        path = self.records / f'performance-20261223-090000-000-{number}.jsonl'
        start = session + number * 100 * MS
        header = dict(event='session_start', schema=2, session_elapsed_ns=session, package=self.package,
                      elapsed_ns=start, columns=['elapsed_ns', 'interval_ns', 'render_ns', 'thread_cpu_ns', 'swap_ns'])
        rows = [header]
        if gaps:
            samples = []
            when = start
            for delay in gaps:
                when += max(0, delay) * MS
                samples.append([when, delay * MS if delay >= 0 else -1, MS, MS, 1])
            state = dict(sample_index=0, end_sample_index=len(gaps) - 1, frame_id=first,
                         end_frame_id=first + len(gaps) - 1, visibility=visibility)
            frames = dict(event='frames', samples=samples, first_frame_id=first, dropped_samples=0, egl_errors=0,
                          state_runs=[state])
            if gaps[-1] > 16.67:
                frames['slow_attribution'] = [dict(frame_id=first + len(gaps) - 1, duration_ns=gaps[-1] * MS,
                    visibility=visibility, elapsed_ns=when, dominant='measured', dropped_spans=0,
                    phases=[dict(phase='asset.miss', exclusive_ns=9 * MS)])]
            rows.append(frames)
        rows.append(dict(event='system', elapsed_ns=start + 99 * MS, VmRSS_kb=number * 1024))
        if reason:
            rows.append(dict(event='session_end', reason=reason, frames=len(gaps), dropped_samples=0, egl_errors=0))
        path.write_text(''.join(json.dumps(row, separators=(',', ':')) + '\n' for row in rows))
        os.utime(path, (number, number))
        return path


class Capture(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.directory = Path(tmp.name) / 'host'
        self.phone = LocalRecords(Path(tmp.name) / 'phone')

    def test_rotation_and_fresh_action_windows(self):
        self.phone.segment(1, 1, 1, 'paused')
        rec = Recording(self.phone, self.directory, 'run', 'standard', 60)
        rec.start()
        session = time.clock_gettime_ns(time.CLOCK_BOOTTIME) + MS
        one = self.phone.segment(2, session, 1, 'rotated', visibility='startup')
        self.phone.segment(3, session, 3, None, gaps=(15, 35))
        rec.poll()
        one.unlink()  # device retention window advanced
        self.phone.segment(3, session, 3, 'paused', gaps=(15, 35))
        actions = [(200, 'menu', 'menu_ready'), (240, 'combat', 'combat_started'),
                   (300, 'combat', 'try_play'), (360, 'combat', 'card_played')]
        (self.directory / 'actions.jsonl').write_text(''.join(json.dumps(dict(run_id='run', action=a, phase=p,
            elapsed_ns=session + t * MS)) + '\n' for t, p, a in actions))
        stats = rec.finish()
        self.assertTrue(stats['complete'], stats)
        self.assertEqual((stats['frames'], stats['fps'], stats['p99_ms']), (4, 50, 35))
        self.assertEqual(stats['by_visibility']['visible']['over_ms']['33'], 1)
        self.assertEqual(stats['highlights']['first_play']['max_ms'], 35)
        self.assertEqual(stats['slow_attribution']['phase_exclusive_ms'], {'asset.miss': 9})
        self.assertEqual(stats['rss_peak_mib'], 3)

    def test_medium_frames_separate_wait_from_compute_without_dropping_samples(self):
        rec = Recording(self.phone, self.directory, 'run', 'standard', 60)
        rec.start()
        start = time.clock_gettime_ns(time.CLOCK_BOOTTIME) + MS
        path = self.phone.segment(1, start, 1, 'paused', gaps=(-1, 33, 35, 35, 40, 40, 50, 51))
        rows = list(map(json.loads, path.read_text().splitlines()))
        # elapsed, interval are unchanged. Only swap and render include wall-clock blocking.
        for sample, (render, cpu, swap) in zip(rows[1]['samples'][2:], [
                (34, 8, 1), (34, 27, 1), (19, 8, 21), (33, 13, 7), (48, -1, 2), (50, 8, 1)]):
            sample[2:] = [render * MS, cpu * MS if cpu >= 0 else -1, swap * MS]
        path.write_text(''.join(json.dumps(r) + '\n' for r in rows))
        (self.directory / 'actions.jsonl').write_text(json.dumps(dict(run_id='run', phase='combat',
            action='combat_started', elapsed_ns=start + 100 * MS)) + '\n')
        report = rec.finish()
        self.assertTrue(report['complete'], report)
        self.assertEqual(report['over_ms'], {'33': 6, '50': 1, '100': 0})
        for scope in (report, report['by_stage']['combat'], report['highlights']['first_fight'],
                      report['by_visibility']['visible']):
            self.assertEqual(scope['medium_33_50_ms'], dict(render_off_cpu=1, thread_cpu=1,
                                                            swap=1, mixed=1, unknown=1))

    def test_quick_pull_uses_recording_epoch_not_restored_or_stale_selection(self):
        root = self.phone.root / 'files'
        run = root / 'automation/runs/auto-test'
        run.mkdir(parents=True)
        (root / 'automation/last_result.json').write_text(json.dumps(dict(
            run_id='auto-test', command='launch', details={'status': {'selected_profile_id': 'bench'}})))
        (run / 'state.json').write_text(json.dumps(dict(run_id='auto-test', elapsed_ns=150 * MS)))
        (root / 'launcher').mkdir()
        (root / 'launcher/selected_instance.json').write_text('{"profile_id":"other"}')
        for profile in ('bench', 'other'):
            folder = root / 'instances' / profile / 'logs'
            folder.mkdir(parents=True)
            (folder / 'godot.log').write_text(profile)
        self.phone.segment(1, 1, 1, 'paused')
        pull(self.phone, self.directory, None)
        self.assertEqual((self.directory / 'godot.log').read_text(), 'bench')
        self.phone.segment(2, 500 * MS, 1, 'paused')
        second = self.directory / 'second'
        pull(self.phone, second, None)
        self.assertEqual((second / 'godot.log').read_text(), 'other')
        self.assertFalse((second / 'state.json').exists())

    def test_latest_after_reboot_uses_only_current_epoch(self):
        self.phone.segment(1, 9_000_000_000, 1, 'paused')
        self.phone.segment(2, 10, 1, 'rotated')
        self.phone.segment(3, 10, 3, 'paused', gaps=(20, 30))
        stats = pull_latest(self.phone, self.directory)
        self.assertTrue(stats['complete'], stats)
        self.assertEqual((stats['segments'], stats['frames'], stats['session_elapsed_ns']), (2, 4, 10))
        self.assertEqual(len(list((self.directory / 'performance').glob('*.jsonl'))), 2)

    def test_pre_state_recorder_keeps_timings_but_never_infers_visibility_or_completion(self):
        path = self.phone.segment(1, 10, 1, None, gaps=(-1, 40))
        header, batch, system = map(json.loads, path.read_text().splitlines())
        header['schema'] = 1
        del header['session_elapsed_ns'], batch['first_frame_id'], batch['state_runs'], batch['slow_attribution']
        path.write_text(''.join(json.dumps(row) + '\n' for row in (header, batch, system)))
        stats = pull_latest(self.phone, self.directory)
        self.assertFalse(stats['complete'])
        self.assertEqual(stats['by_visibility']['unknown']['max_ms'], 40)
        self.assertEqual(stats['fps'], 25)

    def test_missing_segment_even_with_valid_footer(self):
        self.phone.segment(1, 42, 1, 'rotated')
        self.phone.segment(3, 42, 5, 'paused', gaps=(10, 20))
        stats = pull_latest(self.phone, self.directory)
        self.assertFalse(stats['complete'])
        self.assertIn('expected 3, got 5', stats['error'])

    def test_truncated_tail_keeps_partial_samples(self):
        self.phone.segment(1, 7, 1, 'paused')
        path = self.phone.segment(2, 9, 1, None)
        with path.open('ab') as stream:
            stream.write(b'{"event":"frames"')
        stats = pull_latest(self.phone, self.directory)
        self.assertFalse(stats['complete'])
        self.assertEqual(stats['frames'], 2)
        self.assertEqual((self.directory / 'performance' / path.name).read_bytes(), path.read_bytes())

    def test_new_empty_file_never_reports_old_success(self):
        self.phone.segment(1, 1, 1, 'paused')
        bad = self.phone.segment(2, 9, 1, 'paused')
        bad.write_bytes(b'')
        stats = pull_latest(self.phone, self.directory)
        self.assertFalse(stats['complete'])
        self.assertIsNone(stats['fps'])

    def test_pause_before_terminal_state_is_not_full_coverage(self):
        rec = Recording(self.phone, self.directory, 'run', 'standard', 60)
        rec.start()
        session = time.clock_gettime_ns(time.CLOCK_BOOTTIME) + MS
        self.phone.segment(1, session, 1, 'paused')
        (self.directory / 'state.json').write_text(json.dumps(dict(run_id='run', elapsed_ns=session + 1000 * MS)))
        stats = rec.finish()
        self.assertFalse(stats['complete'])
        self.assertIn('before the last', stats['error'])

    def test_complete_but_empty_and_corrupt_batches_fail(self):
        self.phone.segment(1, 10, 1, 'paused', gaps=())
        self.assertFalse(pull_latest(self.phone, self.directory)['complete'])
        path = self.phone.segment(2, 20, 1, 'paused')
        rows = path.read_text().splitlines()
        rows.insert(-1, '{"event":"system","elapsed_ns":null}')
        path.write_text('\n'.join(rows) + '\n')
        stats = pull_latest(self.phone, self.directory)
        self.assertFalse(stats['complete'])
        self.assertIn('invalid system sample', stats['error'])

    def test_interrupted_start_does_not_collect_stale_records(self):
        self.phone.segment(1, 1, 1, 'paused')
        stats = Recording(self.phone, self.directory, 'run', 'deep', 5).finish()
        self.assertFalse(stats['complete'])
        self.assertEqual(stats['segments'], 0)

    def test_blast_latency_uses_view_id_but_not_dump_wrapper_or_sibling_layers(self):
        app = self.phone.package
        surface = f'SurfaceView[{app}/com.godot.game.GodotApp]'
        target = f'4cb9a24 {surface}(BLAST)#37145'
        listing = '\n'.join([
            'RequestedLayerState{' + target + ' parentId=37144}',
            'RequestedLayerState{4cb9a24 ' + surface + '#37144 parentId=37143}',
            'RequestedLayerState{Background for ' + target + ' parentId=37144}',
            target.replace(app, app + '.perf'), target.replace('GodotApp', 'GameSettingsActivity'),
            target.replace(app, app.replace('.', 'x')), target + 'invalid',
        ])
        def layers(text, *baseline):
            command = _history_command(app, 'list', *baseline)
            return subprocess.check_output(['sh', '-c', command], input=text + '\n', text=True).splitlines()

        legacy = f'{surface}(BLAST)#52'
        wrapped = 'RequestedLayerState{' + legacy + ' parentId=51}'
        self.assertEqual(layers(listing), [target])
        self.assertEqual(layers(legacy), [legacy])
        self.assertEqual(layers(wrapped), [legacy])
        self.assertEqual(layers(wrapped + '\n' + listing), [legacy, target])
        self.assertEqual(layers(wrapped + '\n' + listing, legacy), [target])
        self.assertEqual(layers(listing, target), [])

    def test_forwarded_stream_preserves_history_boundaries_and_rejects_disconnect(self):
        capture = _Light(self.phone, self.directory, 60)
        output = io.StringIO()
        name = '4cb9a24 SurfaceView[com.megacrit.sts2re/com.godot.game.GodotApp](BLAST)#37145'
        with tempfile.TemporaryFile() as stream:
            # The second history crosses the 16 KiB transport read boundary.
            stream.write(f'END\n{name}\n8333333\n0 0 0\n1 10000000 3\n1 20000000 3\nEND\n'.encode())
            stream.write(b'8333333\n' + b'0 0 0\n' * 2800 + b'1 20000000 3\n1 40000000 3\nEND\n')
            stream.write(b'1 90000000 3\n')  # interrupted dump, not a new frame
            stream.seek(0)
            with self.assertRaises(DeviceError):
                capture._read_history(stream, output)
        self.assertEqual(capture.layer, name)
        self.assertEqual(output.getvalue().splitlines(), ['10000000', '20000000', '40000000'])
        self.assertEqual(capture.gaps.report()['max_ms'], 20)

    def test_unpadded_start_can_grow_but_a_full_first_window_is_incomplete(self):
        for first in (2, 63):
            with self.subTest(first=first):
                capture = _Light(self.phone, self.directory, 60)
                capture.layer = 'SurfaceView[com.megacrit.sts2re/com.godot.game.GodotApp](BLAST)#52'
                output = io.StringIO()
                for times in (range(1, first + 1), range(1, 64), range(20, 83)):
                    capture._fences('8333333\n' + ''.join(f'1 {t * MS} 3\n' for t in times), output)
                errors = []
                stats = capture.finish(errors)
                self.assertEqual(stats['intervals'], 81)
                self.assertEqual(stats['history_gaps'], int(first == 63))
                self.assertEqual(bool(errors), first == 63)

    def test_history_hole_is_not_a_stall(self):
        capture = _Light(self.phone, self.directory, 60)
        output = io.StringIO()
        for times in [(0, 10, 20), (20, 30, 40), (340, 360)]:
            capture._fences('8333333\n0 9223372036854775807 0\n' + ''.join(f'1 {t * MS} 3\n' for t in times), output)
        self.assertEqual(capture.holes, 1)
        stats = capture.gaps.report()
        self.assertEqual((stats['frames'], stats['fps'], stats['max_ms']), (6, 80, 20))


if __name__ == '__main__':
    unittest.main()
