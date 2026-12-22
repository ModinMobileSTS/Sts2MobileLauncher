#!/usr/bin/env python3
"""Consumer regressions for payload ZIP entry identity; fixtures contain no game data."""
from __future__ import annotations

import hashlib
import json
import struct
import subprocess
import sys
import tempfile
import unittest
import zipfile
from pathlib import Path

import build_android_body_zip as body


class PayloadZipEntryIdentityTest(unittest.TestCase):
    def setUp(self) -> None:
        self.temporary = tempfile.TemporaryDirectory(prefix="sts2-zip-identity-")
        self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name)
        self.dll = b"synthetic-managed-payload"
        self.release = {"version": "fixture-1", "commit": "fixture", "branch": "fixture"}
        self.files = {
            "SlayTheSpire2.pck": b"GDPCsynthetic-pck",
            "release_info.json": json.dumps(self.release).encode(),
            "data_sts2_windows_x86_64/sts2.dll": self.dll,
            "data_sts2_windows_x86_64/sts2.deps.json": json.dumps({
                "targets": {"fixture": {"FixtureAddon/1.0": {
                    "runtime": {"FixtureAddon.dll": {}}
                }}}
            }).encode(),
            "data_sts2_windows_x86_64/sts2.runtimeconfig.json": b"{}",
            "data_sts2_windows_x86_64/FixtureAddon.dll": b"synthetic-addon",
        }

    def archive(self, name: str, separator: str = "/", prefix: str = "") -> Path:
        path = self.root / name
        with zipfile.ZipFile(path, "w") as archive:
            for relative, content in self.files.items():
                archive.writestr((prefix + relative).replace("/", separator), content)
        return path

    def validate_cli(self, path: Path) -> dict:
        result = subprocess.run(
            [sys.executable, str(Path(__file__).with_name("validate_payload_zip.py")), str(path)],
            capture_output=True, text=True, check=False,
        )
        self.assertEqual(0, result.returncode, result.stderr)
        return json.loads(result.stdout)

    def test_backslash_cli_preserves_the_same_payload_identity(self) -> None:
        canonical = self.validate_cli(self.archive("canonical.zip"))
        alternate = self.validate_cli(self.archive("backslash.zip", "\\"))
        self.assertEqual(canonical["identity"], alternate["identity"])
        self.assertEqual(hashlib.sha256(self.dll).hexdigest(), alternate["identity"]["sts2_dll_sha256"])
        self.assertEqual(self.release, alternate["release_info"])

    def test_wrapped_backslash_dependencies_survive_repack(self) -> None:
        source = self.archive("wrapped.zip", "\\", "bundle/")
        checked = body.validate_pc_zip(source)
        self.assertEqual("bundle/", checked["entry_prefix"])
        self.assertEqual(hashlib.sha256(self.dll).hexdigest(), checked["sts2_dll_sha256"])
        keep = body.load_keep_data_basenames(source)
        self.assertIn("FixtureAddon.dll", keep)
        pck = self.root / "android.pck"
        pck.write_bytes(b"GDPCsynthetic-android-pck")
        output = self.root / "android.zip"
        body.package_zip(source, pck, output, {"fixture": True}, keep)
        with zipfile.ZipFile(output) as archive:
            self.assertEqual(b"synthetic-addon", archive.read("data_sts2_windows_x86_64/FixtureAddon.dll"))
            self.assertEqual(self.dll, archive.read("data_sts2_windows_x86_64/sts2.dll"))
            self.assertEqual(pck.read_bytes(), archive.read("SlayTheSpire2.pck"))
        exported = body.validate_output_zip(output)
        self.assertEqual("", exported["entry_prefix"])
        self.assertEqual(checked["sts2_dll_sha256"], exported["sts2_dll_sha256"])

    def test_ambiguous_names_cannot_choose_different_payloads(self) -> None:
        source = self.archive("ambiguous.zip")
        with zipfile.ZipFile(source, "a") as archive:
            archive.writestr("data_sts2_windows_x86_64\\sts2.dll", b"different-payload")
        with self.assertRaises(ValueError):
            body.validate_pc_zip(source)


