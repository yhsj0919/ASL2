"""从本地已校验的 Ubuntu 依赖交叉构建普通客户端和 NG 受监督 V4L2 验收探针。"""
import argparse
import hashlib
import io
from pathlib import Path, PurePosixPath
import runpy
import shutil
import subprocess
import sys
import tarfile
import tempfile

HERE = Path(__file__).resolve().parent
DRIVERS = HERE.parents[1]
ARCHIVE = DRIVERS.parent / 'ASL-Runtime-NG/archive'
VIDEO = HERE.parent / 'assets/ng-video'
SAMPLE = ARCHIVE / 'ASL2-retired/build/asl2-chromium-acceptance-h264.mp4'
SYS = runpy.run_path(str(DRIVERS / 'turnip/build-probe.py'))
LIB, GCC = SYS['LIB'], SYS['GCC']


def headers(root, package, digest):
    src = SYS['POOL'] / package
    if hashlib.sha256(src.read_bytes()).hexdigest() != digest:
        raise ValueError(f'离线头文件校验失败 {src}')
    data = subprocess.check_output(['tar', '-xOf', src, 'data.tar.zst'])
    with tarfile.open(fileobj=io.BytesIO(data), mode='r|zst') as archive:
        for entry in archive:
            name = PurePosixPath(entry.name)
            if (not entry.isfile() or not name.is_relative_to('usr/include')
                    or '..' in name.parts or name.suffix != '.h'):
                continue
            target = root / name
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes(archive.extractfile(entry).read())


def sysroot(root):
    # 和图形探针使用同一 glibc、编译器启动文件和动态加载器，额外需要 Linux 的 V4L2 头文件。
    SYS['prepare'](root, DRIVERS / '.stage/g2/ng-space-driver.bundle')
    headers(root, 'l/linux/linux-libc-dev_7.0.0-48.48_arm64.deb',
            '91d24cb6a39ea9cf976822de0efa1fea7b32db9b76af5c74693e3f812f5a32ad')
    resources = subprocess.check_output(['clang', '-print-resource-dir'], text=True).strip()
    return ['clang', '--target=aarch64-linux-gnu', '-std=gnu11', '-O2', '-Wall',
            '-nostdinc', '-isystem', Path(resources) / 'include',
            '-isystem', 'usr/include/aarch64-linux-gnu', '-isystem', 'usr/include']


def va_adapter(dest):
    # 仅重建 NG 的 DRM 显示适配器。保留 libva 核心、VA 驱动和发行版的原文件。
    source = ARCHIVE / 'upstream/libva224-710eb465c627.tar'
    if hashlib.sha256(source.read_bytes()).hexdigest() != '25ba1a0d1bbd78edfa855bbfd6ac10565cb2b9c8687ae72256e3ee61424dbf92':
        raise ValueError('libva 源码不符')
    dest.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=DRIVERS / '.stage') as work:
        root = Path(work)
        compiler = sysroot(root)
        headers(root, 'libd/libdrm/libdrm-dev_2.4.134-3~ubuntu0.26.04.1_arm64.deb',
                '5736a5589d9b4fece1cbffc6ec5d8fe20adcc3793cbdcc5634415c79df639ae3')
        with tarfile.open(source) as archive:
            for entry in archive:
                path = PurePosixPath(entry.name)
                if not entry.isfile() or path.parent.as_posix() not in ('libva224/va', 'libva224/va/drm'):
                    continue
                if path.suffix not in ('.c', '.h', '.in'):
                    continue
                target = root / path.relative_to('libva224')
                target.parent.mkdir(parents=True, exist_ok=True)
                target.write_bytes(archive.extractfile(entry).read())
        version = (root / 'va/va_version.h.in').read_text(encoding='utf-8')
        for key, value in [('MAJOR_VERSION', '1'), ('MINOR_VERSION', '24'), ('MICRO_VERSION', '0'),
                           ('VERSION', '1.24.0')]:
            version = version.replace(f'@VA_API_{key}@', value)
        (root / 'va/va_version.h').write_text(version, encoding='utf-8')
        patch = shutil.which('patch') or Path(shutil.which('git')).parents[1] / 'usr/bin/patch.exe'
        patches = sorted((ARCHIVE / 'ASL2/dependencies/media-codec/libva').glob('*.patch'))
        for change in [*patches, HERE.parent / '0004-retain-verified-carrier.patch']:
            subprocess.run([patch, '-p1', '--batch', '--forward', '--fuzz=0'], cwd=root, check=True,
                           input=change.read_bytes().replace(b'\r\n', b'\n'))
        with tarfile.open(DRIVERS / '.stage/g2/ng-space-driver.bundle', 'r|*') as archive:
            for entry in archive:
                if entry.isfile() and entry.name.removeprefix('./') == 'lib/libdrm.so.2':
                    drm = archive.extractfile(entry).read()
                    if hashlib.sha256(drm).hexdigest() != 'deeaf31454662ddb7142b5a750d7330c89165197640fbc2d4091f59b31b75947':
                        raise ValueError('共享 libdrm 输入不符')
                    (root / 'libdrm.so.2').write_bytes(drm)
                    break
        inputs = ['va_drm', 'va_drm_auth', 'va_drm_utils']
        subprocess.run([*compiler, '-fPIC', '-I.', '-Iva', '-Iva/drm', '-Iusr/include/libdrm', '-c',
                        *(f'va/drm/{src}.c' for src in inputs)], cwd=root, check=True)
        subprocess.run([shutil.which('ld.lld') or 'ld.lld', '-m', 'aarch64linux', '-shared',
                        '-soname', 'libva-drm.so.2', '--build-id=sha1', '-z', 'defs', '-z', 'relro',
                        '-z', 'now', '-z', 'noexecstack', '-z', 'max-page-size=16384',
                        f'{LIB}/crti.o', f'{GCC}/crtbeginS.o', *(f'{src}.o' for src in inputs),
                        'libdrm.so.2', VIDEO / 'libva.so.2', f'{LIB}/libc.so.6',
                        f'{LIB}/libc_nonshared.a', f'{GCC}/libgcc.a', '--as-needed', f'{LIB}/ld-linux-aarch64.so.1',
                        f'{GCC}/crtendS.o', f'{LIB}/crtn.o', '-o', 'libva-drm.so.2'], cwd=root, check=True)
        shutil.copyfile(root / 'libva-drm.so.2', dest)
        print(dest, hashlib.sha256(dest.read_bytes()).hexdigest())


