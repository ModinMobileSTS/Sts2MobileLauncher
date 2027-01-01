"""Stage Android CoreCLR and, in dual mode, the matching Mono runtime view."""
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
ARCHITECTURES = f'{UPSTREAM}/src/MonoMod.Core/Platforms/Architectures'
PAL = {'libSystem.Native.so', 'libSystem.Globalization.Native.so',
       'libSystem.IO.Compression.Native.so', 'libSystem.Security.Cryptography.Native.Android.so'}
NATIVE = {'libcoreclr.so', 'libclrjit.so', *PAL}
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


def stage_crypto_bridge(jar):
    # The 9 and 11 PALs find the same Java class but require different ctor and
    # callback descriptors. Retain the upstream helpers; never ship stale JAR signatures.
    name = 'net/dot/android/crypto/DotnetProxyTrustManager.class'
    with tempfile.TemporaryDirectory(dir=jar.parent) as tmp:
        work = Path(tmp)
        subprocess.run([Path(os.environ['JAVA_HOME']) / 'bin/javac', '--release', '17', '-cp',
                        Path(os.environ['ANDROID_HOME']) / 'platforms/android-35/android.jar',
                        '-d', work, HERE / 'DotnetProxyTrustManager.java'], check=True)
        with zipfile.ZipFile(jar) as source, zipfile.ZipFile(work / jar.name, 'w') as target:
            source.getinfo(name)
            for entry in source.namelist():
                if entry.endswith('.class'):
                    target.writestr(entry, (work / name).read_bytes() if entry == name else source.read(entry))
        (work / jar.name).replace(jar)


def identity(files):
    stamp = hashlib.sha256()
    for file in sorted(files):
        if file.name != 'STS2Mobile.dll':  # compiled after the runtime sync
            stamp.update(file.name.encode() + b'\0')
            with file.open('rb') as f:
                stamp.update(hashlib.file_digest(f, 'sha256').digest())
    return stamp.hexdigest()


def _build_helper(cache, native, x86_64):
    # Embedded Linux helpers require glibc/libgcc_s. Build the same unwind bridge
    # against Bionic and the NDK's libunwind, then load it from the APK.
    tools = Path(os.environ['ANDROID_HOME']) / 'ndk/28.1.13356709/toolchains/llvm/prebuilt/linux-x86_64/bin'
    if x86_64:
        sources = {
            'x86_64/exhelper_linux_x86_64.asm': '05de1c799901beed445b419b931d63034604138f702bb66492461fb16aa71fe8',
            'x86_64/exhelper_linux_macos_shared.asm': '44d8741ed997892e58b3ebcbd8e554d1de25493f741707f2b45abfe2ad99cb49',
            'x86_64/macros.inc': '34f10c2d1de30903c21be52d9cb9a49291ee2a0f2cceb6fd15a0f76a16070105',
            'x86_64/dwarf_eh.inc': '1c01e3b8b394d393a46964541c91c1a6726ae4147df233c2a2a4dd425af4b5d3',
            'asminc/dwarf_eh.inc': '9f0287d32bcdd71ea63ab1e2cc5edeb70fb5e3503d49dcaf7516a74df5252b88',
        }
        for name, sha in sources.items():
            (cache / name).parent.mkdir(exist_ok=True)
            fetch(cache, name, f'{ARCHITECTURES}/{name}', sha)
        # NASM defaults .init_array to read-only. Its TLS constructor address
        # must be relocatable by Bionic before the loader seals GNU_RELRO.
        subprocess.run(['nasm', '-f', 'elf64', '-Ox', '--before', 'section .init_array write',
                        'exhelper_linux_x86_64.asm', '-o', 'exhelper.o'], cwd=cache / 'x86_64', check=True)
        inputs = ['x86_64/exhelper.o', '-Wl,--eh-frame-hdr,-z,noexecstack']
        clang = tools / 'x86_64-linux-android24-clang'
        helper = 'libsts2_monomod_x86_64.so'
    else:
        sources = {
            'asm.i': 'f3c362e88a7bb48b387089fe4b6f3e844c0326006de4063f4305d6426aeac17d',
            'exhelper_linux_macos_arm64.S': '010c739255583bce68031728b6b937ab3f2b45dce91988d6aed9efb9696b67b6',
            'helper_linux_clearcache.c': 'f8f98d464972b48aa4688e461649b38f28fb2d028933a90de9b1c595bb1227f9',
        }
        for name, sha in sources.items():
            fetch(cache, name, f'{ARCHITECTURES}/arm64/{name}', sha)
        inputs = ['exhelper_linux_macos_arm64.S', 'helper_linux_clearcache.c']
        clang = tools / 'aarch64-linux-android24-clang'
        helper = 'libsts2_monomod_arm64.so'
    subprocess.run([clang, '-shared', '-fPIC', '-O2', '-Wl,-z,defs,-z,max-page-size=16384,-soname,' + helper,
                    *inputs, '-lunwind', '-o', native / helper], cwd=cache, check=True)


def _stage_mono_x64(cache, native, bcl):
    runtime = package(cache, 'microsoft.netcore.app.runtime.mono.android-x64', '9.0.7',
                      '05c4356650c4be08022fc840bf0363c1604716fb43180cc88e50e75a0e9a244f')
    with zipfile.ZipFile(runtime) as pkg:
        # Of the 169 Mono 9.0.7 framework DLLs in the pinned template only
        # CoreLib differs by RID. Keep the patched MonoMod and Harmony intact.
        corelib = 'System.Private.CoreLib.dll'
        extract(pkg, 'runtimes/android-x64/native/' + corelib, bcl / corelib)
        for name in PAL:
            extract(pkg, 'runtimes/android-x64/native/' + name, native / ('libmono9_' + name[3:]))


