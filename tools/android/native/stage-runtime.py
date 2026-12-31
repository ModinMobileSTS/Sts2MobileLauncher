#!/usr/bin/env python3
"""Instrument staged render loops and pair optional ARM64 binaries with their GLThread handoff."""
import argparse
from copy import copy
import hashlib
import io
import os
import subprocess
from pathlib import Path
import shutil
import tempfile
import zipfile

HERE = Path(__file__).resolve().parent
ANDROID = HERE.parents[2] / 'android'
ENGINE = 'libgodot_android.so'
SPINE = 'libspine_godot.android.template_release.arm64.so'
MONO = {'libmonosgen-2.0.so', 'libmono-component-marshal-ilgen.so',
        'libmono-component-debugger.so', 'libmono-component-hot_reload.so',
        'libmono-component-diagnostics_tracing.so'}
BCL = {
    'GodotSharp.dll': '0e4897ecdfb31456a97c7d8028dfb8d7dbdc632e2f73fc9b438d7b266a139289',
    'System.Private.CoreLib.dll': '294891aabf9fb28435b3af2bf371660b3bfad166cfd6ef0095fcaa0369fe48ff',
    'MonoMod.Utils.dll': '0557563916172c0517314d669aaf1d996fb69af1710b2b9c99a481f28235b4f0',
}
TEMPLATE = {
    'jni/arm64-v8a/' + ENGINE: 'cfcc4d1feda70b268d0e08ae37e2d83a24369a59fce391cc0bf1c44e3be75052',
    'jni/arm64-v8a/libc++_shared.so': 'ad74bf43eb1fd576518168f664ad16a74e00eeda9595875c33dd87f6dd197869',
}


def digest(stream):
    h = hashlib.sha256()
    for block in iter(lambda: stream.read(1 << 20), b''):
        h.update(block)
    return h.hexdigest()


def hashes(directory, names):
    result = {}
    for name in names:
        with (directory / name).open('rb') as source:
            result[name] = digest(source)
    return result


def check_manifest(manifest, directory, names):
    # Compare exact `sha256sum` records. Never access a path from the manifest.
    expected = [f'{sha}  {name}' for name, sha in hashes(directory, names).items()]
    if sorted(manifest.read_text().splitlines()) != sorted(expected):
        raise ValueError(f'Stale or incomplete native build: {manifest}; rebuild from source')


def check_build(directory, libraries, recipe):
    if {f.name for f in directory.glob('*.so')} != libraries:
        raise ValueError(f'Unexpected native library set: {directory}')
    check_manifest(directory / 'recipe.sha256', HERE, recipe)
    check_manifest(directory / 'SHA256SUMS', directory, libraries)


def patch_swap(source, work, variant, custom):
    # Match the actual input-adapted template, not a recompiled Java engine.
    targets = {
        'org/godotengine/godot/GodotLib.class': '7c335a6e78ed0f24d0cab33832a1d91fe3cd1422727e2e09a1597d660994068f',
        'org/godotengine/godot/gl/GLSurfaceView$GLThread.class': 'ce593da3634675f1a035d5d749af863f5df5aafa946bbe2ce5aa98bbebdb3ad0',
        'org/godotengine/godot/vulkan/VkRenderer.class': {
            'release': '12f7dad198106fd4511bddc35d12c75452e13fb8ee31c3d7bcea8b03aefefe61',
            'debug': '09cf17b8b85003c383f78cb8b96053c9e8fa85718b5ada06b180f5c454bcad83',
        }[variant],
    }
    result = work / 'classes.jar'
    with zipfile.ZipFile(io.BytesIO(source)) as jar:
        if len(set(jar.namelist())) != len(jar.infolist()):
            raise ValueError('Duplicate Godot class entries')
        files = {}
        for entry, expected in targets.items():
            content = jar.read(entry)
            if hashlib.sha256(content).hexdigest() != expected:
                raise ValueError(f'Unsupported or already patched swap ABI: {entry}')
            files[entry] = work / Path(entry).name
            files[entry].write_bytes(content)
        subprocess.run([Path(os.environ['JAVA_HOME']) / 'bin/java', '--add-exports',
                        'java.base/jdk.internal.org.objectweb.asm=ALL-UNNAMED',
                        HERE / 'PatchGodotSwap.java', str(custom).lower(), *files.values()], check=True)
        with zipfile.ZipFile(result, 'w') as dst:
            for item in jar.infolist():
                replacement = files.get(item.filename)
                dst.writestr(copy(item), replacement.read_bytes() if replacement else jar.read(item))
    return result


