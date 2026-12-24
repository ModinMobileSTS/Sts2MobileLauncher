"""Build lossless, independently decodable runtime groups without touching staged inputs."""
import hashlib
import lzma
import os
from pathlib import Path
import shutil
import sys
import tempfile


INDEX = 'dotnet_bcl/packed.files'
LOOSE = {'MonoMod.Utils.dll', 'STS2Mobile.dll'}  # Independently refreshed on cache hits.


def pack_group(files, target):
    # Matrix/compat rebuilds change other assets much more often than the BCL.
    key = hashlib.sha256(Path(__file__).read_bytes())
    for path in files:
        key.update(path.name.encode() + b'\0')
        with path.open('rb') as src:
            key.update(hashlib.file_digest(src, 'sha256').digest())
    stamp = target.with_suffix('.sha256')
    if target.is_file() and stamp.is_file() and stamp.read_text() == key.hexdigest():
        return
    stamp.unlink(missing_ok=True)
    with tempfile.TemporaryDirectory(dir=target.parent) as tmp:
        packed = Path(tmp) / target.name
        with lzma.open(packed, 'wb', preset=6) as out:
            for path in files:
                with path.open('rb') as src:
                    shutil.copyfileobj(src, out, 1 << 20)
        os.replace(packed, target)
    stamp.write_text(key.hexdigest())


def stage(source, work):
    dest = work / 'assets'
    if not (source / 'dotnet_bcl/coreclr.runtime').is_file() or source.resolve() == dest.resolve():
        raise ValueError('Expected a staged CoreCLR source and a separate output directory')
    if dest.exists():
        shutil.rmtree(dest)
    bcl = source / 'dotnet_bcl'
    mono = source / 'dotnet_mono'
    names = set((bcl / 'mono.files').read_text().splitlines()) if (bcl / 'dual.runtime').exists() else set()
    groups = {'shared': [], 'coreclr': [], 'mono': []}
    for path in sorted(source.rglob('*')):
        if not path.is_file():
            continue
        if path.parent in (bcl, mono) and path.suffix in ('.dll', '.pdb') and path.name not in LOOSE:
            if path.parent == mono:
                group = 'mono'
            elif path.name in names and not (mono / path.name).exists():
                group = 'shared'
            else:
                group = 'coreclr'
            groups[group].append(path)
        else:
            # No duplicate game payload for direct builds. Never write through a link.
            output = dest / path.relative_to(source)
            output.parent.mkdir(parents=True, exist_ok=True)
            os.link(path, output)
    with (dest / INDEX).open('x', encoding='utf-8') as index:
        for group, paths in groups.items():
            if not paths:
                continue
            archive = work / f'{group}.xz'
            pack_group(paths, archive)
            os.link(archive, dest / archive.name)
            for path in paths:
                index.write(f'{group}\t{path.stat().st_size}\t{path.name}\n')


if __name__ == '__main__':
    stage(Path(sys.argv[1]), Path(sys.argv[2]))