def stage(root, android, notices, dual, *, x86_64=False):
    cache = root / 'packages'
    cache.mkdir(exist_ok=True)
    rid = 'android-x64' if x86_64 else 'android-arm64'
    prefix = f'runtimes/{rid}/'
    digest = ('9cc275d3d659073f4af39b4c5fa5c962acdeba751072913ac9b2b99d187bb201' if x86_64 else
              '1dff3d2fe49fbcfc298399eaee44dd4e7c19a47bebcdcfd701831f2cc30f5a71')
    runtime = package(cache, f'microsoft.netcore.app.runtime.{rid}', '11.0.1', digest)
    core = package(cache, 'monomod.core', '1.4.0-prerelease.4',
                   '14de8d972957c285916a6243dd93ab01d205ed295d6c6c9c92fb6b966905b36a')
    utils = package(cache, 'monomod.utils', '25.1.0-prerelease.4',
                    'a548d9d0b6defe4e62a7ee72a465d0e05ea776601736dfcb94ecbbb5bceace41')
    notices['MonoMod.txt'] = fetch(cache, 'LICENSE-MonoMod', UPSTREAM + '/LICENSE',
                                   '0b64833222e3c6a426ad29362d26334619fe02eaf2b89ea9c37805521896c920')
    release = android / 'libs/release'
    native = release / ('x86_64' if x86_64 else 'arm64-v8a')
    bcl = android / 'assets/dotnet_bcl'
    old = {p.name for p in bcl.glob('*.dll')}
    if x86_64:
        native.mkdir(exist_ok=True)
    _build_helper(cache, native, x86_64)
    if dual:
        # Preserve each PAL's SONAME under its alias for Mono's preload and
        # P/Invoke resolution. Only ARM staging starts with the PAL in place.
        if x86_64:
            _stage_mono_x64(cache, native, bcl)
        else:
            for name in PAL:
                (native / name).rename(native / ('libmono9_' + name[3:]))
        # Save only the files about to be replaced; the two runtime views share
        # GodotSharp, Harmony, SteamKit and every other byte-identical dependency.
        mono = android / 'assets/dotnet_mono'
        mono.mkdir()
        mono_files = sorted(bcl.iterdir())
        mono_stamp = identity(mono_files)
        for file in mono_files:
            if file.name in ('MonoMod.Core.dll', 'MonoMod.Utils.dll', 'MonoMod.Core.pdb', 'MonoMod.Utils.pdb'):
                file.rename(mono / file.name)
    with zipfile.ZipFile(core) as pkg:
        extract(pkg, 'lib/net11.0/MonoMod.Core.dll', cache / 'MonoMod.Core.dll')
    build_args = ['--artifacts-path', root / 'CoreClrAndroid', f'-p:RuntimeDir={bcl}'] if x86_64 else []
    subprocess.run([os.environ['DOTNET_BIN'], 'run', '--project', HERE / 'CoreClrAndroid',
                    '-c', 'Release', *build_args, '--', cache / 'MonoMod.Core.dll', bcl / 'MonoMod.Core.dll',
                    *(['--x86_64'] if x86_64 else [])], check=True)
    with zipfile.ZipFile(utils) as pkg:
        extract(pkg, 'lib/net11.0/MonoMod.Utils.dll', bcl / 'MonoMod.Utils.dll')
    for name in ('MonoMod.Core.pdb', 'MonoMod.Utils.pdb'):
        (bcl / name).unlink(missing_ok=True)
    if not dual:
        for lib in native.glob('libmono*.so'):
            lib.unlink()
    with zipfile.ZipFile(runtime) as pkg:
        for name in NATIVE:
            extract(pkg, prefix + 'native/' + name, native / name)
        extract(pkg, prefix + 'native/' + CRYPTO_JAR, release / CRYPTO_JAR)
        if dual:
            stage_crypto_bridge(release / CRYPTO_JAR)
        for name in ('LICENSE.TXT', 'THIRD-PARTY-NOTICES.TXT'):
            extract(pkg, name, cache / name)
            notices['CoreCLR-' + name] = cache / name
        managed = {Path(entry).name: entry for entry in pkg.namelist()
                   if entry.startswith(prefix + 'lib/net11.0/') and entry.endswith('.dll')}
        # System.IO.Hashing is a separate game dependency, not a framework DLL.
        missing = {name for name in old if name.startswith('System.')} - managed.keys() - {'System.IO.Hashing.dll'}
        if missing or 'System.Private.CoreLib.dll' not in managed:
            raise ValueError(f'Incomplete runtime pack: {missing}')
        for name, entry in managed.items():
            dest = bcl / name
            if dual and name in old:
                if dest.stat().st_size == pkg.getinfo(entry).file_size:
                    with dest.open('rb') as a, pkg.open(entry) as b:
                        if hashlib.file_digest(a, 'sha256').digest() == hashlib.file_digest(b, 'sha256').digest():
                            continue
                dest.rename(mono / name)
            extract(pkg, entry, dest)
    # Keep new names away from the old APK's protected BCL cache on rollback.
    (bcl / 'coreclr.private').write_text(''.join(n + '\n' for n in sorted(managed.keys() - old)))
    stamp = identity(bcl.iterdir())
    (bcl / 'coreclr.runtime').write_text(stamp + '\n')
    if dual:
        (bcl / 'mono.files').write_text(''.join(file.name + '\n' for file in mono_files))
        (bcl / 'dual.runtime').write_text(mono_stamp + '\n')
        print(f'Mono 9.0.7 {rid}: {len(mono_files)} files, cache {mono_stamp}')
    print(f'CoreCLR 11.0.1 {rid}: {len(managed)} assemblies, cache {stamp}')
