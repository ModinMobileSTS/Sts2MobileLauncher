#!/usr/bin/env python3
"""Check/apply/reverse the reviewed Godot 4.5.1 Vulkan pool source patch.

This changes source only, never fetches/builds a runtime, and needs Git but no
Python packages. Unknown and partially patched source trees fail closed.
"""
from __future__ import annotations

import argparse
from contextlib import contextmanager
import os
from pathlib import Path
import re
import shutil
import stat
import subprocess
import sys
import tempfile
import uuid

PATCH_PATH = Path(__file__).with_name("godot-patches") / "0001-vulkan-descriptor-pool-retry.patch"
TARGETS = (
    "drivers/vulkan/rendering_device_driver_vulkan.cpp",
    "drivers/vulkan/rendering_device_driver_vulkan.h",
)
_HUNK = re.compile(rb"@@ -(\d+)(?:,(\d+))? \+(\d+)(?:,(\d+))? @@(?: .*)?\r?\n?$")
_INDEX = re.compile(rb"index [0-9a-f]+\.\.[0-9a-f]+(?: 100644)?\r?\n?$")


def validate_patch(data: bytes) -> None:
    """Accept only ordinary textual hunks changing exactly the two fixed files.

    Git alone would also accept renames, mode changes, binary data or additional
    paths. This deliberately small grammar excludes all those operations.
    """
    lines = data.splitlines(keepends=True)
    i = 0
    seen: set[str] = set()
    while i < len(lines) and not lines[i].startswith(b"diff --git "):
        if lines[i].startswith((b"diff ", b"--- ", b"+++ ", b"@@", b"Index: ")):
            raise ValueError("unsupported patch preamble")
        i += 1
    while i < len(lines):
        header = lines[i].rstrip(b"\r\n")
        target = next((name for name in TARGETS if header ==
                       f"diff --git a/{name} b/{name}".encode("ascii")), None)
        if target is None or target in seen:
            raise ValueError("patch must change each approved target exactly once")
        seen.add(target)
        i += 1
        if i < len(lines) and _INDEX.fullmatch(lines[i]):
            i += 1
        expected = (f"--- a/{target}".encode(), f"+++ b/{target}".encode())
        for marker in expected:
            if i >= len(lines) or lines[i].rstrip(b"\r\n") != marker:
                raise ValueError("patch contains unsupported file metadata")
            i += 1
        hunks = 0
        while i < len(lines) and lines[i].startswith(b"@@"):
            match = _HUNK.fullmatch(lines[i])
            if match is None:
                raise ValueError("malformed patch hunk header")
            old_left = int(match[2]) if match[2] is not None else 1
            new_left = int(match[4]) if match[4] is not None else 1
            if old_left == 0 or new_left == 0:
                raise ValueError("patch may not add/delete a complete target")
            i += 1
            while old_left or new_left:
                if i >= len(lines):
                    raise ValueError("truncated patch hunk")
                prefix = lines[i][:1]
                if prefix not in (b" ", b"-", b"+"):
                    raise ValueError("unsupported or truncated patch hunk")
                old_left -= prefix in (b" ", b"-")
                new_left -= prefix in (b" ", b"+")
                if old_left < 0 or new_left < 0:
                    raise ValueError("incorrect patch hunk line counts")
                i += 1
            hunks += 1
        if not hunks:
            raise ValueError("patch target has no textual hunks")
        # git format-patch's optional signature trailer is not patch content.
        if i < len(lines) and lines[i].rstrip(b"\r\n") == b"-- ":
            if any(line.startswith((b"diff ", b"--- ", b"+++ ", b"@@")) for line in lines[i + 1:]):
                raise ValueError("unexpected patch content after signature")
            i = len(lines)
    if seen != set(TARGETS):
        raise ValueError("patch must modify exactly the approved cpp and header")


def _reject_links(path: Path, *, regular: bool = False) -> os.stat_result:
    """lstat every component *before* resolving links, including the root."""
    chain = list(reversed(path.parents)) + [path]
    last = None
    for component in chain:
        info = component.lstat()
        if stat.S_ISLNK(info.st_mode) or getattr(info, "st_file_attributes", 0) & getattr(stat, "FILE_ATTRIBUTE_REPARSE_POINT", 0x400):
            raise ValueError(f"symlink/junction/reparse point is not allowed: {component}")
        if component != path and not stat.S_ISDIR(info.st_mode):
            raise ValueError(f"non-directory source ancestor: {component}")
        last = info
    assert last is not None
    if regular:
        if not stat.S_ISREG(last.st_mode):
            raise ValueError(f"target is not a regular file: {path}")
        if last.st_nlink != 1:
            raise ValueError(f"hardlinked target is not allowed: {path}")
    elif not stat.S_ISDIR(last.st_mode):
        raise ValueError(f"source root is not a directory: {path}")
    return last


