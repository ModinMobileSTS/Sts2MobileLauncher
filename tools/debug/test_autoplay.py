import json
from pathlib import Path
import subprocess
from tempfile import TemporaryDirectory
import unittest

from autoplay import parse
from autoplay_lib.launcher import BOT, ConfigurationError, SANDBOX, TX, choose_mods, validate_status
from autoplay_lib.runner import Watchdog, battery_limit, completed, summarize


class ProfileRollback(unittest.TestCase):
    """Exercise the real run-as payload in a private, disposable app data directory."""
    def setUp(self):
        root = TemporaryDirectory()
        self.addCleanup(root.cleanup)
        self.home = Path(root.name)
        self.profile = self.home / 'files/instances/bench'
        self.account = self.profile / 'default/1'
        self.account.mkdir(parents=True)
        (self.account / 'settings.save').write_text('baseline')
        (self.profile / 'instance.json').write_text('{}')
        self.prefs = self.home / 'shared_prefs/sts2_extra_settings.xml'
        self.prefs.parent.mkdir()
        self.prefs.write_text('original')
        self.cache = self.home / 'files/shader_cache'
        self.cache.mkdir()
        (self.cache / 'driver.cache').write_text('warm')
        self.tx = self.home / TX

    def script(self, action, run='auto-123', cache='repeat', success=True):
        proc = subprocess.run(['sh', '-s', '--', action, 'bench', run, cache], cwd=self.home,
                              input=SANDBOX.read_bytes(), capture_output=True)
        self.assertEqual(proc.returncode == 0, success, proc.stderr)

    def test_interrupted_cold_trial_restores_account_pointers_token_and_device_prefs(self):
        auto = self.tx.parent
        auto.mkdir()
        (auto / 'token.txt').write_text('existing')
        (self.home / 'files/launcher').mkdir()
        self.script('inspect')
        self.script('begin', cache='cold')
        self.assertFalse(self.cache.exists())
        self.cache.mkdir()
        (self.cache / 'driver.cache').write_text('populated')
        (auto / 'token.txt').write_text('temporary')
        (auto / 'autoplay-request.json').write_text('armed')
        (self.home / 'files/launcher/selected_instance.json').write_text('bench')
        self.prefs.write_text('recording')
        self.prefs.with_suffix('.xml.bak').write_text('interrupted write')
        (self.account / 'settings.save').write_text('trial')
        (self.account / 'current_run.save').write_text('battle')
        (self.tx / 'mod').rename(self.profile / 'mods' / BOT)
        self.script('restore', 'auto-wrong', success=False)
        self.assertEqual(self.prefs.read_text(), 'recording')
        self.script('restore')
        self.assertEqual((self.account / 'settings.save').read_text(), 'baseline')
        self.assertFalse((self.account / 'current_run.save').exists())
        self.assertEqual(self.prefs.read_text(), 'original')
        self.assertFalse(self.prefs.with_suffix('.xml.bak').exists())
        self.assertEqual((auto / 'token.txt').read_text(), 'existing')
        self.assertFalse((auto / 'autoplay-request.json').exists())
        self.assertFalse((self.home / 'files/launcher/selected_instance.json').exists())
        self.assertFalse((self.profile / 'mods' / BOT).exists())
        self.assertEqual((self.cache / 'driver.cache').read_text(), 'warm')
        self.assertFalse(self.tx.exists())

    def test_abort_during_copy_or_restore_and_repeat_cache(self):
        self.script('begin')
        self.script('inspect', success=False)
        (self.cache / 'new.cache').touch()
        self.account.rename(self.tx / 'played')  # interrupted between restore renames
        self.script('restore')
        self.assertEqual((self.account / 'settings.save').read_text(), 'baseline')
        self.assertTrue((self.cache / 'new.cache').exists())
        self.script('begin', cache='cold')
        self.script('restore')
        self.assertTrue((self.cache / 'new.cache').exists())

    def test_reject_live_save_links_and_foreign_bot(self):
        nested = self.account / 'modded/profile1/saves'
        nested.mkdir(parents=True)
        save = nested / 'current_run_mp.save'
        save.touch()
        self.script('inspect', success=False)
        save.unlink()
        save = nested / 'other'
        save.symlink_to(self.prefs)
        self.script('inspect', success=False)
        save.unlink()
        (self.profile / 'mods' / BOT).mkdir(parents=True)
        self.script('inspect', success=False)
        self.assertFalse(self.tx.exists())


