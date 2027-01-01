#!/usr/bin/env python3
"""Instrument staged render loops and pair custom binaries with their GLThread handoff."""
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

from native_recipes import MONO_PATCHES, SPINE_PATCHES, godot_patches, x64_recipe

HERE = Path(__file__).resolve().parent
ANDROID = HERE.parents[2] / 'android'
ENGINE = 'libgodot_android.so'
MONO = {'libmonosgen-2.0.so', 'libmono-component-marshal-ilgen.so',
        'libmono-component-debugger.so', 'libmono-component-hot_reload.so',
        'libmono-component-diagnostics_tracing.so'}
BCL = {
    'GodotSharp.dll': '0e4897ecdfb31456a97c7d8028dfb8d7dbdc632e2f73fc9b438d7b266a139289',
    'System.Private.CoreLib.dll': '294891aabf9fb28435b3af2bf371660b3bfad166cfd6ef0095fcaa0369fe48ff',
    'MonoMod.Utils.dll': '0557563916172c0517314d669aaf1d996fb69af1710b2b9c99a481f28235b4f0',
}
TEMPLATES = {
    'arm64-v8a': {
        ENGINE: 'cfcc4d1feda70b268d0e08ae37e2d83a24369a59fce391cc0bf1c44e3be75052',
        'libc++_shared.so': 'ad74bf43eb1fd576518168f664ad16a74e00eeda9595875c33dd87f6dd197869',
    },
    'x86_64': {
        ENGINE: '2b9a50b64328bf1c88a8430885dd0870c8b2db218763e120a792dacb141b5f74',
        'libc++_shared.so': '294e0ce4e88589103952c57c9484f917c26509d66170bc86d07d48f0fc879de4',
    },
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


def stage_aar(aar, variant, engine, output, notices, abi='arm64-v8a'):
    prefix = f'jni/{abi}/'
    with zipfile.ZipFile(aar) as src, zipfile.ZipFile(output, 'w') as dst:
        for filename, sha in (TEMPLATES[abi].items() if engine else ()):
            name = prefix + filename
            with src.open(name) as lib:
                if src.namelist().count(name) != 1 or digest(lib) != sha:
                    raise ValueError(f'Unsupported Android template: {name}')
        if src.namelist().count('classes.jar') != 1:
            raise ValueError('Expected one Godot classes.jar')
        classes = patch_swap(src.read('classes.jar'), output.parent, variant, engine is not None)
        replacements = {'classes.jar': classes}
        if engine:
            replacements[prefix + ENGINE] = engine
        for item in src.infolist():
            if abi == 'x86_64' and item.filename.startswith('jni/') and not item.filename.startswith(prefix):
                continue
            replacement = replacements.get(item.filename)
            data = replacement.open('rb') if replacement else src.open(item)
            with data, dst.open(copy(item), 'w') as target:
                shutil.copyfileobj(data, target, 1 << 20)
        for name, source in notices.items():
            dst.write(source, 'assets/native-licenses/' + name, compress_type=zipfile.ZIP_DEFLATED)


def stage(out, mode, *, x86_64=False):
    if x86_64:
        # An x64 build must never touch a developer's regular assets/libs, even
        # with exported build options or a manually invoked staging command.
        if (mode != 'dual' or ANDROID.parent.parent.name != 'x86_64' or
                ANDROID.parent.parent.parent.name != '.agent' or not ANDROID.parent.name.startswith('project.') or
                out.resolve() != ANDROID.parent.parent / 'native/out'):
            raise ValueError('Use the private x86_64 importer workspace')
    abi = 'x86_64' if x86_64 else 'arm64-v8a'
    spine_lib = 'libspine_godot.android.template_release.' + ('x86_64' if x86_64 else 'arm64') + '.so'
    for variant in (() if x86_64 else ('debug', 'release')):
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
    recipe = x64_recipe('dual-godot') if x86_64 else [*godot_patches(has_coreclr), 'apply-series.sh', 'build-godot.sh', 'PatchGodotSwap.java']
    check_build(engine, {ENGINE}, recipe)
    root = out.parent
    notices = {
        'Godot.txt': root / 'godot/LICENSE.txt',
        'Godot-third-party.txt': root / 'godot/COPYRIGHT.txt',
        'Swappy.txt': root / 'godot/thirdparty/swappy-frame-pacing/LICENSE',
    }
    if mode == 'dual':
        spine = out / 'spine'
        if {f.name for f in spine.glob('*.so')} != {spine_lib}:
            raise ValueError(f'Expected {spine_lib} in {spine}')
        recipe = x64_recipe('spine') if x86_64 else ['build-spine.sh', 'spine-profile.json', *SPINE_PATCHES, 'spine-skinning.h']
        check_manifest(spine / 'recipe.sha256', HERE, recipe)
        check_manifest(spine / 'SHA256SUMS', spine, [spine_lib, 'Spine-Runtimes.txt', 'godot-cpp.txt'])
        notices.update({name: spine / name for name in ('Spine-Runtimes.txt', 'godot-cpp.txt')})
    if x86_64:
        fmod = out / 'fmod'
        audio = {'libfmod.so', 'libfmodstudio.so', 'libGodotFmod.android.template_release.x86_64.so'}
        check_build(fmod, audio, ['x86_64/build-fmod.sh', 'x86_64/verify-fmod.py', 'fmod-profile.json',
                                  'fmod-audible.patch', 'fmod-io.patch', 'fmod-audible.h', 'fmod-io.h'])
        subprocess.run(['python3', HERE / 'x86_64/verify-fmod.py', '--manifest', os.environ['STS2_X86_64_FMOD_SHA256SUMS'],
                        '--output', fmod], check=True)
        native = release / abi
        native.mkdir()
        for lib in audio:
            shutil.copyfile(fmod / lib, native / lib)
    if has_coreclr:
        import coreclr_runtime
        coreclr_runtime.stage(root, ANDROID, notices, mode == 'dual', x86_64=x86_64)
    if mode in ('full', 'dual'):
        recipe = x64_recipe('mono') if x86_64 else [*MONO_PATCHES, 'apply-series.sh', 'build-mono.sh']
        check_build(out / 'mono', MONO, recipe)
        notices['Mono.txt'] = root / 'runtime/LICENSE.TXT'
        notices['Mono-third-party.txt'] = root / 'runtime/THIRD-PARTY-NOTICES.TXT'
    with tempfile.TemporaryDirectory(dir=release) as tmp:
        work = Path(tmp)
        stage_aar(aar, 'release', engine / ENGINE, work / aar.name, notices, abi)
        if mode == 'dual':
            shutil.copyfile(spine / spine_lib, work / spine_lib)
            (work / spine_lib).replace(release / abi / spine_lib)
        if mode in ('full', 'dual'):
            for lib in MONO:
                shutil.copyfile(out / 'mono' / lib, work / lib)
            check_manifest(out / 'mono/SHA256SUMS', work, MONO)
            for lib in MONO:
                (work / lib).replace(release / abi / lib)
        (work / aar.name).replace(aar)
    print(f'Staged native release ({mode}) from {out}')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('out', type=Path, nargs='?')
    parser.add_argument('mode', choices=('template', 'godot', 'full', 'coreclr', 'dual'))
    parser.add_argument('--x86-64', action='store_true')
    args = parser.parse_args()
    if args.mode != 'template' and args.out is None:
        parser.error('custom runtime requires an output directory')
    stage(args.out, args.mode, x86_64=args.x86_64)
