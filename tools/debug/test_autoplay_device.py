#!/usr/bin/env python3
"""Offline regressions for device selection, importer validation and Android state parsing."""
from __future__ import annotations

import hashlib
import io
import tempfile
import unittest
import zipfile
from pathlib import Path

from autoplay_lib.device import (
    Device, DeviceError, _artifact, _base_apk, _battery, _display_matches, _focused, _identity, _locked,
    _resume_importer, _validate_importer,
)

PACKAGE = "com.megacrit.sts2re"
PHONE = """0
92af1214672be301
[ro.hardware]: [tensor]
[ro.build.fingerprint]: [vendor/model/device:15/release:user/release-keys]
[ro.product.cpu.abilist]: [arm64-v8a,armeabi-v7a]
"""
BADGING = """package: name='com.megacrit.sts2re' versionCode='117'
application-debuggable
launchable-activity: name='com.godot.game.GameSettingsActivity' label='Launcher'
"""


class DeviceSelectionTest(unittest.TestCase):
    def test_implicit_or_emulator_targets_are_never_accepted(self):
        for serial in ("", " ", "emulator-5554", "-d"):
            with self.subTest(serial=serial), self.assertRaises(DeviceError):
                Device(serial, PACKAGE)
        for prop in ("[ro.boot.qemu]: [1]", "[ro.kernel.qemu]: [1]",
                     "[ro.product.device]: [sdk_gphone64_arm64]", "[ro.boot.hardware]: [ranchu]"):
            with self.subTest(prop=prop), self.assertRaises(DeviceError):
                _identity(PHONE + prop)

    def test_reused_wireless_endpoint_does_not_identify_another_identical_phone(self):
        self.assertNotEqual(_identity(PHONE), _identity(PHONE.replace("92af", "9122")))
        with self.assertRaises(DeviceError):
            _identity(PHONE.replace("92af1214672be301", "null"))
        with self.assertRaises(DeviceError):
            _identity("10" + PHONE[1:])


class ArtifactTest(unittest.TestCase):
    def test_failed_pull_keeps_previous_complete_file_and_removes_partial_bytes(self):
        with tempfile.TemporaryDirectory() as root:
            dest = Path(root) / "trace.bin"
            dest.write_bytes(b"complete")
            with self.assertRaises(DeviceError), _artifact(dest) as stream:
                stream.write(b"partial")
                raise DeviceError("Disconnected")
            self.assertEqual(b"complete", dest.read_bytes())
            self.assertEqual([dest], list(Path(root).iterdir()))


class ImporterTest(unittest.TestCase):
    def test_mid_chunk_tunnel_loss_resumes_only_after_prefix_verification(self):
        payload = b'abcdefgh' * 170001
        for offset in (0, 65539, len(payload)):
            digest = hashlib.sha256(payload[:offset]).hexdigest()
            stream = io.BytesIO(payload)
            _resume_importer(stream, len(payload), f'{offset}\n{digest}  -')
            self.assertEqual(payload[:offset] + stream.read(), payload)
        for metadata in ('4\n' + hashlib.sha256(b'WRONG').hexdigest(), f'{len(payload) + 1} bad'):
            with self.assertRaises(DeviceError):
                _resume_importer(io.BytesIO(payload), len(payload), metadata)

    def test_package_filter_is_not_exact_and_install_directory_contains_equals(self):
        sibling = f"package:/data/app/~~key==/other/base.apk={PACKAGE}.dev\n"
        path = "/data/app/~~dir==/app-name==/base.apk"
        self.assertIsNone(_base_apk(sibling, PACKAGE))
        self.assertEqual(path, _base_apk(sibling + f"package:{path}={PACKAGE}\n", PACKAGE))
        with self.assertRaises(DeviceError):
            _base_apk("Error: package manager unavailable", PACKAGE)

    def test_renaming_the_direct_apk_cannot_bypass_importer_or_package_checks(self):
        with tempfile.TemporaryDirectory() as root:
            apk = Path(root) / "importer.apk"
            with zipfile.ZipFile(apk, "w") as archive:
                archive.writestr("assets/bootstrap.pck", b"bootstrap")
            _validate_importer(apk, PACKAGE, BADGING)
            for badging in (BADGING.replace(PACKAGE, PACKAGE + ".dev"),
                            BADGING.replace("GameSettingsActivity", "OtherLauncher"),
                            BADGING.replace("application-debuggable", "")):
                with self.subTest(badging=badging), self.assertRaises(DeviceError):
                    _validate_importer(apk, PACKAGE, badging)
            with zipfile.ZipFile(apk, "a") as archive:
                archive.writestr("assets/payload/SlayTheSpire2.zip", b"embedded")
            with self.assertRaises(DeviceError):
                _validate_importer(apk, PACKAGE, BADGING)