class SelectionAndWatchdog(unittest.TestCase):
    def setUp(self):
        self.args = parse(['--serial', 'serial', '--profile', 'bench'])
        self.status = {'settings': {'mod_settings': {'mods_enabled': True}}, 'mods': [
            {'id': BOT, 'enabled': False}, {'id': 'Lib', 'enabled': True}, {'id': 'Extra', 'enabled': False}]}

    def test_selected_mods_respect_original_master_and_explicit_overrides(self):
        self.assertEqual(choose_mods(self.status, 'current', [], ['extra'], ['lib']), {BOT, 'Extra'})
        self.assertEqual(choose_mods(self.status, 'none', ['Lib'], [], []), {BOT, 'Lib'})
        self.status['settings']['mod_settings']['mods_enabled'] = False
        self.assertEqual(choose_mods(self.status, 'current', [], [], []), {BOT})
        for name in ('missing', BOT):
            with self.assertRaises(ConfigurationError):
                choose_mods(self.status, 'all', [], [], [name])
        with self.assertRaises(ConfigurationError):
            choose_mods(self.status, 'current', [], ['Lib'], ['lib'])

    def test_reject_global_or_misdirected_save_even_if_requested_profile_is_isolated(self):
        status = {'package': 'pkg', 'selected_profile_id': 'bench', 'files_dir': '/app/files',
                  'selected_profile': {'id': 'bench', 'save_mode': 'isolated', 'mods_mode': 'isolated',
                                       'dir': '/app/files/instances/bench'},
                  'paths': {'selected_account_root': '/app/files/default/1'}}
        with self.assertRaises(ConfigurationError):
            validate_status(status, 'bench', 'pkg')
        status['selected_profile']['mods_mode'] = 'global'
        with self.assertRaises(ConfigurationError):
            validate_status(status, 'bench', 'pkg')

    def test_scenario_overrides_keep_settings_types_and_limit_mode(self):
        folder = Path(__file__).parent / 'scenarios'
        flags = ['-s', 'serial', '--profile', 'bench', '--scenario']
        args = parse(flags + [str(folder / 'first-fight.json'), '--set', 'fps_limit=60', '--set', 'msaa=0',
                              '--set', 'skip_intro_logo=false', '--mods-only', 'Lib,Extra', '--renderer', 'vulkan'])
        self.assertEqual(args.settings, {'fps_limit': 60, 'vsync': 'off', 'msaa': 0, 'skip_intro_logo': False})
        self.assertEqual((args.goal, args.runs, args.renderer, args.mods_only), ('first-fight', 1, 'vulkan', ['Lib', 'Extra']))
        overnight = parse(flags + [str(folder / 'overnight.json')])
        self.assertIsNone(overnight.runs)
        self.assertEqual(overnight.duration, 28800)
        self.assertEqual(battery_limit(overnight, (40, 42)), 'thermal_limit')
        self.assertEqual(battery_limit(overnight, (14, 32)), 'battery_low')

    def test_liveness_never_substitutes_for_progress_or_a_terminal_result(self):
        guard = Watchdog('a', self.args, 0)
        state = dict(run_id='a', status='playing', progress=3, heartbeat=1)
        self.assertIsNone(guard.check(state, 2))
        self.assertEqual(guard.check(state, 32), 'stalled')
        self.assertEqual(guard.check(dict(state, heartbeat=10), 62), 'stalled')
        with self.assertRaises(ConfigurationError):
            guard.check(dict(state, run_id='stale', status='victory'), 63)
        self.assertEqual(guard.check(dict(state, status='defeat'), 64), 'defeat')
        self.assertTrue(completed('defeat', 'full'))
        self.assertFalse(completed('first_fight', 'full'))
        self.assertTrue(completed('first_fight', 'first-fight'))
        self.assertFalse(completed('defeat', 'first-fight'))
        self.assertEqual(Watchdog('b', self.args, 0).check(None, 300), 'launch_failed')
        self.assertEqual(Watchdog('a', self.args, 0).check(state, 2700), 'timeout')

    def test_partial_run_does_not_inflate_summary(self):
        result = dict(run_id='a', status='recording_incomplete', ok=False, seed='1', elapsed_s=2, character='silent',
                      errors=[], stats={'error': 'missing footer', 'frames': 12})
        with TemporaryDirectory() as directory:
            path = Path(directory)
            summarize(path, [result])
            report = json.loads((path / 'summary.json').read_text())
            self.assertEqual(report['completed'], 0)
            self.assertEqual(report['runs'][0]['error'], 'missing footer')
            self.assertIn('recording_incomplete', (path / 'summary.csv').read_text())
