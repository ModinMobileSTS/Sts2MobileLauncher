#!/usr/bin/env python3
"""Pin FMOD inputs and check the final single-ABI APK, including transitive zstd users."""

import argparse
import hashlib
import json
import lzma
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import zipfile


PAGE = 16384
BRIDGE = 'libGodotFmod.android.template_release.arm64.so'
SPINE = 'libspine_godot.android.template_release.arm64.so'
X64_BRIDGE = 'libGodotFmod.android.template_release.x86_64.so'
X64_SPINE = 'libspine_godot.android.template_release.x86_64.so'
WORKSHOP = 'libworkshop_zstd.so'
ENGINES = {
    'libfmod.so': '39b30fa72de6b9abbed0336bc8c40dc00976af9ba3804d84e3ebd49f5a7fc2d6',
    'libfmodstudio.so': '3b832388b360f29f543652cfa786cd9dde00d1e1960678c999253f7fddfed9f8',
}
# Each source pin permits only itself or its NDK r28b --strip-unneeded output in the APK.
UPSTREAM = '4e5c2529134ed8424a2958e2ed3825a0383ec9b33ffb853778eddd0174ea68fc'
REBUILT = '1e0fb831801f96bd75e86168783b380a67754a738ad3612447bf92e3e996b2b7'
PLAYBACK = '5d15bb2923016e9eacb7602a8361da837e454f95850ddfd0a1e91950a284a3bd'
PLAYBACK_IO = '5de81ddd1fd5bc0766e72922d7d3b0bfb343eaea117f77563409b4441034c9c1'
STRIPPED = {
    UPSTREAM: '63c1455ca51f25b342bf808e41450e92091038d72560829b57f99a217b6013e9',
    REBUILT: 'fa88d75d8d7d377dc621278649bade85f4c5c3d4a6328c57391884c07aeac642',
    PLAYBACK: '10fd50bd81412280d58654b26f6db9aecdbef8a7e6d60c04e14de247690da09e',
    PLAYBACK_IO: 'f03d8fcbfca5464742989cbe9a745e153d0583d733a1a605d84bac4ba6341bda',
}
EXPORTS = {
    BRIDGE: 'fmod_library_init',
    SPINE: 'spine_godot_library_init',
    WORKSHOP: 'Java_top_apricityx_workshop_workshop_AndroidZstdBridge_decompressNative',
}
X64_EXPORTS = {X64_BRIDGE: EXPORTS[BRIDGE], X64_SPINE: EXPORTS[SPINE], WORKSHOP: EXPORTS[WORKSHOP]}
X64_PINNED_LIBS = {X64_SPINE, X64_BRIDGE, *ENGINES}


def digest(path):
    sha = hashlib.sha256()
    with path.open('rb') as source:
        for chunk in iter(lambda: source.read(1 << 20), b''):
            sha.update(chunk)
    return sha.hexdigest()


def verify_elf(path, upstream=False, *, x86_64=False):
    exports = X64_EXPORTS if x86_64 else EXPORTS
    sdk = Path(os.environ['ANDROID_HOME'])
    reader = sdk / 'ndk/28.1.13356709/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-readelf'
    cmd = [reader, '--elf-output-style=JSON', '-l', '--needed-libs']
    if path.name in exports:
        cmd.append('--dyn-syms')
    info, = json.loads(subprocess.check_output([*cmd, path]))
    expected = 'elf64-x86-64' if x86_64 else 'elf64-littleaarch64'
    if info['FileSummary']['Format'] != expected:
        raise ValueError(f'{path.name}: expected {expected}')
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
    if path.name == (X64_BRIDGE if x86_64 else BRIDGE) and {n for n in needed if n.startswith('libfmod')} != ENGINES.keys():
        raise ValueError(f'{path.name}: expected FMOD Core and Studio release dependencies')
    if path.name in exports:
        symbols = (entry['Symbol'] for entry in info['DynamicSymbols'])
        if not any(s['Name']['Name'] == exports[path.name] and s['Type']['Name'] == 'Function'
                   and s['Binding']['Name'] == 'Global' and s['Section']['Value'] != 0
                   and s['Other']['Value'] == 0 for s in symbols):
            raise ValueError(f'{path.name}: missing public entry {exports[path.name]}')


