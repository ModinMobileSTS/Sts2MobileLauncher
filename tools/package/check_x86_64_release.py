#!/usr/bin/env python3
"""Check the separately built GitHub asset against the archived ARM importer."""

import hashlib
import os
from pathlib import Path
import re
import subprocess
import sys
import zipfile


def identity(apk, abi):
    aapt = Path(os.environ['ANDROID_HOME']) / 'build-tools/35.0.0/aapt'
    line = subprocess.check_output([aapt, 'dump', 'badging', apk], text=True).splitlines()[0]
    package = re.match(r"package: name='com\.megacrit\.sts2re' versionCode='(\d+)' versionName='(v[0-9][0-9A-Za-z.+-]*)'", line)
    if not package:
        raise ValueError(f'Unexpected launcher identity: {line}')
    with zipfile.ZipFile(apk) as archive:
        return (*package.groups(), importer_compat_hash(archive, abi))


def importer_compat_hash(archive, abi):
    abis = set()
    for entry in archive.infolist():
        if entry.is_dir():
            continue
        if entry.filename.startswith('assets/payload/'):
            raise ValueError('Direct APKs cannot be GitHub release assets')
        if entry.filename.startswith('lib/'):
            abis.add(entry.filename.split('/')[1])
    if abis != {abi}:
        raise ValueError(f'Expected only {abi}, got {sorted(abis)}')
    for member in ('assets/bootstrap.pck', 'assets/dotnet_bcl/dual.runtime', f'lib/{abi}/libgodot_android.so'):
        if not archive.getinfo(member).file_size:
            raise ValueError(f'Empty {member}')
    with archive.open('assets/compat_packs/sts2-android-compat.zip') as stream:
        return hashlib.file_digest(stream, 'sha256').digest()


if __name__ == '__main__':
    try:
        arm = identity(sys.argv[1], 'arm64-v8a')
        if arm != identity(sys.argv[2], 'x86_64'):
            raise ValueError('Version code, version name or signed compatibility pack differs from ARM importer')
        print(arm[1])
    except (KeyError, OSError, ValueError, zipfile.BadZipFile, subprocess.CalledProcessError) as exc:
        sys.exit(f'GitHub asset mismatch: {exc}')