@contextmanager
def temporary_directory(prefix: str = "godot-vulkan-"):
    """Yield a Path; retain inherited Windows permissions under restricted tokens.

    Python 3.12's Windows mkdir(0700), used by tempfile.mkdtemp, replaces
    inherited permissions and can deny the very sandbox token creating it.
    Default mkdir mode preserves the administrator-controlled temp root ACL.
    No existing permissions are changed; POSIX keeps stdlib's private mode.
    """
    if not re.fullmatch(r"[A-Za-z0-9._-]+", prefix):
        raise ValueError("temporary directory prefix must be a simple name")
    if os.name != "nt":
        with tempfile.TemporaryDirectory(prefix=prefix) as temp:
            yield Path(temp)
        return
    parent = Path(os.path.abspath(tempfile.gettempdir()))
    _reject_links(parent)
    directory = parent / (prefix + uuid.uuid4().hex)
    if not directory.is_absolute() or directory.parent != parent:
        raise ValueError("invalid temporary directory path")
    directory.mkdir()  # Default mode: inherit, do not rewrite Windows ACLs.
    created = _reject_links(directory)
    try:
        yield directory
    finally:
        # Never recursively delete a replacement path or a link inserted by
        # another actor; remove only the absolute directory this call created.
        current = _reject_links(directory)
        if (current.st_dev, current.st_ino) != (created.st_dev, created.st_ino):
            raise RuntimeError("temporary directory identity changed; refusing cleanup")
        shutil.rmtree(directory)


def _snapshot(root: Path) -> dict[str, tuple[bytes, tuple[int, ...]]]:
    _reject_links(root)
    result = {}
    for name in TARGETS:
        target = root / name
        info = _reject_links(target, regular=True)
        # Compare identity as well as content around the preflight checks.
        identity = (info.st_dev, info.st_ino, info.st_nlink, info.st_size, info.st_mtime_ns)
        result[name] = (target.read_bytes(), identity)
    return result


def _git(git: str, root: Path, patch: Path, scratch: Path, *flags: str) -> tuple[int, str]:
    env = {key: value for key, value in os.environ.items()
           if not key.upper().startswith("GIT_")}
    env.update(GIT_CONFIG_NOSYSTEM="1", GIT_CONFIG_GLOBAL=os.devnull, GIT_ATTR_NOSYSTEM="1",
               GIT_CEILING_DIRECTORIES=str(root.parent))
    command = [git, "-C", str(root), "-c", "core.autocrlf=false", "-c", "apply.whitespace=nowarn",
               "apply", *flags, "--", str(patch)]
    # Do not use PIPE: confined Windows processes cannot open named pipes.
    with (scratch / "stdout").open("wb") as out, (scratch / "stderr").open("wb") as err:
        try:
            process = subprocess.run(command, cwd=scratch, env=env, stdin=subprocess.DEVNULL,
                                     stdout=out, stderr=err, timeout=30, check=False)
        except subprocess.TimeoutExpired as exc:
            raise RuntimeError("git apply timed out") from exc
    message = ((scratch / "stderr").read_bytes() + (scratch / "stdout").read_bytes()).decode("utf-8", "replace").strip()
    return process.returncode, message


def run_patch(source_root: Path, action: str = "check") -> str:
    """Return 'pristine'/'applied'; apply/reverse are idempotent.

    The caller must not concurrently edit or replace the source tree. The
    preflight identity/content check detects ordinary concurrent edits, not
    adversarial filesystem races (Git has no no-follow transactional API).
    """
    if action not in ("check", "apply", "reverse"):
        raise ValueError(f"unknown patch action: {action}")
    # abspath normalizes '..' without following a final or ancestor symlink.
    # Check the lexical input too: '..' must not hide traversal through a link.
    supplied = Path(source_root)
    if not supplied.is_absolute():
        supplied = Path.cwd() / supplied
    if not supplied.is_absolute():
        raise ValueError("drive-relative source roots are not supported")
    _reject_links(supplied)
    root = Path(os.path.abspath(supplied))
    before = _snapshot(root)
    # The launcher checkout may materialize text files as CRLF on Windows
    # (`core.autocrlf=true`), while the upstream Godot sources are LF.  Git's
    # patch matcher treats the line ending as part of the context, so always
    # hand it a canonical LF patch without changing the reviewed patch on disk.
    data = PATCH_PATH.read_bytes().replace(b"\r\n", b"\n")
    validate_patch(data)
    git = shutil.which("git")
    if git is None:
        raise RuntimeError("Git is required; no source files were changed")
    with temporary_directory(prefix="godot-vulkan-patch-") as scratch:
        patch = scratch / "reviewed.patch"
        patch.write_bytes(data)
        forward, forward_log = _git(git, root, patch, scratch, "--check")
        reverse, reverse_log = _git(git, root, patch, scratch, "--reverse", "--check")
        if _snapshot(root) != before:
            raise RuntimeError("source files changed during preflight; refusing to write")
        if forward == 0 and reverse != 0:
            state = "pristine"
        elif reverse == 0 and forward != 0:
            state = "applied"
        else:
            raise RuntimeError("unknown or partially patched source; refusing to write\n"
                               f"forward check: {forward_log or forward}\n"
                               f"reverse check: {reverse_log or reverse}")
        if action == "check" or (action == "apply" and state == "applied") or (action == "reverse" and state == "pristine"):
            return state
        flags = ("--reverse",) if action == "reverse" else ()
        code, message = _git(git, root, patch, scratch, *flags)
        if code:
            raise RuntimeError(f"git apply failed ({code}): {message}")
        return "pristine" if action == "reverse" else "applied"


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("source_root", type=Path, help="Godot 4.5.1 source root (Git repository not required)")
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--check", dest="action", action="store_const", const="check", help="read-only check (default)")
    mode.add_argument("--apply", dest="action", action="store_const", const="apply")
    mode.add_argument("--reverse", dest="action", action="store_const", const="reverse")
    parser.set_defaults(action="check")
    args = parser.parse_args(argv)
    try:
        print(run_patch(args.source_root, args.action))
    except (OSError, ValueError, RuntimeError) as exc:
        print(f"error: {exc}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
