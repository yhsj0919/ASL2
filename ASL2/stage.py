from pathlib import Path
import shutil
import subprocess
import sys
import os
import gzip
import hashlib

app = Path(__file__).resolve().parent
ng = app.parent / 'ASL-Runtime-NG'
archive = ng / 'archive'
stage = app / '.stage'
assets = stage / 'assets'
jni = stage / 'jniLibs/arm64-v8a'
assets.mkdir(parents=True, exist_ok=True)
jni.mkdir(parents=True, exist_ok=True)
image = assets / 'ubuntu.tar.bundle'
temp = image.with_suffix('.tmp')
subprocess.run([sys.executable, str(ng / 'runtime/stage-rootfs.py'),
                str(archive / 'baseline/ubuntu-26.04-arm64'), str(temp)], check=True)
temp.replace(image)
shutil.copy2(archive / 'ASL/app/src/main/assets/runtime/libasl-terminal-compat.so', assets)
shutil.copy2(archive / 'ASL/app/src/main/jniLibs/arm64-v8a/libddexec.so', jni)
subprocess.run([sys.executable, str(ng / 'runtime/x11/stage.py'), str(assets)], check=True)

components = assets / 'asl-components'
components.mkdir(exist_ok=True)
g2 = Path(os.environ.get('ASL_G2_ARCHIVE', str(stage / 'g2-mesa-component.tar.gz')))
if not g2.is_file():
    raise FileNotFoundError('Build the G2/Mesa component and set ASL_G2_ARCHIVE to its .tar or .tar.gz')
g2_bundle = components / 'g2-mesa.bundle'
pending = g2_bundle.with_suffix('.tmp')
with g2.open('rb') as source:
    if source.peek(2)[:2] == b'\x1f\x8b':
        with pending.open('wb') as output:
            shutil.copyfileobj(source, output)
    else:
        with pending.open('wb') as output, gzip.GzipFile(filename='', fileobj=output, mode='wb', mtime=0) as zipped:
            shutil.copyfileobj(source, zipped)
pending.replace(g2_bundle)
for name, component in (('g2', g2_bundle), ('xwayland', assets / 'xwayland-24.1.15.bundle')):
    with component.open('rb') as source:
        digest = hashlib.file_digest(source, 'sha256').hexdigest()
    (components / (name + '.sha256')).write_text(digest + '\n', encoding='ascii')


distribution_assets = stage / 'distribution-assets'
distribution_assets.mkdir(exist_ok=True)
for name in ('debian', 'fedora'):
    shutil.copy2(ng / 'runtime/acceptance-images' / (name + '-oci.tar'), distribution_assets / (name + '-oci.bundle'))

# Stage the archived Android compositor only for the independent QA build.
wayland_qa = stage / 'wayland-qa-jni/arm64-v8a'
wayland_qa.mkdir(parents=True, exist_ok=True)
for name in ('libdroiddeckwayland.so', 'libwayland-server.so', 'libffi.so', 'libc++_shared.so'):
    shutil.copy2(archive / 'ASL/app/src/main/jniLibs/arm64-v8a' / name, wayland_qa)

# Build the metadata helper against the pinned ARM64 Android NDK.
sdk = Path(os.environ['ANDROID_HOME'])
host = 'windows-x86_64' if os.name == 'nt' else 'linux-x86_64'
clang = sdk / 'ndk/29.0.14206865/toolchains/llvm/prebuilt' / host / 'bin' / ('clang.exe' if os.name == 'nt' else 'clang')
subprocess.run([str(clang), '--target=aarch64-linux-android35', '-shared', '-fPIC',
                '-Wl,-z,max-page-size=16384', str(ng / 'runtime/android/backup_times.c'),
                '-o', str(jni / 'libngbackup.so')], check=True)
subprocess.run([str(clang), '--target=aarch64-linux-android35', '-O2', '-Wall', '-Wextra',
                '-Wl,-z,max-page-size=16384', str(ng / 'runtime/android/guest_session.c'),
                '-llog', '-o', str(jni / 'libngsession.so')], check=True)
subprocess.run([str(clang), '--target=aarch64-linux-android35', '-O2', '-static', '-Wall', '-Wextra',
                '-Wl,-z,max-page-size=16384', str(ng / 'runtime/android/isolation_probe.c'),
                '-o', str(jni / 'libngisolation.so')], check=True)

