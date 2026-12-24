import contextlib
import hashlib
import io
import json
import os
from pathlib import Path
import subprocess
from tempfile import TemporaryDirectory
import unittest
import zipfile

from autoplay import parse
from autoplay_lib.launcher import BOT, ConfigurationError, SANDBOX, TX, bundled_variant, choose_mods, validate_status
from autoplay_lib.mod_load import mod_load_report
from autoplay_lib.record_stats import Coverage
from autoplay_lib.runner import Watchdog, battery_limit, checkpoint_met, completed, summarize


class ModLoadReport(unittest.TestCase):
    def test_registration_does_not_mask_missing_files_or_a_failed_feature(self):
        with TemporaryDirectory() as directory:
            path = Path(directory)
            entries = [dict(id=name, enabled=name != 'off') for name in
                       (BOT, 'off', 'Case', 'Pause', 'Assets', 'Old', 'Broken', 'Late')]
            (path / 'launcher.json').write_text(json.dumps(dict(mods=entries)))
            self.assertEqual(mod_load_report(path)['counts']['unobserved'], 6)

            def event(name, degraded=False):
                return 'I DOTNET [STS2Mobile] [ModLoad] ' + json.dumps({
                    'id': name, 'registered': True, 'degraded': degraded,
                    'dll': {'resolution': 'missing' if degraded else 'case_fallback'}})

            (path / 'sts2.log').write_text('\n'.join([
                event('Old'), 'I Sts2Logcat collector started time=now', event('Case'),
                'E godot [ERROR] [PAUSE] Unsupported game API; grace was not installed: missing method',
                event('Pause'), event('Assets', True), event('Broken')[:-4], event('Late'),
                'I DOTNET [STS2Mobile] DeferredModPatchQueue: failed to replay deferred patch #3 during Late: invalid',
                event(BOT), event('off'), 'E godot [ERROR] [Other] failed to install a feature']))
            report = mod_load_report(path)
            self.assertEqual(report['counts'], dict(selected=6, observed=1, degraded=3, unobserved=2))
            mods = {row['id']: row for row in report['mods']}
            self.assertEqual(mods['Case']['status'], 'observed')
            self.assertEqual(mods['Pause']['error_lines'], {'feature': 4})
            self.assertEqual(mods['Late']['error_lines'], {'replay': 9})
            self.assertEqual(mods['Assets']['status'], 'degraded')
            self.assertEqual(mods['Old']['status'], 'unobserved')
            self.assertEqual(mods['Broken']['status'], 'unobserved')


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
        return proc.stdout.decode()

    def test_bundled_sync_checks_the_actual_target_and_both_published_files(self):
        family, target = 'sts2-android-compat', 'v0.115.0'
        manifest = dict(schema=2, pack_id=family, targets=[{'target_id': target}])
        data = io.BytesIO()
        with zipfile.ZipFile(data, 'w') as pack:
            pack.writestr(f'{family}/compat_manifest.json', json.dumps(manifest))
            pack.writestr(f'{family}/variants/{target}/STS2Mobile.dll', b'new-code')
            pack.writestr(f'{family}/variants/{target}/port_compat.pck', b'new-pack')
        apk = self.home / 'base.apk'
        with zipfile.ZipFile(apk, 'w') as archive:
            archive.writestr(f'assets/compat_packs/{family}.zip', data.getvalue())
        self.script('begin')
        self.script('stage-compat', 'wrong-owner', apk, success=False)
        staged = self.script('stage-compat', cache=apk)
        with self.assertRaises(ConfigurationError):
            bundled_variant(staged, 'v0.114.0')
        self.assertEqual(hashlib.sha256(data.getvalue()).hexdigest(), bundled_variant(staged, target)['zip_sha256'])
        dll = self.home / 'files/.godot/mono/publish/arm64/STS2Mobile.dll'
        dll.parent.mkdir(parents=True)
        pck = self.home / 'files/port_compat.pck'
        for code, overlay, valid in [(b'old-code', b'new-pack', False), (b'new-code', b'old-pack', False),
                                     (b'new-code', b'new-pack', True)]:
            dll.write_bytes(code)
            pck.write_bytes(overlay)
            self.script('verify-compat', cache=target, success=valid)
        self.script('restore')
        self.assertFalse(self.tx.exists())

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

    def test_isolated_cache_restores_learning_files_and_previous_absence(self):
        launcher = self.home / 'files/launcher'
        launcher.mkdir()
        mono = launcher / 'preload-jit.json'
        core = launcher / 'preload-jit-coreclr.json'
        gles = launcher / 'preload-gles.json'
        assets = launcher / 'preload-learned-assets.json'
        for file in [mono, gles, assets]:
            file.write_text(file.name)
        original = mono.stat().st_mtime_ns
        self.script('begin', cache='isolated')
        self.assertFalse(self.cache.exists())
        for file in [mono, gles, assets, core]:
            self.assertFalse(file.exists())
            file.write_text('test only')
        self.cache.mkdir()
        (launcher / 'preload-jit-coreclr.json.tmp').touch()
        self.script('restore')
        self.assertEqual((self.cache / 'driver.cache').read_text(), 'warm')
        self.assertEqual(mono.stat().st_mtime_ns, original)
        for file in [mono, gles, assets]:
            self.assertEqual(file.read_text(), file.name)
        self.assertFalse(core.exists())
        self.assertFalse((launcher / 'preload-jit-coreclr.json.tmp').exists())

    def test_publish_requires_verified_pair_before_reusing_real_mtimes(self):
        bot = self.profile / 'mods' / BOT

        def stage(dll, timestamp):
            self.script('begin')
            digests = []
            for ext, body in [('dll', dll), ('json', b'{}')]:
                path = self.tx / 'mod' / f'{BOT}.{ext}'
                path.write_bytes(body)
                os.utime(path, (timestamp, timestamp))
                digests.append(hashlib.sha256(body).hexdigest())
            return ':'.join(digests)

        pair = stage(b'a', 1000)
        self.script('publish', cache=pair)
        self.script('restore')
        stage(b'a', 2000)
        self.script('publish', cache=pair)
        self.assertEqual((bot / f'{BOT}.dll').stat().st_mtime, 1000)
        self.assertEqual((bot / f'{BOT}.json').stat().st_mtime, 1000)
        self.script('restore')
        changed = stage(b'b', 3000)
        self.script('publish', cache=pair, success=False)
        self.assertFalse(bot.exists())
        self.script('publish', cache=changed)
        self.assertEqual((bot / f'{BOT}.dll').stat().st_mtime, 3000)
        self.assertEqual((bot / f'{BOT}.json').stat().st_mtime, 3000)
        self.script('restore')
        self.assertFalse(bot.exists())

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

    def test_checkpoint_conflicts_rejected_before_deployment(self):
        flags = ['-s', 'serial', '--profile', 'bench']
        for extra in (['--goal', 'floor'], ['--floor', '0', '--goal', 'floor'], ['--floor', '2'],
                      ['--goal', 'first-shop', '--shop', 'leave'], ['--goal', 'first-upgrade', '--rest', 'heal'],
                      ['--goal', 'card-screens', '--shop', 'buy']):
            with self.subTest(flags=extra), contextlib.redirect_stderr(io.StringIO()), self.assertRaises(SystemExit):
                parse(flags + extra)
        preset = Path(__file__).parent / 'scenarios/card-screens.json'
        args = parse(flags + ['--scenario', str(preset), '--reward', 'last'])
        self.assertEqual((args.shop, args.reward, args.cache), ('preview-remove', 'last', 'isolated'))

    def test_only_closed_deck_visits_count_not_a_preview_or_an_upgrade(self):
        self.args.goal = 'card-screens'
        coverage = Coverage()
        result = {'status': 'card_screens', 'stats': {'coverage': coverage.report()}}
        ns = 0

        def event(action, detail=None):
            nonlocal ns
            ns += 1_000_000
            coverage.observe(dict(action=action, detail=detail, floor=3, elapsed_ns=ns))

        def finish():
            event('map_ready')
            event('card_screens')
            result['stats']['coverage'] = coverage.report()
            return checkpoint_met(self.args, result)

        deck = 'NDeckCardSelectScreen'
        for screen in ['NCardRewardSelectionScreen'] * 2 + [deck, 'NDeckUpgradeSelectScreen']:
            for marker in ('selection_enter', 'selection_ready', 'selection_exit'):
                event(marker, screen)
        event('removal_cancelled')
        event('purchase_completed')
        event('selection_enter', deck)
        event('selection_ready', deck)
        self.assertFalse(finish())
        event('selection_exit', deck)
        self.assertTrue(finish())
        self.assertEqual(coverage.selections[-1]['enter_to_ready_ms'], 1)
        self.assertFalse(completed('defeat', self.args.goal))

    def test_merchant_and_smith_require_success_not_only_an_open_screen(self):
        for goal, marker in [('first-shop', 'purchase_completed'), ('first-upgrade', 'smith_completed'),
                             ('floor', None)]:
            args = self.args
            args.goal, args.floor = goal, 8
            terminal = goal.replace('-', '_')
            coverage = {'last_action': terminal, 'actions': {'map_ready': 1, 'open_shop': 1, 'rest_option': 1}}
            result = {'status': terminal, 'state': {'floor': 7}, 'stats': {'coverage': coverage}}
            self.assertFalse(checkpoint_met(args, result))
            if marker:
                coverage['actions'][marker] = 1
            else:
                result['state']['floor'] = 8
            self.assertTrue(checkpoint_met(args, result))
            coverage['last_action'] = 'map_ready'
            self.assertFalse(checkpoint_met(args, result))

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
