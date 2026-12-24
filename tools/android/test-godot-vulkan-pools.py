#!/usr/bin/env python3
"""Offline patch/CLI regression; no Godot build, Vulkan loader or GPU is used.

Fixtures reconstruct only old hunk text with padding, NOT a full upstream tree.
The separate extracted-C++ harness tests the patched native allocation code.
"""
from __future__ import annotations

import importlib.util
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import unittest
from unittest import mock

sys.dont_write_bytecode = True
SCRIPT = Path(__file__).with_name("patch-godot-vulkan-pools.py")
spec = importlib.util.spec_from_file_location("vulkan_pool_patch", SCRIPT)
assert spec is not None and spec.loader is not None
patcher = importlib.util.module_from_spec(spec)
spec.loader.exec_module(patcher)
HUNK = re.compile(rb"@@ -(\d+)(?:,(\d+))? \+(\d+)(?:,(\d+))? @@")


def patch_fixture(data: bytes) -> tuple[dict[str, bytes], list[tuple[str, int, list[bytes], list[bytes]]]]:
    """Reconstruct actual old hunk bytes at their original line numbers."""
    # The patch runner canonicalizes CRLF checkouts before invoking Git. Keep
    # synthetic source fixtures in the same LF form as upstream Godot.
    data = data.replace(b"\r\n", b"\n")
    patcher.validate_patch(data)
    lines = data.splitlines(keepends=True)
    files: dict[str, list[bytes]] = {}
    hunks = []
    target = None
    i = 0
    while i < len(lines):
        if lines[i].startswith(b"diff --git "):
            target = lines[i].decode("ascii").split(" b/", 1)[1].strip()
            files[target] = []
        match = HUNK.match(lines[i])
        if match is None:
            i += 1
            continue
        assert target is not None
        start = int(match[1]) - 1
        old_left = int(match[2]) if match[2] is not None else 1
        new_left = int(match[4]) if match[4] is not None else 1
        old, new = [], []
        i += 1
        while old_left or new_left:
            line = lines[i]
            if line[:1] in (b" ", b"-"):
                old.append(line[1:])
                old_left -= 1
            if line[:1] in (b" ", b"+"):
                new.append(line[1:])
                new_left -= 1
            i += 1
        output = files[target]
        if len(output) > start:
            raise AssertionError("overlapping fixture hunks are unsupported")
        while len(output) < start:
            output.append(f"// synthetic non-Godot padding {len(output) + 1}\n".encode())
        output.extend(old)
        hunks.append((target, start, old, new))
    return {name: b"".join(lines) + b"// synthetic fixture tail\n" for name, lines in files.items()}, hunks


class PatchTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        if shutil.which("git") is None:
            raise RuntimeError("Git is required for the offline integration regression")
        cls.patch = patcher.PATCH_PATH.read_bytes()
        cls.baseline, cls.hunks = patch_fixture(cls.patch)

    def setUp(self) -> None:
        self.temp = patcher.temporary_directory(prefix="godot-pool-tests-")
        self.work = self.temp.__enter__()
        self.addCleanup(self.temp.__exit__, None, None, None)
        self.root = self.work / "source space 中文 & literal"
        for name, content in self.baseline.items():
            path = self.root / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(content)
        self.sentinel = self.root / "unrelated.txt"
        self.sentinel.write_bytes(b"unrelated local edits\n")

    def contents(self) -> dict[str, bytes]:
        return {path.relative_to(self.root).as_posix(): path.read_bytes()
                for path in self.root.rglob("*") if path.is_file()}

    def assert_rejected_unchanged(self) -> None:
        before = self.contents()
        for action in ("check", "apply", "reverse"):
            with self.subTest(action=action):
                with self.assertRaises((ValueError, RuntimeError, OSError)):
                    patcher.run_patch(self.root, action)
                self.assertEqual(before, self.contents())

    def test_release_patch_changes_only_two_expected_files(self) -> None:
        self.assertEqual(set(self.baseline), set(patcher.TARGETS))
        self.assertGreaterEqual(len(self.hunks), 2)
        patcher.validate_patch(self.patch)

    def test_check_is_read_only(self) -> None:
        before = self.contents()
        metadata = {name: (self.root / name).stat().st_mtime_ns for name in patcher.TARGETS}
        self.assertEqual("pristine", patcher.run_patch(self.root))
        self.assertEqual(before, self.contents())
        self.assertEqual(metadata, {name: (self.root / name).stat().st_mtime_ns for name in patcher.TARGETS})

    def test_apply_reverse_and_idempotence_without_git_repository(self) -> None:
        self.assertFalse((self.root / ".git").exists())
        before = self.contents()
        self.assertEqual("pristine", patcher.run_patch(self.root, "reverse"))
        self.assertEqual(before, self.contents())
        self.assertEqual("applied", patcher.run_patch(self.root, "apply"))
        applied = self.contents()
        for name in patcher.TARGETS:
            self.assertNotEqual(before[name], applied[name])
        self.assertEqual(before["unrelated.txt"], applied["unrelated.txt"])
        self.assertEqual("applied", patcher.run_patch(self.root, "check"))
        self.assertEqual("applied", patcher.run_patch(self.root, "apply"))
        self.assertEqual(applied, self.contents())
        self.assertEqual("pristine", patcher.run_patch(self.root, "reverse"))
        self.assertEqual(before, self.contents())
        self.assertEqual("pristine", patcher.run_patch(self.root, "reverse"))
        self.assertEqual(before, self.contents())

    def test_apply_in_real_git_repository_without_commit(self) -> None:
        with (self.work / "git-init.log").open("wb") as log:
            result = subprocess.run([shutil.which("git"), "-C", str(self.root), "init"],
                                    stdin=subprocess.DEVNULL, stdout=log, stderr=log, timeout=30)
        self.assertEqual(result.returncode, 0)
        self.assertEqual("applied", patcher.run_patch(self.root, "apply"))
        self.assertEqual("pristine", patcher.run_patch(self.root, "reverse"))
        for name in patcher.TARGETS:
            self.assertEqual(self.baseline[name], (self.root / name).read_bytes())

    def test_nested_source_does_not_discover_or_modify_parent_repository(self) -> None:
        for name in patcher.TARGETS:
            parent_target = self.work / name
            parent_target.parent.mkdir(parents=True, exist_ok=True)
            parent_target.write_bytes(b"parent repository sentinel, do not touch\n")
        with (self.work / "parent-git-init.log").open("wb") as log:
            result = subprocess.run([shutil.which("git"), "-C", str(self.work), "init"],
                                    stdin=subprocess.DEVNULL, stdout=log, stderr=log, timeout=30)
        self.assertEqual(0, result.returncode)
        self.assertEqual("pristine", patcher.run_patch(self.root))
        self.assertEqual("applied", patcher.run_patch(self.root, "apply"))
        for name in patcher.TARGETS:
            self.assertNotEqual(self.baseline[name], (self.root / name).read_bytes())
            self.assertEqual(b"parent repository sentinel, do not touch\n", (self.work / name).read_bytes())
        self.assertEqual("pristine", patcher.run_patch(self.root, "reverse"))
        for name in patcher.TARGETS:
            self.assertEqual(self.baseline[name], (self.root / name).read_bytes())

    def test_each_half_applied_file_fails_closed(self) -> None:
        for restored in patcher.TARGETS:
            with self.subTest(restored=restored):
                for name, content in self.baseline.items():
                    (self.root / name).write_bytes(content)
                patcher.run_patch(self.root, "apply")
                (self.root / restored).write_bytes(self.baseline[restored])
                self.assert_rejected_unchanged()

    def test_one_applied_hunk_fails_closed(self) -> None:
        target, start, old, new = next(hunk for hunk in self.hunks if hunk[2] != hunk[3])
        lines = self.baseline[target].splitlines(keepends=True)
        self.assertEqual(old, lines[start:start + len(old)])
        lines[start:start + len(old)] = new
        (self.root / target).write_bytes(b"".join(lines))
        self.assert_rejected_unchanged()

    def test_unknown_context_and_missing_target_fail_closed(self) -> None:
        for name in patcher.TARGETS:
            with self.subTest(target=name):
                (self.root / name).write_bytes(b"not a supported source revision\n")
                self.assert_rejected_unchanged()
                (self.root / name).write_bytes(self.baseline[name])
        missing = self.root / patcher.TARGETS[1]
        missing.unlink()
        self.assert_rejected_unchanged()

    def test_target_directory_is_rejected(self) -> None:
        target = self.root / patcher.TARGETS[0]
        target.unlink()
        target.mkdir()
        self.assert_rejected_unchanged()

    def test_external_edits_outside_hunks_are_preserved(self) -> None:
        name = patcher.TARGETS[0]
        path = self.root / name
        external = b"// external local change, must survive both directions\n"
        path.write_bytes(path.read_bytes() + external)
        before = self.contents()
        patcher.run_patch(self.root, "apply")
        self.assertTrue(path.read_bytes().endswith(external))
        patcher.run_patch(self.root, "reverse")
        self.assertEqual(before, self.contents())

    def test_unrelated_current_directory_and_cli_default(self) -> None:
        other = self.work / "unrelated cwd"
        other.mkdir()
        with (self.work / "cli-out").open("wb") as out, (self.work / "cli-err").open("wb") as err:
            result = subprocess.run([sys.executable, "-B", str(SCRIPT), str(self.root)], cwd=other,
                                    stdin=subprocess.DEVNULL, stdout=out, stderr=err, timeout=30)
        self.assertEqual(0, result.returncode, (self.work / "cli-err").read_text())
        self.assertEqual("pristine", (self.work / "cli-out").read_text().strip())
        self.assertEqual([], list(other.iterdir()))
        self.assertEqual(self.baseline[patcher.TARGETS[0]], (self.root / patcher.TARGETS[0]).read_bytes())

    def test_git_argv_and_redirects_are_safe(self) -> None:
        real_run = subprocess.run
        calls = []
        def run(command, **kwargs):
            calls.append(command)
            self.assertEqual(command[1:3], ["-C", str(self.root)])
            self.assertEqual(kwargs["stdin"], subprocess.DEVNULL)
            self.assertNotEqual(kwargs["stdout"], subprocess.PIPE)
            self.assertNotEqual(kwargs["stderr"], subprocess.PIPE)
            self.assertNotIn("shell", kwargs)
            self.assertNotIn("--unsafe-paths", command)
            self.assertNotIn("--reject", command)
            self.assertEqual(command[-2], "--")
            return real_run(command, **kwargs)
        with mock.patch.object(patcher.subprocess, "run", side_effect=run):
            self.assertEqual("pristine", patcher.run_patch(self.root))
        self.assertEqual(2, len(calls))
        self.assertIn("--check", calls[0])
        self.assertIn("--reverse", calls[1])

    def test_ambiguous_dual_success_is_rejected(self) -> None:
        with mock.patch.object(patcher, "_git", return_value=(0, "")):
            self.assert_rejected_unchanged()

    def test_git_missing_is_an_error(self) -> None:
        with mock.patch.object(patcher.shutil, "which", return_value=None):
            self.assert_rejected_unchanged()

    def test_invalid_action_does_not_run_git(self) -> None:
        with mock.patch.object(patcher, "_git") as git:
            with self.assertRaises(ValueError):
                patcher.run_patch(self.root, "anything")
            git.assert_not_called()

    def test_concurrent_change_during_preflight_is_not_overwritten(self) -> None:
        real_git = patcher._git
        path = self.root / patcher.TARGETS[0]
        changed = self.baseline[patcher.TARGETS[0]] + b"// concurrent edit\n"
        count = 0
        def git(*args):
            nonlocal count
            result = real_git(*args)
            count += 1
            if count == 2:
                path.write_bytes(changed)
            return result
        with mock.patch.object(patcher, "_git", side_effect=git):
            with self.assertRaisesRegex(RuntimeError, "changed during preflight"):
                patcher.run_patch(self.root, "apply")
        self.assertEqual(changed, path.read_bytes())
        self.assertEqual(self.baseline[patcher.TARGETS[1]], (self.root / patcher.TARGETS[1]).read_bytes())

    def test_patch_target_injection_and_metadata_rejected(self) -> None:
        bad_patches = [
            self.patch.replace(b"rendering_device_driver_vulkan.cpp", b"../../outside.cpp"),
            self.patch.replace(b"rendering_device_driver_vulkan.h", b"--output=outside.h"),
            self.patch + b"diff --git a/extra b/extra\n--- a/extra\n+++ b/extra\n@@ -1 +1 @@\n-a\n+b\n",
            self.patch.replace(b"--- a/", b"new file mode 120000\n--- a/", 1),
            self.patch.replace(b"--- a/", b"rename from outside\n--- a/", 1),
            self.patch[:self.patch.index(b"@@") + 2],
            b"--- a/outside\n+++ b/outside\n@@ -1 +1 @@\n-a\n+b\n" + self.patch,
        ]
        path = self.work / "invalid.patch"
        for index, data in enumerate(bad_patches):
            with self.subTest(index=index):
                path.write_bytes(data)
                with mock.patch.object(patcher, "PATCH_PATH", path), mock.patch.object(patcher, "_git") as git:
                    self.assert_rejected_unchanged()
                    git.assert_not_called()

    def _symlink(self, target: Path, link: Path, directory: bool = False) -> None:
        try:
            link.symlink_to(target, target_is_directory=directory)
        except (OSError, NotImplementedError) as exc:
            self.skipTest(f"symlink creation unavailable: {exc}")

    def test_target_symlink_is_rejected(self) -> None:
        target = self.root / patcher.TARGETS[0]
        outside = self.work / "outside.cpp"
        outside.write_bytes(target.read_bytes())
        target.unlink()
        self._symlink(outside, target)
        before = outside.read_bytes()
        self.assert_rejected_unchanged()
        self.assertEqual(before, outside.read_bytes())

    def test_broken_target_symlink_is_rejected(self) -> None:
        target = self.root / patcher.TARGETS[1]
        target.unlink()
        self._symlink(self.work / "missing", target)
        self.assert_rejected_unchanged()
        self.assertFalse((self.work / "missing").exists())

    def test_source_root_symlink_is_rejected(self) -> None:
        alias = self.work / "alias"
        self._symlink(self.root, alias, directory=True)
        before = self.contents()
        for action in ("check", "apply", "reverse"):
            with self.assertRaises(ValueError):
                patcher.run_patch(alias, action)
        self.assertEqual(before, self.contents())

    def test_internal_ancestor_symlink_is_rejected(self) -> None:
        original = self.root / "drivers"
        moved = self.work / "outside-drivers"
        original.rename(moved)
        self._symlink(moved, original, directory=True)
        for action in ("check", "apply", "reverse"):
            with self.assertRaises(ValueError):
                patcher.run_patch(self.root, action)
        for name in patcher.TARGETS:
            self.assertEqual(self.baseline[name], (self.root / name).read_bytes())

    def test_hardlinked_targets_are_rejected(self) -> None:
        for name in patcher.TARGETS:
            target = self.root / name
            outside = self.work / (target.name + ".hardlink")
            try:
                os.link(target, outside)
            except (OSError, NotImplementedError) as exc:
                self.skipTest(f"hardlink creation unavailable: {exc}")
            before = outside.read_bytes()
            self.assert_rejected_unchanged()
            self.assertEqual(before, outside.read_bytes())
            outside.unlink()

    @unittest.skipUnless(os.name == "nt", "Windows junction-specific regression")
    def test_junction_root_is_rejected(self) -> None:
        alias = self.work / "junction"
        with (self.work / "mklink.log").open("wb") as log:
            result = subprocess.run(["cmd", "/d", "/c", "mklink", "/J", str(alias), str(self.root)],
                                    stdin=subprocess.DEVNULL, stdout=log, stderr=log, timeout=30)
        if result.returncode:
            self.skipTest("junction creation unavailable: " + (self.work / "mklink.log").read_text(errors="replace"))
        before = self.contents()
        for action in ("check", "apply", "reverse"):
            with self.assertRaises(ValueError):
                patcher.run_patch(alias, action)
        self.assertEqual(before, self.contents())


if __name__ == "__main__":
    unittest.main(verbosity=2)
