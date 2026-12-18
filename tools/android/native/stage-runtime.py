#!/usr/bin/env python3
"""Replace only the staged release ARM64 binaries from a trusted local build."""
import argparse
from copy import copy
import hashlib
from pathlib import Path
import shutil
import tempfile
import zipfile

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


def replace_engine(aar, engine, output, notices):
    with zipfile.ZipFile(aar) as src, zipfile.ZipFile(output, 'w') as dst:
        for name, sha in TEMPLATE.items():
            with src.open(name) as lib:
                if src.namelist().count(name) != 1 or digest(lib) != sha:
                    raise ValueError(f'Unsupported Android template: {name}')
        for item in src.infolist():
            data = engine.open('rb') if item.filename == 'jni/arm64-v8a/' + ENGINE else src.open(item)
            with data, dst.open(copy(item), 'w') as target:
                shutil.copyfileobj(data, target, 1 << 20)
        for name, source in notices.items():
            dst.write(source, 'assets/native-licenses/' + name, compress_type=zipfile.ZIP_DEFLATED)


def stage(out, mode):
    release = ANDROID / 'libs/release'
    aar = release / 'godot-lib.template_release.aar'
    if hashes(ANDROID / 'assets/dotnet_bcl', BCL) != BCL:
        raise ValueError('Unsupported GodotSharp, CoreLib or MonoMod helper')
    check_build(out / 'godot', {ENGINE}, ['godot.patch', 'canvas.patch', 'build-godot.sh'])
    root = out.parent
    notices = {
        'Godot.txt': root / 'godot/LICENSE.txt',
        'Godot-third-party.txt': root / 'godot/COPYRIGHT.txt',
        'Swappy.txt': root / 'godot/thirdparty/swappy-frame-pacing/LICENSE',
    }
    if mode == 'full':
        check_build(out / 'mono', MONO, ['mono.patch', 'build-mono.sh'])
        notices['Mono.txt'] = root / 'runtime/LICENSE.TXT'
        notices['Mono-third-party.txt'] = root / 'runtime/THIRD-PARTY-NOTICES.TXT'
    with tempfile.TemporaryDirectory(dir=release) as tmp:
        work = Path(tmp)
        replace_engine(aar, out / 'godot' / ENGINE, work / aar.name, notices)
        if mode == 'full':
            for lib in MONO:
                shutil.copyfile(out / 'mono' / lib, work / lib)
            check_manifest(out / 'mono/SHA256SUMS', work, MONO)
            for lib in MONO:
                (work / lib).replace(release / 'arm64-v8a' / lib)
        (work / aar.name).replace(aar)
    print(f'Staged native release ({mode}) from {out}')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('out', type=Path)
    parser.add_argument('mode', choices=('godot', 'full'))
    args = parser.parse_args()
    stage(args.out, args.mode)
