from pathlib import Path
import io
import json
import shlex
import posixpath
import tarfile
import sys

image, output = map(Path, sys.argv[1:])
with tarfile.open(output, 'w:gz', compresslevel=1) as dest:
    for layer in json.loads((image / 'manifest.json').read_bytes())['layers']:
        with tarfile.open(image / 'blobs/sha256' / layer['digest'][7:]) as src:
            for entry in src:
                name = entry.name
                if name.startswith('/') or '..' in name.split('/') or posixpath.basename(name).startswith('.wh.'):
                    raise ValueError(f'Unsupported image path: {name}')
                if entry.islnk() and entry.linkname == 'usr/bin/coreutils':
                    command = shlex.quote(posixpath.basename(name))
                    script = f'#!/bin/bash\nexec /usr/bin/coreutils {command} "$@"\n'.encode()
                    entry.type = tarfile.REGTYPE
                    entry.linkname = ''
                    entry.size = len(script)
                    dest.addfile(entry, io.BytesIO(script))
                    continue
                if entry.islnk():
                    target = entry.linkname
                    if target.startswith('/') or '..' in target.split('/'):
                        raise ValueError(target)
                    entry.type = tarfile.SYMTYPE
                    entry.linkname = posixpath.relpath(target, posixpath.dirname(name) or '.')
                if entry.issym() and entry.linkname.startswith('/'):
                    entry.linkname = posixpath.relpath(entry.linkname.lstrip('/'), posixpath.dirname(name) or '.')
                if not (entry.isfile() or entry.isdir() or entry.issym()):
                    raise ValueError(name)
                entry.mode &= 0o1777
                dest.addfile(entry, src.extractfile(entry) if entry.isfile() else None)
