#!/usr/bin/env python3
"""Check a licensed FMOD 2.03.06 SDK or its x86_64 release outputs against reviewed pins."""

import argparse
import os
from pathlib import Path
import re
import runpy
import subprocess


native = runpy.run_path(str(Path(__file__).resolve().parents[1] / 'verify-libs.py'))
BRIDGE = 'libGodotFmod.android.template_release.x86_64.so'
LIBS = {'libfmod.so': 'api/core/lib', 'libfmodstudio.so': 'api/studio/lib'}
CORE_EXPORTS = {
    'FMOD_System_Create', 'FMOD_System_GetVersion', 'JNI_OnLoad',
    'Java_org_fmod_FMOD_SetInputEnumerationChanged', 'Java_org_fmod_FMOD_SetOutputEnumerationChanged',
    'Java_org_fmod_FMOD_OutputAAudioHeadphonesChanged',
    'Java_org_fmod_MediaCodec_fmodReadAt', 'Java_org_fmod_MediaCodec_fmodGetSize',
}


def read_pins(manifest):
    # Never derive trusted hashes from the build inputs or the generated output manifest.
    expected = {f'{base}/x86_64/{name}' for name, base in LIBS.items()}
    pins = {}
    for line in manifest.read_text(encoding='ascii').splitlines():
        match = re.fullmatch(r'([0-9a-f]{64}) [ *](.+)', line)
        if not match or match[2] not in expected or match[2] in pins:
            raise ValueError(f'{manifest}: expected one sha256sum entry per path: {sorted(expected)}')
        pins[match[2]] = match[1]
    if pins.keys() != expected:
        raise ValueError(f'{manifest}: missing {sorted(expected - pins.keys())}')
    return pins


def verify_sdk_version(sdk):
    # The full Android SDK also contains the two known 2.03.06 release binaries.
    # They anchor the SDK version only; neither is copied into the x86_64 build.
    header = (sdk / 'api/core/inc/fmod_common.h').read_text(encoding='utf-8')
    if re.findall(r'^\s*#define\s+FMOD_VERSION\s+(\S+)', header, re.MULTILINE) != ['0x00020306']:
        raise ValueError(f'{sdk}: expected FMOD_VERSION 0x00020306 (2.03.06)')
    for name, base in LIBS.items():
        path = sdk / base / 'arm64-v8a' / name
        if native['digest'](path) != native['ENGINES'][name]:
            raise ValueError(f'{path}: not the pinned FMOD 2.03.06 Android SDK release')


def verify_engine(path, expected):
    if native['digest'](path) != expected:
        raise ValueError(f'{path}: does not match the trusted FMOD 2.03.06 x86_64 manifest')
    native['verify_elf'](path, x86_64=True)
    reader = Path(os.environ['ANDROID_HOME']) / 'ndk/28.1.13356709/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-readelf'
    info = subprocess.check_output([reader, '-W', '-d', '--dyn-syms', path], text=True)
    if re.findall(r'\(SONAME\).*?\[(.*?)\]', info) != [path.name]:
        raise ValueError(f'{path}: expected release SONAME {path.name}')
    needed = set(re.findall(r'\(NEEDED\).*?\[(.*?)\]', info))
    core = path.name == 'libfmod.so'
    if 'liblog.so' not in needed or {n for n in needed if n.startswith('libfmod')} != (set() if core else {'libfmod.so'}):
        raise ValueError(f'{path}: expected Android Core and Studio release pairing')
    exports = set(re.findall(r'\bFUNC\s+GLOBAL\s+DEFAULT\s+\d+\s+(\S+)$', info, re.MULTILINE))
    missing = (CORE_EXPORTS if core else {'FMOD_Studio_System_Create'}) - exports
    if missing:
        raise ValueError(f'{path}: missing FMOD exports: {sorted(missing)}')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--manifest', type=Path, required=True, help='trusted sha256sum file with both SDK-relative release paths')
    source = parser.add_mutually_exclusive_group(required=True)
    source.add_argument('--sdk', type=Path, help='extracted FMOD Engine 2.03.06 Android SDK')
    source.add_argument('--output', type=Path, help='directory containing both engines and the rebuilt bridge')
    args = parser.parse_args()
    try:
        pins = read_pins(args.manifest)
        if args.sdk:
            verify_sdk_version(args.sdk)
        for name, base in LIBS.items():
            relative = f'{base}/x86_64/{name}'
            verify_engine(args.sdk / relative if args.sdk else args.output / name, pins[relative])
        if args.output:
            native['verify_elf'](args.output / BRIDGE, x86_64=True)
    except (OSError, ValueError, subprocess.CalledProcessError) as error:
        parser.exit(1, f'FMOD x86_64 verification failed: {error}\n')


if __name__ == '__main__':
    main()
