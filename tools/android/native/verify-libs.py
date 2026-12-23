#!/usr/bin/env python3
"""Pin the FMOD inputs and check the final ARM64 APK, including transitive zstd users."""

import argparse
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import zipfile


PAGE = 16384
BRIDGE = 'libGodotFmod.android.template_release.arm64.so'
WORKSHOP = 'libworkshop_zstd.so'
ENGINES = {
    'libfmod.so': '39b30fa72de6b9abbed0336bc8c40dc00976af9ba3804d84e3ebd49f5a7fc2d6',
    'libfmodstudio.so': '3b832388b360f29f543652cfa786cd9dde00d1e1960678c999253f7fddfed9f8',
}
# Each source pin permits only itself or its NDK r28b --strip-unneeded output in the APK.
UPSTREAM = '4e5c2529134ed8424a2958e2ed3825a0383ec9b33ffb853778eddd0174ea68fc'
REBUILT = '1e0fb831801f96bd75e86168783b380a67754a738ad3612447bf92e3e996b2b7'
STRIPPED = {
    UPSTREAM: '63c1455ca51f25b342bf808e41450e92091038d72560829b57f99a217b6013e9',
    REBUILT: 'fa88d75d8d7d377dc621278649bade85f4c5c3d4a6328c57391884c07aeac642',
}
EXPORTS = {
    BRIDGE: 'fmod_library_init',
    WORKSHOP: 'Java_top_apricityx_workshop_workshop_AndroidZstdBridge_decompressNative',
}


def digest(path):
    sha = hashlib.sha256()
    with path.open('rb') as source:
        for chunk in iter(lambda: source.read(1 << 20), b''):
            sha.update(chunk)
    return sha.hexdigest()


def verify_elf(path, upstream=False):
    sdk = Path(os.environ['ANDROID_HOME'])
    reader = sdk / 'ndk/28.1.13356709/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-readelf'
    cmd = [reader, '--elf-output-style=JSON', '-l', '--needed-libs']
    if path.name in EXPORTS:
        cmd.append('--dyn-syms')
    info, = json.loads(subprocess.check_output([*cmd, path]))
    if info['FileSummary']['Format'] != 'elf64-littleaarch64':
        raise ValueError(f'{path.name}: expected ARM64 ELF')
    programs = [entry['ProgramHeader'] for entry in info['ProgramHeaders']]
    loads = [p for p in programs if p['Type']['Name'] == 'PT_LOAD']
    if not loads:
        raise ValueError(f'{path.name}: no PT_LOAD')
    if not upstream:
        for load in loads:
            if load['Alignment'] < PAGE or (load['VirtualAddress'] - load['Offset']) % PAGE:
                raise ValueError(f'{path.name}: PT_LOAD is not 16 KiB aligned')
        # A partial page at the end of RELRO must not also contain writable data.
        for p in programs:
            if p['Type']['Name'] == 'PT_GNU_RELRO':
                end = p['VirtualAddress'] + p['MemSize']
                if end % PAGE and any(l['Flags']['Value'] & 2 and
                                      l['VirtualAddress'] < end < l['VirtualAddress'] + l['MemSize']
                                      for l in loads):
                    raise ValueError(f'{path.name}: writable data shares the 16 KiB RELRO page')
    needed = set(info['NeededLibraries'])
    if 'libzstd.so' in needed:
        raise ValueError(f'{path.name}: still requires libzstd.so')
    if path.name == BRIDGE and {n for n in needed if n.startswith('libfmod')} != ENGINES.keys():
        raise ValueError(f'{path.name}: expected FMOD Core and Studio release dependencies')
    if path.name in EXPORTS:
        symbols = (entry['Symbol'] for entry in info['DynamicSymbols'])
        if not any(s['Name']['Name'] == EXPORTS[path.name] and s['Type']['Name'] == 'Function'
                   and s['Binding']['Name'] == 'Global' and s['Section']['Value'] != 0
                   and s['Other']['Value'] == 0 for s in symbols):
            raise ValueError(f'{path.name}: missing public entry {EXPORTS[path.name]}')


def verify_apk(apk, bridge_sha):
    prefix = 'lib/arm64-v8a/'
    seen = set()
    with zipfile.ZipFile(apk) as archive, tempfile.TemporaryDirectory() as tmp:
        for entry in archive.infolist():
            if not entry.filename.startswith(prefix) or not entry.filename.endswith('.so'):
                continue
            name = entry.filename[len(prefix):]
            if '/' in name or name in seen or name == 'libzstd.so':
                raise ValueError(f'Unexpected or duplicate native library: {entry.filename}')
            seen.add(name)
            path = Path(tmp) / name
            with archive.open(entry) as src, path.open('wb') as out:
                shutil.copyfileobj(src, out, 1 << 20)
            if name == BRIDGE and digest(path) not in (bridge_sha, STRIPPED[bridge_sha]):
                raise ValueError('Packaged FMOD bridge differs from staged input')
            verify_elf(path, upstream=name == BRIDGE and bridge_sha == UPSTREAM)
            path.unlink()
    missing = (ENGINES.keys() | EXPORTS.keys()) - seen
    if missing:
        raise ValueError(f'Missing ARM64 libraries: {sorted(missing)}')
    zipalign = Path(os.environ['ANDROID_HOME']) / 'build-tools/35.0.0/zipalign'
    subprocess.run([zipalign, '-c', '-P', '16', '4', apk], check=True)
    print(f'Checked {len(seen)} ARM64 libraries, static Workshop zstd and APK ZIP alignment')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('fmod_dir', type=Path)
    parser.add_argument('--allow-upstream-bridge', action='store_true',
                        help='Also accept the exact 4 KiB bridge from addons.zip (not 16 KiB compatible)')
    parser.add_argument('--apk', type=Path)
    args = parser.parse_args()
    try:
        for name, expected in ENGINES.items():
            if digest(args.fmod_dir / name) != expected:
                raise ValueError(f'Expected the pinned FMOD 2.03.06 {name}')
        bridge = args.fmod_dir / BRIDGE
        sha = digest(bridge)
        if sha == UPSTREAM and args.allow_upstream_bridge:
            print('WARNING: original 4 KiB FMOD bridge; this build is NOT 16 KiB compatible.', flush=True)
        elif sha != REBUILT:
            raise ValueError(f'Expected the pinned 16 KiB FMOD 2.03.06 bridge, got {sha}')
        if args.apk:
            verify_apk(args.apk, sha)
        else:
            verify_elf(bridge, upstream=sha == UPSTREAM)
            print(f'FMOD 2.03.06: {bridge} SHA-256={sha}')
    except (OSError, ValueError, subprocess.CalledProcessError, zipfile.BadZipFile) as error:
        parser.exit(1, f'Native verification failed: {error}\n')


if __name__ == '__main__':
    main()