def packed_digests(archive):
    index = 'assets/dotnet_bcl/packed.files'
    groups = {'shared': [], 'coreclr': [], 'mono': []}
    for line in archive.read(index).decode().splitlines():
        group, length, name = line.split('\t')
        if group not in groups or int(length) <= 0 or Path(name).name != name or not name.endswith(('.dll', '.pdb')):
            raise ValueError(f'Invalid runtime index: {line}')
        groups[group].append((name, int(length)))
    hashes = {}
    shared = set()
    for group, members in groups.items():
        if not members:
            continue
        info = archive.getinfo(f'assets/{group}.xz')
        if info.compress_type != zipfile.ZIP_STORED:
            raise ValueError(f'Double compression of {info.filename}')
        folder = 'dotnet_mono' if group == 'mono' else 'dotnet_bcl'
        with archive.open(info) as src, lzma.open(src) as stream:
            for name, length in members:
                path = f'assets/{folder}/{name}'
                if group == 'shared':
                    shared.add(name)
                if path in hashes or path in archive.NameToInfo or (group == 'mono' and name in shared):
                    raise ValueError(f'Duplicate assembly: {path}')
                sha = hashlib.sha256()
                while length:
                    data = stream.read(min(length, 1 << 20))
                    if not data:
                        raise ValueError(f'Truncated assembly: {path}')
                    sha.update(data)
                    length -= len(data)
                hashes[path] = sha.digest()
            if stream.read(1):
                raise ValueError(f'Extra bytes in {info.filename}')
    if 'assets/dotnet_bcl/dual.runtime' in archive.namelist():
        mono = set(archive.read('assets/dotnet_bcl/mono.files').decode().splitlines())
        if mono != shared | {n for n, _ in groups['mono']} | {'STS2Mobile.dll', 'MonoMod.Utils.dll'}:
            raise ValueError('Packed groups do not match Mono view')
    return hashes


def verify_dual(archive, libs, *, x86_64=False):
    helper = 'libsts2_monomod_x86_64.so' if x86_64 else 'libsts2_monomod_arm64.so'
    expected = {'libgodot_android.so', 'libcoreclr.so', 'libclrjit.so', 'libmonosgen-2.0.so',
                helper, 'libmono-component-marshal-ilgen.so',
                'libmono-component-debugger.so', 'libmono-component-diagnostics_tracing.so',
                'libmono-component-hot_reload.so'}
    for suffix in ('Native', 'Globalization.Native', 'IO.Compression.Native', 'Security.Cryptography.Native.Android'):
        expected.update(f'lib{alias}System.{suffix}.so' for alias in ('', 'mono9_'))
    for name in ('Spine-Runtimes.txt', 'godot-cpp.txt'):
        if not archive.getinfo('assets/native-licenses/' + name).file_size:
            raise ValueError(f'Missing Spine notice: {name}')
    if not expected <= libs:
        raise ValueError(f'Incomplete dual runtime: {sorted(expected - libs)}')
    verify_managed(archive, True)


def verify_managed(archive, dual):
    bcl = 'assets/dotnet_bcl/'
    mono = 'assets/dotnet_mono/'
    packed = packed_digests(archive)
    files = set(archive.namelist()).union(packed) - {bcl + 'packed.files'}
    names = archive.read(bcl + 'mono.files').decode().splitlines() if dual else []
    overrides = {name[len(mono):] for name in files if name.startswith(mono)}
    if not overrides <= set(names) or len(names) != len(set(names)):
        raise ValueError('Inconsistent Mono runtime manifest')
    managed = [n[len(bcl):] for n in files if n.startswith(bcl) and not n.endswith(('.runtime', 'mono.files'))]
    views = [(bcl, managed, 'coreclr.runtime')]
    if dual:
        for name in ('GodotSharp.dll', '0Harmony.dll', 'STS2Mobile.dll'):
            if name not in names or name in overrides or bcl + name not in files:
                raise ValueError(f'Expected one shared assembly: {name}')
        for name in ('System.Private.CoreLib.dll', 'MonoMod.Core.dll', 'MonoMod.Utils.dll'):
            if name not in overrides or bcl + name not in files:
                raise ValueError(f'Expected isolated runtime versions: {name}')
        views.append((mono, names, 'dual.runtime'))
    for prefix, runtime_files, marker in views:
        stamp = hashlib.sha256()
        for name in sorted(runtime_files):
            if name == 'STS2Mobile.dll':
                continue
            origin = prefix if name in overrides else bcl
            stamp.update(name.encode() + b'\0')
            if origin + name in packed:
                stamp.update(packed[origin + name])
            else:
                with archive.open(origin + name) as source:
                    stamp.update(hashlib.file_digest(source, 'sha256').digest())
        if archive.read(bcl + marker).decode().strip() != stamp.hexdigest():
            raise ValueError(f'APK managed assembly set mismatches {marker}')
    print(f'Checked {len(packed)} packed files, {len(managed)} CoreCLR entries, {len(names)} Mono entries')


def verify_x64_layout(archive):
    files = set(archive.namelist())
    if any(name.startswith('assets/payload/') and not name.endswith('/') for name in files):
        raise ValueError('The x86_64 importer must not contain a game payload')
    if any(name.startswith('lib/') and not name.endswith('/') and not name.startswith('lib/x86_64/') for name in files):
        raise ValueError('Unexpected ABI in x86_64 importer')
    if 'assets/dotnet_bcl/dual.runtime' not in files or not archive.getinfo('assets/bootstrap.pck').file_size:
        raise ValueError('Expected a dual-runtime importer')
    for name in ('libsts2_steam.so', 'libsteam_api.so', 'libsteamclient.so', 'libsts2_monomod_arm64.so'):
        if 'lib/x86_64/' + name in files:
            raise ValueError(f'Unexpected native component: {name}')


