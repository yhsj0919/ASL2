"""给 ASL 组装默认共享组件。独立调用时不重做系统镜像和合成器。"""
import gzip
import hashlib
import os
from pathlib import Path, PurePosixPath
import shutil
import tarfile
import uuid

APP = Path(__file__).resolve().parent
DEFAULT_DRIVER = APP.parent / 'ASL-Drivers/.stage/g2/ng-space-driver.bundle'
REQUIRED = {'g2.json', 'egl.json', 'lib/libvulkan_g2.so', 'lib/libng-render.so.1',
            'lib/gbm/dri_gbm.so', 'lib/dri/zink_dri.so', 'lib/dri/swrast_dri.so',
            'lib/libedit.so.2', 'lib/libtinfo.so.6'}


def stage_components(assets):
    components = assets / 'asl-components'
    components.mkdir(exist_ok=True)
    g2 = Path(os.environ.get('ASL_G2_ARCHIVE', DEFAULT_DRIVER))
    if not g2.is_file():
        raise FileNotFoundError('请先运行 ASL-Drivers/g2/package-scoped.py 或设置 ASL_G2_ARCHIVE 指向完成组包的驱动')
    bundle = components / 'g2-mesa.bundle'
    # A mode-0700 temp directory on Windows gives its children owner-only
    # ACLs even after rename. Use ordinary inherited build-directory ACLs.
    tmp = components / ('.stage-' + uuid.uuid4().hex)
    tmp.mkdir()
    try:
        pending = tmp / bundle.name
        with g2.open('rb') as source, pending.open('wb') as output:
            if source.peek(2)[:2] == b'\x1f\x8b':
                shutil.copyfileobj(source, output)
            else:
                with gzip.GzipFile(filename='', fileobj=output, mode='wb', mtime=0) as zipped:
                    shutil.copyfileobj(source, zipped)
        seen = set()
        with tarfile.open(pending, 'r:gz') as archive:
            for member in archive:
                path = PurePosixPath(member.name)
                if path.is_absolute() or '..' in path.parts or not (member.isfile() or member.isdir()):
                    raise ValueError(f'G2 包含无效条目 {path}')
                if member.isfile():
                    if str(path) in seen:
                        raise ValueError(f'G2 包含重复条目 {path}')
                    if not member.size and str(path) in REQUIRED:
                        raise ValueError(f'G2 组件文件为空 {path}')
                    seen.add(str(path))
        if REQUIRED - seen:
            raise ValueError(f'G2 组件缺少跨发行版运行库 {sorted(REQUIRED - seen)}')
        for name, component in (('g2', pending), ('xwayland', assets / 'xwayland-24.1.15.bundle')):
            with component.open('rb') as source:
                digest = hashlib.file_digest(source, 'sha256').hexdigest()
            (tmp / (name + '.sha256')).write_bytes((digest + '\n').encode('ascii'))
        pending.replace(bundle)
        for name in ('g2.sha256', 'xwayland.sha256'):
            (tmp / name).replace(components / name)
    finally:
        for name in (bundle.name, 'g2.sha256', 'xwayland.sha256'):
            (tmp / name).unlink(missing_ok=True)
        tmp.rmdir()


if __name__ == '__main__':
    stage_components(APP / '.stage/assets')
