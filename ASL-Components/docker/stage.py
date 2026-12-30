"""只打包 NG 的本机适配入口和 ARM64 清单，Docker 本体在首次安装时下载。"""
import argparse
import json
import os
from pathlib import Path
import shutil
import struct
import subprocess
import tempfile
import zipfile

from prepare import TOOLS

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]


def is_arm64_go(data):
    # 对齐 NG 的 elf_is_go。曾用 -buildid= 省去 Go 标识，文件权限及摘要均正常，
    # 但 CLI 包装程序再 exec 上游程序时无法按 Go 路径处理。只查 ELF 程序头，
    # 不依赖可能被 strip 清除的节名、调试符号或具体二进制文件名。
    if data[:6] != b"\x7fELF\x02\x01" or struct.unpack_from("<H", data, 18)[0] != 183:
        return False
    offset = struct.unpack_from("<Q", data, 32)[0]
    size, count = struct.unpack_from("<HH", data, 54)
    for i in range(count):
        kind, _, pos, _, _, length = struct.unpack_from("<IIQQQQ", data, offset + i * size)
        if kind != 4:  # PT_NOTE
            continue
        end = pos + length
        while pos + 16 <= end:
            name, desc = struct.unpack_from("<II", data, pos)
            if name == 4 and data[pos + 12:pos + 16] == b"Go\0\0":
                return True
            pos += 12 + ((name + 3) & ~3) + ((desc + 3) & ~3)
    return False


def stage(go=None):
    go = go or shutil.which("go") or ROOT / "ASL2/.stage/ng-docker16/toolchain/go/bin/go.exe"
    if not Path(go).is_file():
        raise FileNotFoundError("找不到 Go SDK，请将 go 加入 PATH 或使用 --go 指定路径")
    env = dict(os.environ, GOOS="linux", GOARCH="arm64", CGO_ENABLED="0",
               GOPROXY="off", GOTOOLCHAIN="local", GO111MODULE="off")
    env.setdefault("GOCACHE", str(HERE / "build/go-cache"))
    entries = json.loads((HERE / "arm64.lock.json").read_text(encoding="utf-8"))
    # 复用离线验收清单中的文件白名单。NG 提供本机运行时，不需要 rootlesskit。
    packages = ["\t".join((item["Package"], item["Size"], item["SHA256"], item["Filename"],
                           *TOOLS[item["Package"]]))
                for item in entries if item["Package"] != "docker-ce-rootless-extras"]
    dest = HERE / "assets/docker/ng-tools.zip"
    dest.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=HERE) as tmp:
        output = Path(tmp) / dest.name
        with zipfile.ZipFile(output, "w") as bundle:
            def add(name, data):
                bundle.writestr(zipfile.ZipInfo(name), data, compress_type=zipfile.ZIP_DEFLATED)
            add("packages.tsv", ("\n".join(packages) + "\n").encode())
            for tool in ("oci", "network", "compose"):
                directory = ROOT / "ASL-Runtime-NG/runtime" / tool
                binary = Path(tmp) / f"ng-{tool}"
                # NG 要识别静态 Go 程序并接管后续 exec。保留 ELF 中 Go 工具链生成的标识。
                subprocess.run([str(go), "build", "-trimpath", "-buildvcs=false",
                                "-ldflags=-s -w", "-o", str(binary), "."],
                               cwd=directory, env=env, check=True)
                data = binary.read_bytes()
                if not is_arm64_go(data):
                    raise RuntimeError(f"{binary.name} 缺少 ARM64 Go ELF 标识")
                add(binary.name, data)
        output.replace(dest)
    print(f"{dest}: {dest.stat().st_size} bytes")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--go", type=Path, help="Go SDK 的 go 可执行文件")
    args = parser.parse_args()
    stage(args.go.resolve() if args.go else None)