class AndroidBodyResourceUidTest(unittest.TestCase):
    def setUp(self) -> None:
        temp = tempfile.TemporaryDirectory(prefix="sts2-uid-")
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.project = self.root / "project"
        self.project.mkdir()
        self.raw = self.root / "raw.pck"
        self.output = self.root / "filtered.pck"

    @staticmethod
    def cache_bytes(*entries: tuple[int, str]) -> bytes:
        result = bytearray(struct.pack("<I", len(entries)))
        for uid, path in entries:
            encoded = path.encode()
            result.extend(struct.pack("<QI", uid, len(encoded)))
            result.extend(encoded)
        return bytes(result)

    def write_pck(self, files: dict[str, bytes]) -> None:
        # Godot v3 pack, relative offsets. Keep this independent of the rewriter.
        data = bytearray()
        directory = bytearray(struct.pack("<I", len(files)))
        for name, content in files.items():
            key = name.encode()
            key += b"\0" * (-len(key) % 4)
            directory.extend(struct.pack("<I", len(key)) + key)
            directory.extend(struct.pack("<QQ16sI", len(data), len(content), hashlib.md5(content).digest(), 0))
            data.extend(content)
        header = struct.pack("<IIIIIIQQ16I", body.MAGIC, 3, 4, 5, 1, 2, 112, 112 + len(data), *([0] * 16))
        self.raw.write_bytes(header.ljust(112, b"\0") + data + directory)

    def test_import_backed_spine_and_converted_tres_restore_original_uids(self) -> None:
        imported = self.project / ".godot/imported"
        imported.mkdir(parents=True)
        atlas = ".godot/imported/a.spatlas"
        skeleton = ".godot/imported/a.spskel"
        (self.project / atlas).write_bytes(b"atlas")
        (self.project / skeleton).write_bytes(b"skeleton")
        # Recovered projects can have only the .import and cooked payload.
        (self.project / "a.atlas.import").write_text(f'[remap]\nuid="uid://b0"\npath="res://{atlas}"\n')
        (self.project / "a.skel.import").write_text(f'[remap]\nuid="uid://b1"\npath="res://{skeleton}"\n')
        (self.project / "角色.tres").write_text(
            '[gd_resource type="Resource" uid="uid://b2"]\n'
            '[ext_resource type="SpineAtlasResource" uid="uid://b0" path="res://a.atlas" id="1"]\n'
            '[ext_resource type="SpineSkeletonFileResource" path="res://a.skel" uid="uid://b1" id="2"]\n'
        )
        (self.project / "room.tscn").write_text(
            '[gd_scene format=3]\n'
            '[ext_resource type="Resource" path="res://角色.tres" uid="uid://b3" id="1"]\n'
            f'[ext_resource type="Resource" path="res://{atlas}" uid="uid://b4" id="2"]\n'
        )
        targets = {}
        body.synthesize_missing_uid_sidecars(self.project, targets)
        self.assertEqual("uid://b2\n", (self.project / "角色.tres.uid").read_text())
        cache = self.cache_bytes((7, "res://old.txt"), (7, "res://current.txt"))
        self.write_pck({
            "res://.godot/uid_cache.bin": cache,
            "角色.tres.remap": b'[remap]\npath="res://.godot/exported/data.res"\n',
            ".godot/exported/data.res": b"RSRC",
            "res://a.atlas.import": (self.project / "a.atlas.import").read_bytes(),
        })
        extras = body.collect_spine_pck_extra_files(self.project, self.project)
        body.rewrite_filtered_pck(self.raw, self.output, extras, targets)
        entries = body.read_pck(self.output).entries
        names = [body.pck_path_key(entry.path) for entry in entries]
        self.assertEqual(1, names.count("a.atlas.import"))
        self.assertTrue({atlas, skeleton, "a.skel.import"} <= set(names))
        entry, = [entry for entry in entries if body.pck_path_key(entry.path) == ".godot/uid_cache.bin"]
        content = self.output.read_bytes()[entry.offset:entry.offset + entry.size]
        self.assertEqual(hashlib.md5(content).digest(), entry.md5)
        self.assertEqual(7, struct.unpack_from("<I", content)[0])
        self.assertEqual(cache[4:], content[4:len(cache)])
        self.assertEqual({7: "current.txt", 59: "a.atlas", 60: "a.skel", 61: "角色.tres", 62: "角色.tres",
                          63: atlas}, body.read_uid_cache(content))

    def test_wrong_import_payload_is_not_rescued_by_an_unrelated_artifact(self) -> None:
        for missing in ("missing.spatlas", "wrong.spskel"):
            with self.subTest(missing=missing):
                self.write_pck({
                    "a.atlas.import": f'[remap]\nuid="uid://b"\npath="res://{missing}"\n'.encode(),
                    "unrelated.spatlas": b"atlas", "wrong.spskel": b"skeleton",
                })
                with self.assertRaises(body.BuildError):
                    body.rewrite_filtered_pck(self.raw, self.output, uid_targets={})

    def test_conflicting_or_corrupt_export_cache_is_not_overwritten(self) -> None:
        for cache in (self.cache_bytes((1, "res://other.tres")), struct.pack("<IQI", 1, 1, 999)):
            with self.subTest(cache=cache):
                self.write_pck({body.UID_CACHE: cache, "room.tres": b"[gd_resource]"})
                with self.assertRaises(body.BuildError):
                    body.rewrite_filtered_pck(self.raw, self.output, uid_targets={"room.tres": {"uid://b"}})

    def test_sidecars_never_escape_project_or_overwrite_existing_files(self) -> None:
        (self.project / "local.gd").touch()
        sidecar = self.project / "local.gd.uid"
        sidecar.write_text("uid://c\n")
        scene = self.project / "room.tscn"
        scene.write_text('[ext_resource uid="uid://b" path="res://local.gd"]\n')
        body.synthesize_missing_uid_sidecars(self.project)
        self.assertEqual("uid://c\n", sidecar.read_text())
        (self.root / "escaped.gd").touch()
        (self.project / "outside").symlink_to(self.root, target_is_directory=True)
        for path in ("../escaped.gd", "outside/escaped.gd"):
            scene.write_text(f'[ext_resource uid="uid://b" path="res://{path}"]\n')
            with self.assertRaises(body.BuildError):
                body.synthesize_missing_uid_sidecars(self.project)
            self.assertFalse((self.root / "escaped.gd.uid").exists())


if __name__ == "__main__":
    unittest.main()
