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

shutil.copy2(archive / 'ASL/app/src/main/assets/runtime/libasl-terminal-compat.so', assets)
subprocess.run([sys.executable, str(ng / 'runtime/android/build-launcher.py'), str(jni / 'libddexec.so')], check=True)
subprocess.run([sys.executable, str(ng / 'runtime/x11/stage.py'), str(assets)], check=True)

stage_components(assets)
subprocess.run([sys.executable, str(app.parent / 'ASL-Components/docker/stage.py')], check=True)

# 合成器由 build-wayland-qa.ps1 从源码构建。归档二进制缺少窗口标记和
# 透明背景 JNI，重新整理镜像或资产时不能把已构建的合成器换回旧版。
wayland_qa = stage / 'wayland-qa-jni/arm64-v8a'
wayland_qa.mkdir(parents=True, exist_ok=True)
for name in ('libwayland-server.so', 'libffi.so', 'libc++_shared.so'):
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
# 按真实行跨度整理 Camera2 YUV，避免在安卓和客体之间重复 JPEG 编解码。
subprocess.run([str(clang), '--target=aarch64-linux-android35', '-O3', '-Wall', '-Wextra',
                '-shared', '-fPIC', '-Wl,-z,max-page-size=16384', str(ng / 'runtime/android/camera_i420.c'),
                '-o', str(jni / 'libngcamera.so')], check=True)
# Shared guest ABI for both glibc and musl. Never link Android libc into the guest.
# 客体加载器不识别 Android 私有 RELR，构造函数的 INIT_ARRAY 必须使用普通 RELA。
for source, library in [('space_tun.c', 'libngtun.so'), ('guest_interfaces.c', 'libnginterfaces.so'),
                        ('render_device.c', 'libngrendernode.so'), ('render_gbm.c', 'libnggbm.so')]:
    subprocess.run([str(clang), '--target=aarch64-linux-android35', '-U_FORTIFY_SOURCE', '-O2',
                    '-Wl,--pack-dyn-relocs=none',
                    '-fno-stack-protector', '-nostdlib', '-shared', '-fPIC', '-mno-outline-atomics',
                    '-I', str(app.parent / 'ASL-Drivers/g2'),
                    '-Wl,-z,max-page-size=16384', str(ng / 'runtime/android' / source),
                    '-o', str(jni / library)], check=True)
subprocess.run([str(clang), '--target=aarch64-linux-android35', '-O2', '-static', '-Wall', '-Wextra',
                '-Wl,-z,max-page-size=16384', str(ng / 'runtime/android/isolation_probe.c'),
                '-o', str(jni / 'libngisolation.so')], check=True)

