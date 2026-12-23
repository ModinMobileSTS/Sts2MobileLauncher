"""Stage a self-contained Android ARM64 CoreCLR runtime; no desktop or Mono BCL."""
import hashlib
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import zipfile

HERE = Path(__file__).resolve().parent
MONOMOD = 'e7306f4986c01e86241603cd0ecd592c57cca6d1'
UPSTREAM = f'https://raw.githubusercontent.com/MonoMod/MonoMod/{MONOMOD}'
ARM64 = f'{UPSTREAM}/src/MonoMod.Core/Platforms/Architectures/arm64'
RID = 'runtimes/android-arm64/'
NATIVE = {'libcoreclr.so', 'libclrjit.so', 'libSystem.Native.so',
          'libSystem.Globalization.Native.so', 'libSystem.IO.Compression.Native.so',
          'libSystem.Security.Cryptography.Native.Android.so'}
CRYPTO_JAR = 'libSystem.Security.Cryptography.Native.Android.jar'


def fetch(root, name, url, expected):
    path = root / name
    if not path.exists():
        with tempfile.NamedTemporaryFile(dir=root) as tmp:
            subprocess.run(['curl', '-fsSL', '--proto', '=https', '--proto-redir', '=https',
                            '--max-time', '180', '-o', tmp.name, url], check=True)
            if hashlib.file_digest(tmp, 'sha256').hexdigest() != expected:
                raise ValueError(f'Invalid download: {name}')
            os.link(tmp.name, path)
    with path.open('rb') as f:
        if hashlib.file_digest(f, 'sha256').hexdigest() != expected:
            raise ValueError(f'Unexpected SHA-256: {path}')
    return path


def package(root, name, version, digest):
    filename = f'{name}.{version}.nupkg'
    url = f'https://api.nuget.org/v3-flatcontainer/{name}/{version}/{filename}'
    return fetch(root, filename, url, digest)


def extract(archive, entry, dest):
    with archive.open(entry) as src, dest.open('wb') as dst:
        shutil.copyfileobj(src, dst)


def stage(root, android, notices):
    cache = root / 'packages'
    cache.mkdir(exist_ok=True)
    runtime = package(cache, 'microsoft.netcore.app.runtime.android-arm64', '11.0.1',
                      '1dff3d2fe49fbcfc298399eaee44dd4e7c19a47bebcdcfd701831f2cc30f5a71')
    core = package(cache, 'monomod.core', '1.4.0-prerelease.4',
                   '14de8d972957c285916a6243dd93ab01d205ed295d6c6c9c92fb6b966905b36a')
    utils = package(cache, 'monomod.utils', '25.1.0-prerelease.4',
                    'a548d9d0b6defe4e62a7ee72a465d0e05ea776601736dfcb94ecbbb5bceace41')
    notices['MonoMod.txt'] = fetch(cache, 'LICENSE-MonoMod', UPSTREAM + '/LICENSE',
                                   '0b64833222e3c6a426ad29362d26334619fe02eaf2b89ea9c37805521896c920')
    # Upstream's embedded helper is for glibc. Compile its ARM64 unwind bridge
    # with Bionic, so no writable/executable library drop in the app's /tmp.
    sources = {
        'asm.i': 'f3c362e88a7bb48b387089fe4b6f3e844c0326006de4063f4305d6426aeac17d',
        'exhelper_linux_macos_arm64.S': '010c739255583bce68031728b6b937ab3f2b45dce91988d6aed9efb9696b67b6',
        'helper_linux_clearcache.c': 'f8f98d464972b48aa4688e461649b38f28fb2d028933a90de9b1c595bb1227f9',
    }
    for name, sha in sources.items():
        fetch(cache, name, f'{ARM64}/{name}', sha)
    release = android / 'libs/release'
    native = release / 'arm64-v8a'
    bcl = android / 'assets/dotnet_bcl'
    old = {p.name for p in bcl.glob('*.dll')}
    clang = Path(os.environ['ANDROID_HOME']) / 'ndk/28.1.13356709/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android24-clang'
    helper = 'libsts2_monomod_arm64.so'
    subprocess.run([clang, '-shared', '-fPIC', '-O2', '-Wl,-z,defs,-z,max-page-size=16384,-soname,' + helper,
                    'exhelper_linux_macos_arm64.S', 'helper_linux_clearcache.c', '-lunwind',
                    '-o', native / helper], cwd=cache, check=True)
    with zipfile.ZipFile(core) as pkg:
        extract(pkg, 'lib/net11.0/MonoMod.Core.dll', cache / 'MonoMod.Core.dll')
    subprocess.run([os.environ['DOTNET_BIN'], 'run', '--project', HERE / 'CoreClrAndroid',
                    '-c', 'Release', '--', cache / 'MonoMod.Core.dll', bcl / 'MonoMod.Core.dll'], check=True)
    with zipfile.ZipFile(utils) as pkg:
        extract(pkg, 'lib/net11.0/MonoMod.Utils.dll', bcl / 'MonoMod.Utils.dll')
    for name in ('MonoMod.Core.pdb', 'MonoMod.Utils.pdb'):
        (bcl / name).unlink(missing_ok=True)
    for lib in native.glob('libmono*.so'):
        lib.unlink()
    with zipfile.ZipFile(runtime) as pkg:
        for name in NATIVE:
            extract(pkg, RID + 'native/' + name, native / name)
        extract(pkg, RID + 'native/' + CRYPTO_JAR, release / CRYPTO_JAR)
        for name in ('LICENSE.TXT', 'THIRD-PARTY-NOTICES.TXT'):
            extract(pkg, name, cache / name)
            notices['CoreCLR-' + name] = cache / name
        managed = {Path(entry).name: entry for entry in pkg.namelist()
                   if entry.startswith(RID + 'lib/net11.0/') and entry.endswith('.dll')}
        # System.IO.Hashing is a separate game dependency, not a framework DLL.
        missing = {name for name in old if name.startswith('System.')} - managed.keys() - {'System.IO.Hashing.dll'}
        if missing or 'System.Private.CoreLib.dll' not in managed:
            raise ValueError(f'Incomplete runtime pack: {missing}')
        for name, entry in managed.items():
            extract(pkg, entry, bcl / name)
    # Keep new names away from the old APK's protected BCL cache on rollback.
    (bcl / 'coreclr.private').write_text(''.join(n + '\n' for n in sorted(managed.keys() - old)))
    stamp = hashlib.sha256()
    for file in sorted(bcl.iterdir()):
        if file.name not in ('STS2Mobile.dll', 'coreclr.runtime'):
            stamp.update(file.name.encode() + b'\0')
            with file.open('rb') as f:
                stamp.update(hashlib.file_digest(f, 'sha256').digest())
    (bcl / 'coreclr.runtime').write_text(stamp.hexdigest() + '\n')
    print(f'CoreCLR 11.0.1 android-arm64: {len(managed)} assemblies, cache {stamp.hexdigest()}')