class AndroidStateTest(unittest.TestCase):
    def test_only_an_explicitly_nonsecure_lock_can_be_dismissed(self):
        self.assertTrue(_locked("  showing=true\n  secure=false\n"))
        self.assertFalse(_locked("  showing=false\n  secure=true\n  inputRestricted=false\n"))
        for policy in ("showing=true\nsecure=true", "showing=true", "showingAndNotOccluded=false",
                       "showing=true\nsecure=false\nmSimSecure=true",
                       "showing=false\nmInputRestricted=true\nsecure=true"):
            with self.subTest(policy=policy), self.assertRaises(DeviceError):
                _locked(policy)

    def test_new_keyguard_requires_current_owner_unlocked_and_sim_ready(self):
        trust = 'User "owner" (id=0, flags=0x4c13) (current): trustManaged=0, deviceLocked=0, isActiveUnlockRunning=0'
        policy = 'showing=true\ninputRestricted=true\nsimSecure=false'
        self.assertTrue(_locked(policy, trust))
        for bad in (trust.replace('id=0', 'id=10'), trust.replace('Locked=0', 'Locked=1'), trust.replace('(current)', '')):
            with self.assertRaises(DeviceError):
                _locked(policy, bad)
        with self.assertRaises(DeviceError):
            _locked(policy.replace('simSecure=false', 'simSecure=true'), trust)

    def test_display_transition_is_not_enough_and_always_on_is_asleep(self):
        self.assertFalse(_display_matches("mWakefulness=Awake\nDisplay Power: state=OFF", True))
        self.assertFalse(_display_matches("mWakefulness=Asleep\nmScreenState=ON", False))
        self.assertTrue(_display_matches("mWakefulness=Dozing\nmScreenState=DOZE_SUSPEND", False))
        with self.assertRaises(DeviceError):
            _display_matches("mWakefulness=Awake", True)

    def test_focus_must_be_the_exact_launcher_window_and_owner(self):
        target = f"{PACKAGE}/com.godot.game.GodotApp"
        self.assertTrue(_focused(f"  mCurrentFocus=Window{{abc u0 {target}}}", PACKAGE, "GodotApp"))
        for field in (f"mFocusedApp=ActivityRecord{{abc u0 {target}}}",
                      f"mCurrentFocus=Window{{abc u10 {target}}}",
                      f"mCurrentFocus=Window{{abc u0 {target}Settings}}",
                      f"mCurrentFocus=Window{{abc u0 other/{target}}}"):
            with self.subTest(field=field):
                self.assertFalse(_focused(field, PACKAGE, "GodotApp"))

    def test_scaled_battery_level_and_missing_thermal_readings(self):
        self.assertEqual((65, -2.1), _battery("  level: 130\n  scale: 200\n  temperature: -21\n"))
        for dump in ("level: 97\nscale: 100", "level: 0\nscale: 0\ntemperature: 342"):
            with self.subTest(dump=dump), self.assertRaises(DeviceError):
                _battery(dump)


if __name__ == "__main__":
    unittest.main()
