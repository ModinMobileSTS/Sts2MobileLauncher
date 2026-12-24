"""Local build cache for the optional test mod; never invokes an APK build."""
import fcntl
import hashlib
from pathlib import Path
import subprocess

ROOT = Path(__file__).resolve().parents[3]
PROJECT = ROOT / 'tools/debug/AutoPlayMod'
BOT = 'Sts2AutoPlay'


def importer_path() -> Path:
    result = subprocess.run(['bash', '-ec', '''
        source tools/env/load-local-config.sh
        sts2_load_dotenv >/dev/null
        sts2_config_path IMPORTER_DIST_APK android.importer.dist dist/sts2-re-importer.apk
    '''], cwd=ROOT, capture_output=True, text=True, check=True)
    return Path(result.stdout.strip())


def sync_compat_for(serial: str) -> bool:
    # Never authorize an app-wide replacement from a shared scenario file.
    result = subprocess.run(['bash', '-ec', '''
        source tools/env/load-local-config.sh
        sts2_load_dotenv >/dev/null
        sts2_config_value STS2_AUTOPLAY_SYNC_COMPAT_SERIAL android.autoplay.sync_compat_serial
    '''], cwd=ROOT, capture_output=True, text=True, check=True)
    return result.stdout.strip() == serial


def build_mod() -> tuple[Path, Path]:
    env = subprocess.run(['bash', '-ec', '''
        source tools/env/load-local-config.sh
        sts2_init_env
        printf '%s\\n' "$(sts2_config_value DOTNET_BIN build.dotnet dotnet)" \
            "$(sts2_compat_reference_dir_for_flavor original-v0.115.0)"
    '''], cwd=ROOT, capture_output=True, text=True, check=True)
    dotnet, reference = env.stdout.splitlines()
    if not reference:
        raise ValueError('Set STS2_ORIGINAL_V1150_REFERENCE_DIR in .env for the test MOD build')
    project = PROJECT / 'AutoPlayMod.csproj'
    manifest = PROJECT / f'{BOT}.json'
    dll = PROJECT / f'bin/Release/net9.0/{BOT}.dll'
    fingerprint = hashlib.sha256()
    refs = Path(reference)
    for path in [project, manifest, *sorted(PROJECT.glob('*.cs')), refs / 'sts2.dll', refs / 'GodotSharp.dll']:
        fingerprint.update(path.name.encode())
        with path.open('rb') as src:
            for chunk in iter(lambda: src.read(1024 * 1024), b''):
                fingerprint.update(chunk)
    dll.parent.mkdir(parents=True, exist_ok=True)
    with (dll.parent / 'autoplay.build').open('a+') as stamp:
        fcntl.flock(stamp, fcntl.LOCK_EX)
        stamp.seek(0)
        if not dll.is_file() or stamp.read() != fingerprint.hexdigest():
            subprocess.run([dotnet, 'build', str(project), '-c', 'Release', '-v:q', '--no-incremental',
                            '-p:GameReferenceDir=' + reference], cwd=ROOT, check=True)
            if not dll.is_file():
                raise FileNotFoundError(dll)
            stamp.seek(0)
            stamp.truncate()
            stamp.write(fingerprint.hexdigest())
    return dll, manifest
