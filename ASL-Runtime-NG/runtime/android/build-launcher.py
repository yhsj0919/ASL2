"""从只读归档构建 NG ARM64 动态程序启动器。"""
import hashlib
import os
from pathlib import Path
import subprocess
import sys

here = Path(__file__).resolve().parent
source = here.parents[1] / "archive/ASL/dependencies/runtime/ddexec.c"
data = source.read_bytes()
if hashlib.sha256(data).hexdigest() != "2495b9206d4ef90e1ec854de9a06a6298f751dc3d9de23980bf1a5d01817b2e4":
    raise ValueError("请先核对归档启动器入口及信号 ABI")
code = data.decode().replace("\r\n", "\n")
anchors = {
    "static size_t slen(": '#include "guest_glibc_start.h"\n\n',
    "    uintptr_t entry = has_interp ? interp.entry : prog.entry;": """
    // 覆盖直接启动加载器和带 PT_INTERP 的程序。静态 ELF 与 musl 保留原入口。
    const char *loader = has_interp ? prog.interp : basename;
    for (const char *s = loader; *s; ++s) if (*s == '/') loader = s + 1;
    if (seq(loader, "ld-linux-aarch64.so.1") && ng_early_glibc())
        die("cannot initialize glibc signal ABI", path, 0);
"""
}
for anchor, addition in anchors.items():
    if code.count(anchor) != 1:
        raise ValueError(f"找不到唯一入口 {anchor}")
    code = code.replace(anchor, addition + anchor)

windows = os.name == "nt"
host = "windows-x86_64" if windows else "linux-x86_64"
cc = Path(os.environ["ANDROID_HOME"]) / "ndk/29.0.14206865/toolchains/llvm/prebuilt" / host / "bin" / ("clang.exe" if windows else "clang")
output = Path(sys.argv[1])
output.parent.mkdir(exist_ok=True, parents=True)
subprocess.run([str(cc), "--target=aarch64-linux-android26", "-std=gnu11", "-Os",
                "-nostdlib", "-static-pie", "-fno-builtin", "-fno-stack-protector",
                "-Wl,-e,_start", "-Wl,-z,max-page-size=16384", "-I", str(here),
                "-x", "c", "-", "-o", str(output)], input=code.encode(), check=True)
# 该入口没有 CRT 或动态重定位阶段。未重定位的信号处理器地址会变成 SIG_DFL。
readelf = cc.with_name("llvm-readelf.exe" if windows else "llvm-readelf")
if b"R_AARCH64_" in subprocess.check_output([str(readelf), "-r", str(output)]):
    output.unlink()
    raise ValueError("NG 启动器存在未处理的重定位")
