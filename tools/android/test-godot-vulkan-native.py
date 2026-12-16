#!/usr/bin/env python3
"""Optional host C++ regression for real patched Godot allocation/pool methods.

Only temporary copies are patched. No engine, Vulkan SDK, GPU or Python packages
are required. Missing source/compiler is explicitly SKIP, not a behavioral pass.
Allocation uses stubbed pool helpers; separate complete helper/reset methods use
container API-shape adapters and fake Vulkan. This is not a full-engine/driver test.
"""
from __future__ import annotations

import argparse
import importlib.util
import os
from pathlib import Path
import shutil
import subprocess
import sys

START = "\t// Need a descriptor pool."
END = "\n\tfor (uint32_t i = 0; i < writes_amount; i++) {"
PLACEHOLDER = "// @STS2_ALLOCATION_BLOCK@"


def extract_block(source: str) -> str:
    if source.count(START) != 1:
        raise ValueError("expected exactly one original descriptor allocation anchor")
    start = source.index(START)
    end = source.find(END, start)
    if end < 0:
        raise ValueError("missing original descriptor update loop after allocation")
    return source[start:end]


def extract_method(source: str, return_type: str, name: str) -> str:
    """Extract an unchanged complete Godot method, including signature.

    Godot method closing braces are column-zero; nested braces are indented.
    Anchors are deliberately exact and extraction fails closed on source drift.
    """
    anchor = f"{return_type} RenderingDeviceDriverVulkan::{name}("
    if source.count(anchor) != 1:
        raise ValueError(f"expected exactly one method anchor: {name}")
    start = source.index(anchor)
    end = source.find("\n}", start)
    if end < 0:
        raise ValueError(f"missing method closing brace: {name}")
    return source[start:end + 2]


def run_logged(command: list[str], cwd: Path, name: str,
               env: dict[str, str] | None = None) -> None:
    """Avoid named-pipe stdio, including when running inside the Windows sandbox."""
    stdout = cwd / (name + ".stdout.log")
    stderr = cwd / (name + ".stderr.log")
    with stdout.open("wb") as out, stderr.open("wb") as err:
        result = subprocess.run(command, cwd=cwd, stdin=subprocess.DEVNULL,
                                stdout=out, stderr=err, env=env, timeout=120, check=False)
    for log in (stdout, stderr):
        text = log.read_text(encoding="utf-8", errors="replace")
        if text:
            print(text, end="" if text.endswith("\n") else "\n")
    if result.returncode:
        raise RuntimeError(f"{name} failed (exit {result.returncode})")


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--source-root", type=Path,
                        help="Godot 4.5.1 pristine or already-patched source root")
    parser.add_argument("--compiler", type=Path,
                        help="explicit C++ compiler executable (zig/zig.exe uses the c++ subcommand)")
    parser.add_argument("--require-compiler", action="store_true",
                        help="fail instead of SKIP when native execution is unavailable (CI)")
    args = parser.parse_args(argv)
    if args.source_root is None:
        print("FAIL: --require-compiler also requires --source-root." if args.require_compiler
              else "SKIP: --source-root not supplied; native behavior was NOT tested.")
        return 1 if args.require_compiler else 0
    here = Path(__file__).resolve().parent
    try:
        # Do not leave import bytecode in the checkout.
        sys.dont_write_bytecode = True
        spec = importlib.util.spec_from_file_location(
            "godot_vulkan_patch", here / "patch-godot-vulkan-pools.py")
        if spec is None or spec.loader is None:
            raise RuntimeError("cannot load patch helper")
        helper = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(helper)
        with helper.temporary_directory(prefix="godot-vulkan-native-") as scratch:
            for relative in helper.TARGETS:
                target = scratch / relative
                target.parent.mkdir(parents=True, exist_ok=True)
                shutil.copyfile(args.source_root / relative, target)
            helper.run_patch(scratch, "apply")
            source = (scratch / "drivers/vulkan/rendering_device_driver_vulkan.cpp").read_text(encoding="utf-8")
            block = extract_block(source)
            template = (here / "tests/VulkanDescriptorPool.Tests/harness.cpp").read_text(encoding="utf-8")
            if template.count(PLACEHOLDER) != 1:
                raise ValueError("expected exactly one harness placeholder")
            generated = scratch / "harness.cpp"
            generated.write_text(template.replace(PLACEHOLDER, block), encoding="utf-8")
            methods = "\n\n".join(extract_method(source, result, name) for result, name in (
                ("VkDescriptorPool", "_descriptor_set_pool_find_or_create"),
                ("void", "_descriptor_set_pool_unreference"),
                ("void", "linear_uniform_set_pools_reset"),
            ))
            pool_template = (here / "tests/VulkanDescriptorPool.Tests/pool_helpers.cpp").read_text(encoding="utf-8")
            pool_placeholder = "// @STS2_POOL_METHODS@"
            if pool_template.count(pool_placeholder) != 1:
                raise ValueError("expected exactly one pool-method harness placeholder")
            pool_generated = scratch / "pool_helpers.cpp"
            pool_generated.write_text(pool_template.replace(pool_placeholder, methods), encoding="utf-8")
            compiler = (str(args.compiler.resolve()) if args.compiler is not None else
                        next((path for name in ("clang++", "g++", "c++")
                              if (path := shutil.which(name))), None))
            if args.compiler is not None and not args.compiler.is_file():
                raise ValueError(f"compiler executable does not exist: {args.compiler}")
            if compiler is None:
                if args.require_compiler:
                    raise RuntimeError("no clang++/g++/c++ on PATH; native execution required")
                print("SKIP: no clang++/g++/c++ on PATH; patch and extraction checked, "
                      "native behavior was NOT tested.")
                return 0
            binary = scratch / ("vulkan-tests.exe" if sys.platform == "win32" else "vulkan-tests")
            compiler_command = [compiler]
            compiler_env = None
            if Path(compiler).name.lower() in ("zig", "zig.exe"):
                compiler_command.append("c++")
                # Zig otherwise writes its global cache under the user profile.
                # Keep all native-test artifacts inside the managed scratch tree.
                compiler_env = dict(os.environ, ZIG_LOCAL_CACHE_DIR=str(scratch / "zig-local-cache"),
                                    ZIG_GLOBAL_CACHE_DIR=str(scratch / "zig-global-cache"))
            run_logged([*compiler_command, "-std=c++17", "-Wall", "-Wextra",
                        str(generated), "-o", str(binary)], scratch, "compile", compiler_env)
            run_logged([str(binary)], scratch, "behavior")
            print("PASS: real patched C++ allocation block behavior (stubbed pool/Vulkan APIs).")
            pool_binary = scratch / ("pool-tests.exe" if sys.platform == "win32" else "pool-tests")
            run_logged([*compiler_command, "-std=c++17", "-Wall", "-Wextra",
                        str(pool_generated), "-o", str(pool_binary)], scratch, "compile-pools", compiler_env)
            run_logged([str(pool_binary)], scratch, "behavior-pools")
            print("PASS: complete extracted C++ pool-helper/reset methods (container adapters/fake Vulkan).")
        return 0
    except (OSError, ValueError, RuntimeError, subprocess.SubprocessError) as exc:
        print(f"FAIL: {exc}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
