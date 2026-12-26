from pathlib import Path
import shutil
import subprocess
import sys
import os
from stage_components import stage_components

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

stage_components(assets)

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

