from pathlib import Path
import runpy
import unittest
from native_frames import frames


class FrameIntervals(unittest.TestCase):
    def setUp(self):
        self.counters = [(7, 300, 1), (26, 400, 2), (36, 500, 3)]
        self.slices = [
            (8, 10, 1, 'egl'), (10, 13, 1, 'post_wait'), (13, 29, 1, 'step'),
            (14, 24, 1, 'instantiate'), (15, 21, 1, 'instantiate'), (16, 20, 1, 'jit:06000010'),
            (17, 19, 1, 'jit'), (18, 32, 2, 'gc_minor'), (29, 30, 1, 'egl'),
            (31, 38, 1, 'step'), (38, 40, 1, 'egl')]

    def test_disjoint_combat_windows_use_real_present_gaps(self):
        stats = runpy.run_path(str(Path(__file__).with_name('game-frame-stats.py')))['frame_stats']
        ms = 1_000_000
        times = [x * ms for x in (0, 10, 20, 980, 1000, 1030, 1040)]
        combat = stats(times, (5 * ms, 25 * ms), (999 * ms, 1059 * ms))
        self.assertEqual(combat['fps'], 62.5)
        self.assertEqual(combat['max_ms'], 30)
        self.assertEqual(combat['over_ms']['12.5'], 2)

    def test_exclusive_costs_and_cross_thread_overlap(self):
        first, last = frames(self.slices, self.counters, 11, 39)
        self.assertEqual(first[3], {'post_wait': 3, 'step': 6, 'instantiate': 6, 'jit:06000010': 2,
                                    'jit': 2, 'outside': 0, 'egl': 1})
        self.assertEqual(first[4:], (2, 100, 2, 12))
        self.assertEqual(last[-1], 2)
        self.assertEqual(last[3]['outside'], 1)
        self.assertEqual(sum(last[3].values()), last[2])

    def test_missing_swap_or_mismatched_draw_fails(self):
        for missing in (0, 2, 8, 10):
            with self.subTest(missing=missing), self.assertRaises(ValueError):
                list(frames(self.slices[:missing] + self.slices[missing + 1:], self.counters, 11, 39))
        with self.assertRaises(ValueError):
            list(frames(self.slices, [(7, 1, 1), (12, 2, 1)], 11, 39))

    def test_rejects_clock_and_thread_resets(self):
        for counters in (self.counters[::-1], [(7, 900, 1), (26, 100, 2)]):
            with self.assertRaises(ValueError):
                list(frames(self.slices, counters, 11, 39))
        with self.assertRaises(ValueError):
            list(frames(self.slices + [(30, 31, 2, 'egl')], self.counters, 11, 39))


if __name__ == '__main__':
    unittest.main()