def stage_aar(aar, variant, engine, output, notices):
    with zipfile.ZipFile(aar) as src, zipfile.ZipFile(output, 'w') as dst:
        for name, sha in (TEMPLATE.items() if engine else ()):
            with src.open(name) as lib:
                if src.namelist().count(name) != 1 or digest(lib) != sha:
                    raise ValueError(f'Unsupported Android template: {name}')
        if src.namelist().count('classes.jar') != 1:
            raise ValueError('Expected one Godot classes.jar')
        classes = patch_swap(src.read('classes.jar'), output.parent, variant, engine is not None)
        replacements = {'classes.jar': classes}
        if engine:
            replacements['jni/arm64-v8a/' + ENGINE] = engine
        for item in src.infolist():
            replacement = replacements.get(item.filename)
            data = replacement.open('rb') if replacement else src.open(item)
            with data, dst.open(copy(item), 'w') as target:
                shutil.copyfileobj(data, target, 1 << 20)
        for name, source in notices.items():
            dst.write(source, 'assets/native-licenses/' + name, compress_type=zipfile.ZIP_DEFLATED)


def stage(out, mode):
    for variant in ('debug', 'release'):
        if variant == 'release' and mode != 'template':
            continue
        template = ANDROID / 'libs' / variant / f'godot-lib.template_{variant}.aar'
        with tempfile.TemporaryDirectory(dir=template.parent) as tmp:
            output = Path(tmp) / template.name
            stage_aar(template, variant, None, output, {})
            output.replace(template)
    if mode == 'template':
        return
    release = ANDROID / 'libs/release'
    aar = release / 'godot-lib.template_release.aar'
    if hashes(ANDROID / 'assets/dotnet_bcl', BCL) != BCL:
        raise ValueError('Unsupported GodotSharp, CoreLib or MonoMod helper')
    has_coreclr = mode in ('coreclr', 'dual')
    engine = out / ('dual-godot' if has_coreclr else 'godot')
    patches = ['godot.patch', 'canvas.patch', 'frame-stages.patch', 'uid.patch', 'material-scan.patch',
               'noise-jobs.patch', 'particle-batches.patch', 'tree-trace.patch', 'deferred-release.patch',
               'particle-variants.patch', 'shader-trace.patch', 'shader-learning.patch']
    if has_coreclr:
        patches.append('coreclr.patch')
    patches.extend(['text-fallback.patch', 'mod-pack-scope.patch', 'canvas-primitive.patch', 'material-remap.patch', 'power-saving.patch',
                    'spine-atlas.patch', 'spine-mesh.patch', 'spine-stream-cache.patch', 'card-direct.patch',
                    'alpha-geometry.patch', 'particle-draw.patch', 'canvas-static.patch', 'canvas-replay.patch',
                    'clear-transition.patch', 'astc-bounds.patch', 'canvas-coverage.patch', 'frame-work.patch',
                    'canvas-idle.patch', 'selection-clip.patch', 'dock-mask.patch', 'particle-lifetime.patch',
                    'particle-alpha.patch', 'reduced-coverage.patch', 'card-ripple.patch', 'group-clear.patch'])
    patches.extend(['powervr-cache.patch', 'vulkan-descriptors.patch'])
    patches.extend(['stock-layers.patch', 'spine-contour.patch', 'particle-contour.patch', 'fx-buffer.patch',
                    'opaque-tiles.patch', 'direct-window.patch', 'adaptive-mips.patch'])
    patches.extend(['opensl-idle.patch', 'occlusion-budget.patch', 'shader-variants-cpu.patch', 'pck-read-batch.patch',
                    'mp3-batch.patch', 'canvas-dispatch.patch', 'tween-tail.patch', 'gles-multitex-batch.patch',
                    'power-shader-warmup.patch', 'line-reuse.patch', 'cpu-particle-display.patch', 'richtext-idle.patch',
                    'spine-slot-state.patch', 'gles-multitex-runs.patch', 'canvas-z-buckets.patch'])
    patches.extend(['refcount-unreference.patch', 'pck-directory.patch', 'startup-timing.patch'])
    patches.extend(['setup2-failure.patch', 'pck-open.patch', 'managed-binding.patch', 'window-lifecycle.patch', 'joy-lifecycle.patch'])
    check_build(engine, {ENGINE}, [*patches, 'apply-series.sh', 'build-godot.sh', 'PatchGodotSwap.java'])
    root = out.parent
    notices = {
        'Godot.txt': root / 'godot/LICENSE.txt',
        'Godot-third-party.txt': root / 'godot/COPYRIGHT.txt',
        'Swappy.txt': root / 'godot/thirdparty/swappy-frame-pacing/LICENSE',
    }
    if mode == 'dual':
        spine = out / 'spine'
        if {f.name for f in spine.glob('*.so')} != {SPINE}:
            raise ValueError('Rebuild the dual Spine extension with tools/android/native/build-spine.sh')
        check_manifest(spine / 'recipe.sha256', HERE, ['build-spine.sh', 'spine-profile.json', 'spine-skinning.patch',
                                                     'spine-pose.patch', 'spine-empty.patch', 'spine-retain.patch',
                                                     'spine-balance.patch', 'spine-cpu.patch', 'spine-wrapper-lifetime.patch',
                                                     'spine-skinning.h'])
        check_manifest(spine / 'SHA256SUMS', spine, [SPINE, 'Spine-Runtimes.txt', 'godot-cpp.txt'])
        notices.update({name: spine / name for name in ('Spine-Runtimes.txt', 'godot-cpp.txt')})
    if has_coreclr:
        import coreclr_runtime
        coreclr_runtime.stage(root, ANDROID, notices, mode == 'dual')
    if mode in ('full', 'dual'):
        check_build(out / 'mono', MONO, ['mono.patch', 'vm-trace.patch', 'prejit.patch', 'gc-schedule.patch',
                                        'jit-trace.patch', 'jit-learning.patch', 'apply-series.sh', 'build-mono.sh'])
        notices['Mono.txt'] = root / 'runtime/LICENSE.TXT'
        notices['Mono-third-party.txt'] = root / 'runtime/THIRD-PARTY-NOTICES.TXT'
    with tempfile.TemporaryDirectory(dir=release) as tmp:
        work = Path(tmp)
        stage_aar(aar, 'release', engine / ENGINE, work / aar.name, notices)
        if mode == 'dual':
            shutil.copyfile(spine / SPINE, work / SPINE)
            (work / SPINE).replace(release / 'arm64-v8a' / SPINE)
        if mode in ('full', 'dual'):
            for lib in MONO:
                shutil.copyfile(out / 'mono' / lib, work / lib)
            check_manifest(out / 'mono/SHA256SUMS', work, MONO)
            for lib in MONO:
                (work / lib).replace(release / 'arm64-v8a' / lib)
        (work / aar.name).replace(aar)
    print(f'Staged native release ({mode}) from {out}')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('out', type=Path, nargs='?')
    parser.add_argument('mode', choices=('template', 'godot', 'full', 'coreclr', 'dual'))
    args = parser.parse_args()
    if args.mode != 'template' and args.out is None:
        parser.error('custom runtime requires an output directory')
    stage(args.out, args.mode)
