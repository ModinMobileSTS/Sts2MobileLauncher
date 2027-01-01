#!/usr/bin/env python3
"""A mixed-ABI, direct or native-Steam build must not become an x64 attachment."""
import io
from pathlib import Path
import runpy
import tempfile
import unittest
import zipfile

HERE = Path(__file__).resolve().parent
verify = runpy.run_path(str(HERE.parent / 'android/native/verify-libs.py'))
release = runpy.run_path(str(HERE / 'check_x86_64_release.py'))
fmod = runpy.run_path(str(HERE.parent / 'android/native/x86_64/verify-fmod.py'))


class ImporterTests(unittest.TestCase):
    def archive(self, abi, *extras, compat=b'full-family'):
        archive = zipfile.ZipFile(io.BytesIO(), 'w')
        self.addCleanup(archive.close)
        archive.writestr('assets/compat_packs/sts2-android-compat.zip', compat)
        for path in ('assets/bootstrap.pck', 'assets/dotnet_bcl/dual.runtime',
                     f'lib/{abi}/libgodot_android.so', *extras):
            archive.writestr(path, b'content')
        return archive

    def test_same_compat_across_architectures(self):
        signature = release['importer_compat_hash']
        arm = signature(self.archive('arm64-v8a'), 'arm64-v8a')
        self.assertEqual(arm, signature(self.archive('x86_64'), 'x86_64'))
        self.assertNotEqual(arm, signature(self.archive('x86_64', compat=b'dev'), 'x86_64'))
        with self.assertRaisesRegex(ValueError, 'Expected only arm64-v8a'):
            signature(self.archive('x86_64'), 'arm64-v8a')

    def test_reject_mixed_and_direct(self):
        for path in ('lib/arm64-v8a/libfmod.so', 'assets/payload/SlayTheSpire2.zip'):
            with self.subTest(path=path):
                apk = self.archive('x86_64', path)
                with self.assertRaisesRegex(ValueError, 'ABI|payload'):
                    verify['verify_x64_layout'](apk)
                with self.assertRaisesRegex(ValueError, 'Expected only|Direct APKs'):
                    release['importer_compat_hash'](apk, 'x86_64')

    def test_reject_steam_and_arm_helper(self):
        for name in ('libsts2_steam.so', 'libsteam_api.so', 'libsteamclient.so', 'libsts2_monomod_arm64.so'):
            with self.subTest(name=name), self.assertRaisesRegex(ValueError, 'Unexpected native component'):
                verify['verify_x64_layout'](self.archive('x86_64', 'lib/x86_64/' + name))

    def test_reject_ambiguous_fmod_pins(self):
        with tempfile.TemporaryDirectory() as work:
            pins = Path(work) / 'hashes'
            line = '0' * 64 + '  api/core/lib/x86_64/libfmod.so\n'
            for invalid in (line, line * 2, line.replace('x86_64', 'arm64-v8a')):
                pins.write_text(invalid)
                with self.subTest(invalid=invalid), self.assertRaises(ValueError):
                    fmod['read_pins'](pins)


if __name__ == '__main__':
    unittest.main()