def verify_apk(apk, bridge_sha, *, x64_libs=None):
    x86_64 = x64_libs is not None
    abi = 'x86_64' if x86_64 else 'arm64-v8a'
    prefix = f'lib/{abi}/'
    seen = set()
    with zipfile.ZipFile(apk) as archive, tempfile.TemporaryDirectory() as tmp:
        if len(set(archive.namelist())) != len(archive.infolist()):
            raise ValueError('Duplicate archive members')
        if x86_64:
            verify_x64_layout(archive)
        if os.environ.get('STS2_NATIVE_MODE') == 'dual' and 'assets/dotnet_bcl/dual.runtime' not in archive.namelist():
            raise ValueError('Dual runtime requested but not packaged')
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
            if x86_64 and name in X64_PINNED_LIBS and digest(path) != digest(x64_libs / name):
                raise ValueError(f'Packaged {name} differs from staged x86_64 build')
            if name == SPINE and os.environ.get('STS2_NATIVE_MODE') == 'dual':
                original = Path(os.environ['STS2_NATIVE_ROOT']) / 'out/spine' / SPINE
                if digest(path) != digest(original):
                    raise ValueError('Packaged Spine extension differs from the pinned dual build')
            if name == BRIDGE and (x86_64 or digest(path) not in (bridge_sha, STRIPPED[bridge_sha])):
                raise ValueError('Packaged FMOD bridge differs from staged input')
            verify_elf(path, upstream=name == BRIDGE and bridge_sha == UPSTREAM, x86_64=x86_64)
            path.unlink()
        if 'assets/dotnet_bcl/dual.runtime' in archive.namelist():
            verify_dual(archive, seen, x86_64=x86_64)
        elif 'assets/dotnet_bcl/coreclr.runtime' in archive.namelist():
            verify_managed(archive, False)
        overhead = apk.stat().st_size - sum(e.compress_size for e in archive.infolist())
        print(f'APK: {apk.stat().st_size / 2**20:.2f} MiB, including {overhead / 2**20:.2f} MiB ZIP layout and signatures')
    required = ENGINES.keys() | (X64_EXPORTS if x86_64 else EXPORTS).keys()
    if x86_64:
        required.update({'libc++_shared.so', 'libarchive-jni.so', 'libsts2_frame_trace.so', 'libmonomod_android_libc_shim.so'})
    missing = required - seen
    if missing:
        raise ValueError(f'Missing {abi} libraries: {sorted(missing)}')
    zipalign = Path(os.environ['ANDROID_HOME']) / 'build-tools/35.0.0/zipalign'
    subprocess.run([zipalign, '-c', '-P', '16', '4', apk], check=True)
    print(f'Checked {len(seen)} {"x86_64" if x86_64 else "ARM64"} libraries, static Workshop zstd and APK ZIP alignment')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('fmod_dir', type=Path)
    parser.add_argument('--allow-upstream-bridge', action='store_true',
                        help='Also accept the exact 4 KiB bridge from addons.zip (not 16 KiB compatible)')
    parser.add_argument('--apk', type=Path)
    parser.add_argument('--x86-64', action='store_true', help='Check a staged x86_64 importer only')
    args = parser.parse_args()
    try:
        if args.x86_64:
            if not args.apk or args.allow_upstream_bridge or args.fmod_dir.name != 'x86_64':
                parser.error('--x86-64 requires the private x86_64 library directory and --apk')
            verify_apk(args.apk, None, x64_libs=args.fmod_dir)
            return
        for name, expected in ENGINES.items():
            if digest(args.fmod_dir / name) != expected:
                raise ValueError(f'Expected the pinned FMOD 2.03.06 {name}')
        bridge = args.fmod_dir / BRIDGE
        sha = digest(bridge)
        if sha == UPSTREAM and args.allow_upstream_bridge:
            print('WARNING: original 4 KiB FMOD bridge; this build is NOT 16 KiB compatible.', flush=True)
        elif sha not in (REBUILT, PLAYBACK, PLAYBACK_IO):
            raise ValueError(f'Expected the pinned 16 KiB FMOD 2.03.06 bridge, got {sha}')
        if args.apk:
            verify_apk(args.apk, sha)
        else:
            verify_elf(bridge, upstream=sha == UPSTREAM)
            print(f'FMOD 2.03.06: {bridge} SHA-256={sha}')
    except (KeyError, OSError, ValueError, subprocess.CalledProcessError, zipfile.BadZipFile) as error:
        parser.exit(1, f'Native verification failed: {error}\n')


if __name__ == '__main__':
    main()