def build(dest, chrome):
    dest.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=DRIVERS / '.stage') as work:
        root = Path(work)
        compiler = sysroot(root)
        for name, bridge in [('ng-avc-probe', False), ('ng-avc-bridge', True)]:
            subprocess.run([*compiler, '-Wextra', '-Werror', '-fPIE',
                            *(['-DNG_AVC_CLIENT'] if bridge else []),
                            '-c', HERE / 'v4l2-avc.c', '-o', 'probe.o'], cwd=root, check=True)
            subprocess.run([shutil.which('ld.lld') or 'ld.lld', '-m', 'aarch64linux', '-pie',
                            '--dynamic-linker', SYS['INTERPRETER'],
                            '--build-id=sha1', '-z', 'relro', '-z', 'now', '-z', 'noexecstack',
                            '-z', 'max-page-size=16384', f'{LIB}/Scrt1.o', f'{LIB}/crti.o',
                            f'{GCC}/crtbeginS.o', 'probe.o', *([VIDEO / 'libng-devices.so.1'] if bridge else []),
                            f'{LIB}/libc.so.6', f'{LIB}/libc_nonshared.a', f'{GCC}/libgcc.a',
                            '--as-needed', f'{LIB}/ld-linux-aarch64.so.1',
                            f'{GCC}/crtendS.o', f'{LIB}/crtn.o', '-o', name], cwd=root, check=True)
        subprocess.run([sys.executable, HERE / 'avc-sample.py', SAMPLE, root / 'ng-avc-packets'], check=True)
        for name in ('ng-avc-probe', 'ng-avc-bridge', 'ng-avc-packets'):
            shutil.copyfile(root / name, dest / name)
            print(name, hashlib.sha256((dest / name).read_bytes()).hexdigest())
        if chrome:
            shutil.copyfile(SAMPLE, dest / 'ng-avc.mp4')
            shutil.copyfile(HERE / 'ng-avc.html', dest / 'ng-avc.html')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--output', type=Path, default=DRIVERS / '.stage/turnip/qa-assets')
    parser.add_argument('--chrome', action='store_true', help='同时准备 Chrome 的本地 MP4 原片')
    parser.add_argument('--va', type=Path, help='仅构建并输出指定路径的 libva-drm.so.2')
    options = parser.parse_args()
    if options.va:
        va_adapter(options.va)
    else:
        build(options.output, options.chrome)
